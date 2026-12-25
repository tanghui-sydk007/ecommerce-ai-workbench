package io.github.aiops.workbench.connector;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.connector.ConnectorEnvelope.BatchIngestReport;
import io.github.aiops.workbench.connector.ConnectorEnvelope.ConflictRecord;
import io.github.aiops.workbench.connector.ConnectorEnvelope.IngestResult;
import io.github.aiops.workbench.connector.ConnectorEnvelope.IngestStatus;
import io.github.aiops.workbench.connector.ConnectorEnvelope.StoredEnvelope;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Server-bound external connector SPI service:
 * 1. Manages store-scoped read-only connections (ACTIVE / PAUSED / REVOKED).
 * 2. Validates and ingests contract v1.0 envelopes idempotently with revision-conflict journaling (no silent overwrite).
 * 3. Pre-reserves external action keys and enforces UNKNOWN reconciliation before any retry.
 */
@Lazy
@Service
public class ConnectorIngestService {
    public enum AdapterKind { FILE_IMPORT, ODOO_SANDBOX, STOREFRONT_SANDBOX, HELPDESK_SANDBOX }

    public enum ConnectionStatus { ACTIVE, PAUSED, REVOKED }

    public enum ActionStatus { RESERVED, SUCCEEDED, UNKNOWN, FAILED }

    public record Connection(
            UUID storeId, String connectionId, String sourceSystem, AdapterKind adapterKind,
            ConnectionStatus status, UUID createdBy, Instant createdAt, Instant updatedAt) {}

    public record ActionRecord(
            UUID storeId, Workspace workspace, UUID objectId, String actionKey, String actionKind,
            String requestDigest, ActionStatus status, UUID actorId, String receiptRef,
            String errorDetail, Instant createdAt, Instant updatedAt) {}

    public static class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    private static final String CONNECTION_ID_REGEX = "^[a-zA-Z0-9._-]{3,64}$";
    private static final String SOURCE_SYSTEM_REGEX = "^[a-z][a-z0-9._-]{1,63}$";
    private static final String ACTION_KEY_REGEX = "^[a-zA-Z0-9:._-]{4,128}$";
    private static final String ACTION_KIND_REGEX = "^[a-z][a-z0-9._-]{1,63}$";
    private static final int MAX_BATCH_SIZE = 500;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AccessControl access;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    ConnectorIngestService(AccessControl access, JdbcClient jdbc, TransactionTemplate transaction) {
        this.access = access;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    @Transactional
    public Connection registerConnection(ObjectKey scopeTarget, String connectionId,
                                         String sourceSystem, AdapterKind adapterKind) {
        if (scopeTarget == null || connectionId == null || !connectionId.matches(CONNECTION_ID_REGEX)
                || sourceSystem == null || !sourceSystem.matches(SOURCE_SYSTEM_REGEX) || adapterKind == null) {
            throw new IllegalArgumentException("Invalid connector connection definition");
        }
        var actor = requireManageAccess(scopeTarget);
        try {
            jdbc.sql("""
                    insert into connector_connection
                        (merchant_id, store_id, connection_id, source_system, adapter_kind, status, created_by)
                    values (?, ?, ?, ?, ?, 'ACTIVE', ?)
                    """).params(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId,
                    sourceSystem, adapterKind.name(), actor).update();
        } catch (DuplicateKeyException e) {
            throw new Conflict("Connection already exists for store");
        }
        return loadConnection(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId);
    }

    @Transactional
    public Connection updateConnectionStatus(ObjectKey scopeTarget, String connectionId, ConnectionStatus newStatus) {
        if (scopeTarget == null || connectionId == null || !connectionId.matches(CONNECTION_ID_REGEX)
                || newStatus == null) {
            throw new IllegalArgumentException("Target, valid connectionId, and status are required");
        }
        requireManageAccess(scopeTarget);
        var current = loadConnection(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId);
        if (current.status() == ConnectionStatus.REVOKED) {
            throw new Conflict("Revoked connection cannot be modified");
        }
        int updated = jdbc.sql("""
                update connector_connection
                   set status = ?, updated_at = clock_timestamp()
                 where merchant_id = ? and store_id = ? and connection_id = ? and status <> 'REVOKED'
                """).params(newStatus.name(), scopeTarget.merchantId(), scopeTarget.storeId(), connectionId).update();
        if (updated != 1) {
            throw new Conflict("Connection state changed concurrently");
        }
        return loadConnection(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId);
    }

    @Transactional(readOnly = true)
    public List<Connection> listConnections(ObjectKey scopeTarget) {
        if (scopeTarget == null) throw new IllegalArgumentException("Target required");
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        return jdbc.sql("""
                select store_id, connection_id, source_system, adapter_kind, status, created_by, created_at, updated_at
                from connector_connection
                where merchant_id = ? and store_id = ?
                order by connection_id
                """).params(scopeTarget.merchantId(), scopeTarget.storeId())
                .query((rs, n) -> mapConnection(rs)).list();
    }

    /**
     * Ingest a single standard envelope with server-bound merchant/store isolation, active connection check,
     * contract v1.0 validation, deduplication, and append-only revision-conflict journaling.
     */
    @Transactional
    public IngestResult ingest(ObjectKey scopeTarget, ConnectorEnvelope envelope) {
        if (scopeTarget == null || envelope == null) {
            throw new IllegalArgumentException("Target and envelope are required");
        }
        var actor = requireManageAccess(scopeTarget);
        Instant dbNow = jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single().toInstant();

        // Fail closed immediately on missing/paused/revoked connections before exposing payload validation details.
        // Skip SQL lookup if connectionId contains NUL bytes so EnvelopeValidator rejects it cleanly without PG 22021.
        // FOR SHARE serializes against concurrent PAUSED/REVOKED updates without hiding REVOKED rows under FOR UPDATE RLS.
        if (envelope.connectionId() != null && !envelope.connectionId().isBlank()
                && envelope.connectionId().indexOf('\u0000') < 0) {
            var conn = loadConnectionForShare(scopeTarget.merchantId(), scopeTarget.storeId(), envelope.connectionId());
            if (conn.status() != ConnectionStatus.ACTIVE) {
                throw new AccessDeniedException("Connector connection is not ACTIVE: " + conn.status());
            }
            if (envelope.sourceSystem() != null && !conn.sourceSystem().equals(envelope.sourceSystem())) {
                throw new AccessDeniedException("Envelope sourceSystem does not match registered connection");
            }
        }

        var errors = EnvelopeValidator.validate(envelope, dbNow);
        if (!errors.isEmpty()) {
            return new IngestResult(IngestStatus.REJECTED, null, null, null, errors);
        }

        var validated = EnvelopeValidator.validateAndNormalize(envelope, dbNow);
        var insertedId = jdbc.sql("""
                insert into connector_envelope (
                    merchant_id, store_id, connection_id, record_type, source_system, source_event_id,
                    source_revision, data_class, locator, observed_at, received_at, ingested_at,
                    content_digest, payload_json, ingested_by)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), ?)
                on conflict (merchant_id, store_id, connection_id, source_system, source_event_id, source_revision)
                do nothing
                returning id
                """).params(
                scopeTarget.merchantId(), scopeTarget.storeId(), envelope.connectionId(), envelope.recordType(),
                envelope.sourceSystem(), envelope.sourceEventId(), envelope.sourceRevision(),
                validated.dataClass().name(), envelope.locator(),
                OffsetDateTime.ofInstant(validated.observedAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(validated.receivedAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(dbNow, ZoneOffset.UTC),
                validated.contentDigest(), validated.canonicalPayloadJson(), actor)
                .query(UUID.class).optional();
        if (insertedId.isPresent()) {
            return new IngestResult(IngestStatus.ACCEPTED, insertedId.get(), null,
                    validated.contentDigest(), List.of());
        }

        var existing = jdbc.sql("""
                select id, content_digest from connector_envelope
                where merchant_id = ? and store_id = ? and connection_id = ?
                  and source_system = ? and source_event_id = ? and source_revision = ?
                """).params(scopeTarget.merchantId(), scopeTarget.storeId(), envelope.connectionId(),
                envelope.sourceSystem(), envelope.sourceEventId(), envelope.sourceRevision())
                .query((rs, n) -> new ExistingDigest(rs.getObject("id", UUID.class), rs.getString("content_digest")))
                .single();
        if (existing.digest().equals(validated.contentDigest())) {
            return new IngestResult(IngestStatus.DEDUPLICATED, existing.id(), null,
                    existing.digest(), List.of());
        }

        UUID conflictId = jdbc.sql("""
                insert into connector_conflict (
                    merchant_id, store_id, connection_id, record_type, source_system, source_event_id,
                    source_revision, existing_digest, incoming_digest, existing_envelope_id, detected_by)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                returning id
                """).params(
                scopeTarget.merchantId(), scopeTarget.storeId(), envelope.connectionId(), envelope.recordType(),
                envelope.sourceSystem(), envelope.sourceEventId(), envelope.sourceRevision(),
                existing.digest(), validated.contentDigest(), existing.id(), actor)
                .query(UUID.class).single();
        return new IngestResult(IngestStatus.CONFLICTED, existing.id(), conflictId,
                validated.contentDigest(), List.of());
    }

    /**
     * Ingest a batch with per-item transaction isolation so partial rejections or revision conflicts
     * never roll back valid sibling envelopes. Totals always satisfy accepted + deduplicated + conflicted + rejected == input.
     */
    @Transactional(propagation = Propagation.NEVER)
    public BatchIngestReport ingestBatch(ObjectKey scopeTarget, List<ConnectorEnvelope> envelopes) {
        if (scopeTarget == null || envelopes == null || envelopes.size() > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("Target and bounded envelopes list (<= " + MAX_BATCH_SIZE + ") required");
        }
        // Fail closed on unauthorized callers even for empty batches.
        transaction.executeWithoutResult(tx -> requireManageAccess(scopeTarget));

        int accepted = 0;
        int deduplicated = 0;
        int conflicted = 0;
        int rejected = 0;
        var results = new ArrayList<IngestResult>(envelopes.size());
        for (ConnectorEnvelope env : envelopes) {
            if (env == null) {
                rejected++;
                results.add(new IngestResult(IngestStatus.REJECTED, null, null, null,
                        List.of(new ConnectorEnvelope.ValidationError("INVALID_ENVELOPE", "$", "Envelope must not be null"))));
                continue;
            }
            IngestResult item = transaction.execute(tx -> ingest(scopeTarget, env));
            if (item == null) throw new IllegalStateException("Unexpected null ingest result");
            results.add(item);
            switch (item.status()) {
                case ACCEPTED -> accepted++;
                case DEDUPLICATED -> deduplicated++;
                case CONFLICTED -> conflicted++;
                case REJECTED -> rejected++;
            }
        }
        return new BatchIngestReport(accepted, deduplicated, conflicted, rejected, results);
    }

    /**
     * Ingest a batch of raw JSON envelope maps so unknown or forbidden top-level keys
     * (such as client-supplied {@code merchantId}, {@code storeId}, or {@code apiToken})
     * are explicitly rejected instead of silently dropped during DTO binding.
     */
    @Transactional(propagation = Propagation.NEVER)
    public BatchIngestReport ingestRawBatch(ObjectKey scopeTarget, List<Map<String, Object>> rawEnvelopes) {
        if (scopeTarget == null || rawEnvelopes == null || rawEnvelopes.size() > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("Target and bounded envelopes list (<= " + MAX_BATCH_SIZE + ") required");
        }
        transaction.executeWithoutResult(tx -> requireManageAccess(scopeTarget));

        int accepted = 0;
        int deduplicated = 0;
        int conflicted = 0;
        int rejected = 0;
        var results = new ArrayList<IngestResult>(rawEnvelopes.size());
        for (Map<String, Object> raw : rawEnvelopes) {
            if (raw == null) {
                rejected++;
                results.add(new IngestResult(IngestStatus.REJECTED, null, null, null,
                        List.of(new ConnectorEnvelope.ValidationError("INVALID_ENVELOPE", "$", "Envelope must not be null"))));
                continue;
            }
            IngestResult item = transaction.execute(tx -> ingestRaw(scopeTarget, raw));
            if (item == null) throw new IllegalStateException("Unexpected null ingest result");
            results.add(item);
            switch (item.status()) {
                case ACCEPTED -> accepted++;
                case DEDUPLICATED -> deduplicated++;
                case CONFLICTED -> conflicted++;
                case REJECTED -> rejected++;
            }
        }
        return new BatchIngestReport(accepted, deduplicated, conflicted, rejected, results);
    }

    @SuppressWarnings("unchecked")
    private IngestResult ingestRaw(ObjectKey scopeTarget, Map<String, Object> raw) {
        requireManageAccess(scopeTarget);
        Instant dbNow = jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single().toInstant();

        if (raw.get("connectionId") instanceof String cid && !cid.isBlank() && cid.indexOf('\u0000') < 0) {
            var conn = loadConnectionForShare(scopeTarget.merchantId(), scopeTarget.storeId(), cid);
            if (conn.status() != ConnectionStatus.ACTIVE) {
                throw new AccessDeniedException("Connector connection is not ACTIVE: " + conn.status());
            }
            if (raw.get("sourceSystem") instanceof String ss && !conn.sourceSystem().equals(ss)) {
                throw new AccessDeniedException("Envelope sourceSystem does not match registered connection");
            }
        }

        var rawErrors = EnvelopeValidator.validateRawMap(raw, dbNow);
        if (!rawErrors.isEmpty()) {
            return new IngestResult(IngestStatus.REJECTED, null, null, null, rawErrors);
        }

        var env = new ConnectorEnvelope(
                (String) raw.get("contractVersion"),
                (String) raw.get("recordType"),
                (String) raw.get("sourceSystem"),
                (String) raw.get("connectionId"),
                (String) raw.get("sourceEventId"),
                (String) raw.get("sourceRevision"),
                (String) raw.get("observedAt"),
                (String) raw.get("receivedAt"),
                (String) raw.get("dataClass"),
                (String) raw.get("locator"),
                (Map<String, Object>) raw.get("payload"));
        return ingest(scopeTarget, env);
    }

    @Transactional(readOnly = true)
    public List<StoredEnvelope> listEnvelopes(ObjectKey scopeTarget, String connectionId) {
        if (scopeTarget == null || connectionId == null || !connectionId.matches(CONNECTION_ID_REGEX)) {
            throw new IllegalArgumentException("Target and valid connectionId are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        access.require(scopeTarget, Field.ORIGINAL, Action.READ);
        return jdbc.sql("""
                select id, connection_id, record_type, source_system, source_event_id, source_revision,
                       data_class, locator, observed_at, received_at, ingested_at, content_digest, payload_json::text
                from connector_envelope
                where merchant_id = ? and store_id = ? and connection_id = ?
                order by ingested_at desc, id desc
                """).params(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId)
                .query((rs, n) -> new StoredEnvelope(
                        rs.getObject("id", UUID.class),
                        rs.getString("connection_id"),
                        rs.getString("record_type"),
                        rs.getString("source_system"),
                        rs.getString("source_event_id"),
                        rs.getString("source_revision"),
                        rs.getString("data_class"),
                        rs.getString("locator"),
                        rs.getObject("observed_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("received_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("ingested_at", OffsetDateTime.class).toInstant(),
                        rs.getString("content_digest"),
                        rs.getString("payload_json"))).list();
    }

    @Transactional(readOnly = true)
    public List<ConflictRecord> listConflicts(ObjectKey scopeTarget, String connectionId) {
        if (scopeTarget == null || connectionId == null || !connectionId.matches(CONNECTION_ID_REGEX)) {
            throw new IllegalArgumentException("Target and valid connectionId are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        access.require(scopeTarget, Field.ORIGINAL, Action.READ);
        return jdbc.sql("""
                select id, connection_id, record_type, source_system, source_event_id, source_revision,
                       existing_digest, incoming_digest, existing_envelope_id, detected_at
                from connector_conflict
                where merchant_id = ? and store_id = ? and connection_id = ?
                order by detected_at desc, id desc
                """).params(scopeTarget.merchantId(), scopeTarget.storeId(), connectionId)
                .query((rs, n) -> new ConflictRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("connection_id"),
                        rs.getString("record_type"),
                        rs.getString("source_system"),
                        rs.getString("source_event_id"),
                        rs.getString("source_revision"),
                        rs.getString("existing_digest"),
                        rs.getString("incoming_digest"),
                        rs.getObject("existing_envelope_id", UUID.class),
                        rs.getObject("detected_at", OffsetDateTime.class).toInstant())).list();
    }

    /**
     * Pre-reserve an action key inside a DB transaction BEFORE any future external write call.
     * Prevents cross-object key hijacking, parameter drift, and blind retries while UNKNOWN.
     */
    @Transactional
    public ActionRecord reserveAction(ObjectKey scopeTarget, String actionKey, String actionKind,
                                      Map<String, Object> actionParams) {
        if (scopeTarget == null || actionKey == null || !actionKey.matches(ACTION_KEY_REGEX)
                || actionKind == null || !actionKind.matches(ACTION_KIND_REGEX) || actionParams == null) {
            throw new IllegalArgumentException("Invalid action reservation parameters");
        }
        var actor = access.require(scopeTarget, Field.SUMMARY, Action.EDIT).subjectId();
        String requestDigest = hashActionParams(actionKind, actionParams);

        var inserted = jdbc.sql("""
                insert into connector_action_key (
                    merchant_id, store_id, workspace, object_id, action_key, action_kind,
                    request_digest, status, actor_id)
                values (?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?)
                on conflict (merchant_id, store_id, action_key) do nothing
                returning store_id, workspace, object_id, action_key, action_kind, request_digest,
                          status, actor_id, receipt_ref, error_detail, created_at, updated_at
                """).params(scopeTarget.merchantId(), scopeTarget.storeId(), scopeTarget.workspace().name(),
                scopeTarget.objectId(), actionKey, actionKind, requestDigest, actor)
                .query((rs, n) -> mapAction(rs)).optional();
        if (inserted.isPresent()) {
            return inserted.get();
        }

        var existing = loadAction(scopeTarget.merchantId(), scopeTarget.storeId(), actionKey);
        if (existing.workspace() != scopeTarget.workspace() || !existing.objectId().equals(scopeTarget.objectId())) {
            throw new Conflict("Action key already claimed by another object");
        }
        if (!existing.actionKind().equals(actionKind) || !existing.requestDigest().equals(requestDigest)) {
            throw new Conflict("Action parameters changed for existing actionKey");
        }
        return switch (existing.status()) {
            case SUCCEEDED -> existing; // Idempotent replay of completed action without duplicate write.
            case UNKNOWN -> throw new Conflict("Action is UNKNOWN and must be reconciled before retry");
            case RESERVED -> throw new Conflict("Action is already reserved in flight");
            case FAILED -> throw new Conflict("Action previously failed; allocate a new actionKey");
        };
    }

    /** Settle a RESERVED action as SUCCEEDED only after strict scope and digest receipt verification. */
    @Transactional
    public ActionRecord settleAction(ObjectKey scopeTarget, String actionKey,
                                     String expectedRequestDigest, String receiptRef) {
        if (scopeTarget == null || actionKey == null || !actionKey.matches(ACTION_KEY_REGEX)
                || expectedRequestDigest == null
                || receiptRef == null || receiptRef.isBlank() || receiptRef.length() > 256
                || receiptRef.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Valid target, actionKey, digest, and receiptRef are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.EDIT);
        var current = loadAction(scopeTarget.merchantId(), scopeTarget.storeId(), actionKey);
        verifyActionOwnershipAndDigest(scopeTarget, current, expectedRequestDigest);
        if (current.status() != ActionStatus.RESERVED) {
            throw new Conflict("Only RESERVED action can be settled directly; current status=" + current.status());
        }
        return updateActionRow(scopeTarget, actionKey, ActionStatus.RESERVED, ActionStatus.SUCCEEDED,
                receiptRef.trim(), null);
    }

    /** Mark a timed-out or lost-receipt RESERVED action as UNKNOWN to block blind retries until reconciled. */
    @Transactional
    public ActionRecord markActionUnknown(ObjectKey scopeTarget, String actionKey, String detail) {
        if (scopeTarget == null || actionKey == null || !actionKey.matches(ACTION_KEY_REGEX)
                || detail == null || detail.isBlank()
                || detail.length() > 512 || detail.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Target, valid actionKey, and bounded detail are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.EDIT);
        var current = loadAction(scopeTarget.merchantId(), scopeTarget.storeId(), actionKey);
        if (current.workspace() != scopeTarget.workspace() || !current.objectId().equals(scopeTarget.objectId())) {
            throw new AccessDeniedException("Action ownership mismatch");
        }
        if (current.status() != ActionStatus.RESERVED) {
            throw new Conflict("Only RESERVED action can be marked UNKNOWN; current status=" + current.status());
        }
        return updateActionRow(scopeTarget, actionKey, ActionStatus.RESERVED, ActionStatus.UNKNOWN,
                null, detail.trim());
    }

    /** Reconcile an UNKNOWN action to SUCCEEDED (with verified receiptRef) or FAILED after upstream status lookup. */
    @Transactional
    public ActionRecord reconcileAction(ObjectKey scopeTarget, String actionKey, String expectedRequestDigest,
                                        boolean upstreamSucceeded, String receiptRef, String detail) {
        if (scopeTarget == null || actionKey == null || !actionKey.matches(ACTION_KEY_REGEX)
                || expectedRequestDigest == null) {
            throw new IllegalArgumentException("Target, valid actionKey, and expectedRequestDigest are required");
        }
        if (upstreamSucceeded) {
            if (receiptRef == null || receiptRef.isBlank() || receiptRef.length() > 256
                    || receiptRef.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("Reconciling to SUCCEEDED requires non-blank receiptRef");
            }
            if (detail != null && (detail.length() > 512 || detail.indexOf('\u0000') >= 0)) {
                throw new IllegalArgumentException("Reconciliation detail must be <= 512 chars without NUL bytes");
            }
        } else {
            if (receiptRef != null || detail == null || detail.isBlank() || detail.length() > 512
                    || detail.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("Reconciling to FAILED requires null receiptRef and bounded detail");
            }
        }
        String normalizedDetail = (detail == null || detail.isBlank()) ? null : detail.trim();
        access.require(scopeTarget, Field.SUMMARY, Action.EDIT);
        var current = loadAction(scopeTarget.merchantId(), scopeTarget.storeId(), actionKey);
        verifyActionOwnershipAndDigest(scopeTarget, current, expectedRequestDigest);
        if (current.status() != ActionStatus.UNKNOWN) {
            throw new Conflict("Only UNKNOWN action can be reconciled; current status=" + current.status());
        }
        return updateActionRow(scopeTarget, actionKey, ActionStatus.UNKNOWN,
                upstreamSucceeded ? ActionStatus.SUCCEEDED : ActionStatus.FAILED,
                upstreamSucceeded ? receiptRef.trim() : null,
                normalizedDetail);
    }

    /** Compute the canonical SHA-256 request digest for action reservation and independent receipt verification. */
    public static String computeActionRequestDigest(String actionKind, Map<String, Object> actionParams) {
        if (actionKind == null || !actionKind.matches(ACTION_KIND_REGEX) || actionParams == null) {
            throw new IllegalArgumentException("Valid actionKind and actionParams are required");
        }
        return hashActionParams(actionKind, actionParams);
    }

    @Transactional(readOnly = true)
    public ActionRecord getAction(ObjectKey scopeTarget, String actionKey) {
        if (scopeTarget == null || actionKey == null || !actionKey.matches(ACTION_KEY_REGEX)) {
            throw new IllegalArgumentException("Target and valid actionKey are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        var record = loadAction(scopeTarget.merchantId(), scopeTarget.storeId(), actionKey);
        if (record.workspace() != scopeTarget.workspace() || !record.objectId().equals(scopeTarget.objectId())) {
            throw new AccessDeniedException("Action ownership mismatch");
        }
        return record;
    }

    private UUID requireManageAccess(ObjectKey scopeTarget) {
        var actor = access.require(scopeTarget, Field.SUMMARY, Action.EDIT).subjectId();
        access.require(scopeTarget, Field.ORIGINAL, Action.EDIT);
        return actor;
    }

    private Connection loadConnection(UUID merchantId, UUID storeId, String connectionId) {
        if (connectionId == null || connectionId.indexOf('\u0000') >= 0) {
            throw new AccessDeniedException("Connector connection unavailable");
        }
        return jdbc.sql("""
                select store_id, connection_id, source_system, adapter_kind, status, created_by, created_at, updated_at
                from connector_connection
                where merchant_id = ? and store_id = ? and connection_id = ?
                """).params(merchantId, storeId, connectionId).query((rs, n) -> mapConnection(rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Connector connection unavailable"));
    }

    private Connection loadConnectionForShare(UUID merchantId, UUID storeId, String connectionId) {
        if (connectionId == null || connectionId.indexOf('\u0000') >= 0) {
            throw new AccessDeniedException("Connector connection unavailable");
        }
        return jdbc.sql("""
                select store_id, connection_id, source_system, adapter_kind, status, created_by, created_at, updated_at
                from connector_connection
                where merchant_id = ? and store_id = ? and connection_id = ?
                for share
                """).params(merchantId, storeId, connectionId).query((rs, n) -> mapConnection(rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Connector connection unavailable"));
    }

    private ActionRecord loadAction(UUID merchantId, UUID storeId, String actionKey) {
        if (actionKey == null || actionKey.indexOf('\u0000') >= 0) {
            throw new AccessDeniedException("Action record unavailable");
        }
        return jdbc.sql("""
                select store_id, workspace, object_id, action_key, action_kind, request_digest,
                       status, actor_id, receipt_ref, error_detail, created_at, updated_at
                from connector_action_key
                where merchant_id = ? and store_id = ? and action_key = ?
                """).params(merchantId, storeId, actionKey).query((rs, n) -> mapAction(rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Action record unavailable"));
    }

    private ActionRecord updateActionRow(ObjectKey scopeTarget, String actionKey,
                                         ActionStatus expectedStatus, ActionStatus targetStatus,
                                         String receiptRef, String detail) {
        return jdbc.sql("""
                update connector_action_key
                   set status = ?, receipt_ref = ?, error_detail = ?, updated_at = clock_timestamp()
                 where merchant_id = ? and store_id = ? and action_key = ? and status = ?
                returning store_id, workspace, object_id, action_key, action_kind, request_digest,
                          status, actor_id, receipt_ref, error_detail, created_at, updated_at
                """).params(targetStatus.name(), receiptRef, detail, scopeTarget.merchantId(),
                scopeTarget.storeId(), actionKey, expectedStatus.name())
                .query((rs, n) -> mapAction(rs)).optional()
                .orElseThrow(() -> new Conflict("Action state changed concurrently"));
    }

    private static void verifyActionOwnershipAndDigest(ObjectKey scopeTarget, ActionRecord current,
                                                       String expectedRequestDigest) {
        if (current.workspace() != scopeTarget.workspace() || !current.objectId().equals(scopeTarget.objectId())) {
            throw new AccessDeniedException("Action ownership mismatch");
        }
        if (!current.requestDigest().equals(expectedRequestDigest)) {
            throw new Conflict("Receipt request digest does not match reserved action");
        }
    }

    private static String hashActionParams(String actionKind, Map<String, Object> params) {
        rejectForbiddenKeys(params);
        Object canonical = EnvelopeValidator.canonicalize(params);
        return EnvelopeValidator.sha256Hex(actionKind + "|" + JSON.writeValueAsString(canonical));
    }

    private static void rejectForbiddenKeys(Object value) {
        if (value instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String k) || EnvelopeValidator.isForbiddenPayloadKey(k)) {
                    throw new IllegalArgumentException("Forbidden tenant, sensitive, or invalid key in action parameters: "
                            + entry.getKey());
                }
                rejectForbiddenKeys(entry.getValue());
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                rejectForbiddenKeys(item);
            }
        }
    }

    private record ExistingDigest(UUID id, String digest) {}

    private static Connection mapConnection(ResultSet rs) throws SQLException {
        return new Connection(
                rs.getObject("store_id", UUID.class),
                rs.getString("connection_id"),
                rs.getString("source_system"),
                AdapterKind.valueOf(rs.getString("adapter_kind")),
                ConnectionStatus.valueOf(rs.getString("status")),
                rs.getObject("created_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static ActionRecord mapAction(ResultSet rs) throws SQLException {
        return new ActionRecord(
                rs.getObject("store_id", UUID.class),
                Workspace.valueOf(rs.getString("workspace")),
                rs.getObject("object_id", UUID.class),
                rs.getString("action_key"),
                rs.getString("action_kind"),
                rs.getString("request_digest"),
                ActionStatus.valueOf(rs.getString("status")),
                rs.getObject("actor_id", UUID.class),
                rs.getString("receipt_ref"),
                rs.getString("error_detail"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
