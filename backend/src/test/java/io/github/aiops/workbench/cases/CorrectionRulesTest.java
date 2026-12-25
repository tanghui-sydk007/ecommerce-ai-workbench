package io.github.aiops.workbench.cases;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.cases.CorrectionRules.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CorrectionRulesTest {
    private static final Instant T09 = Instant.parse("2026-12-12T00:00:00Z"); // 09:00 +09:00
    private static final Instant T10 = Instant.parse("2026-12-12T01:00:00Z"); // 10:00 +09:00
    private static final Instant T11 = Instant.parse("2026-12-12T02:00:00Z"); // 11:00 +09:00
    private static final Instant T11_05 = Instant.parse("2026-12-12T02:05:00Z");
    private static final Instant T12 = Instant.parse("2026-12-12T03:00:00Z"); // 12:00 +09:00

    private static TargetSpec jpImage2() {
        return new TargetSpec("L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10);
    }

    @Test
    void prd54TimelineLateOldScreenshotDoesNotRegressAndRegressionInvalidates() {
        var target = jpImage2();
        var receipt = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.ACCEPTED, "channel", "acc-1", "1",
                false, null, "V2", "change-1", Coverage.CLEAR, "ref/acc-1", T10, T10.plusSeconds(30), T10.plusSeconds(30));
        var good11 = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-11", "1",
                false, "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-11", T11, T11.plusSeconds(10), T11.plusSeconds(10));
        var late09 = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-09", "1",
                false, "45 mm", "V1", null, Coverage.CLEAR, "ref/obs-09", T09, T11_05, T11_05);

        // Receipt alone proves submission only, not display.
        var afterReceipt = CorrectionRules.evaluateCorrection(target, List.of(receipt));
        assertTrue(afterReceipt.submissionVerified());
        assertFalse(afterReceipt.currentVerified());
        assertFalse(afterReceipt.changeVerified());
        assertEquals(DisplayState.UNVERIFIED, afterReceipt.targetDisplay());

        // 11:00 clear observation matches target revision.
        var after11 = CorrectionRules.evaluateCorrection(target, List.of(receipt, good11));
        assertTrue(after11.submissionVerified());
        assertTrue(after11.currentVerified());
        assertTrue(after11.changeVerified());
        assertEquals("35 mm", after11.latestValue());

        // 11:05 arrives late 09:00 screenshot showing 45 mm -> history only, does not regress 11:00 MATCH.
        var afterLate = CorrectionRules.evaluateCorrection(target, List.of(receipt, good11, late09));
        assertTrue(afterLate.currentVerified());
        assertTrue(afterLate.changeVerified());
        assertEquals("35 mm", afterLate.latestValue());
        assertTrue(afterLate.timeline().getLast().historyOnly());

        // 12:00 credible regression observation showing 45 mm -> invalidates MATCH.
        var regress12 = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-12", "1",
                false, "45 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-12", T12, T12.plusSeconds(5), T12.plusSeconds(5));
        var afterRegress = CorrectionRules.evaluateCorrection(target, List.of(receipt, good11, late09, regress12));
        assertFalse(afterRegress.currentVerified());
        assertFalse(afterRegress.changeVerified());
        assertEquals(DisplayState.MISMATCH, afterRegress.targetDisplay());
        assertEquals("45 mm", afterRegress.latestValue());
    }

    @Test
    void sameTimestampContradictionBecomesConflict() {
        var target = jpImage2();
        var obsA = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-a", "1",
                false, "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/a", T12, T12.plusSeconds(1), T12.plusSeconds(1));
        var obsB = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-b", "1",
                false, "45 mm", "V2", "change-1", Coverage.CLEAR, "ref/b", T12, T12.plusSeconds(2), T12.plusSeconds(2));

        var status = CorrectionRules.evaluateCorrection(target, List.of(obsA, obsB));
        assertEquals(DisplayState.CONFLICT, status.currentDisplay());
        assertEquals(DisplayState.CONFLICT, status.targetDisplay());
        assertFalse(status.currentVerified());
        assertNull(status.latestValue());
    }

    @Test
    void separateCasesWithDifferentProofRequirementsEvaluateClosureIndependently() {
        var target = jpImage2();
        var obs11 = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-11", "1",
                false, "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-11", T11, T11.plusSeconds(10), T11.plusSeconds(10));
        var corrStatus = CorrectionRules.evaluateCorrection(target, List.of(obs11));
        UUID corrId = UUID.randomUUID();

        // Case A: requires COMMUNICATION + DISPLAY_CURRENT -> both satisfied -> eligible to resolve.
        var caseAReqs = List.of(
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null,
                        RequirementStatus.OPEN, null, true, null),
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "page", ProofKind.DISPLAY_CURRENT, true, corrId,
                        RequirementStatus.OPEN, null, true, corrStatus)
        );
        var eligA = CorrectionRules.evaluateClosureEligibility(caseAReqs);
        assertTrue(eligA.canResolve());
        assertFalse(eligA.canExclude());
        assertTrue(eligA.missingItems().isEmpty());

        // Case B: additionally requires SUBMISSION -> still missing receipt -> cannot resolve.
        var caseBReqs = List.of(
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null,
                        RequirementStatus.OPEN, null, true, null),
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "page", ProofKind.DISPLAY_CURRENT, true, corrId,
                        RequirementStatus.OPEN, null, true, corrStatus),
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "sub", ProofKind.SUBMISSION, true, corrId,
                        RequirementStatus.OPEN, null, true, corrStatus)
        );
        var eligB = CorrectionRules.evaluateClosureEligibility(caseBReqs);
        assertFalse(eligB.canResolve());
        assertTrue(eligB.canStopUnresolved());
        assertEquals(1, eligB.missingItems().size());
        assertTrue(eligB.missingItems().getFirst().contains("sub"));

        // All excluded case -> canExclude=true, canResolve=false.
        var exclReqs = List.of(
                CorrectionRules.evaluateRequirement(UUID.randomUUID(), "page", ProofKind.DISPLAY_CHANGE, true, corrId,
                        RequirementStatus.EXCLUDED, "第2单证实为错发，不属错图原因", false, corrStatus)
        );
        var eligExcl = CorrectionRules.evaluateClosureEligibility(exclReqs);
        assertFalse(eligExcl.canResolve());
        assertTrue(eligExcl.canExclude());
    }

    @Test
    void feedbackRateRequiresSameScopeDenominatorAndNeverInventsRate() {
        var known = CorrectionRules.feedbackRate(2, 100);
        assertEquals(2, known.observedOrders());
        assertEquals(100, known.comparableOrders());
        assertEquals(new BigDecimal("2.00"), known.ratePercent());
        assertEquals("KNOWN", known.denominatorStatus());

        var unknown = CorrectionRules.feedbackRate(2, null);
        assertEquals(2, unknown.observedOrders());
        assertNull(unknown.ratePercent());
        assertEquals("UNKNOWN", unknown.denominatorStatus());

        var zeroDenom = CorrectionRules.feedbackRate(2, 0);
        assertNull(zeroDenom.ratePercent());
        assertEquals("UNKNOWN", zeroDenom.denominatorStatus());
    }

    @Test
    void candidateCommonCauseIsStrictlyAdvisoryAndGroupsTwoOrMoreMatchingCases() {
        UUID c1 = UUID.randomUUID();
        UUID c2 = UUID.randomUUID();
        UUID c3 = UUID.randomUUID();
        var candidates = CorrectionRules.suggestCommonCauses(List.of(
                new CaseSignal(c1, "J1", "L-JP", "B", true),
                new CaseSignal(c2, "J2", "L-JP", "B", true),
                new CaseSignal(c3, "US1", "L-US", "A", true)
        ));
        assertEquals(1, candidates.size());
        assertTrue(candidates.getFirst().candidateOnly());
        assertEquals(2, candidates.getFirst().distinctOrders());
        assertEquals(List.of(c1, c2), candidates.getFirst().caseIds());

        // Duplicate signal for the same caseId must not produce a candidate group.
        var dupOnly = CorrectionRules.suggestCommonCauses(List.of(
                new CaseSignal(c1, "J1", "L-JP", "B", true),
                new CaseSignal(c1, "J1", "L-JP", "B", true)
        ));
        assertTrue(dupOnly.isEmpty());
    }

    @Test
    void targetRevisionUpdateInvalidatesPreUpdateEvidenceAndDisputedConflictEmitsNonHistoryTimelineNote() {
        var v2Target = new TargetSpec("L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, 2L);
        var oldObs = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-11", "1",
                false, "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-11", T11, T11.plusSeconds(5), T11.plusSeconds(5), 1L);
        var status = CorrectionRules.evaluateCorrection(v2Target, List.of(oldObs));
        assertFalse(status.currentVerified());
        assertFalse(status.changeVerified());
        assertEquals(DisplayState.UNVERIFIED, status.targetDisplay());
        assertTrue(status.timeline().getFirst().historyOnly());

        // Disputed earlier-timestamp record sharing (source, eventKey, sourceRev) with active proof
        // must flip state to CONFLICT and emit a non-history conflict note (never "仅补历史").
        var v1Target = new TargetSpec("L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, 1L);
        var activeObs = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-11", "1",
                false, "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-11", T11, T11.plusSeconds(5), T11.plusSeconds(5), 1L);
        var earlierDisputed = new EvidenceRecord(UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual", "obs-11", "1",
                true, "45 mm", "V2", "change-1", Coverage.CLEAR, "ref/obs-11-alt", T09, T11_05, T11_05, 1L);
        var conflictStatus = CorrectionRules.evaluateCorrection(v1Target, List.of(activeObs, earlierDisputed));
        assertEquals(DisplayState.CONFLICT, conflictStatus.currentDisplay());
        assertFalse(conflictStatus.timeline().getLast().historyOnly());
        assertTrue(conflictStatus.timeline().getLast().note().contains("同源异文冲突"));
    }
}
