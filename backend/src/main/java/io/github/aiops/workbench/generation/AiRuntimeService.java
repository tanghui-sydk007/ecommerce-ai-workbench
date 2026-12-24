package io.github.aiops.workbench.generation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Governed AI execution pipeline:
 * 1. Enforces object/field MODEL_INPUT permissions and active non-withdrawn evidence revision.
 * 2. Prunes payload strictly to the capability's allowedFields and strips tenant/PII keys via FieldSetPruner.
 * 3. Applies Redis rate limiting and PostgreSQL daily budget reservation outside external provider calls.
 * 4. Routes via ModelRouter with idempotent audit persistence and clean budget release on fallback/revocation.
 */
@Lazy
@Service
public class AiRuntimeService {
    public enum ExecutionStatus { SUCCEEDED, FALLBACK_MANUAL, RATE_LIMITED, BUDGET_EXCEEDED }

    public record ExecutionResult(UUID auditId, String capabilityCode, String capabilityVersion,
                                  long evidenceRevision, ModelTier tier, String resolvedProvider,
                                  Set<String> prunedFields, String inputDigest, ExecutionStatus status,
                                  String outputText, String fallbackReason, int unitsCharged,
                                  Instant createdAt) {}

    private record PreparedCall(UUID actorId, Capability capability, long evidenceRevision,
                                FieldSetPruner.Pruned pruned, String inputDigest, ExecutionResult replay) {}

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
        return run(target, requestId, capabilityCode, version, evidenceRevision, rawSections, true);
    }

    /** Execute an ACTIVE capability with strict field pruning, budget reservation, and idempotent audit. */
    @Transactional(propagation = Propagation.NEVER)
    public ExecutionResult execute(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                   long evidenceRevision, Map<Field, Map<String, Object>> rawSections) {
        return run(target, requestId, capabilityCode, version, evidenceRevision, rawSections, false);
    }

    @Transactional(readOnly = true)
    public List<ExecutionResult> auditHistory(ObjectKey target) {
        if (target == null) throw new IllegalArgumentException("Target required");
        access.require(target, Field.SUMMARY, Action.READ);
        return jdbc.sql("""
                select id, capability_code, capability_version, evidence_revision, requested_tier,
                       resolved_provider, pruned_fields, input_digest, status, output_text,
                       fallback_reason, units_charged, created_at
                from ai_route_audit
                where merchant_id = ? and store_id = ? and workspace = ? and object_id = ?
                order by created_at desc
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId())
                .query((rs, n) -> mapAudit(rs)).list();
    }

    private ExecutionResult run(ObjectKey target, UUID requestId, String capabilityCode, String version,
                                long evidenceRevision, Map<Field, Map<String, Object>> rawSections,
                                boolean isTrial) {
        if (target == null || requestId == null || capabilityCode == null || version == null
                || evidenceRevision < 1 || rawSections == null) {
            throw new IllegalArgumentException("Target, requestId, capability, revision, and sections are required");
        }

        // Phase 1 TX: validate permissions, evidence, capability status, prune fields, and check idempotent replay.
        PreparedCall prepared = transaction.execute(tx -> {
            var actor = authorizeCall(target, isTrial);
            var capability = catalog.load(target.merchantId(), capabilityCode, version);
            validateCapabilityScope(target, capability, evidenceRevision, isTrial);
            var pruned = FieldSetPruner.prune(capability.allowedFields(), rawSections);
            String digest = digest(capability.code(), capability.version(), evidenceRevision, pruned.payload());
            var existing = findReplay(target, actor, requestId, capabilityCode, version, evidenceRevision, digest);
            return new PreparedCall(actor, capability, evidenceRevision, pruned, digest, existing);
        });
        if (prepared == null) throw new IllegalStateException("Failed to prepare execution");
        if (prepared.replay() != null) return prepared.replay();

        var cap = prepared.capability();
        boolean permitted = rate.allowCapability(target.merchantId(), cap.code(), 60);
        if (!permitted) {
            return recordBlockedOutcome(target, requestId, prepared, ExecutionStatus.RATE_LIMITED,
                    "rate-limiter", "Rate limit exceeded; fallback to manual handling", isTrial);
        }

        int unitsToReserve = Math.min(cap.maxUnits(), switch (cap.tier()) {
            case FAST -> 1;
            case STANDARD -> 2;
            case REASONING -> 3;
        });
        LocalDate reservedDay = transaction.execute(tx -> {
            authorizeCall(target, isTrial);
            return reserveUnits(target.merchantId(), unitsToReserve);
        });
        if (reservedDay == null) {
            return recordBlockedOutcome(target, requestId, prepared, ExecutionStatus.BUDGET_EXCEEDED,
                    "budget-ledger", "Daily merchant budget exhausted; fallback to manual handling", isTrial);
        }

        // External/provider invocation happens strictly OUTSIDE any database transaction or row lock.
        ModelRouter.RouteOutcome outcome;
        try {
            var modelRequest = new ModelRequest(cap.code(), cap.version(), cap.tier(),
                    prepared.pruned().payload(), prepared.inputDigest(), unitsToReserve);
            outcome = router.route(cap.providerMode(), modelRequest);
        } catch (RuntimeException e) {
            releaseReservationSafely(target, reservedDay, unitsToReserve);
            throw e;
        }

        // Phase 2 TX: re-verify grants (defend against revocation during provider call), settle or release budget, persist audit.
        try {
            return transaction.execute(tx -> {
                var actor = authorizeCall(target, isTrial);
                var freshCap = catalog.load(target.merchantId(), capabilityCode, version);
                validateCapabilityScope(target, freshCap, evidenceRevision, isTrial);
                var existing = findReplay(target, actor, requestId, capabilityCode, version,
                        evidenceRevision, prepared.inputDigest());
                if (existing != null) {
                    releaseUnits(target.merchantId(), reservedDay, unitsToReserve);
                    return existing;
                }
                if (outcome.response().isPresent()) {
                    var resp = outcome.response().get();
                    var inserted = tryInsertAudit(target, actor, requestId, prepared, ExecutionStatus.SUCCEEDED,
                            outcome.resolvedProvider(), resp.outputText(), null, resp.unitsUsed());
                    if (inserted.isEmpty()) {
                        releaseUnits(target.merchantId(), reservedDay, unitsToReserve);
                        var winner = findReplay(target, actor, requestId, capabilityCode, version,
                                evidenceRevision, prepared.inputDigest());
                        if (winner != null) return winner;
                        throw new Generations.Conflict("Concurrent execution conflict for requestId");
                    }
                    settleUnits(target.merchantId(), reservedDay, unitsToReserve, resp.unitsUsed());
                    if (isTrial) {
                        catalog.markTrialedInternal(target, actor, capabilityCode, version, evidenceRevision);
                    }
                    return inserted.get();
                } else {
                    releaseUnits(target.merchantId(), reservedDay, unitsToReserve);
                    var inserted = tryInsertAudit(target, actor, requestId, prepared, ExecutionStatus.FALLBACK_MANUAL,
                            outcome.resolvedProvider(), null, outcome.fallbackReason(), 0);
                    if (inserted.isPresent()) return inserted.get();
                    var winner = findReplay(target, actor, requestId, capabilityCode, version,
                            evidenceRevision, prepared.inputDigest());
                    if (winner != null) return winner;
                    throw new Generations.Conflict("Concurrent execution conflict for requestId");
                }
            });
        } catch (RuntimeException e) {
            releaseReservationSafely(target, reservedDay, unitsToReserve);
            throw e;
        }
    }

    private ExecutionResult recordBlockedOutcome(ObjectKey target, UUID requestId, PreparedCall prepared,
                                                 ExecutionStatus status, String provider,
                                                 String fallbackReason, boolean isTrial) {
        return transaction.execute(tx -> {
            var actor = authorizeCall(target, isTrial);
            var existing = findReplay(target, actor, requestId, prepared.capability().code(),
                    prepared.capability().version(), prepared.evidenceRevision(), prepared.inputDigest());
            if (existing != null) return existing;
            var inserted = tryInsertAudit(target, actor, requestId, prepared, status, provider, null, fallbackReason, 0);
            if (inserted.isPresent()) return inserted.get();
            var winner = findReplay(target, actor, requestId, prepared.capability().code(),
                    prepared.capability().version(), prepared.evidenceRevision(), prepared.inputDigest());
            if (winner != null) return winner;
            throw new Generations.Conflict("Concurrent execution conflict for requestId");
        });
    }

    private UUID authorizeCall(ObjectKey target, boolean isTrial) {
        var actor = access.require(target, Field.SUMMARY, Action.READ).subjectId();
        if (isTrial) {
            access.require(target, Field.SUMMARY, Action.EDIT);
        }
        return actor;
    }

    private void validateCapabilityScope(ObjectKey target, Capability capability, long evidenceRevision, boolean isTrial) {
        if (capability.workspace() != target.workspace()) {
            throw new AccessDeniedException("Capability workspace mismatch");
        }
        if (isTrial) {
            if (capability.status() != LifecycleStatus.DRAFT) {
                throw new Generations.Conflict("Trial requires capability in DRAFT status");
            }
        } else if (capability.status() != LifecycleStatus.ACTIVE) {
            throw new Generations.Conflict("Capability is not ACTIVE");
        }
        for (Field field : capability.allowedFields()) {
            access.require(target, field, Action.MODEL_INPUT);
        }
        var citation = revisions.forModel(target, evidenceRevision);
        if (citation.purpose() != capability.purpose()) {
            throw new AccessDeniedException("Evidence purpose does not match capability");
        }
    }

    private ExecutionResult findReplay(ObjectKey target, UUID actor, UUID requestId, String code,
                                       String version, long evidenceRevision, String inputDigest) {
        return jdbc.sql("""
                select id, capability_code, capability_version, evidence_revision, requested_tier,
                       resolved_provider, pruned_fields, input_digest, status, output_text,
                       fallback_reason, units_charged, created_at
                from ai_route_audit
                where merchant_id = ? and store_id = ? and workspace = ? and object_id = ?
                  and actor_id = ? and request_id = ?
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId(),
                actor, requestId).query((rs, n) -> mapAudit(rs)).optional().map(saved -> {
            if (!saved.capabilityCode().equals(code) || !saved.capabilityVersion().equals(version)
                    || saved.evidenceRevision() != evidenceRevision || !saved.inputDigest().equals(inputDigest)) {
                throw new Generations.Conflict("Request parameters changed for existing requestId");
            }
            return saved;
        }).orElse(null);
    }

    private java.util.Optional<ExecutionResult> tryInsertAudit(ObjectKey target, UUID actor, UUID requestId,
                                                               PreparedCall prepared, ExecutionStatus status,
                                                               String provider, String output,
                                                               String fallbackReason, int unitsCharged) {
        String prunedJson = JSON.writeValueAsString(prepared.pruned().droppedPaths().stream().sorted().toList());
        var capability = prepared.capability();
        String safeProvider = provider == null || provider.isBlank() ? "unknown"
                : provider.length() <= 64 ? provider : provider.substring(0, 64);
        return jdbc.sql("""
                insert into ai_route_audit (merchant_id, store_id, workspace, object_id, actor_id, request_id,
                    capability_code, capability_version, evidence_revision, requested_tier, resolved_provider,
                    pruned_fields, input_digest, status, output_text, fallback_reason, units_charged)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                    ARRAY(select jsonb_array_elements_text(?::jsonb)), ?, ?, ?, ?, ?)
                on conflict (merchant_id, store_id, workspace, object_id, actor_id, request_id) do nothing
                returning id, capability_code, capability_version, evidence_revision, requested_tier,
                          resolved_provider, pruned_fields, input_digest, status, output_text,
                          fallback_reason, units_charged, created_at
                """).params(target.merchantId(), target.storeId(), target.workspace().name(), target.objectId(),
                actor, requestId, capability.code(), capability.version(), prepared.evidenceRevision(),
                capability.tier().name(), safeProvider, prunedJson, prepared.inputDigest(), status.name(), output,
                fallbackReason, unitsCharged).query((rs, n) -> mapAudit(rs)).optional();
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

    private void releaseReservationSafely(ObjectKey target, LocalDate day, int reserved) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AccessControl.Identity id)
                || !id.merchantId().equals(target.merchantId())) {
            return;
        }
        try {
            transaction.executeWithoutResult(tx -> {
                jdbc.sql("select set_config('workbench.merchant', ?, true)")
                        .param(target.merchantId().toString()).query((rs, n) -> rs.getString(1)).single();
                releaseUnits(target.merchantId(), day, reserved);
            });
        } catch (RuntimeException ignored) {
            // Best-effort cleanup if database connection is unavailable.
        }
    }

    private static String digest(String code, String version, long revision, Map<String, Object> prunedPayload) {
        try {
            Object canonicalObj = canonicalize(prunedPayload);
            String canonical = code + "|" + version + "|" + revision + "|" + JSON.writeValueAsString(canonicalObj);
            var md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            for (var entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            var out = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        return value;
    }

    private static ExecutionResult mapAudit(java.sql.ResultSet rs) throws java.sql.SQLException {
        Array sqlArray = rs.getArray("pruned_fields");
        String[] rawPruned = sqlArray == null ? new String[0] : (String[]) sqlArray.getArray();
        return new ExecutionResult(
                rs.getObject("id", UUID.class),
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
