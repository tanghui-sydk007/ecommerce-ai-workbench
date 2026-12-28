package io.github.aiops.workbench.cases;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CorrectionRules.*;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Shared correction targets, per-case proof requirements, observation-time verification,
 * explicit human closures, and database-enforced single reopening per closure cycle.
 */
@Lazy
@Service
@Transactional
public class CorrectionDesk {
    public static class Conflict extends RuntimeException {
        public Conflict(String message) { super(message); }
    }

    private enum SubjectKind { CASE, CORRECTION }

    private static final String CASE_CLOSURES_SQL = """
            select c.closure_id, c.cycle, c.result, c.actor_id, c.reason, c.residual_risk, c.review_condition,
                   c.closed_at, r.reopened_by, r.reopened_at, r.reason as reopen_reason,
                   exists (select 1 from case_closure_basis b
                           where (b.merchant_id,b.store_id,b.closure_id) = (c.merchant_id,c.store_id,c.closure_id)
                             and b.proof_kind in ('DISPLAY_CURRENT','DISPLAY_CHANGE')
                             and b.requirement_status = 'VERIFIED') as used_display
            from case_closure c
            left join case_reopening r
              on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
            where c.merchant_id = ? and c.store_id = ? and c.subject_kind = 'CASE' and c.case_object_id = ?
            order by c.cycle
            """;

    private static final String CORRECTION_CLOSURES_SQL = """
            select c.closure_id, c.cycle, c.result, c.actor_id, c.reason, c.residual_risk, c.review_condition,
                   c.closed_at, r.reopened_by, r.reopened_at, r.reason as reopen_reason, false as used_display
            from case_closure c
            left join case_reopening r
              on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
            where c.merchant_id = ? and c.store_id = ? and c.subject_kind = 'CORRECTION' and c.correction_id = ?
            order by c.cycle
            """;

    public record DispatchRequest(UUID requestId, String mapping, String slotKey, String goalKey,
                                  String expectedValue, String targetRev, String operationRef,
                                  Instant changedAt, UUID ownerId, UUID verifierId, Instant dueAt) {
        public DispatchRequest {
            if (requestId == null || blank(mapping) || blank(slotKey) || blank(goalKey)
                    || blank(expectedValue) || blank(targetRev) || changedAt == null) {
                throw new IllegalArgumentException("Missing required dispatch fields");
            }
        }
    }

    public record TargetUpdateRequest(UUID requestId, long expectedRevision, String goalKey,
                                      String expectedValue, String targetRev, String operationRef,
                                      Instant changedAt, String reason) {
        public TargetUpdateRequest {
            if (requestId == null || expectedRevision < 1 || blank(goalKey) || blank(expectedValue)
                    || blank(targetRev) || changedAt == null || blank(reason)) {
                throw new IllegalArgumentException("Goal update requires expectedRevision, new target, and reason");
            }
        }
    }

    public record RequirementRequest(UUID requestId, String itemKey, ProofKind proofKind, boolean required,
                                     UUID correctionId, UUID ownerId, UUID verifierId, Instant dueAt) {
        public RequirementRequest {
            if (requestId == null || blank(itemKey) || proofKind == null) {
                throw new IllegalArgumentException("Missing required requirement fields");
            }
            boolean needsCorrection = proofKind == ProofKind.DISPLAY_CURRENT
                    || proofKind == ProofKind.DISPLAY_CHANGE
                    || proofKind == ProofKind.SUBMISSION;
            if (needsCorrection != (correctionId != null)) {
                throw new IllegalArgumentException("correctionId must be provided iff proofKind targets a shared correction");
            }
        }
    }

    public record ExcludeRequest(UUID requestId, String reason) {
        public ExcludeRequest {
            if (requestId == null || blank(reason)) {
                throw new IllegalArgumentException("Exclusion requires a non-blank reason");
            }
        }
    }

    public record VerifyMisshipRequest(UUID requestId, String note) {
        public VerifyMisshipRequest {
            if (requestId == null || blank(note)) {
                throw new IllegalArgumentException("Misship verification requires evidence note");
            }
        }
    }

    public record EvidenceInput(UUID requestId, EvidenceKind kind, String source, String eventKey, String sourceRev,
                                String observedValue, String observedRev, String operationRef, Coverage coverage,
                                String evidenceRef, Instant observedAt, Instant receivedAt) {
        public EvidenceInput {
            if (requestId == null || kind == null || blank(source) || blank(eventKey) || blank(sourceRev)
                    || blank(evidenceRef) || observedAt == null || receivedAt == null) {
                throw new IllegalArgumentException("Missing required evidence fields");
            }
            if (coverage == null) coverage = Coverage.CLEAR;
            if (observedAt.isAfter(receivedAt)) {
                throw new IllegalArgumentException("observedAt must not be after receivedAt");
            }
            if (kind == EvidenceKind.ACCEPTED && blank(operationRef)) {
                throw new IllegalArgumentException("ACCEPTED receipt requires operationRef");
            }
        }
    }

    public record CloseRequest(UUID requestId, ClosureResult result, String reason,
                               String residualRisk, String reviewCondition) {
        public CloseRequest {
            if (requestId == null || result == null || blank(reason)) {
                throw new IllegalArgumentException("Closure requires requestId, result, and reason");
            }
            if (result == ClosureResult.UNRESOLVED_STOPPED && (blank(residualRisk) || blank(reviewCondition))) {
                throw new IllegalArgumentException("UNRESOLVED_STOPPED requires residualRisk and reviewCondition");
            }
            if (result != ClosureResult.UNRESOLVED_STOPPED && (!blank(residualRisk) || !blank(reviewCondition))) {
                throw new IllegalArgumentException("residualRisk and reviewCondition are only allowed for UNRESOLVED_STOPPED");
            }
        }
    }

    public record ClosureView(UUID closureId, int cycle, ClosureResult result, UUID actorId, String reason,
                              String residualRisk, String reviewCondition, Instant closedAt,
                              UUID reopenedBy, Instant reopenedAt, String reopenReason,
                              @JsonIgnore boolean usedDisplay) {
        /** A later split cannot change which evidence was disclosed by an earlier decision. */
        public ClosureView forReader(boolean displayReadable) {
            if (displayReadable || !usedDisplay) return this;
            return new ClosureView(closureId, cycle, result, actorId, "商品结案依据当前不可见", null, null,
                    closedAt, reopenedBy, reopenedAt, reopenedAt == null ? null : "商品复核依据当前不可见", true);
        }
    }

    public record CorrectionView(UUID id, String mapping, String slotKey, String goalKey, String expectedValue,
                                 String targetRev, String operationRef, Instant changedAt,
                                 UUID ownerId, UUID verifierId, Instant dueAt, long revision,
                                 boolean closed, boolean superseded, Instant closedAt, int reopenCount, int linkedCaseCount,
                                 CorrectionStatus status, List<EvidenceRecord> evidence,
                                 List<ClosureView> closures, boolean reused) {}

    public record Verification(UUID actorId, Instant at) {}

    public record CaseClosureView(UUID caseId, String ticket, String edition, boolean communicationEnded,
                                  boolean closed, ClosureResult activeClosureResult, int reopenCount,
                                  ClosureEligibility eligibility, List<RequirementState> requirements,
                                  List<ClosureView> closures, @JsonIgnore Map<UUID, Verification> verifications) {}

    public record Board(List<CorrectionView> corrections, List<CaseClosureView> cases,
                        List<CommonCauseCandidate> candidates, FeedbackRate feedbackRate) {}

    private final JdbcClient jdbc;
    private final AccessControl access;
    private final Assignments assignments;
    private final Clock clock;
    private final List<LinkedDisplay> displays;

    /** A linked target has one authoritative ledger. Empty means this adapter does not own the target. */
    public interface LinkedDisplay {
        Optional<CorrectionStatus> current(UUID merchant, UUID store, TargetSpec target);
    }

    CorrectionDesk(JdbcClient jdbc, AccessControl access, Assignments assignments, Clock clock, List<LinkedDisplay> displays) {
        this.jdbc = jdbc;
        this.access = access;
        this.assignments = assignments;
        this.clock = clock;
        this.displays = displays;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Unavailable");
    }

    private static byte[] sha256(String... parts) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                String value = part == null ? "" : part;
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
                digest.update(bytes);
                digest.update((byte) '|');
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String hexSha256(String... parts) {
        byte[] bytes = sha256(parts);
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    // Global lock ordering DAG: Level 0 (req) -> Level 1 (correction-slot) -> Level 2 (correction-id) -> Level 3 (case-closure).
    private void lockKey(String key) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(key).query((rs, n) -> true).single();
    }

    private void lockRequest(UUID merchantId, UUID storeId, UUID actorId, String op, UUID requestId) {
        lockKey("req/" + merchantId + "/" + storeId + "/" + actorId + "/" + op + "/" + requestId);
    }

    private void lockSlot(UUID merchantId, UUID storeId, String mapping, String slotKey, String goalKey) {
        lockKey("correction-slot/" + merchantId + "/" + storeId + "/" + mapping + "/" + slotKey + "/" + goalKey);
    }

    private void lockCorrection(UUID merchantId, UUID storeId, UUID correctionId) {
        lockKey("correction-id/" + merchantId + "/" + storeId + "/" + correctionId);
    }

    private void lockCase(UUID merchantId, UUID storeId, UUID caseObjectId) {
        lockKey("case-closure/" + merchantId + "/" + storeId + "/" + caseObjectId);
    }

    private Identity requireStoreAccess(UUID storeId, Action action) {
        var caseKeys = access.visible(Workspace.CASE, Field.SUMMARY, action).stream()
                .filter(k -> storeId.equals(k.storeId())).toList();
        if (!caseKeys.isEmpty()) {
            return access.require(caseKeys.getFirst(), Field.SUMMARY, action);
        }
        var prodKeys = access.visible(Workspace.PRODUCT, Field.SUMMARY, action).stream()
                .filter(k -> storeId.equals(k.storeId())).toList();
        if (!prodKeys.isEmpty()) {
            return access.require(prodKeys.getFirst(), Field.SUMMARY, action);
        }
        throw denied();
    }

    private Identity requireCaseOwner(UUID storeId, UUID caseObjectId) {
        ObjectKey caseKey = access.require(storeId, Workspace.CASE, caseObjectId, Field.SUMMARY, Action.EDIT);
        access.require(caseKey, Field.SUMMARY, Action.READ);
        Identity user = access.require(caseKey, Field.ORIGINAL, Action.READ);
        assignments.requireOwner(caseKey);
        return user;
    }

    private UUID validateStoreSubject(UUID storeId, UUID requested, UUID fallback) {
        UUID resolved = requested == null ? fallback : requested;
        if (resolved.equals(fallback)) return resolved;
        boolean eligible = jdbc.sql("select correction_subject_eligible(?, ?)")
                .params(storeId, resolved).query(Boolean.class).single();
        if (!eligible) {
            throw new IllegalArgumentException("Nominated owner or verifier is not authorized in this store");
        }
        return resolved;
    }

    private UUID findReplay(UUID merchantId, UUID storeId, UUID actorId, String op, UUID requestId, byte[] digest) {
        var existing = jdbc.sql("""
                select payload_digest, target_id from case_correction_request
                where merchant_id = ? and store_id = ? and actor_id = ? and operation = ? and request_id = ?
                """).params(merchantId, storeId, actorId, op, requestId)
                .query((rs, n) -> Map.entry(rs.getBytes("payload_digest"), rs.getObject("target_id", UUID.class)))
                .optional();
        if (existing.isEmpty()) return null;
        if (!Arrays.equals(existing.get().getKey(), digest)) {
            throw new Conflict("Idempotency key reused with different payload");
        }
        return existing.get().getValue();
    }

    private void recordRequest(UUID merchantId, UUID storeId, UUID actorId, String op, UUID requestId,
                               byte[] digest, UUID targetId) {
        jdbc.sql("""
                insert into case_correction_request (merchant_id, store_id, actor_id, operation, request_id, payload_digest, target_id)
                values (?, ?, ?, ?, ?, ?, ?)
                """).params(merchantId, storeId, actorId, op, requestId, digest, targetId).update();
    }

    /** A composite case operation has one result, even when several requirement commands implement it. */
    public void handle(ObjectKey key, String action, Resolution command, Runnable operation) {
        var actor = access.require(key, Field.ORIGINAL, Action.EDIT);
        access.require(key, Field.ORIGINAL, Action.READ);
        access.require(key, Field.SUMMARY, Action.READ);
        access.require(key, Field.SUMMARY, Action.EDIT);
        var scope = "CASE_INBOX";
        var digest = sha256(key.objectId().toString(), action, Long.toString(command.caseVersion()),
                Long.toString(command.assignment()), Integer.toString(command.cycle()), Long.toString(command.pageVersion()));
        lockRequest(actor.merchantId(), key.storeId(), actor.subjectId(), scope, command.requestId());
        if (findReplay(actor.merchantId(), key.storeId(), actor.subjectId(), scope, command.requestId(), digest) != null) {
            return;
        }
        operation.run();
        recordRequest(actor.merchantId(), key.storeId(), actor.subjectId(), scope, command.requestId(), digest, key.objectId());
    }

    private boolean isCaseClosed(UUID merchantId, UUID storeId, UUID caseObjectId) {
        return jdbc.sql("""
                select exists (
                    select 1 from case_closure c
                    left join case_reopening r
                      on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
                    where c.merchant_id = ? and c.store_id = ? and c.subject_kind = 'CASE'
                      and c.case_object_id = ? and r.closure_id is null
                )
                """).params(merchantId, storeId, caseObjectId).query(Boolean.class).single();
    }

    /**
     * Dispatch or reuse the single active shared correction for (mapping, slotKey, normalizedGoalKey).
     * Concurrent calls for the same target converge onto one active correction item.
     */
    public CorrectionView dispatch(UUID storeId, DispatchRequest req) {
        Identity initial = requireStoreAccess(storeId, Action.EDIT);
        String mapping = req.mapping().trim();
        String slotKey = req.slotKey().trim();
        String goalKey = CorrectionRules.normalizeGoalKey(req.goalKey());
        byte[] digest = sha256(mapping, slotKey, goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                Objects.toString(req.operationRef(), ""), req.changedAt().toString(),
                Objects.toString(req.ownerId(), ""), Objects.toString(req.verifierId(), ""),
                Objects.toString(req.dueAt(), ""));

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "DISPATCH", req.requestId());
        lockSlot(initial.merchantId(), storeId, mapping, slotKey, goalKey);
        Identity user = requireStoreAccess(storeId, Action.EDIT);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "DISPATCH", req.requestId(), digest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, replayed, true);
        }

        var existingId = jdbc.sql("""
                select correction_id from case_correction
                where merchant_id = ? and store_id = ? and mapping = ? and slot_key = ? and goal_key = ?
                  and closed_at is null
                """).params(user.merchantId(), storeId, mapping, slotKey, goalKey)
                .query(UUID.class).optional();

        UUID correctionId;
        boolean reused;
        if (existingId.isPresent()) {
            correctionId = existingId.get();
            reused = true;
        } else {
            correctionId = UUID.randomUUID();
            reused = false;
            UUID owner = validateStoreSubject(storeId, req.ownerId(), user.subjectId());
            UUID verifier = validateStoreSubject(storeId, req.verifierId(), user.subjectId());
            jdbc.sql("""
                    insert into case_correction (
                        merchant_id, store_id, correction_id, mapping, slot_key, goal_key,
                        expected_value, target_rev, operation_ref, changed_at,
                        owner_id, verifier_id, due_at, revision, target_revision, created_by
                    ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1, ?)
                    """).params(user.merchantId(), storeId, correctionId,
                    mapping, slotKey, goalKey,
                    req.expectedValue().trim(), req.targetRev().trim(),
                    blank(req.operationRef()) ? null : req.operationRef().trim(),
                    utc(req.changedAt()), owner, verifier, utc(req.dueAt()), user.subjectId()).update();

            jdbc.sql("""
                    insert into case_correction_event (
                        merchant_id, store_id, correction_id, revision, operation, actor_id, request_id,
                        reason, goal_key, expected_value, target_rev, operation_ref, changed_at
                    ) values (?, ?, ?, 1, 'DISPATCH', ?, ?, '初始派发纠正目标', ?, ?, ?, ?, ?)
                    """).params(user.merchantId(), storeId, correctionId, user.subjectId(), req.requestId(),
                    goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                    blank(req.operationRef()) ? null : req.operationRef().trim(), utc(req.changedAt())).update();
        }
        recordRequest(user.merchantId(), storeId, user.subjectId(), "DISPATCH", req.requestId(), digest, correctionId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, reused);
    }

    /**
     * Update an open correction's target with a mandatory reason, incrementing revision & target_revision
     * so pre-update evidence can never satisfy the new target, and reopening dependent closed cases.
     */
    public CorrectionView updateTarget(UUID storeId, UUID correctionId, TargetUpdateRequest req) {
        Identity initial = requireStoreAccess(storeId, Action.EDIT);
        String newGoalKey = CorrectionRules.normalizeGoalKey(req.goalKey());
        byte[] digest = sha256(correctionId.toString(), Long.toString(req.expectedRevision()),
                newGoalKey, req.expectedValue().trim(), req.targetRev().trim(),
                Objects.toString(req.operationRef(), ""), req.changedAt().toString(), req.reason().trim());

        var probe = loadCorrectionRow(initial.merchantId(), storeId, correctionId);
        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "UPDATE_TARGET", req.requestId());
        var slotKeys = new TreeSet<String>();
        slotKeys.add(probe.goalKey());
        slotKeys.add(newGoalKey);
        for (String gk : slotKeys) {
            lockSlot(initial.merchantId(), storeId, probe.mapping(), probe.slotKey(), gk);
        }
        lockCorrection(initial.merchantId(), storeId, correctionId);
        Identity user = requireStoreAccess(storeId, Action.EDIT);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "UPDATE_TARGET", req.requestId(), digest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, replayed, false);
        }

        var row = loadCorrectionRow(user.merchantId(), storeId, correctionId);
        if (row.closedAt() != null) {
            throw new Conflict("Cannot mutate target of a closed correction");
        }
        if (row.revision() != req.expectedRevision() || !row.goalKey().equals(probe.goalKey())) {
            throw new Conflict("Stale correction revision");
        }
        boolean goalOccupied = jdbc.sql("""
                select exists (
                    select 1 from case_correction
                    where merchant_id = ? and store_id = ? and mapping = ? and slot_key = ?
                      and goal_key = ? and closed_at is null and correction_id <> ?
                )
                """).params(user.merchantId(), storeId, row.mapping(), row.slotKey(), newGoalKey, correctionId)
                .query(Boolean.class).single();
        if (goalOccupied) {
            throw new Conflict("An active shared correction already exists for this target");
        }

        long nextRev = row.revision() + 1;
        long nextTargetRev = row.targetRevision() + 1;
        String newOpRef = blank(req.operationRef()) ? null : req.operationRef().trim();
        jdbc.sql("""
                update case_correction
                set goal_key = ?, expected_value = ?, target_rev = ?, operation_ref = ?, changed_at = ?,
                    revision = ?, target_revision = ?
                where merchant_id = ? and store_id = ? and correction_id = ?
                """).params(newGoalKey, req.expectedValue().trim(), req.targetRev().trim(),
                newOpRef, utc(req.changedAt()), nextRev, nextTargetRev,
                user.merchantId(), storeId, correctionId).update();

        jdbc.sql("""
                insert into case_correction_event (
                    merchant_id, store_id, correction_id, revision, operation, actor_id, request_id,
                    reason, goal_key, expected_value, target_rev, operation_ref, changed_at
                ) values (?, ?, ?, ?, 'UPDATE_TARGET', ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(user.merchantId(), storeId, correctionId, nextRev, user.subjectId(), req.requestId(),
                req.reason().trim(), newGoalKey, req.expectedValue().trim(), req.targetRev().trim(),
                newOpRef, utc(req.changedAt())).update();

        var updatedRow = loadCorrectionRow(user.merchantId(), storeId, correctionId);
        var updatedStatus = CorrectionRules.evaluateCorrection(
                updatedRow.spec(), loadEvidence(user.merchantId(), storeId, correctionId));
        reopenAffectedClosuresOnce(user.merchantId(), storeId, correctionId, null, user.subjectId(),
                updatedRow, updatedStatus, "共享纠正目标已变更，须按新目标重新核验");

        recordRequest(user.merchantId(), storeId, user.subjectId(), "UPDATE_TARGET", req.requestId(), digest, correctionId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
    }

    /**
     * Attach a per-case proof requirement (optionally linked to a shared correction).
     */
    public CaseClosureView addRequirement(UUID storeId, UUID caseObjectId, RequirementRequest req) {
        Identity initial = requireCaseOwner(storeId, caseObjectId);
        String itemKey = req.itemKey().trim();
        byte[] digest = sha256(caseObjectId.toString(), itemKey, req.proofKind().name(),
                Boolean.toString(req.required()), Objects.toString(req.correctionId(), ""),
                Objects.toString(req.ownerId(), ""), Objects.toString(req.verifierId(), ""),
                Objects.toString(req.dueAt(), ""));

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "ADD_REQ", req.requestId());
        lockCase(initial.merchantId(), storeId, caseObjectId);
        Identity user = requireCaseOwner(storeId, caseObjectId);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "ADD_REQ", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }
        if (isCaseClosed(user.merchantId(), storeId, caseObjectId)) {
            throw new Conflict("Case is already closed; reopen before modifying requirements");
        }
        if (req.correctionId() != null) {
            loadCorrectionRow(user.merchantId(), storeId, req.correctionId());
        }
        boolean duplicateItem = jdbc.sql("""
                select exists (
                    select 1 from case_requirement
                    where merchant_id = ? and store_id = ? and object_id = ? and item_key = ?
                )
                """).params(user.merchantId(), storeId, caseObjectId, itemKey).query(Boolean.class).single();
        if (duplicateItem) {
            throw new Conflict("Requirement itemKey already exists for this case");
        }

        UUID requirementId = UUID.randomUUID();
        UUID owner = validateStoreSubject(storeId, req.ownerId(), user.subjectId());
        UUID verifier = validateStoreSubject(storeId, req.verifierId(), user.subjectId());
        jdbc.sql("""
                insert into case_requirement (
                    merchant_id, store_id, object_id, requirement_id, item_key, rev_no,
                    proof_kind, required, correction_id, owner_id, verifier_id, due_at,
                    status, actor_id, request_id
                ) values (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)
                """).params(user.merchantId(), storeId, caseObjectId, requirementId, itemKey,
                req.proofKind().name(), req.required(), req.correctionId(), owner, verifier,
                utc(req.dueAt()), user.subjectId(), req.requestId()).update();

        recordRequest(user.merchantId(), storeId, user.subjectId(), "ADD_REQ", req.requestId(), digest, requirementId);
        return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
    }

    /**
     * Exclude a single case's requirement with an explicit reason (e.g., 2nd order confirmed MISSHIP).
     * Never deletes or modifies the shared correction that other cases depend on.
     */
    public CaseClosureView excludeRequirement(UUID storeId, UUID caseObjectId, UUID requirementId, ExcludeRequest req) {
        Identity initial = requireCaseOwner(storeId, caseObjectId);
        byte[] digest = sha256(caseObjectId.toString(), requirementId.toString(), req.reason().trim());

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "EXCLUDE_REQ", req.requestId());
        lockCase(initial.merchantId(), storeId, caseObjectId);
        Identity user = requireCaseOwner(storeId, caseObjectId);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "EXCLUDE_REQ", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }
        if (isCaseClosed(user.merchantId(), storeId, caseObjectId)) {
            throw new Conflict("Case is already closed; reopen before excluding requirements");
        }

        int updated = jdbc.sql("""
                update case_requirement
                set status = 'EXCLUDED', excluded_reason = ?, verified_by = null, verified_at = null
                where merchant_id = ? and store_id = ? and object_id = ? and requirement_id = ?
                """).params(req.reason().trim(), user.merchantId(), storeId, caseObjectId, requirementId).update();
        if (updated == 0) throw denied();

        recordRequest(user.merchantId(), storeId, user.subjectId(), "EXCLUDE_REQ", req.requestId(), digest, requirementId);
        return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
    }

    /**
     * Verify a per-case MISSHIP requirement with explicit physical/shipment proof note.
     */
    public CaseClosureView verifyMisship(UUID storeId, UUID caseObjectId, UUID requirementId, VerifyMisshipRequest req) {
        Identity initial = requireCaseOwner(storeId, caseObjectId);
        byte[] digest = sha256(caseObjectId.toString(), requirementId.toString(), req.note().trim());

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "VERIFY_MISSHIP", req.requestId());
        lockCase(initial.merchantId(), storeId, caseObjectId);
        Identity user = requireCaseOwner(storeId, caseObjectId);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "VERIFY_MISSHIP", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }
        if (isCaseClosed(user.merchantId(), storeId, caseObjectId)) {
            throw new Conflict("Case is already closed; reopen before verifying requirements");
        }

        int updated = jdbc.sql("""
                update case_requirement
                set status = 'VERIFIED', excluded_reason = null, verified_by = ?, verified_at = ?, verification_note = ?
                where merchant_id = ? and store_id = ? and object_id = ? and requirement_id = ? and proof_kind = 'MISSHIP'
                """).params(user.subjectId(), utc(clock.instant()), req.note().trim(),
                user.merchantId(), storeId, caseObjectId, requirementId).update();
        if (updated == 0) throw new Conflict("Requirement not found or not MISSHIP");

        recordRequest(user.merchantId(), storeId, user.subjectId(), "VERIFY_MISSHIP", req.requestId(), digest, requirementId);
        return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
    }

    /**
     * Record receipt or observation evidence on a shared correction.
     * Re-evaluates verification by observation time and selectively reopens affected closure cycles ONCE.
     */
    public CorrectionView recordEvidence(UUID storeId, UUID correctionId, EvidenceInput input) {
        Identity initial = requireStoreAccess(storeId, Action.EDIT);
        Instant now = clock.instant();
        if (input.observedAt().isAfter(now)) {
            throw new IllegalArgumentException("observedAt cannot be in the future");
        }
        String evidenceDigest = hexSha256(input.kind().name(),
                Objects.toString(input.observedValue(), "").trim(),
                Objects.toString(input.observedRev(), "").trim(),
                Objects.toString(input.operationRef(), "").trim(),
                input.coverage().name(), input.evidenceRef().trim(), input.observedAt().toString());
        byte[] reqDigest = sha256(correctionId.toString(), input.source().trim(), input.eventKey().trim(),
                input.sourceRev().trim(), evidenceDigest, input.receivedAt().toString());

        var probe = loadCorrectionRow(initial.merchantId(), storeId, correctionId);
        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "RECORD_EVIDENCE", input.requestId());
        lockSlot(initial.merchantId(), storeId, probe.mapping(), probe.slotKey(), probe.goalKey());
        lockCorrection(initial.merchantId(), storeId, correctionId);
        Identity user = requireStoreAccess(storeId, Action.EDIT);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "RECORD_EVIDENCE", input.requestId(), reqDigest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
        }

        var row = loadCorrectionRow(user.merchantId(), storeId, correctionId);
        if (!row.goalKey().equals(probe.goalKey())) {
            throw new Conflict("Correction target changed concurrently; please retry");
        }
        var sameDigest = jdbc.sql("""
                select evidence_id from case_correction_evidence
                where merchant_id = ? and store_id = ? and correction_id = ?
                  and source = ? and event_key = ? and source_rev = ? and digest = ?
                """).params(user.merchantId(), storeId, correctionId,
                input.source().trim(), input.eventKey().trim(), input.sourceRev().trim(), evidenceDigest)
                .query(UUID.class).optional();

        UUID evidenceId;
        if (sameDigest.isPresent()) {
            evidenceId = sameDigest.get();
        } else {
            boolean disputed = jdbc.sql("""
                    select exists (
                        select 1 from case_correction_evidence
                        where merchant_id = ? and store_id = ? and correction_id = ?
                          and source = ? and event_key = ? and source_rev = ?
                    )
                    """).params(user.merchantId(), storeId, correctionId,
                    input.source().trim(), input.eventKey().trim(), input.sourceRev().trim())
                    .query(Boolean.class).single();

            evidenceId = UUID.randomUUID();
            jdbc.sql("""
                    insert into case_correction_evidence (
                        merchant_id, store_id, correction_id, evidence_id, target_revision,
                        kind, source, event_key, source_rev, digest, disputed,
                        observed_value, observed_rev, operation_ref, coverage, evidence_ref,
                        observed_at, received_at, actor_id, request_id
                    ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(user.merchantId(), storeId, correctionId, evidenceId, row.targetRevision(),
                    input.kind().name(), input.source().trim(), input.eventKey().trim(), input.sourceRev().trim(),
                    evidenceDigest, disputed,
                    blank(input.observedValue()) ? null : input.observedValue().trim(),
                    blank(input.observedRev()) ? null : input.observedRev().trim(),
                    blank(input.operationRef()) ? null : input.operationRef().trim(),
                    input.coverage().name(), input.evidenceRef().trim(),
                    utc(input.observedAt()), utc(input.receivedAt()), user.subjectId(), input.requestId()).update();

            // Evaluate updated status and selectively reopen affected closure cycles at most ONCE.
            var allEvidence = loadEvidence(user.merchantId(), storeId, correctionId);
            var status = CorrectionRules.evaluateCorrection(row.spec(), allEvidence);
            reopenAffectedClosuresOnce(user.merchantId(), storeId, correctionId, evidenceId, user.subjectId(),
                    row, status, "共享纠正出现可信回退证据，重开依赖该纠正的结案轮次");
        }

        recordRequest(user.merchantId(), storeId, user.subjectId(), "RECORD_EVIDENCE", input.requestId(), reqDigest, evidenceId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
    }

    private void reopenAffectedClosuresOnce(UUID merchantId, UUID storeId, UUID correctionId, UUID evidenceId,
                                            UUID actorId, CorrectionRow row, CorrectionStatus status,
                                            String caseReopenReason) {
        // 1. Reopen the shared correction itself at most once per closure cycle if invalidated.
        boolean corrValid = status.changeVerified()
                && (blank(row.operationRef()) || status.submissionVerified());
        if (!corrValid) {
            var activeCorrClosure = jdbc.sql("""
                    select c.closure_id from case_closure c
                    left join case_reopening r
                      on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
                    where c.merchant_id = ? and c.store_id = ? and c.subject_kind = 'CORRECTION'
                      and c.correction_id = ? and c.result = 'RESOLVED' and r.closure_id is null
                    order by c.cycle desc limit 1
                    """).params(merchantId, storeId, correctionId).query(UUID.class).optional();
            if (activeCorrClosure.isPresent()) {
                boolean activeSlotOccupied = jdbc.sql("""
                        select exists (
                            select 1 from case_correction
                            where merchant_id = ? and store_id = ? and mapping = ? and slot_key = ?
                              and goal_key = ? and closed_at is null and correction_id <> ?
                        )
                        """).params(merchantId, storeId, row.mapping(), row.slotKey(), row.goalKey(), correctionId)
                        .query(Boolean.class).single();
                String corrReason = activeSlotOccupied
                        ? "新可信反证推翻已核展示结论；同目标已有新的进行中纠正，本轮次已标记重开并归并至当前活跃纠正"
                        : "新可信反证推翻已核展示结论，重开本次纠正轮次";
                int inserted = jdbc.sql("""
                        insert into case_reopening (merchant_id, store_id, closure_id, correction_id, evidence_id, reopened_by, reason)
                        values (?, ?, ?, ?, cast(? as uuid), ?, ?)
                        on conflict (merchant_id, store_id, closure_id) do nothing
                        """).params(merchantId, storeId, activeCorrClosure.get(), correctionId,
                        new SqlParameterValue(Types.OTHER, evidenceId), actorId, corrReason).update();
                if (inserted > 0 && !activeSlotOccupied) {
                    jdbc.sql("""
                            update case_correction set closed_at = null, revision = revision + 1
                            where merchant_id = ? and store_id = ? and correction_id = ?
                            """).params(merchantId, storeId, correctionId).update();
                }
            }
        }

        // 2. Selectively reopen ONLY closed cases whose closure_basis relied on a now-invalidated VERIFIED requirement.
        // Executed via tightly scoped SECURITY DEFINER function so PRODUCT/operations actors reopen dependent
        // cases in the same (merchant_id, store_id) without learning unauthorized case IDs.
        jdbc.sql("select reopen_invalidated_case_closures(?, ?, cast(? as uuid), ?, ?, ?, ?)")
                .params(storeId, correctionId, new SqlParameterValue(Types.OTHER, evidenceId),
                        status.currentVerified(), status.changeVerified(), status.submissionVerified(),
                        caseReopenReason)
                .query(Integer.class).single();
    }

    /**
     * Explicitly close a shared correction (human action only; never auto-closed by model or evidence arrival).
     */
    public CorrectionView closeCorrection(UUID storeId, UUID correctionId, CloseRequest req) {
        Identity initial = requireStoreAccess(storeId, Action.EDIT);
        byte[] digest = sha256(correctionId.toString(), req.result().name(), req.reason().trim(),
                Objects.toString(req.residualRisk(), "").trim(), Objects.toString(req.reviewCondition(), "").trim());

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "CLOSE_CORR", req.requestId());
        lockCorrection(initial.merchantId(), storeId, correctionId);
        Identity user = requireStoreAccess(storeId, Action.EDIT);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "CLOSE_CORR", req.requestId(), digest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
        }

        var row = loadCorrectionRow(user.merchantId(), storeId, correctionId);
        if (row.closedAt() != null) {
            throw new Conflict("Correction is already closed");
        }
        var status = CorrectionRules.evaluateCorrection(row.spec(), loadEvidence(user.merchantId(), storeId, correctionId));
        if (req.result() == ClosureResult.RESOLVED) {
            boolean ready = status.changeVerified() && (blank(row.operationRef()) || status.submissionVerified());
            if (!ready) {
                throw new Conflict("Shared correction evidence is incomplete or mismatched; cannot close RESOLVED");
            }
        }

        int nextCycle = jdbc.sql("""
                select coalesce(max(cycle), 0) + 1 from case_closure
                where merchant_id = ? and store_id = ? and subject_kind = 'CORRECTION' and correction_id = ?
                """).params(user.merchantId(), storeId, correctionId).query(Integer.class).single();

        UUID closureId = UUID.randomUUID();
        Instant closedAt = clock.instant();
        jdbc.sql("""
                insert into case_closure (
                    merchant_id, store_id, closure_id, subject_kind, correction_id, cycle,
                    result, actor_id, request_id, reason, residual_risk, review_condition, closed_at
                ) values (?, ?, ?, 'CORRECTION', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(user.merchantId(), storeId, closureId, correctionId, nextCycle,
                req.result().name(), user.subjectId(), req.requestId(), req.reason().trim(),
                blank(req.residualRisk()) ? null : req.residualRisk().trim(),
                blank(req.reviewCondition()) ? null : req.reviewCondition().trim(),
                utc(closedAt)).update();

        jdbc.sql("""
                update case_correction set closed_at = ?, revision = revision + 1
                where merchant_id = ? and store_id = ? and correction_id = ?
                """).params(utc(closedAt), user.merchantId(), storeId, correctionId).update();

        recordRequest(user.merchantId(), storeId, user.subjectId(), "CLOSE_CORR", req.requestId(), digest, closureId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
    }

    /**
     * Explicitly close an individual case based on its OWN mandatory requirements.
     * Locks all linked shared corrections before the case lock to eliminate write-skew races with recordEvidence.
     */
    public CaseClosureView closeCase(UUID storeId, UUID caseObjectId, CloseRequest req) {
        byte[] digest = sha256(caseObjectId.toString(), req.result().name(), req.reason().trim(),
                Objects.toString(req.residualRisk(), "").trim(), Objects.toString(req.reviewCondition(), "").trim());
        return closeCase(storeId, caseObjectId, req.requestId(), digest, 0, ignored -> req);
    }

    public record Resolution(UUID requestId, long caseVersion, long assignment, int cycle, long pageVersion) {}

    /** A retry identifies the original decision, not a new reason assembled from today's product data. */
    public CaseClosureView resolveCase(UUID storeId, UUID caseObjectId, Resolution command, Function<Instant, String> reason) {
        var digest = sha256(caseObjectId.toString(), "RESOLVED", Long.toString(command.caseVersion()),
                Long.toString(command.assignment()), Integer.toString(command.cycle()), Long.toString(command.pageVersion()));
        return closeCase(storeId, caseObjectId, command.requestId(), digest, command.pageVersion(), closedAt ->
                new CloseRequest(command.requestId(), ClosureResult.RESOLVED, reason.apply(closedAt), null, null));
    }

    private CaseClosureView closeCase(UUID storeId, UUID caseObjectId, UUID requestId, byte[] digest,
                                      long pageVersion, Function<Instant, CloseRequest> decision) {
        Identity initial = requireCaseOwner(storeId, caseObjectId);
        var linkedCorrections = new TreeSet<UUID>(jdbc.sql("""
                select distinct correction_id from case_requirement
                where merchant_id = ? and store_id = ? and object_id = ? and correction_id is not null
                """).params(initial.merchantId(), storeId, caseObjectId).query(UUID.class).list());

        lockRequest(initial.merchantId(), storeId, initial.subjectId(), "CLOSE_CASE", requestId);
        for (UUID corrId : linkedCorrections) {
            lockCorrection(initial.merchantId(), storeId, corrId);
        }
        lockCase(initial.merchantId(), storeId, caseObjectId);
        Identity user = requireCaseOwner(storeId, caseObjectId);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "CLOSE_CASE", requestId, digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }

        var current = loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        for (var r : current.requirements()) {
            if (r.correctionId() != null && !linkedCorrections.contains(r.correctionId())) {
                throw new Conflict("Case requirements changed concurrently; please retry");
            }
        }
        if (current.closed()) {
            throw new Conflict("Case is already closed");
        }
        // Decide at the exact instant PostgreSQL will retain, even at a supply cutover.
        var closedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var req = decision.apply(closedAt);
        boolean allowed = switch (req.result()) {
            case RESOLVED -> current.eligibility().canResolve();
            case EXCLUDED -> current.eligibility().canExclude();
            case UNRESOLVED_STOPPED -> current.eligibility().canStopUnresolved();
        };
        if (!allowed) {
            throw new Conflict("Case closure criteria not met for " + req.result()
                    + ": " + String.join("; ", current.eligibility().missingItems()));
        }

        int nextCycle = jdbc.sql("""
                select coalesce(max(cycle), 0) + 1 from case_closure
                where merchant_id = ? and store_id = ? and subject_kind = 'CASE' and case_object_id = ?
                """).params(user.merchantId(), storeId, caseObjectId).query(Integer.class).single();

        UUID closureId = UUID.randomUUID();
        jdbc.sql("""
                insert into case_closure (
                    merchant_id, store_id, closure_id, subject_kind, case_object_id, cycle,
                    result, actor_id, request_id, reason, residual_risk, review_condition, closed_at
                ) values (?, ?, ?, 'CASE', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(user.merchantId(), storeId, closureId, caseObjectId, nextCycle,
                req.result().name(), user.subjectId(), req.requestId(), req.reason().trim(),
                blank(req.residualRisk()) ? null : req.residualRisk().trim(),
                blank(req.reviewCondition()) ? null : req.reviewCondition().trim(),
                utc(closedAt)).update();

        for (var r : current.requirements()) {
            if (!r.required()) continue;
            String snapStatus = r.storedStatus() == RequirementStatus.EXCLUDED
                    ? "EXCLUDED"
                    : (r.satisfied() ? "VERIFIED" : "OPEN");
            jdbc.sql("""
                    insert into case_closure_basis (
                        merchant_id, store_id, closure_id, object_id, requirement_id,
                        correction_id, proof_kind, requirement_status, display_version
                    ) values (?, ?, ?, ?, ?, ?, ?, ?, nullif(?, 0))
                    """).params(user.merchantId(), storeId, closureId, caseObjectId, r.requirementId(),
                    r.correctionId(), r.proofKind().name(), snapStatus,
                    r.proofKind() == ProofKind.DISPLAY_CURRENT && snapStatus.equals("VERIFIED") ? pageVersion : 0L).update();
        }

        recordRequest(user.merchantId(), storeId, user.subjectId(), "CLOSE_CASE", req.requestId(), digest, closureId);
        return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
    }

    /**
     * Read full shared-corrections board, per-case closure states (strictly ORIGINAL-READ-authorized cases),
     * candidate common causes (derived from actual confirmed mapping and open page-mismatch cases),
     * and denominator-safe feedback rate.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Board board(UUID storeId, Integer comparableOrders) {
        Identity user = requireStoreAccess(storeId, Action.READ);
        var corrIds = jdbc.sql("""
                select correction_id from case_correction
                where merchant_id = ? and store_id = ?
                order by created_at, correction_id
                """).params(user.merchantId(), storeId).query(UUID.class).list();

        var corrections = new ArrayList<CorrectionView>(corrIds.size());
        var statusByCorr = new HashMap<UUID, CorrectionStatus>();
        for (var cid : corrIds) {
            var view = loadCorrectionView(user.merchantId(), storeId, cid, false);
            corrections.add(view);
            statusByCorr.put(cid, view.status());
        }

        // INNER JOIN case_order_ref enforces ORIGINAL READ via V22 RLS so revoked-ORIGINAL callers
        // never see case requirements, closures, counts, or candidate groups for unauthorized cases.
        var caseRows = jdbc.sql("""
                select c.object_id, r.ticket, c.order_key,
                       coalesce(l.label_edition, r.label_edition, c.edition) as edition,
                       coalesce(l.label_mapping, r.label_mapping) as label_mapping
                from case_contact c
                join case_order_ref r
                  on (r.merchant_id, r.store_id, r.object_id) = (c.merchant_id, c.store_id, c.object_id)
                left join lateral (
                    select label_edition, label_mapping from case_activity ca
                    where (ca.merchant_id, ca.store_id, ca.object_id) = (c.merchant_id, c.store_id, c.object_id)
                      and ca.kind = 'LABEL'
                    order by ca.revision limit 1
                ) l on true
                where c.merchant_id = ? and c.store_id = ?
                order by c.object_id
                """).params(user.merchantId(), storeId)
                .query((rs, n) -> new CaseSummaryRow(
                        rs.getObject("object_id", UUID.class),
                        rs.getString("ticket"),
                        rs.getString("order_key"),
                        rs.getString("edition"),
                        rs.getString("label_mapping")
                )).list();

        var cases = new ArrayList<CaseClosureView>(caseRows.size());
        var signals = new ArrayList<CaseSignal>();
        var distinctOrders = new LinkedHashSet<String>();
        for (var row : caseRows) {
            var view = loadCaseClosureView(user.merchantId(), storeId, row.objectId(), row.ticket(), row.edition(), statusByCorr);
            cases.add(view);
            if (!blank(row.orderKey())) {
                distinctOrders.add(row.orderKey());
            }
            boolean confirmedMisship = view.requirements().stream()
                    .anyMatch(r -> r.proofKind() == ProofKind.MISSHIP && r.storedStatus() == RequirementStatus.VERIFIED);
            boolean allDisplayExcluded = !view.requirements().isEmpty() && view.requirements().stream()
                    .filter(r -> r.proofKind() == ProofKind.DISPLAY_CHANGE || r.proofKind() == ProofKind.DISPLAY_CURRENT)
                    .allMatch(r -> r.storedStatus() == RequirementStatus.EXCLUDED)
                    && view.requirements().stream().anyMatch(r -> r.proofKind() == ProofKind.DISPLAY_CHANGE || r.proofKind() == ProofKind.DISPLAY_CURRENT);
            boolean pageMismatch = !view.closed() && !confirmedMisship && !allDisplayExcluded;
            if (pageMismatch && !blank(row.labelMapping()) && !blank(row.edition())) {
                signals.add(new CaseSignal(row.objectId(), row.orderKey(), row.labelMapping(), row.edition(), true));
            }
        }
        return new Board(
                List.copyOf(corrections),
                List.copyOf(cases),
                CorrectionRules.suggestCommonCauses(signals),
                CorrectionRules.feedbackRate(distinctOrders.size(), comparableOrders)
        );
    }

    private record CaseSummaryRow(UUID objectId, String ticket, String orderKey, String edition, String labelMapping) {}

    private record CorrectionRow(UUID id, String mapping, String slotKey, String goalKey, String expectedValue,
                                 String targetRev, String operationRef, Instant changedAt,
                                 UUID ownerId, UUID verifierId, Instant dueAt, long revision,
                                 long targetRevision, Instant closedAt) {
        TargetSpec spec() {
            return new TargetSpec(mapping, slotKey, goalKey, expectedValue, targetRev, operationRef, changedAt, targetRevision);
        }
    }

    private CorrectionRow loadCorrectionRow(UUID merchantId, UUID storeId, UUID correctionId) {
        return jdbc.sql("""
                select correction_id, mapping, slot_key, goal_key, expected_value, target_rev, operation_ref,
                       changed_at, owner_id, verifier_id, due_at, revision, target_revision, closed_at
                from case_correction
                where merchant_id = ? and store_id = ? and correction_id = ?
                """).params(merchantId, storeId, correctionId)
                .query((rs, n) -> new CorrectionRow(
                        rs.getObject("correction_id", UUID.class),
                        rs.getString("mapping"),
                        rs.getString("slot_key"),
                        rs.getString("goal_key"),
                        rs.getString("expected_value"),
                        rs.getString("target_rev"),
                        rs.getString("operation_ref"),
                        instant(rs.getObject("changed_at", OffsetDateTime.class)),
                        rs.getObject("owner_id", UUID.class),
                        rs.getObject("verifier_id", UUID.class),
                        instant(rs.getObject("due_at", OffsetDateTime.class)),
                        rs.getLong("revision"),
                        rs.getLong("target_revision"),
                        instant(rs.getObject("closed_at", OffsetDateTime.class))
                )).optional().orElseThrow(CorrectionDesk::denied);
    }

    private List<EvidenceRecord> loadEvidence(UUID merchantId, UUID storeId, UUID correctionId) {
        return jdbc.sql("""
                select evidence_id, target_revision, kind, source, event_key, source_rev, disputed,
                       observed_value, observed_rev, operation_ref, coverage, evidence_ref,
                       observed_at, received_at, recorded_at
                from case_correction_evidence
                where merchant_id = ? and store_id = ? and correction_id = ?
                order by recorded_at, evidence_id
                """).params(merchantId, storeId, correctionId)
                .query((rs, n) -> new EvidenceRecord(
                        rs.getObject("evidence_id", UUID.class),
                        EvidenceKind.valueOf(rs.getString("kind")),
                        rs.getString("source"),
                        rs.getString("event_key"),
                        rs.getString("source_rev"),
                        rs.getBoolean("disputed"),
                        rs.getString("observed_value"),
                        rs.getString("observed_rev"),
                        rs.getString("operation_ref"),
                        Coverage.valueOf(rs.getString("coverage")),
                        rs.getString("evidence_ref"),
                        instant(rs.getObject("observed_at", OffsetDateTime.class)),
                        instant(rs.getObject("received_at", OffsetDateTime.class)),
                        instant(rs.getObject("recorded_at", OffsetDateTime.class)),
                        rs.getLong("target_revision")
                )).list();
    }

    private List<ClosureView> loadClosures(UUID merchantId, UUID storeId, SubjectKind subjectKind, UUID subjectId) {
        String sql = subjectKind == SubjectKind.CASE ? CASE_CLOSURES_SQL : CORRECTION_CLOSURES_SQL;
        return jdbc.sql(sql).params(merchantId, storeId, subjectId)
                .query((rs, n) -> new ClosureView(
                        rs.getObject("closure_id", UUID.class),
                        rs.getInt("cycle"),
                        ClosureResult.valueOf(rs.getString("result")),
                        rs.getObject("actor_id", UUID.class),
                        rs.getString("reason"),
                        rs.getString("residual_risk"),
                        rs.getString("review_condition"),
                        instant(rs.getObject("closed_at", OffsetDateTime.class)),
                        rs.getObject("reopened_by", UUID.class),
                        instant(rs.getObject("reopened_at", OffsetDateTime.class)),
                        rs.getString("reopen_reason"),
                        rs.getBoolean("used_display")
                )).list();
    }

    private Optional<CorrectionStatus> linked(UUID merchant, UUID store, CorrectionRow row) {
        return displays.stream().flatMap(source -> source.current(merchant, store, row.spec()).stream()).findFirst();
    }

    /** Called by the product ledger under its listing lock. Never returns dependent ticket identifiers. */
    public void recheckDisplay(UUID store, ObjectKey material, String mapping, String slot, long version,
                               Function<TargetSpec, List<Long>> invalidations) {
        var merchant = requireStoreAccess(store, Action.EDIT).merchantId();
        if (!store.equals(material.storeId()) || !merchant.equals(material.merchantId())
                || material.workspace() != Workspace.PRODUCT) throw denied();
        var ids = jdbc.sql("""
                select correction_id from case_correction
                where merchant_id = ? and store_id = ? and mapping = ? and slot_key = ?
                order by correction_id
                """).params(merchant, store, mapping, slot).query(UUID.class).list();
        for (UUID id : ids) {
            var invalidated = invalidations.apply(loadCorrectionRow(merchant, store, id).spec());
            if (invalidated.isEmpty()) continue;
            lockCorrection(merchant, store, id);
            access.require(material, Field.ORIGINAL, Action.READ);
            access.require(material, Field.ORIGINAL, Action.EDIT);
            access.require(material, Field.SUMMARY, Action.READ);
            jdbc.sql("""
                    select reopen_display_dependents(:store, :id, :material, :event, cast(array[:versions] as bigint[]))
                    """).param("store", store).param("id", id).param("material", material.objectId())
                    .param("event", version).param("versions", invalidated).query((rs, n) -> true).single();
        }
    }

    private CorrectionView loadCorrectionView(UUID merchantId, UUID storeId, UUID correctionId, boolean reused) {
        var row = loadCorrectionRow(merchantId, storeId, correctionId);
        var evidence = loadEvidence(merchantId, storeId, correctionId);
        var status = linked(merchantId, storeId, row)
                .orElseGet(() -> CorrectionRules.evaluateCorrection(row.spec(), evidence));
        var closures = loadClosures(merchantId, storeId, SubjectKind.CORRECTION, correctionId);
        int reopenCount = (int) closures.stream().filter(c -> c.reopenedAt() != null).count();
        boolean closed = row.closedAt() != null;
        boolean superseded = closed && !closures.isEmpty() && closures.getLast().reopenedAt() != null;
        int linkedCases = jdbc.sql("""
                select count(distinct object_id) from case_requirement
                where merchant_id = ? and store_id = ? and correction_id = ? and status <> 'EXCLUDED'
                """).params(merchantId, storeId, correctionId).query(Integer.class).single();
        return new CorrectionView(row.id(), row.mapping(), row.slotKey(), row.goalKey(), row.expectedValue(),
                row.targetRev(), row.operationRef(), row.changedAt(), row.ownerId(), row.verifierId(),
                row.dueAt(), row.revision(), closed, superseded, row.closedAt(), reopenCount, linkedCases,
                status, evidence, closures, reused);
    }

    private CaseClosureView loadCaseClosureView(UUID merchantId, UUID storeId, UUID caseObjectId) {
        var summary = jdbc.sql("""
                select c.object_id, r.ticket,
                       coalesce(l.label_edition, r.label_edition, c.edition) as edition
                from case_contact c
                join case_order_ref r
                  on (r.merchant_id, r.store_id, r.object_id) = (c.merchant_id, c.store_id, c.object_id)
                left join lateral (
                    select label_edition from case_activity ca
                    where (ca.merchant_id, ca.store_id, ca.object_id) = (c.merchant_id, c.store_id, c.object_id)
                      and ca.kind = 'LABEL'
                    order by ca.revision limit 1
                ) l on true
                where c.merchant_id = ? and c.store_id = ? and c.object_id = ?
                """).params(merchantId, storeId, caseObjectId)
                .query((rs, n) -> new CaseSummaryRow(
                        rs.getObject("object_id", UUID.class),
                        rs.getString("ticket"),
                        null,
                        rs.getString("edition"),
                        null
                )).optional().orElseThrow(CorrectionDesk::denied);
        return loadCaseClosureView(merchantId, storeId, caseObjectId, summary.ticket(), summary.edition(), new HashMap<>());
    }

    private CaseClosureView loadCaseClosureView(UUID merchantId, UUID storeId, UUID caseObjectId,
                                                String ticket, String edition,
                                                Map<UUID, CorrectionStatus> statusCache) {
        // Matches CaseStore.ROWS ended predicate: END must be valid and not superseded by a later customer message.
        boolean commEnded = jdbc.sql("""
                select exists (
                    select 1 from case_activity a
                    where a.merchant_id = ? and a.store_id = ? and a.object_id = ?
                      and a.kind = 'END'
                      and a.observed_at <= a.created_at
                      and a.observed_at <= statement_timestamp()
                      and not exists (
                          select 1 from case_message m
                          where (m.merchant_id, m.store_id, m.object_id) = (a.merchant_id, a.store_id, a.object_id)
                            and m.received_at > a.observed_at
                            and m.received_at <= statement_timestamp()
                      )
                )
                """).params(merchantId, storeId, caseObjectId).query(Boolean.class).single();

        record RawReq(UUID id, String itemKey, ProofKind proofKind, boolean required,
                      UUID correctionId, RequirementStatus status, String excludedReason, Verification verification) {}

        var rawReqs = jdbc.sql("""
                select requirement_id, item_key, proof_kind, required, correction_id, status, excluded_reason,
                       verified_by, verified_at
                from case_requirement
                where merchant_id = ? and store_id = ? and object_id = ?
                order by created_at, item_key
                """).params(merchantId, storeId, caseObjectId)
                .query((rs, n) -> new RawReq(
                        rs.getObject("requirement_id", UUID.class),
                        rs.getString("item_key"),
                        ProofKind.valueOf(rs.getString("proof_kind")),
                        rs.getBoolean("required"),
                        rs.getObject("correction_id", UUID.class),
                        RequirementStatus.valueOf(rs.getString("status")),
                        rs.getString("excluded_reason"),
                        rs.getObject("verified_by") == null ? null : new Verification(
                                rs.getObject("verified_by", UUID.class), rs.getTimestamp("verified_at").toInstant())
                )).list();

        var evaluated = new ArrayList<RequirementState>(rawReqs.size());
        var verifications = new HashMap<UUID, Verification>();
        for (var r : rawReqs) {
            if (r.verification() != null) verifications.put(r.id(), r.verification());
            CorrectionStatus corrStatus = null;
            if (r.correctionId() != null) {
                corrStatus = statusCache.computeIfAbsent(r.correctionId(), cid -> {
                    var crow = loadCorrectionRow(merchantId, storeId, cid);
                    return linked(merchantId, storeId, crow).orElseGet(() ->
                            CorrectionRules.evaluateCorrection(crow.spec(), loadEvidence(merchantId, storeId, cid)));
                });
            }
            evaluated.add(CorrectionRules.evaluateRequirement(
                    r.id(), r.itemKey(), r.proofKind(), r.required(), r.correctionId(),
                    r.status(), r.excludedReason(), commEnded, corrStatus));
        }

        var eligibility = CorrectionRules.evaluateClosureEligibility(evaluated);
        var closures = loadClosures(merchantId, storeId, SubjectKind.CASE, caseObjectId);
        int reopenCount = (int) closures.stream().filter(c -> c.reopenedAt() != null).count();
        ClosureView activeClosure = closures.isEmpty() ? null : closures.getLast();
        boolean closed = activeClosure != null && activeClosure.reopenedAt() == null;
        return new CaseClosureView(caseObjectId, ticket, edition, commEnded, closed,
                closed ? activeClosure.result() : null, reopenCount, eligibility, List.copyOf(evaluated), closures,
                Map.copyOf(verifications));
    }
}
