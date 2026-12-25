package io.github.aiops.workbench.cases;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import io.github.aiops.workbench.cases.CorrectionRules.*;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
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
        }
    }

    public record ClosureView(UUID closureId, int cycle, ClosureResult result, UUID actorId, String reason,
                              String residualRisk, String reviewCondition, Instant closedAt,
                              UUID reopenedBy, Instant reopenedAt, String reopenReason) {}

    public record CorrectionView(UUID id, String mapping, String slotKey, String goalKey, String expectedValue,
                                 String targetRev, String operationRef, Instant changedAt,
                                 UUID ownerId, UUID verifierId, Instant dueAt, long revision,
                                 boolean closed, Instant closedAt, int reopenCount, int linkedCaseCount,
                                 CorrectionStatus status, List<EvidenceRecord> evidence,
                                 List<ClosureView> closures, boolean reused) {}

    public record CaseClosureView(UUID caseId, String ticket, String edition, boolean communicationEnded,
                                  boolean closed, ClosureResult activeClosureResult, int reopenCount,
                                  ClosureEligibility eligibility, List<RequirementState> requirements,
                                  List<ClosureView> closures) {}

    public record Board(List<CorrectionView> corrections, List<CaseClosureView> cases,
                        List<CommonCauseCandidate> candidates, FeedbackRate feedbackRate) {}

    private final JdbcClient jdbc;
    private final AccessControl access;
    private final Clock clock;

    CorrectionDesk(JdbcClient jdbc, AccessControl access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Unavailable");
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String hexSha256(String text) {
        byte[] bytes = sha256(text);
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

    private void lockKey(String key) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(key).query((rs, n) -> true).single();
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

    /**
     * Dispatch or reuse the single active shared correction for (mapping, slotKey, normalizedGoalKey).
     * Concurrent calls for the same target converge onto one active correction item.
     */
    public CorrectionView dispatch(UUID storeId, DispatchRequest req) {
        Identity user = requireStoreAccess(storeId, Action.EDIT);
        String goalKey = CorrectionRules.normalizeGoalKey(req.goalKey());
        String payload = String.join("|", req.mapping().trim(), req.slotKey().trim(), goalKey,
                req.expectedValue().trim(), req.targetRev().trim(),
                Objects.toString(req.operationRef(), ""), req.changedAt().toString());
        byte[] digest = sha256(payload);

        lockKey("correction/" + user.merchantId() + "/" + storeId + "/" + req.mapping().trim()
                + "/" + req.slotKey().trim() + "/" + goalKey);

        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "DISPATCH", req.requestId(), digest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, replayed, true);
        }

        var existingId = jdbc.sql("""
                select correction_id from case_correction
                where merchant_id = ? and store_id = ? and mapping = ? and slot_key = ? and goal_key = ?
                  and closed_at is null
                """).params(user.merchantId(), storeId, req.mapping().trim(), req.slotKey().trim(), goalKey)
                .query(UUID.class).optional();

        UUID correctionId;
        boolean reused;
        if (existingId.isPresent()) {
            correctionId = existingId.get();
            reused = true;
        } else {
            correctionId = UUID.randomUUID();
            reused = false;
            UUID owner = req.ownerId() == null ? user.subjectId() : req.ownerId();
            UUID verifier = req.verifierId() == null ? user.subjectId() : req.verifierId();
            jdbc.sql("""
                    insert into case_correction (
                        merchant_id, store_id, correction_id, mapping, slot_key, goal_key,
                        expected_value, target_rev, operation_ref, changed_at,
                        owner_id, verifier_id, due_at, revision, created_by
                    ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """).params(user.merchantId(), storeId, correctionId,
                    req.mapping().trim(), req.slotKey().trim(), goalKey,
                    req.expectedValue().trim(), req.targetRev().trim(),
                    blank(req.operationRef()) ? null : req.operationRef().trim(),
                    utc(req.changedAt()), owner, verifier, utc(req.dueAt()), user.subjectId()).update();

            jdbc.sql("""
                    insert into case_correction_event (
                        merchant_id, store_id, correction_id, revision, actor_id, request_id,
                        reason, goal_key, expected_value, target_rev, operation_ref, changed_at
                    ) values (?, ?, ?, 1, ?, ?, '初始派发纠正目标', ?, ?, ?, ?, ?)
                    """).params(user.merchantId(), storeId, correctionId, user.subjectId(), req.requestId(),
                    goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                    blank(req.operationRef()) ? null : req.operationRef().trim(), utc(req.changedAt())).update();
        }
        recordRequest(user.merchantId(), storeId, user.subjectId(), "DISPATCH", req.requestId(), digest, correctionId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, reused);
    }

    /**
     * Update an open correction's target with a mandatory reason, incrementing revision and forcing re-verification.
     */
    public CorrectionView updateTarget(UUID storeId, UUID correctionId, TargetUpdateRequest req) {
        Identity user = requireStoreAccess(storeId, Action.EDIT);
        String goalKey = CorrectionRules.normalizeGoalKey(req.goalKey());
        byte[] digest = sha256(String.join("|", correctionId.toString(), Long.toString(req.expectedRevision()),
                goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                Objects.toString(req.operationRef(), ""), req.changedAt().toString(), req.reason().trim()));

        lockKey("correction-id/" + user.merchantId() + "/" + storeId + "/" + correctionId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "UPDATE_TARGET", req.requestId(), digest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, replayed, false);
        }

        var row = loadCorrectionRow(user.merchantId(), storeId, correctionId);
        if (row.closedAt() != null) {
            throw new Conflict("Cannot mutate target of a closed correction");
        }
        if (row.revision() != req.expectedRevision()) {
            throw new Conflict("Stale correction revision");
        }
        long nextRev = row.revision() + 1;
        jdbc.sql("""
                update case_correction
                set goal_key = ?, expected_value = ?, target_rev = ?, operation_ref = ?, changed_at = ?, revision = ?
                where merchant_id = ? and store_id = ? and correction_id = ?
                """).params(goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                blank(req.operationRef()) ? null : req.operationRef().trim(),
                utc(req.changedAt()), nextRev, user.merchantId(), storeId, correctionId).update();

        jdbc.sql("""
                insert into case_correction_event (
                    merchant_id, store_id, correction_id, revision, actor_id, request_id,
                    reason, goal_key, expected_value, target_rev, operation_ref, changed_at
                ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(user.merchantId(), storeId, correctionId, nextRev, user.subjectId(), req.requestId(),
                req.reason().trim(), goalKey, req.expectedValue().trim(), req.targetRev().trim(),
                blank(req.operationRef()) ? null : req.operationRef().trim(), utc(req.changedAt())).update();

        recordRequest(user.merchantId(), storeId, user.subjectId(), "UPDATE_TARGET", req.requestId(), digest, correctionId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
    }

    /**
     * Attach a per-case proof requirement (optionally linked to a shared correction).
     */
    public CaseClosureView addRequirement(UUID storeId, UUID caseObjectId, RequirementRequest req) {
        ObjectKey caseKey = access.require(storeId, Workspace.CASE, caseObjectId, Field.SUMMARY, Action.EDIT);
        Identity user = access.require(caseKey, Field.SUMMARY, Action.READ);
        byte[] digest = sha256(String.join("|", caseObjectId.toString(), req.itemKey().trim(), req.proofKind().name(),
                Boolean.toString(req.required()), Objects.toString(req.correctionId(), "")));

        lockKey("case-closure/" + user.merchantId() + "/" + storeId + "/" + caseObjectId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "ADD_REQ", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }

        if (req.correctionId() != null) {
            // Confirm correction belongs to same merchant + store and is visible.
            loadCorrectionRow(user.merchantId(), storeId, req.correctionId());
        }
        int nextRev = jdbc.sql("""
                select coalesce(max(rev_no), 0) + 1 from case_requirement
                where merchant_id = ? and store_id = ? and object_id = ? and item_key = ?
                """).params(user.merchantId(), storeId, caseObjectId, req.itemKey().trim())
                .query(Integer.class).single();

        UUID requirementId = UUID.randomUUID();
        UUID owner = req.ownerId() == null ? user.subjectId() : req.ownerId();
        UUID verifier = req.verifierId() == null ? user.subjectId() : req.verifierId();
        jdbc.sql("""
                insert into case_requirement (
                    merchant_id, store_id, object_id, requirement_id, item_key, rev_no,
                    proof_kind, required, correction_id, owner_id, verifier_id, due_at,
                    status, actor_id, request_id
                ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)
                """).params(user.merchantId(), storeId, caseObjectId, requirementId, req.itemKey().trim(), nextRev,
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
        ObjectKey caseKey = access.require(storeId, Workspace.CASE, caseObjectId, Field.SUMMARY, Action.EDIT);
        Identity user = access.require(caseKey, Field.SUMMARY, Action.READ);
        byte[] digest = sha256(String.join("|", caseObjectId.toString(), requirementId.toString(), req.reason().trim()));

        lockKey("case-closure/" + user.merchantId() + "/" + storeId + "/" + caseObjectId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "EXCLUDE_REQ", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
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
        ObjectKey caseKey = access.require(storeId, Workspace.CASE, caseObjectId, Field.SUMMARY, Action.EDIT);
        Identity user = access.require(caseKey, Field.SUMMARY, Action.READ);
        byte[] digest = sha256(String.join("|", caseObjectId.toString(), requirementId.toString(), req.note().trim()));

        lockKey("case-closure/" + user.merchantId() + "/" + storeId + "/" + caseObjectId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "VERIFY_MISSHIP", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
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
        Identity user = requireStoreAccess(storeId, Action.EDIT);
        Instant now = clock.instant();
        if (input.observedAt().isAfter(now)) {
            throw new IllegalArgumentException("observedAt cannot be in the future");
        }
        String contentKey = String.join("|", input.kind().name(), Objects.toString(input.observedValue(), "").trim(),
                Objects.toString(input.observedRev(), "").trim(), Objects.toString(input.operationRef(), "").trim(),
                input.coverage().name(), input.evidenceRef().trim(), input.observedAt().toString());
        String evidenceDigest = hexSha256(contentKey);
        byte[] reqDigest = sha256(correctionId + "|" + input.source().trim() + "|" + input.eventKey().trim()
                + "|" + input.sourceRev().trim() + "|" + evidenceDigest);

        lockKey("correction-id/" + user.merchantId() + "/" + storeId + "/" + correctionId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "RECORD_EVIDENCE", input.requestId(), reqDigest);
        if (replayed != null) {
            return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
        }

        var row = loadCorrectionRow(user.merchantId(), storeId, correctionId);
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
                        merchant_id, store_id, correction_id, evidence_id, kind, source, event_key, source_rev,
                        digest, disputed, observed_value, observed_rev, operation_ref, coverage, evidence_ref,
                        observed_at, received_at, actor_id, request_id
                    ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(user.merchantId(), storeId, correctionId, evidenceId,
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
            reopenAffectedClosuresOnce(user.merchantId(), storeId, correctionId, evidenceId, user.subjectId(), row, status);
        }

        recordRequest(user.merchantId(), storeId, user.subjectId(), "RECORD_EVIDENCE", input.requestId(), reqDigest, evidenceId);
        return loadCorrectionView(user.merchantId(), storeId, correctionId, false);
    }

    private void reopenAffectedClosuresOnce(UUID merchantId, UUID storeId, UUID correctionId, UUID evidenceId,
                                            UUID actorId, CorrectionRow row, CorrectionStatus status) {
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
                int inserted = jdbc.sql("""
                        insert into case_reopening (merchant_id, store_id, closure_id, correction_id, evidence_id, reopened_by, reason)
                        values (?, ?, ?, ?, ?, ?, '新可信反证推翻已核展示结论，重开本次纠正轮次')
                        on conflict (merchant_id, store_id, closure_id) do nothing
                        """).params(merchantId, storeId, activeCorrClosure.get(), correctionId, evidenceId, actorId).update();
                if (inserted > 0) {
                    jdbc.sql("""
                            update case_correction set closed_at = null, revision = revision + 1
                            where merchant_id = ? and store_id = ? and correction_id = ?
                            """).params(merchantId, storeId, correctionId).update();
                }
            }
        }

        // 2. Selectively reopen ONLY closed cases whose closure_basis relied on a now-invalidated VERIFIED requirement.
        // Excluded requirements (e.g. a 2nd order split as MISSHIP) are untouched.
        var dependentClosures = jdbc.sql("""
                select distinct c.closure_id, b.proof_kind
                from case_closure c
                join case_closure_basis b
                  on (b.merchant_id, b.store_id, b.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
                left join case_reopening r
                  on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
                where c.merchant_id = ? and c.store_id = ? and c.subject_kind = 'CASE'
                  and c.result = 'RESOLVED' and r.closure_id is null
                  and b.correction_id = ? and b.requirement_status = 'VERIFIED'
                """).params(merchantId, storeId, correctionId)
                .query((rs, n) -> Map.entry(rs.getObject("closure_id", UUID.class),
                        ProofKind.valueOf(rs.getString("proof_kind")))).list();

        for (var dep : dependentClosures) {
            boolean stillSatisfied = switch (dep.getValue()) {
                case DISPLAY_CURRENT -> status.currentVerified();
                case DISPLAY_CHANGE -> status.changeVerified();
                case SUBMISSION -> status.submissionVerified();
                default -> true;
            };
            if (!stillSatisfied) {
                jdbc.sql("""
                        insert into case_reopening (merchant_id, store_id, closure_id, correction_id, evidence_id, reopened_by, reason)
                        values (?, ?, ?, ?, ?, ?, '共享纠正出现可信回退证据，重开依赖该纠正的结案轮次')
                        on conflict (merchant_id, store_id, closure_id) do nothing
                        """).params(merchantId, storeId, dep.getKey(), correctionId, evidenceId, actorId).update();
            }
        }
    }

    /**
     * Explicitly close a shared correction (human action only; never auto-closed by model or evidence arrival).
     */
    public CorrectionView closeCorrection(UUID storeId, UUID correctionId, CloseRequest req) {
        Identity user = requireStoreAccess(storeId, Action.EDIT);
        byte[] digest = sha256(String.join("|", correctionId.toString(), req.result().name(), req.reason().trim(),
                Objects.toString(req.residualRisk(), "").trim(), Objects.toString(req.reviewCondition(), "").trim()));

        lockKey("correction-id/" + user.merchantId() + "/" + storeId + "/" + correctionId);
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
     * Snapshots every mandatory requirement in case_closure_basis for selective reopening.
     */
    public CaseClosureView closeCase(UUID storeId, UUID caseObjectId, CloseRequest req) {
        ObjectKey caseKey = access.require(storeId, Workspace.CASE, caseObjectId, Field.SUMMARY, Action.EDIT);
        Identity user = access.require(caseKey, Field.ORIGINAL, Action.READ);
        byte[] digest = sha256(String.join("|", caseObjectId.toString(), req.result().name(), req.reason().trim(),
                Objects.toString(req.residualRisk(), "").trim(), Objects.toString(req.reviewCondition(), "").trim()));

        lockKey("case-closure/" + user.merchantId() + "/" + storeId + "/" + caseObjectId);
        UUID replayed = findReplay(user.merchantId(), storeId, user.subjectId(), "CLOSE_CASE", req.requestId(), digest);
        if (replayed != null) {
            return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        }

        var current = loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
        if (current.closed()) {
            throw new Conflict("Case is already closed");
        }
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
                utc(clock.instant())).update();

        for (var r : current.requirements()) {
            if (!r.required()) continue;
            String snapStatus = r.storedStatus() == RequirementStatus.EXCLUDED
                    ? "EXCLUDED"
                    : (r.satisfied() ? "VERIFIED" : "OPEN");
            jdbc.sql("""
                    insert into case_closure_basis (
                        merchant_id, store_id, closure_id, object_id, requirement_id,
                        correction_id, proof_kind, requirement_status
                    ) values (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(user.merchantId(), storeId, closureId, caseObjectId, r.requirementId(),
                    r.correctionId(), r.proofKind().name(), snapStatus).update();
        }

        recordRequest(user.merchantId(), storeId, user.subjectId(), "CLOSE_CASE", req.requestId(), digest, closureId);
        return loadCaseClosureView(user.merchantId(), storeId, caseObjectId);
    }

    /**
     * Read full shared-corrections board, per-case closure states, candidate common causes, and denominator-safe feedback rate.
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

        var caseRows = jdbc.sql("""
                select c.object_id, coalesce(r.ticket, c.ticket_key) as ticket, c.order_key, c.edition
                from case_contact c
                left join case_order_ref r
                  on (r.merchant_id, r.store_id, r.object_id) = (c.merchant_id, c.store_id, c.object_id)
                where c.merchant_id = ? and c.store_id = ?
                order by c.object_id
                """).params(user.merchantId(), storeId)
                .query((rs, n) -> new CaseSummaryRow(
                        rs.getObject("object_id", UUID.class),
                        rs.getString("ticket"),
                        rs.getString("order_key"),
                        rs.getString("edition")
                )).list();

        var cases = new ArrayList<CaseClosureView>(caseRows.size());
        var signals = new ArrayList<CaseSignal>();
        var distinctOrders = new java.util.LinkedHashSet<String>();
        for (var row : caseRows) {
            var view = loadCaseClosureView(user.merchantId(), storeId, row.objectId(), row.ticket(), row.edition(), statusByCorr);
            cases.add(view);
            if (row.orderKey() != null && !row.orderKey().isBlank()) {
                distinctOrders.add(row.orderKey());
            }
            if (row.edition() != null && !row.edition().isBlank()) {
                signals.add(new CaseSignal(row.objectId(), row.orderKey(), "L-JP", row.edition(), true));
            }
        }
        return new Board(
                List.copyOf(corrections),
                List.copyOf(cases),
                CorrectionRules.suggestCommonCauses(signals),
                CorrectionRules.feedbackRate(distinctOrders.size(), comparableOrders)
        );
    }

    private record CaseSummaryRow(UUID objectId, String ticket, String orderKey, String edition) {}

    private record CorrectionRow(UUID id, String mapping, String slotKey, String goalKey, String expectedValue,
                                 String targetRev, String operationRef, Instant changedAt,
                                 UUID ownerId, UUID verifierId, Instant dueAt, long revision, Instant closedAt) {
        TargetSpec spec() {
            return new TargetSpec(mapping, slotKey, goalKey, expectedValue, targetRev, operationRef, changedAt);
        }
    }

    private CorrectionRow loadCorrectionRow(UUID merchantId, UUID storeId, UUID correctionId) {
        return jdbc.sql("""
                select correction_id, mapping, slot_key, goal_key, expected_value, target_rev, operation_ref,
                       changed_at, owner_id, verifier_id, due_at, revision, closed_at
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
                        instant(rs.getObject("closed_at", OffsetDateTime.class))
                )).optional().orElseThrow(CorrectionDesk::denied);
    }

    private List<EvidenceRecord> loadEvidence(UUID merchantId, UUID storeId, UUID correctionId) {
        return jdbc.sql("""
                select evidence_id, kind, source, event_key, source_rev, disputed, observed_value, observed_rev,
                       operation_ref, coverage, evidence_ref, observed_at, received_at, recorded_at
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
                        instant(rs.getObject("recorded_at", OffsetDateTime.class))
                )).list();
    }

    private List<ClosureView> loadClosures(UUID merchantId, UUID storeId, String subjectKind, UUID subjectId) {
        String col = "CASE".equals(subjectKind) ? "case_object_id" : "correction_id";
        return jdbc.sql("""
                select c.closure_id, c.cycle, c.result, c.actor_id, c.reason, c.residual_risk, c.review_condition,
                       c.closed_at, r.reopened_by, r.reopened_at, r.reason as reopen_reason
                from case_closure c
                left join case_reopening r
                  on (r.merchant_id, r.store_id, r.closure_id) = (c.merchant_id, c.store_id, c.closure_id)
                where c.merchant_id = ? and c.store_id = ? and c.subject_kind = ? and c.""" + col + """
                 = ?
                order by c.cycle
                """).params(merchantId, storeId, subjectKind, subjectId)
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
                        rs.getString("reopen_reason")
                )).list();
    }

    private CorrectionView loadCorrectionView(UUID merchantId, UUID storeId, UUID correctionId, boolean reused) {
        var row = loadCorrectionRow(merchantId, storeId, correctionId);
        var evidence = loadEvidence(merchantId, storeId, correctionId);
        var status = CorrectionRules.evaluateCorrection(row.spec(), evidence);
        var closures = loadClosures(merchantId, storeId, "CORRECTION", correctionId);
        int reopenCount = (int) closures.stream().filter(c -> c.reopenedAt() != null).count();
        int linkedCases = jdbc.sql("""
                select count(distinct object_id) from case_requirement
                where merchant_id = ? and store_id = ? and correction_id = ? and status <> 'EXCLUDED'
                """).params(merchantId, storeId, correctionId).query(Integer.class).single();
        return new CorrectionView(row.id(), row.mapping(), row.slotKey(), row.goalKey(), row.expectedValue(),
                row.targetRev(), row.operationRef(), row.changedAt(), row.ownerId(), row.verifierId(),
                row.dueAt(), row.revision(), row.closedAt() != null, row.closedAt(), reopenCount, linkedCases,
                status, evidence, closures, reused);
    }

    private CaseClosureView loadCaseClosureView(UUID merchantId, UUID storeId, UUID caseObjectId) {
        var summary = jdbc.sql("""
                select c.object_id, coalesce(r.ticket, c.ticket_key) as ticket, c.edition
                from case_contact c
                left join case_order_ref r
                  on (r.merchant_id, r.store_id, r.object_id) = (c.merchant_id, c.store_id, c.object_id)
                where c.merchant_id = ? and c.store_id = ? and c.object_id = ?
                """).params(merchantId, storeId, caseObjectId)
                .query((rs, n) -> new CaseSummaryRow(
                        rs.getObject("object_id", UUID.class),
                        rs.getString("ticket"),
                        null,
                        rs.getString("edition")
                )).optional().orElseThrow(CorrectionDesk::denied);
        return loadCaseClosureView(merchantId, storeId, caseObjectId, summary.ticket(), summary.edition(), new HashMap<>());
    }

    private CaseClosureView loadCaseClosureView(UUID merchantId, UUID storeId, UUID caseObjectId,
                                                String ticket, String edition,
                                                Map<UUID, CorrectionStatus> statusCache) {
        boolean commEnded = jdbc.sql("""
                select exists (
                    select 1 from case_activity
                    where merchant_id = ? and store_id = ? and object_id = ? and kind = 'END'
                )
                """).params(merchantId, storeId, caseObjectId).query(Boolean.class).single();

        record RawReq(UUID id, String itemKey, int revNo, ProofKind proofKind, boolean required,
                      UUID correctionId, RequirementStatus status, String excludedReason) {}

        var rawReqs = jdbc.sql("""
                select requirement_id, item_key, rev_no, proof_kind, required, correction_id, status, excluded_reason
                from case_requirement
                where merchant_id = ? and store_id = ? and object_id = ?
                order by item_key, rev_no desc
                """).params(merchantId, storeId, caseObjectId)
                .query((rs, n) -> new RawReq(
                        rs.getObject("requirement_id", UUID.class),
                        rs.getString("item_key"),
                        rs.getInt("rev_no"),
                        ProofKind.valueOf(rs.getString("proof_kind")),
                        rs.getBoolean("required"),
                        rs.getObject("correction_id", UUID.class),
                        RequirementStatus.valueOf(rs.getString("status")),
                        rs.getString("excluded_reason")
                )).list();

        // Keep the latest revision per item_key.
        var latestByKey = new LinkedHashMap<String, RawReq>();
        for (var r : rawReqs) {
            latestByKey.putIfAbsent(r.itemKey(), r);
        }

        var evaluated = new ArrayList<RequirementState>(latestByKey.size());
        for (var r : latestByKey.values()) {
            CorrectionStatus corrStatus = null;
            if (r.correctionId() != null) {
                corrStatus = statusCache.computeIfAbsent(r.correctionId(), cid -> {
                    var crow = loadCorrectionRow(merchantId, storeId, cid);
                    return CorrectionRules.evaluateCorrection(crow.spec(), loadEvidence(merchantId, storeId, cid));
                });
            }
            evaluated.add(CorrectionRules.evaluateRequirement(
                    r.id(), r.itemKey(), r.proofKind(), r.required(), r.correctionId(),
                    r.status(), r.excludedReason(), commEnded, corrStatus));
        }

        var eligibility = CorrectionRules.evaluateClosureEligibility(evaluated);
        var closures = loadClosures(merchantId, storeId, "CASE", caseObjectId);
        int reopenCount = (int) closures.stream().filter(c -> c.reopenedAt() != null).count();
        ClosureView activeClosure = closures.isEmpty() ? null : closures.getLast();
        boolean closed = activeClosure != null && activeClosure.reopenedAt() == null;
        return new CaseClosureView(caseObjectId, ticket, edition, commEnded, closed,
                closed ? activeClosure.result() : null, reopenCount, eligibility, List.copyOf(evaluated), closures);
    }
}
