package io.github.aiops.workbench.generation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.generation.AiCapabilityCatalog.Capability;
import io.github.aiops.workbench.generation.AiCapabilityCatalog.LifecycleStatus;
import io.github.aiops.workbench.generation.ModelProvider.ModelRequest;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.FieldSetPruner;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Governed AI execution pipeline:
 * 1. Enforces store/workspace/field MODEL_INPUT permissions and active non-withdrawn evidence revision.
 * 2. Prunes payload strictly to the capability's allowedFields and strips tenant/PII keys via FieldSetPruner.
 * 3. Persists an atomic IN_FLIGHT audit claim with per-request budget reservation before calling external providers.
 * 4. Runs external providers strictly outside DB transactions, re-verifies grants on Phase 2, and settles once.
 */
@Lazy
@Service
public class AiRuntimeService {
    public enum OperationMode { TRIAL, EXECUTE }

    public enum ExecutionStatus { IN_FLIGHT, SUCCEEDED, FALLBACK_MANUAL, RATE_LIMITED, BUDGET_EXCEEDED, DENIED }

    public record ExecutionResult(UUID auditId, OperationMode operationMode, String capabilityCode,
                                  String capabilityVersion, long evidenceRevision, ModelTier tier,
                                  String resolvedProvider, Set<String> prunedFields, String inputDigest,
                                  ExecutionStatus status, String outputText, String fallbackReason,
                                  int unitsCharged, Instant createdAt) {}

    private record PreparedCall(UUID actorId, OperationMode mode, Capability capability, long evidenceRevision,
                                FieldSetPruner.Pruned pruned, String inputDigest, ExecutionResult replay) {}

    private record ClaimedRun(UUID auditId, LocalDate budgetDay, int reservedUnits, ExecutionResult terminalResult) {}

    private record SettledRelease(LocalDate budgetDay, int reservedUnits) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AccessControl access;
    private final Revisions revisions;
    private final AiCapabilityCatalog catalog;
    private final GenerationRateLimit rate;
    private final ModelRouter router;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    AiRuntimeService(AccessControl access, Revisions revisions, AiCapabilityCatalog catalog,
                     GenerationRateLimit rate, ModelRouter router, JdbcClient jdbc,
                     TransactionTemplate transaction) {
        this.access = access;
        this.revisions = revisions;
        this.catalog = catalog;
        this.rate = rate;
        this.router = router;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** Execute a DRAFT capability trial; promotes DRAFT -> TRIALED only on SUCCEEDED outcome. */
    @Transactional(propagation = Propagation.NEVER)
    public ExecutionResult trial(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                 long evidenceRevision, Map<Field, Map<String, Object>> rawSections) {
        return run(target, requestId, capabilityCode, version, evidenceRevision, rawSections, OperationMode.TRIAL, null);
    }

    /** Execute an ACTIVE capability with strict field pruning, budget reservation, and idempotent audit. */
    @Transactional(propagation = Propagation.NEVER)
    public ExecutionResult execute(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                   long evidenceRevision, Map<Field, Map<String, Object>> rawSections) {
        return run(target, requestId, capabilityCode, version, evidenceRevision, rawSections, OperationMode.EXECUTE, null);
    }

    /** Package-private test hook invoked strictly outside DB transactions right before provider dispatch. */
    @Transactional(propagation = Propagation.NEVER)
    ExecutionResult executeWithHook(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                    long evidenceRevision, Map<Field, Map<String, Object>> rawSections,
                                    Runnable beforeProvider) {
        return run(target, requestId, capabilityCode, version, evidenceRevision, rawSections,
                OperationMode.EXECUTE, beforeProvider);
    }

    @Transactional
    public List<ExecutionResult> auditHistory(ObjectKey target) {
        if (target == null) throw new IllegalArgumentException("Target required");
        long currentRevision = revisions.lockForRead(target);
        var visibleCitations = new java.util.HashMap<Long, Boolean>();
        for (var entry : revisions.history(target)) {
            if (entry.operation() == Revisions.Operation.CITE) {
                visibleCitations.put(entry.revision(), !entry.withdrawn());
            }
        }
        var rows = jdbc.sql("""
                select a.id, a.operation_mode, a.capability_code, a.capability_version, a.evidence_revision,
                       a.requested_tier, a.resolved_provider, a.pruned_fields, a.input_digest, a.status,
                       a.output_text, a.fallback_reason, a.units_charged, a.created_at, c.allowed_fields
                from ai_route_audit a
                join ai_capability c
                  on c.merchant_id = a.merchant_id
                 and c.store_id = a.store_id
                 and c.capability_code = a.capability_code
                 and c.version = a.capability_version
                where a.merchant_id = ? and a.store_id = ? and a.workspace = ? and a.object_id = ?
                  and a.status <> 'IN_FLIGHT'
                order by a.created_at desc
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId())
                .query((rs, n) -> mapAuditWithFields(rs)).list();
        var checked = new LinkedHashSet<Field>();
        var results = new ArrayList<ExecutionResult>(rows.size());
        for (var row : rows) {
            for (Field field : row.allowedFields()) {
                if (checked.add(field)) {
                    access.require(target, field, Action.READ);
                }
            }
            var raw = row.result();
            Boolean activeCitation = visibleCitations.get(raw.evidenceRevision());
            if (activeCitation == null) {
                throw new AccessDeniedException("Cited evidence unavailable");
            }
            ExecutionResult safe = (raw.evidenceRevision() == currentRevision && activeCitation) ? raw
                    : new ExecutionResult(raw.auditId(), raw.operationMode(), raw.capabilityCode(),
                            raw.capabilityVersion(), raw.evidenceRevision(), raw.tier(), raw.resolvedProvider(),
                            raw.prunedFields(), raw.inputDigest(), raw.status(), null, raw.fallbackReason(),
                            raw.unitsCharged(), raw.createdAt());
            results.add(safe);
        }
        return List.copyOf(results);
    }

    private ExecutionResult run(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                long evidenceRevision, Map<Field, Map<String, Object>> rawSections,
                                OperationMode mode, Runnable beforeProvider) {
        if (target == null || requestId == null || capabilityCode == null || version == null
                || evidenceRevision < 1 || rawSections == null) {
            throw new IllegalArgumentException("Target, requestId, capability, revision, and sections are required");
        }

        // Phase 1 TX: verify permissions & evidence first, check idempotent replay BEFORE lifecycle status,
        // and only enforce DRAFT/ACTIVE status for brand-new requests.
        PreparedCall prepared = transaction.execute(tx -> {
            var actor = authorizeCall(target, mode);
            var capability = catalog.load(target.merchantId(), target.storeId(), capabilityCode, version);
            validatePermissionsAndEvidence(target, capability, evidenceRevision);
            var pruned = FieldSetPruner.prune(capability.allowedFields(), rawSections);
            String digest = digest(mode, capability.code(), capability.version(), evidenceRevision, pruned.payload());
            var existing = findReplayOrRejectInFlight(target, actor, requestId, mode,
                    capabilityCode, version, evidenceRevision, digest);
            if (existing != null) {
                return new PreparedCall(actor, mode, capability, evidenceRevision, pruned, digest, existing);
            }
            validateLifecycleStatus(capability, mode);
            return new PreparedCall(actor, mode, capability, evidenceRevision, pruned, digest, null);
        });
        if (prepared == null) throw new IllegalStateException("Failed to prepare execution");
        if (prepared.replay() != null) return prepared.replay();

        var cap = prepared.capability();
        boolean permitted = rate.allowCapability(target.merchantId(), cap.code(), 60);
        if (!permitted) {
            return recordRateLimitedOutcome(target, requestId, prepared);
        }

        int unitsToReserve = Math.min(cap.maxUnits(), switch (cap.tier()) {
            case FAST -> 1;
            case STANDARD -> 2;
            case REASONING -> 3;
        });

        // Phase 1.5 TX: re-verify grants & evidence after Redis call, atomically claim IN_FLIGHT & reserve budget.
        ClaimedRun claimed = transaction.execute(tx -> {
            var actor = authorizeCall(target, mode);
            var freshCap = catalog.load(target.merchantId(), target.storeId(), capabilityCode, version);
            validatePermissionsAndEvidence(target, freshCap, evidenceRevision);
            var existing = findReplayOrRejectInFlight(target, actor, requestId, mode,
                    capabilityCode, version, evidenceRevision, prepared.inputDigest());
            if (existing != null) {
                return new ClaimedRun(null, null, 0, existing);
            }
            validateLifecycleStatus(freshCap, mode);
            LocalDate day = reserveUnits(target.merchantId(), unitsToReserve);
            if (day == null) {
                var inserted = tryInsertAudit(target, actor, requestId, prepared, ExecutionStatus.BUDGET_EXCEEDED,
                        "budget-ledger", null, "Daily merchant budget exhausted; fallback to manual handling",
                        0, 0, null);
                if (inserted.isPresent()) {
                    return new ClaimedRun(null, null, 0, inserted.get());
                }
                var winner = findReplayOrRejectInFlight(target, actor, requestId, mode,
                        capabilityCode, version, evidenceRevision, prepared.inputDigest());
                if (winner != null) return new ClaimedRun(null, null, 0, winner);
                throw new Generations.Conflict("Concurrent execution conflict for requestId");
            }
            var inFlight = tryInsertAudit(target, actor, requestId, prepared, ExecutionStatus.IN_FLIGHT,
                    "pending", null, null, 0, unitsToReserve, day);
            if (inFlight.isEmpty()) {
                // Another thread claimed requestId in the exact same instant; immediately release our own reservation in this TX.
                releaseUnits(target.merchantId(), day, unitsToReserve);
                var winner = findReplayOrRejectInFlight(target, actor, requestId, mode,
                        capabilityCode, version, evidenceRevision, prepared.inputDigest());
                if (winner != null) return new ClaimedRun(null, null, 0, winner);
                throw new Generations.Conflict("Concurrent execution conflict for requestId");
            }
            return new ClaimedRun(inFlight.get().auditId(), day, unitsToReserve, null);
        });
        if (claimed == null) throw new IllegalStateException("Failed to claim execution");
        if (claimed.terminalResult() != null) return claimed.terminalResult();

        // External/provider invocation runs strictly OUTSIDE any database transaction or row lock.
        ModelRouter.RouteOutcome outcome;
        try {
            if (beforeProvider != null) beforeProvider.run();
            var modelRequest = new ModelRequest(cap.code(), cap.version(), cap.tier(),
                    prepared.pruned().payload(), prepared.inputDigest(), claimed.reservedUnits());
            outcome = router.route(cap.providerMode(), modelRequest);
        } catch (Throwable t) {
            settleFailedInFlightSafely(target, prepared.actorId(), claimed.auditId(), ExecutionStatus.FALLBACK_MANUAL,
                    "provider-error", "Provider failed unexpectedly; reservation released");
            throw t;
        }

        // Phase 2 TX: temporarily clear interrupt status during settlement so HikariCP/JDBC completes cleanly, then restore.
        boolean interruptedDuringProvider = Thread.interrupted();
        try {
            return transaction.execute(tx -> {
                var actor = authorizeCall(target, mode);
                var freshCap = catalog.load(target.merchantId(), target.storeId(), capabilityCode, version);
                validatePermissionsAndEvidence(target, freshCap, evidenceRevision);
                validateLifecycleStatus(freshCap, mode);
                if (outcome.response().isPresent()) {
                    var resp = outcome.response().get();
                    var settled = settleInFlightRow(target.merchantId(), claimed.auditId(),
                            ExecutionStatus.SUCCEEDED, outcome.resolvedProvider(), resp.outputText(),
                            null, resp.unitsUsed());
                    if (settled.isEmpty()) {
                        throw new Generations.Conflict("Execution already settled");
                    }
                    settleUnits(target.merchantId(), claimed.budgetDay(), claimed.reservedUnits(), resp.unitsUsed());
                    if (mode == OperationMode.TRIAL) {
                        catalog.markTrialedInternal(target, actor, capabilityCode, version, evidenceRevision);
                    }
                    return settled.get();
                } else {
                    var settled = settleInFlightRow(target.merchantId(), claimed.auditId(),
                            ExecutionStatus.FALLBACK_MANUAL, outcome.resolvedProvider(), null,
                            outcome.fallbackReason(), 0);
                    if (settled.isEmpty()) {
                        throw new Generations.Conflict("Execution already settled");
                    }
                    releaseUnits(target.merchantId(), claimed.budgetDay(), claimed.reservedUnits());
                    return settled.get();
                }
            });
        } catch (Throwable t) {
            // Only transitions and releases budget IF our exact auditId is still IN_FLIGHT; never touches other requests.
            settleFailedInFlightSafely(target, prepared.actorId(), claimed.auditId(), ExecutionStatus.DENIED,
                    "access-guard", "Execution aborted or revoked during settlement");
            throw t;
        } finally {
            if (interruptedDuringProvider) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private ExecutionResult recordRateLimitedOutcome(ObjectKey target, UUID requestId, PreparedCall prepared) {
        return transaction.execute(tx -> {
            var actor = authorizeCall(target, prepared.mode());
            var freshCap = catalog.load(target.merchantId(), target.storeId(),
                    prepared.capability().code(), prepared.capability().version());
            validatePermissionsAndEvidence(target, freshCap, prepared.evidenceRevision());
            var existing = findReplayOrRejectInFlight(target, actor, requestId, prepared.mode(),
                    prepared.capability().code(), prepared.capability().version(),
                    prepared.evidenceRevision(), prepared.inputDigest());
            if (existing != null) return existing;
            validateLifecycleStatus(freshCap, prepared.mode());
            var inserted = tryInsertAudit(target, actor, requestId, prepared, ExecutionStatus.RATE_LIMITED,
                    "rate-limiter", null, "Rate limit exceeded; fallback to manual handling", 0, 0, null);
            if (inserted.isPresent()) return inserted.get();
            var winner = findReplayOrRejectInFlight(target, actor, requestId, prepared.mode(),
                    prepared.capability().code(), prepared.capability().version(),
                    prepared.evidenceRevision(), prepared.inputDigest());
            if (winner != null) return winner;
            throw new Generations.Conflict("Concurrent execution conflict for requestId");
        });
    }

    private UUID authorizeCall(ObjectKey target, OperationMode mode) {
        var actor = access.require(target, Field.SUMMARY, Action.READ).subjectId();
        if (mode == OperationMode.TRIAL) {
            access.require(target, Field.SUMMARY, Action.EDIT);
        }
        return actor;
    }

    private void validatePermissionsAndEvidence(ObjectKey target, Capability capability, long evidenceRevision) {
        if (capability.workspace() != target.workspace() || !capability.storeId().equals(target.storeId())) {
            throw new AccessDeniedException("Capability scope mismatch");
        }
        for (Field field : capability.allowedFields()) {
            access.require(target, field, Action.MODEL_INPUT);
        }
        var citation = revisions.forModel(target, evidenceRevision);
        if (citation.purpose() != capability.purpose()) {
            throw new AccessDeniedException("Evidence purpose does not match capability");
        }
    }

    private static void validateLifecycleStatus(Capability capability, OperationMode mode) {
        if (mode == OperationMode.TRIAL) {
            if (capability.status() != LifecycleStatus.DRAFT) {
                throw new Generations.Conflict("Trial requires capability in DRAFT status");
            }
        } else if (capability.status() != LifecycleStatus.ACTIVE) {
            throw new Generations.Conflict("Capability is not ACTIVE");
        }
    }

    private ExecutionResult findReplayOrRejectInFlight(ObjectKey target, UUID actor, UUID requestId,
                                                       OperationMode mode, String code, String version,
                                                       long evidenceRevision, String inputDigest) {
        return jdbc.sql("""
                select id, operation_mode, capability_code, capability_version, evidence_revision,
                       requested_tier, resolved_provider, pruned_fields, input_digest, status,
                       output_text, fallback_reason, units_charged, created_at
                from ai_route_audit
                where merchant_id = ? and store_id = ? and workspace = ? and object_id = ?
                  and actor_id = ? and request_id = ?
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId(),
                actor, requestId).query((rs, n) -> mapAudit(rs)).optional().map(saved -> {
            if (saved.operationMode() != mode || !saved.capabilityCode().equals(code)
                    || !saved.capabilityVersion().equals(version)
                    || saved.evidenceRevision() != evidenceRevision
                    || !saved.inputDigest().equals(inputDigest)) {
                throw new Generations.Conflict("Request parameters changed for existing requestId");
            }
            if (saved.status() == ExecutionStatus.IN_FLIGHT) {
                throw new Generations.Conflict("Request is already in flight");
            }
            return saved;
        }).orElse(null);
    }

    private Optional<ExecutionResult> tryInsertAudit(ObjectKey target, UUID actor, UUID requestId,
                                                     PreparedCall prepared, ExecutionStatus status,
                                                     String provider, String output, String fallbackReason,
                                                     int unitsCharged, int reservedUnits, LocalDate budgetDay) {
        String prunedJson = JSON.writeValueAsString(prepared.pruned().droppedPaths().stream().sorted().toList());
        var capability = prepared.capability();
        String safeProvider = sanitizeProvider(provider);
        return jdbc.sql("""
                insert into ai_route_audit (merchant_id, store_id, workspace, object_id, actor_id, request_id,
                    operation_mode, capability_code, capability_version, evidence_revision, requested_tier,
                    resolved_provider, pruned_fields, input_digest, status, output_text, fallback_reason,
                    units_charged, reserved_units, budget_day)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                    ARRAY(select jsonb_array_elements_text(?::jsonb)), ?, ?, ?, ?, ?, ?, ?)
                on conflict (merchant_id, store_id, workspace, object_id, actor_id, request_id) do nothing
                returning id, operation_mode, capability_code, capability_version, evidence_revision,
                          requested_tier, resolved_provider, pruned_fields, input_digest, status,
                          output_text, fallback_reason, units_charged, created_at
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId(),
                actor, requestId, prepared.mode().name(), capability.code(), capability.version(),
                prepared.evidenceRevision(), capability.tier().name(), safeProvider, prunedJson,
                prepared.inputDigest(), status.name(), output, fallbackReason, unitsCharged,
                reservedUnits, budgetDay).query((rs, n) -> mapAudit(rs)).optional();
    }

    private Optional<ExecutionResult> settleInFlightRow(UUID merchantId, UUID auditId, ExecutionStatus status,
                                                        String provider, String output, String fallbackReason,
                                                        int unitsCharged) {
        return jdbc.sql("""
                update ai_route_audit
                   set status = ?,
                       resolved_provider = ?,
                       output_text = ?,
                       fallback_reason = ?,
                       units_charged = ?,
                       reserved_units = 0,
                       budget_day = null
                 where merchant_id = ? and id = ? and status = 'IN_FLIGHT'
                returning id, operation_mode, capability_code, capability_version, evidence_revision,
                          requested_tier, resolved_provider, pruned_fields, input_digest, status,
                          output_text, fallback_reason, units_charged, created_at
                """).params(status.name(), sanitizeProvider(provider), output, fallbackReason, unitsCharged,
                merchantId, auditId).query((rs, n) -> mapAudit(rs)).optional();
    }

    private void settleFailedInFlightSafely(ObjectKey target, UUID actorId, UUID auditId, ExecutionStatus status,
                                            String provider, String reason) {
        if (target == null || actorId == null || auditId == null) return;
        boolean wasInterrupted = Thread.interrupted();
        try {
            transaction.executeWithoutResult(tx -> {
                jdbc.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                        .params(target.merchantId().toString(), actorId.toString())
                        .query((rs, n) -> rs.getString(1)).single();
                var released = jdbc.sql("""
                        with current_row as (
                            select id, reserved_units, budget_day
                            from ai_route_audit
                            where merchant_id = ? and id = ? and status = 'IN_FLIGHT'
                            for update
                        ), updated as (
                            update ai_route_audit a
                               set status = ?,
                                   resolved_provider = ?,
                                   output_text = null,
                                   fallback_reason = ?,
                                   units_charged = 0,
                                   reserved_units = 0,
                                   budget_day = null
                              from current_row c
                             where a.merchant_id = ? and a.id = c.id and a.status = 'IN_FLIGHT'
                            returning c.budget_day, c.reserved_units
                        )
                        select budget_day, reserved_units from updated
                        """).params(target.merchantId(), auditId, status.name(), sanitizeProvider(provider),
                        reason, target.merchantId()).query((rs, n) -> new SettledRelease(
                        rs.getObject("budget_day", LocalDate.class), rs.getInt("reserved_units"))).optional();
                released.ifPresent(r -> {
                    if (r.budgetDay() != null && r.reservedUnits() > 0) {
                        releaseUnits(target.merchantId(), r.budgetDay(), r.reservedUnits());
                    }
                });
            });
        } catch (RuntimeException ignored) {
            // Best-effort cleanup if database connection is unavailable.
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private LocalDate reserveUnits(UUID merchantId, int units) {
        var day = jdbc.sql("select (clock_timestamp() at time zone 'UTC')::date").query(LocalDate.class).single();
        jdbc.sql("insert into generation_budget (merchant_id, budget_day) values (?, ?) on conflict do nothing")
                .params(merchantId, day).update();
        int updated = jdbc.sql("""
                update generation_budget set reserved = reserved + ?
                where merchant_id = ? and budget_day = ? and spent + reserved + ? <= daily_limit
                """).params(units, merchantId, day, units).update();
        return updated == 1 ? day : null;
    }

    private void settleUnits(UUID merchantId, LocalDate day, int reserved, int charged) {
        int updated = jdbc.sql("""
                update generation_budget set reserved = reserved - ?, spent = spent + ?
                where merchant_id = ? and budget_day = ? and reserved >= ? and spent + ? <= daily_limit
                """).params(reserved, charged, merchantId, day, reserved, charged).update();
        if (updated != 1) throw new Generations.Conflict("Missing budget reservation");
    }

    private void releaseUnits(UUID merchantId, LocalDate day, int reserved) {
        jdbc.sql("""
                update generation_budget set reserved = reserved - ?
                where merchant_id = ? and budget_day = ? and reserved >= ?
                """).params(reserved, merchantId, day, reserved).update();
    }

    private static String sanitizeProvider(String provider) {
        if (provider == null) return "unknown";
        String trimmed = provider.trim();
        if (trimmed.isEmpty()) return "unknown";
        return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
    }

    private static String digest(OperationMode mode, String code, String version,
                                 long revision, Map<String, Object> prunedPayload) {
        try {
            Object canonicalObj = canonicalize(prunedPayload);
            String canonical = mode.name() + "|" + code + "|" + version + "|" + revision + "|"
                    + JSON.writeValueAsString(canonicalObj);
            var md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            for (var entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        throw new IllegalArgumentException("Payload values must be JSON primitives, maps, or lists");
    }

    private record AuditedRow(ExecutionResult result, Set<Field> allowedFields) {}

    private static AuditedRow mapAuditWithFields(ResultSet rs) throws SQLException {
        var raw = mapAudit(rs);
        Array allowedSql = rs.getArray("allowed_fields");
        String[] rawAllowed = allowedSql == null ? new String[0] : (String[]) allowedSql.getArray();
        var allowed = new LinkedHashSet<Field>();
        Arrays.stream(rawAllowed).map(Field::valueOf).forEach(allowed::add);
        return new AuditedRow(raw, Set.copyOf(allowed));
    }

    private static ExecutionResult mapAudit(ResultSet rs) throws SQLException {
        Array sqlArray = rs.getArray("pruned_fields");
        String[] rawPruned = sqlArray == null ? new String[0] : (String[]) sqlArray.getArray();
        return new ExecutionResult(
                rs.getObject("id", UUID.class),
                OperationMode.valueOf(rs.getString("operation_mode")),
                rs.getString("capability_code"),
                rs.getString("capability_version"),
                rs.getLong("evidence_revision"),
                ModelTier.valueOf(rs.getString("requested_tier")),
                rs.getString("resolved_provider"),
                Set.copyOf(Arrays.asList(rawPruned)),
                rs.getString("input_digest"),
                ExecutionStatus.valueOf(rs.getString("status")),
                rs.getString("output_text"),
                rs.getString("fallback_reason"),
                rs.getInt("units_charged"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
