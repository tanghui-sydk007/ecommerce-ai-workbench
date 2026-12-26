package io.github.aiops.workbench.cases;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Pure deterministic rules for shared correction verification, per-case closure eligibility,
 * single-reopen evaluation, candidate common-cause hints, and denominator-safe feedback rates.
 */
public final class CorrectionRules {
    public enum ProofKind { COMMUNICATION, DISPLAY_CURRENT, DISPLAY_CHANGE, SUBMISSION, MISSHIP }
    public enum RequirementStatus { OPEN, VERIFIED, EXCLUDED }
    public enum EvidenceKind { ACCEPTED, OBSERVATION }
    public enum Coverage { CLEAR, PARTIAL, UNREADABLE, FAILED }
    public enum DisplayState { UNVERIFIED, MATCH, MISMATCH, UNCLEAR, CONFLICT }
    public enum SubmissionState { UNKNOWN, ACCEPTED, CONFLICT }
    public enum ClosureResult { RESOLVED, EXCLUDED, UNRESOLVED_STOPPED }

    public record TargetSpec(String mapping, String slotKey, String goalKey, String expectedValue,
                             String targetRev, String operationRef, Instant changedAt, long targetRevision) {
        public TargetSpec(String mapping, String slotKey, String goalKey, String expectedValue,
                          String targetRev, String operationRef, Instant changedAt) {
            this(mapping, slotKey, goalKey, expectedValue, targetRev, operationRef, changedAt, 1L);
        }
    }

    public record EvidenceRecord(UUID id, EvidenceKind kind, String source, String eventKey, String sourceRev,
                                 boolean disputed, String observedValue, String observedRev, String operationRef,
                                 Coverage coverage, String evidenceRef, Instant observedAt, Instant receivedAt,
                                 Instant recordedAt, long targetRevision) {
        public EvidenceRecord(UUID id, EvidenceKind kind, String source, String eventKey, String sourceRev,
                              boolean disputed, String observedValue, String observedRev, String operationRef,
                              Coverage coverage, String evidenceRef, Instant observedAt, Instant receivedAt,
                              Instant recordedAt) {
            this(id, kind, source, eventKey, sourceRev, disputed, observedValue, observedRev, operationRef,
                    coverage, evidenceRef, observedAt, receivedAt, recordedAt, 1L);
        }
    }

    public record EvidenceEvaluation(UUID evidenceId, boolean historyOnly, String note) {}

    public record CorrectionStatus(DisplayState currentDisplay, DisplayState targetDisplay,
                                   SubmissionState submission, String latestValue, Instant asOf,
                                   boolean currentVerified, boolean changeVerified, boolean submissionVerified,
                                   List<EvidenceEvaluation> timeline) {}

    public record RequirementState(UUID requirementId, String itemKey, ProofKind proofKind, boolean required,
                                   UUID correctionId, RequirementStatus storedStatus, String excludedReason,
                                   boolean satisfied, String pendingGap) {}

    public record ClosureEligibility(boolean canResolve, boolean canExclude, boolean canStopUnresolved,
                                     List<String> missingItems) {}

    public record FeedbackRate(int observedOrders, Integer comparableOrders, BigDecimal ratePercent,
                               String denominatorStatus, String note) {}

    public record CommonCauseCandidate(String mapping, String edition, String suggestedGoalKey,
                                       List<UUID> caseIds, int distinctOrders, boolean candidateOnly, String note) {}

    public record CaseSignal(UUID caseId, String orderRef, String mapping, String edition, boolean pageMismatch) {}

    private CorrectionRules() {}

    public static String normalizeGoalKey(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("goalKey is required");
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
    }

    /**
     * Evaluate all recorded evidence for one shared correction strictly by observation time.
     * Late older observations are preserved as historyOnly and never regress a newer verified conclusion.
     */
    public static CorrectionStatus evaluateCorrection(TargetSpec target, List<EvidenceRecord> records) {
        Objects.requireNonNull(target, "target");
        var ordered = records.stream()
                .sorted(Comparator.comparing(EvidenceRecord::recordedAt).thenComparing(EvidenceRecord::id))
                .toList();

        EvidenceRecord latestReceipt = null;
        boolean receiptConflict = false;
        Set<String> receiptKeys = new LinkedHashSet<>();

        EvidenceRecord latestObs = null;
        boolean obsConflict = false;
        boolean unclear = false;
        Set<String> obsKeys = new LinkedHashSet<>();
        Set<String> obsRevs = new LinkedHashSet<>();
        Set<String> obsOps = new LinkedHashSet<>();

        var timeline = new ArrayList<EvidenceEvaluation>();
        for (var rec : ordered) {
            if (rec.targetRevision() < target.targetRevision()) {
                timeline.add(new EvidenceEvaluation(rec.id(), true,
                        "早于当前目标修订 v" + target.targetRevision() + "，仅补历史，须按新目标重新核验"));
                continue;
            }
            String key = rec.source() + "|" + rec.eventKey() + "|" + rec.sourceRev();
            boolean invalidatedActive = false;
            if (rec.disputed()) {
                if (receiptKeys.contains(key)) {
                    receiptConflict = true;
                    invalidatedActive = true;
                }
                if (obsKeys.contains(key)) {
                    obsConflict = true;
                    invalidatedActive = true;
                }
            }
            if (rec.kind() == EvidenceKind.ACCEPTED) {
                if (rec.observedAt().isBefore(target.changedAt())) {
                    timeline.add(new EvidenceEvaluation(rec.id(), !invalidatedActive,
                            invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "早于本次变更的受理回执，仅补历史"));
                    continue;
                }
                if (target.operationRef() != null && !target.operationRef().isBlank()
                        && !target.operationRef().equals(rec.operationRef())) {
                    timeline.add(new EvidenceEvaluation(rec.id(), !invalidatedActive,
                            invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "操作号与目标不匹配，不计入本次受理"));
                    continue;
                }
                int cmp = latestReceipt == null ? 1 : rec.observedAt().compareTo(latestReceipt.observedAt());
                if (cmp < 0) {
                    timeline.add(new EvidenceEvaluation(rec.id(), !invalidatedActive,
                            invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "较早回执，仅补历史"));
                    continue;
                }
                if (cmp > 0) {
                    receiptConflict = false;
                    receiptKeys.clear();
                }
                receiptKeys.add(key);
                receiptConflict |= rec.disputed();
                latestReceipt = rec;
                timeline.add(new EvidenceEvaluation(rec.id(), false,
                        receiptConflict ? "回执存在同源异文，待复核" : "渠道受理凭据已记录（不代替前台展示核验）"));
                continue;
            }

            // OBSERVATION
            if (!rec.observedAt().isAfter(target.changedAt())) {
                timeline.add(new EvidenceEvaluation(rec.id(), !invalidatedActive,
                        invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "观察时间未晚于本次变更，仅补历史"));
                continue;
            }
            if (rec.coverage() != Coverage.CLEAR || rec.observedValue() == null || rec.observedValue().isBlank()) {
                unclear = true;
                timeline.add(new EvidenceEvaluation(rec.id(), false,
                        invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "覆盖范围不清或缺失数值，需人工复核"));
                continue;
            }
            int cmp = latestObs == null ? 1 : rec.observedAt().compareTo(latestObs.observedAt());
            if (cmp < 0) {
                timeline.add(new EvidenceEvaluation(rec.id(), !invalidatedActive,
                        invalidatedActive ? "同源异文冲突，推翻当前核验结论，待复核" : "较早观察截图，仅补历史，不回退较新结论"));
                continue;
            }
            if (cmp > 0) {
                obsConflict = false;
                obsKeys.clear();
                obsRevs.clear();
                obsOps.clear();
            }
            obsKeys.add(key);
            if (rec.observedRev() != null && !rec.observedRev().isBlank()) obsRevs.add(rec.observedRev());
            if (rec.operationRef() != null && !rec.operationRef().isBlank()) obsOps.add(rec.operationRef());
            boolean sameTimeValueConflict = cmp == 0 && latestObs != null
                    && !Objects.equals(rec.observedValue().trim(), latestObs.observedValue().trim());
            boolean multiRevConflict = obsRevs.size() > 1 || obsOps.size() > 1;
            obsConflict |= rec.disputed() || sameTimeValueConflict || multiRevConflict;
            if (cmp > 0 || matchesTargetRevision(target, rec)) {
                latestObs = rec;
            }
            String note = obsConflict
                    ? "同刻观察冲突，待复核"
                    : target.expectedValue().trim().equals(rec.observedValue().trim())
                            ? (matchesTargetRevision(target, rec) ? "目标位置与修订均相符" : "当前页面相符，但尚未指认目标修订")
                            : "页面展示不符（实测 " + rec.observedValue().trim() + "，期望 " + target.expectedValue().trim() + "）";
            timeline.add(new EvidenceEvaluation(rec.id(), false, note));
        }

        SubmissionState subState = latestReceipt == null
                ? SubmissionState.UNKNOWN
                : (receiptConflict ? SubmissionState.CONFLICT : SubmissionState.ACCEPTED);

        DisplayState currentDisplay;
        if (obsConflict) {
            currentDisplay = DisplayState.CONFLICT;
        } else if (latestObs == null) {
            currentDisplay = unclear ? DisplayState.UNCLEAR : DisplayState.UNVERIFIED;
        } else {
            currentDisplay = target.expectedValue().trim().equals(latestObs.observedValue().trim())
                    ? DisplayState.MATCH : DisplayState.MISMATCH;
        }

        DisplayState targetDisplay = (latestObs == null || obsConflict || matchesTargetRevision(target, latestObs))
                ? currentDisplay : DisplayState.UNVERIFIED;

        return new CorrectionStatus(
                currentDisplay,
                targetDisplay,
                subState,
                (latestObs == null || obsConflict) ? null : latestObs.observedValue().trim(),
                latestObs == null ? null : latestObs.observedAt(),
                currentDisplay == DisplayState.MATCH,
                targetDisplay == DisplayState.MATCH,
                subState == SubmissionState.ACCEPTED,
                List.copyOf(timeline)
        );
    }

    private static boolean matchesTargetRevision(TargetSpec target, EvidenceRecord rec) {
        if (rec.observedRev() == null || !target.targetRev().equals(rec.observedRev())) return false;
        if (target.operationRef() != null && !target.operationRef().isBlank()
                && rec.operationRef() != null && !rec.operationRef().isBlank()) {
            return target.operationRef().equals(rec.operationRef());
        }
        return true;
    }

    /**
     * Evaluate a single requirement's live satisfaction status against communication state and shared correction state.
     */
    public static RequirementState evaluateRequirement(
            UUID requirementId, String itemKey, ProofKind proofKind, boolean required, UUID correctionId,
            RequirementStatus storedStatus, String excludedReason, boolean communicationEnded,
            CorrectionStatus correctionStatus) {
        if (storedStatus == RequirementStatus.EXCLUDED) {
            return new RequirementState(requirementId, itemKey, proofKind, required, correctionId,
                    storedStatus, excludedReason, true, null);
        }
        boolean satisfied = switch (proofKind) {
            case COMMUNICATION -> communicationEnded;
            case DISPLAY_CURRENT -> correctionStatus != null && correctionStatus.currentVerified();
            case DISPLAY_CHANGE -> correctionStatus != null && correctionStatus.changeVerified();
            case SUBMISSION -> correctionStatus != null && correctionStatus.submissionVerified();
            case MISSHIP -> storedStatus == RequirementStatus.VERIFIED;
        };
        String gap = satisfied ? null : switch (proofKind) {
            case COMMUNICATION -> "缺少客户沟通结束凭据";
            case DISPLAY_CURRENT -> "页面当前展示尚未核实相符";
            case DISPLAY_CHANGE -> "指定改版展示尚未核实相符";
            case SUBMISSION -> "缺少渠道提交受理凭据";
            case MISSHIP -> "错发实物核实尚未完成";
        };
        return new RequirementState(requirementId, itemKey, proofKind, required, correctionId,
                storedStatus, excludedReason, satisfied, gap);
    }

    /**
     * Determine whether a case can be closed as RESOLVED, EXCLUDED, or UNRESOLVED_STOPPED.
     * Models can never auto-close; this only computes eligibility for an authorized human actor.
     */
    public static ClosureEligibility evaluateClosureEligibility(List<RequirementState> requirements) {
        var mandatory = requirements.stream().filter(RequirementState::required).toList();
        if (mandatory.isEmpty()) {
            return new ClosureEligibility(false, false, false, List.of("尚未约定任何必需证明项"));
        }
        var missing = new ArrayList<String>();
        int verifiedCount = 0;
        int excludedCount = 0;
        for (var req : mandatory) {
            if (req.storedStatus() == RequirementStatus.EXCLUDED) {
                excludedCount++;
            } else if (req.satisfied()) {
                verifiedCount++;
            } else {
                missing.add(req.itemKey() + ": " + req.pendingGap());
            }
        }
        boolean allDecided = missing.isEmpty();
        boolean canExclude = allDecided && excludedCount == mandatory.size();
        boolean canResolve = allDecided && verifiedCount >= 1;
        boolean canStopUnresolved = !missing.isEmpty();
        return new ClosureEligibility(canResolve, canExclude, canStopUnresolved, List.copyOf(missing));
    }

    /**
     * Compute feedback rate strictly on distinct observed orders against a same-scope denominator.
     * Never uses message count as numerator and never invents a rate when denominator is missing or <= 0.
     */
    public static FeedbackRate feedbackRate(int distinctObservedOrders, Integer comparableOrders) {
        if (distinctObservedOrders < 0) throw new IllegalArgumentException("distinctObservedOrders must be >= 0");
        if (comparableOrders == null || comparableOrders <= 0) {
            return new FeedbackRate(
                    distinctObservedOrders,
                    comparableOrders,
                    null,
                    "UNKNOWN",
                    "缺少同口径订单分母，仅展示观察到的去重订单数"
            );
        }
        if (distinctObservedOrders > comparableOrders) {
            throw new IllegalArgumentException("distinctObservedOrders cannot exceed comparableOrders");
        }
        BigDecimal rate = BigDecimal.valueOf(distinctObservedOrders)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(comparableOrders), 2, RoundingMode.HALF_UP);
        return new FeedbackRate(
                distinctObservedOrders,
                comparableOrders,
                rate,
                "KNOWN",
                "按同口径去重订单计算（不以消息条数代替订单数，且改图通过不能直接归因退货率变化）"
        );
    }

    /**
     * Propose candidate common-cause groups across authorized cases. Output is strictly advisory
     * (candidateOnly=true) and never mutates state or triggers closure.
     */
    public static List<CommonCauseCandidate> suggestCommonCauses(List<CaseSignal> signals) {
        var groups = new java.util.LinkedHashMap<String, List<CaseSignal>>();
        for (var s : signals) {
            if (!s.pageMismatch() || s.mapping() == null || s.mapping().isBlank()
                    || s.edition() == null || s.edition().isBlank()) {
                continue;
            }
            String key = s.mapping() + "|" + s.edition();
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(s);
        }
        var out = new ArrayList<CommonCauseCandidate>();
        for (var entry : groups.entrySet()) {
            var members = entry.getValue();
            var distinctCaseIds = members.stream().map(CaseSignal::caseId).distinct().toList();
            if (distinctCaseIds.size() < 2) continue;
            var first = members.getFirst();
            long distinctOrders = members.stream()
                    .map(CaseSignal::orderRef)
                    .filter(o -> o != null && !o.isBlank())
                    .distinct()
                    .count();
            out.add(new CommonCauseCandidate(
                    first.mapping(),
                    first.edition(),
                    normalizeGoalKey(first.mapping() + "-" + first.edition() + "-image-thickness"),
                    distinctCaseIds,
                    (int) distinctOrders,
                    true,
                    "候选共因线索（仅辅助归类，须主责人核实拆合，不得自动派单或结案）"
            ));
        }
        return List.copyOf(out);
    }
}
