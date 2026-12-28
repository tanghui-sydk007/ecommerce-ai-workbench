package io.github.aiops.workbench.content;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.facts.Catalog.Listing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.github.aiops.workbench.content.DisplayReview.*;
import static io.github.aiops.workbench.content.DisplaySource.*;
import static org.junit.jupiter.api.Assertions.*;

class DisplayReviewTest {
    private final Listing jp = new Listing("L-JP", "CABLE-01", "B", "JP");
    private final Position image = new Position(Media.IMAGE, "image-2", "40,80,310,90");

    private static String at(String time) {
        return time == null ? null : "2026-12-12T" + time + ":00+09:00";
    }

    private Target change(String revision, String time) {
        return new Target(image, "ja-JP", revision, "35 mm", "guide#2", Goal.BOTH, "op-" + revision, at(time));
    }

    private Evidence seen(String id, String time, String revision, String value) {
        return new Evidence(Kind.OBSERVATION, Method.MANUAL, "observer", id, "1", "archive/" + id,
                "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, revision, at(time), at("13:00"), value,
                Coverage.CLEAR, null);
    }

    private List<Long> invalidatedBy(String observed, String value) {
        var target = new Target(image, "ja-JP", "lot", "35 mm", "guide", Goal.CURRENT, null, null);
        var received = Instant.parse("2026-12-12T04:00:00Z");
        var original = new DisplayDesk.Proof(1, UUID.randomUUID(), received, seen("first", "10:00", "B", "35 mm"), false);
        var later = new DisplayDesk.Proof(2, UUID.randomUUID(), received, seen("second", observed, "B", value), false);
        return DisplayDesk.invalidated(jp, target, Instant.parse("2026-12-12T00:00:00Z"),
                Instant.parse("2026-12-12T02:00:00Z"), List.of(original, later));
    }

    @Test
    void observationsFromTheNextBatchDoNotInvalidateThePreviousOne() {
        assertEquals(List.of(), invalidatedBy("11:00", "32 mm"));
        assertEquals(List.of(), invalidatedBy("11:30", "32 mm"));
    }

    @Test
    void lateContradictionStillCountsInsideTheOriginalPeriod() {
        assertEquals(List.of(1L), invalidatedBy("10:30", "32 mm"));
        assertEquals(List.of(1L), invalidatedBy("10:00", "32 mm"));
        assertEquals(List.of(), invalidatedBy("09:59", "32 mm"));
        assertEquals(List.of(), invalidatedBy("10:30", "35 mm"));
    }

    @Test
    void newUsBatchIsIndependentButLateEvidenceInTheClosedPeriodStillCounts() {
        var listing = new Listing("L-US", "CABLE-01", "B", "US");
        var target = new Target(image, "en-US", "LOT-2", "32 mm", "guide", Goal.CURRENT, null, null);
        var start = instant(at("09:00"));
        var end = instant(at("11:00"));
        var pinned = usReading(1, "10:00", "32 mm");
        var nextLot = usReading(2, "11:30", "35 mm");
        var late = usReading(3, "10:30", "35 mm");
        assertEquals(List.of(), DisplayDesk.invalidated(listing, target, start, end, List.of(pinned, nextLot)));
        assertEquals(List.of(1L), DisplayDesk.invalidated(listing, target, start, end, List.of(pinned, nextLot, late)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"11:00", "10:59", "10:55", "11:05"})
    void correctingThePinnedReadingAfterARetrospectiveSplitStillInvalidatesThatReading(String correctedAt) {
        var listing = new Listing("L-US", "CABLE-01", "B", "US");
        var target = new Target(image, "en-US", "LOT-2", "32 mm", "guide", Goal.CURRENT, null, null);
        var start = instant(at("09:00"));
        // Inserting LOT-1 [09:30, 10:00) later shortens the fragment that starts at 09:00.
        var cutoff = instant(at("09:30"));
        var earlier = usReading(1, "09:15", "32 mm");
        var pinned = usReading(2, "11:00", "32 mm");
        var otherLot = usReading(3, "09:45", "35 mm");
        var replacement = usReading(2, correctedAt, "35 mm").evidence();
        assertEquals(pinned.evidence().key(), replacement.key());
        assertFalse(pinned.evidence().sameOriginal(replacement));
        var corrected = new DisplayDesk.Proof(4, pinned.actor(), instant(at("13:00")), replacement, true);
        var proofs = List.of(earlier, pinned, otherLot, corrected);

        var product = new DisplayReview(listing, target, null);
        product.record(pinned.evidence(), false);
        product.record(corrected.evidence(), true);
        assertEquals(Status.CONFLICT, product.finding().current());
        assertEquals(List.of(), DisplayDesk.invalidated(listing, target, start, cutoff, proofs.subList(0, 3)));
        assertEquals(List.of(2L), DisplayDesk.invalidated(listing, target, start, null, List.of(pinned, corrected)));
        assertEquals(List.of(2L), DisplayDesk.invalidated(listing, target, start, cutoff, proofs));
    }

    @Test
    void aRetimedCorrectionDisputesOnlyTheOriginalWitnessGroupAfterASplit() {
        var listing = new Listing("L-US", "CABLE-01", "B", "US");
        var target = new Target(image, "en-US", "LOT-2", "32 mm", "guide", Goal.CURRENT, null, null);
        var start = instant(at("09:00"));
        var cutoff = instant(at("09:30"));
        var earlier = usReading(1, "10:55", "32 mm");
        var first = usReading(2, "11:00", "32 mm");
        var corroboration = usReading(3, "11:00", "32 mm");
        var later = usReading(4, "11:10", "32 mm");
        var independent = usReading(5, "10:50", "35 mm");
        var correction = new DisplayDesk.Proof(6, first.actor(), instant(at("13:00")),
                usReading(2, "10:55", "35 mm").evidence(), true);
        assertEquals(List.of(), DisplayDesk.invalidated(listing, target, start, cutoff,
                List.of(earlier, first, corroboration, later, independent)));
        // Sharing the corrected timestamp does not make the earlier event part of the original group.
        assertEquals(List.of(2L, 3L), DisplayDesk.invalidated(listing, target, start, cutoff,
                List.of(earlier, first, corroboration, later, independent, correction)));
    }

    @Test
    void aSplitPreservesConflictsAtThePinnedInstantWithoutExtendingTheOldPeriod() {
        var listing = new Listing("L-US", "CABLE-01", "B", "US");
        var target = new Target(image, "en-US", "LOT-2", "32 mm", "guide", Goal.CURRENT, null, null);
        var start = instant(at("09:00"));
        var cutoff = instant(at("09:30"));
        var pinned = usReading(1, "11:00", "32 mm");
        var contradiction = usReading(2, "11:00", "35 mm");
        assertEquals(List.of(), DisplayDesk.invalidated(listing, target, start, cutoff,
                List.of(pinned, usReading(2, "11:00", "32 mm"))));
        assertEquals(List.of(), DisplayDesk.invalidated(listing, target, start, cutoff,
                List.of(pinned, usReading(2, "11:30", "35 mm"))));
        assertEquals(List.of(1L), DisplayDesk.invalidated(listing, target, start, null, List.of(pinned, contradiction)));
        assertEquals(List.of(1L), DisplayDesk.invalidated(listing, target, start, cutoff, List.of(pinned, contradiction)));
    }

    private DisplayDesk.Proof usReading(long version, String time, String actual) {
        var proof = new Evidence(Kind.OBSERVATION, Method.MANUAL, "desk", "us-" + version, "1", "archive/" + version,
                "L-US", "US", "en-US", "CABLE-01", "B", image, "B", at(time), at("13:00"), actual,
                Coverage.CLEAR, null);
        return new DisplayDesk.Proof(version, UUID.randomUUID(), instant(at("13:00")), proof, false);
    }

    private Finding check(Target target, Evidence... input) {
        var review = new DisplayReview(jp, target, null);
        for (var evidence : input) review.record(evidence, false);
        return review.finding();
    }

    @Test
    void ingestionCutoffIsInclusiveAndUsesTheOffsetOfEachTimestamp() {
        var original = seen("one", "11:00", null, "35 mm");
        var cutoff = instant("2026-12-12T04:00:00Z");
        assertFalse(original.futureAt(cutoff));
        assertTrue(original.futureAt(cutoff.minusNanos(1)));
        var receipt = new Evidence(Kind.ACCEPTED, Method.FILE, "channel", "1", "1", "export/1",
                "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, "V2", "2026-12-11T20:00:00-08:00",
                at("13:00"), null, null, "op-V2");
        assertFalse(receipt.futureAt(cutoff));
        assertTrue(receipt.futureAt(cutoff.minusSeconds(1)));
    }

    @Test
    void nonEmptyRevisionAndOperationArePartOfTheOriginal() {
        var original = seen("one", "11:00", null, "35 mm");
        assertFalse(original.sameOriginal(seen("one", "11:00", "V2", "35 mm")));
        var withOperation = new Evidence(Kind.OBSERVATION, Method.MANUAL, "observer", "one", "1", "archive/one",
                "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, null, at("11:00"), at("13:00"), "35 mm",
                Coverage.CLEAR, "op-2");
        assertFalse(original.sameOriginal(withOperation));
    }

    @Test
    void receiptAndOldImageDoNotVerifyDisplay() {
        var receipt = new Evidence(Kind.ACCEPTED, Method.FILE, "channel", "1", "1", "export/1",
                "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, "V2", at("10:00"), at("10:01"),
                null, null, "op-V2");
        var result = check(change("V2", "10:00"), receipt, seen("old", "09:00", "V2", "45 mm"));
        assertEquals(Kind.ACCEPTED, result.delivery());
        assertEquals(Status.UNVERIFIED, result.display());
        assertFalse(result.eligible());
    }

    @Test
    void noSubmissionIsNeededForCurrentButNeitherTimeNorOperationProvesRevision() {
        var sample = seen("one", "11:00", null, "35 mm");
        var current = new Target(image, "ja-JP", "scope", "35 mm", "guide#2", Goal.CURRENT, null, null);
        assertTrue(check(current, sample).eligible());
        assertEquals(Kind.UNKNOWN, check(current, sample).delivery());
        var specified = change("V2", "10:00");
        assertEquals(Status.MATCH, check(specified, sample).current());
        assertEquals(Status.UNVERIFIED, check(specified, sample).display());
        assertEquals(Status.UNVERIFIED, check(specified, seen("wrong", "11:00", "V1", "35 mm")).display());
        assertEquals(Status.UNVERIFIED, check(specified, seen("none", null, "V2", "35 mm")).display());
        assertEquals(Status.UNVERIFIED, check(specified, seen("at", "10:00", "V2", "35 mm")).display());
    }

    @Test
    void noLastWriterWinsAndHistoryDoesNotOverwriteOrReopenTwice() {
        var review = new DisplayReview(jp, change("V2", "10:00"), null);
        review.record(seen("AA", "11:00", "V2", "35 mm"), false);
        review.record(seen("AB", "09:00", "V2", "45 mm"), false);
        assertEquals(Status.MATCH, review.finding().display());
        review.record(seen("AC", "12:00", "V2", "45 mm"), false);
        assertEquals(Status.MISMATCH, review.finding().display());
        assertEquals(0, review.finding().reopened());
        review.record(seen("AD", "12:00", "V2", "35 mm"), false);
        assertEquals(Status.CONFLICT, review.finding().display());
        assertFalse(review.finding().eligible());
    }

    @Test
    void manualAndFileEvidenceMustActuallyCoverTheNamedPosition() {
        var target = change("V2", "10:00");
        var review = new DisplayReview(jp, target, null);
        for (String difference : java.util.List.of("variant", "time", "market", "locale", "sku", "shop", "slot",
                "region", "origin", "oral", "transcript", "partial", "failed", "clock", "valid")) {
            var evidence = new Evidence(Kind.OBSERVATION, switch (difference) {
                case "oral" -> Method.ORAL;
                case "transcript" -> Method.TRANSCRIPT;
                default -> Method.FILE;
            }, "origin".equals(difference) ? null : "file", difference, "1", "folder/" + difference,
                    "shop".equals(difference) ? "L-US" : "L-JP", "market".equals(difference) ? "US" : "JP",
                    "locale".equals(difference) ? "en-US" : "ja-JP", "sku".equals(difference) ? "other" : "CABLE-01",
                    "variant".equals(difference) ? "A" : "B", switch (difference) {
                        case "slot" -> new Position(Media.IMAGE, "image-1", image.region());
                        case "region" -> new Position(Media.IMAGE, image.slot(), "0,0,10,10");
                        default -> image;
                    }, "V2", "time".equals(difference) ? null : at("11:00"),
                    "clock".equals(difference) ? at("10:59") : at("11:01"), "35 mm", switch (difference) {
                        case "partial" -> Coverage.PARTIAL;
                        case "failed" -> Coverage.FAILED;
                        default -> Coverage.CLEAR;
                    }, null);
            review.record(evidence, false);
            assertEquals("valid".equals(difference), review.finding().display() == Status.MATCH, difference);
        }
        assertEquals(Kind.UNKNOWN, review.finding().delivery());
        assertFalse(review.finding().eligible());
    }

    @Test
    void everyRevisionInATieParticipatesRegardlessOfArrivalOrder() {
        var target = change("V2", "10:00");
        var unidentified = seen("A", "11:00", null, "35 mm");
        var wrong = seen("B", "11:00", "V1", "35 mm");
        var right = seen("C", "11:00", "V2", "35 mm");
        assertEquals(Status.CONFLICT, check(target, unidentified, wrong, right).display());
        assertEquals(Status.CONFLICT, check(target, right, wrong, unidentified).display());
        assertEquals(Status.MATCH, check(target, unidentified, right).display());
        assertEquals(Status.MATCH, check(target, wrong, right, seen("D", "11:01", "V2", "35 mm")).display());
    }

    @Test
    void revisionTieDoesNotContradictAnAgreedCurrentReading() {
        var target = change("V2", "10:00");
        var a = seen("A", "11:00", "V2", "35 mm");
        var b = seen("B", "11:00", "V1", "35 mm");
        for (var finding : new Finding[]{check(target, a, b), check(target, b, a)}) {
            assertEquals(Status.MATCH, finding.current());
            assertEquals("35 mm", finding.value());
            assertEquals(Status.CONFLICT, finding.display());
            assertFalse(finding.eligible());
        }
        assertEquals(Status.CONFLICT, check(target, a, seen("C", "11:00", "V1", "45 mm")).current());
        var disputed = new DisplayReview(jp, target, null);
        disputed.record(a, false);
        disputed.record(b, true);
        assertEquals(Status.CONFLICT, disputed.finding().current());
    }

    @Test
    void receiptsStaySeparateEvenWithDifferentOffsetsAndWrongOperations() {
        var goal = change("V2", "10:00");
        for (var kind : Kind.values()) {
            if (kind == Kind.OBSERVATION) continue;
            for (String op : java.util.List.of("op-V2", "other")) {
                var receipt = new Evidence(kind, Method.FILE, "channel", "r1", "1", "export/1",
                        "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, "V2", "2026-12-12T01:00:00Z",
                        at("10:01"), null, null, op);
                var result = check(goal, receipt);
                assertEquals(op.equals("other") ? Kind.UNKNOWN : kind, result.delivery());
                assertEquals(Status.UNVERIFIED, result.display());
            }
        }
        var first = seen("A", "11:00", "V2", "35 mm");
        var second = new Evidence(Kind.OBSERVATION, Method.FILE, "file", "2", "1", "file/2",
                "L-JP", "JP", "ja-JP", "CABLE-01", "B", image, "V2", "2026-12-12T02:00:00Z",
                at("11:02"), "45 mm", Coverage.CLEAR, null);
        assertEquals(Status.CONFLICT, check(goal, first, second).display());
        assertEquals(Status.CONFLICT, check(goal, second, first).display());
    }

    @Test
    void laterChangeBoundsEarlierRevisionAndObservedTimeOrdersLateEvidence() {
        var first = new DisplayReview(jp, change("V1", "10:00"), instant(at("11:30")));
        first.record(seen("late", "11:00", "V1", "35 mm"), false);
        first.record(seen("later", "12:10", "V2", "45 mm"), false);
        assertEquals(Status.MATCH, first.finding().display());
        assertEquals(Status.UNVERIFIED, check(change("V2", "11:30"), seen("late", "11:00", "V1", "35 mm")).display());
        assertThrows(IllegalArgumentException.class, () -> new Position(Media.SUBTITLE, "clip", "510,100"));
        assertThrows(IllegalArgumentException.class, () -> new Position(Media.IMAGE, "page", "0,4,0,5"));
    }
}
