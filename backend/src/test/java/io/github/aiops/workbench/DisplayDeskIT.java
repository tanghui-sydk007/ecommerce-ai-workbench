package io.github.aiops.workbench;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.content.DisplayDesk.Change;
import io.github.aiops.workbench.content.DisplayDesk.Conflict;
import io.github.aiops.workbench.content.DisplayDesk.State;
import io.github.aiops.workbench.content.DisplayReview.Status;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.github.aiops.workbench.ProductFixture.login;
import static io.github.aiops.workbench.content.DisplayDesk.Command.*;
import static io.github.aiops.workbench.content.DisplaySource.*;
import static org.junit.jupiter.api.Assertions.*;

class DisplayDeskIT extends R1aFixture {
    private static final String JP = "L-JP";
    private static final Position IMAGE = new Position(Media.IMAGE, "image-2", "40,80,310,90");
    private static final JsonNode DAY = input("F12").required("fixture");
    @Autowired DisplayDesk desk;
    @Autowired ObjectMapper json;

    @BeforeEach
    void authorizeReview() {
        provision(editor);
    }

    private static String at(String time) {
        return DAY.required("day").asString() + "T" + time + ":00+09:00";
    }

    private Target plan(String rev, String operation, String time) {
        return new Target(IMAGE, "ja-JP", rev, "35 mm", DAY.required("target").required("expected_source").asString(),
                operation == null ? Goal.CURRENT : Goal.BOTH, operation, time == null ? null : at(time));
    }

    private static Evidence observed(JsonNode sample, String rev) {
        return snapshot(sample.required("id").asString(), at(sample.required("at").asString()),
                at(sample.required("received").asString()), rev, null, sample.required("mm").asInt() + " mm");
    }

    private static Evidence snapshot(String id, String observed, String received, String rev, String operation, String value) {
        return new Evidence(Kind.OBSERVATION, Method.MANUAL, "合成日店观察", id, "1", "合成归档/" + id,
                JP, "JP", "ja-JP", "CABLE-01", "B", IMAGE, rev, observed, received, value, Coverage.CLEAR, operation);
    }

    private State create(String shop, Target goal) {
        return desk.apply(target, new Change(UUID.randomUUID(), desk.read(target, shop).version(), shop, CREATE,
                null, goal, null));
    }

    private State record(State before, Evidence evidence) {
        return desk.apply(target, new Change(UUID.randomUUID(), before.version(), before.mapping(), RECORD,
                before.items().getLast().id(), null, evidence));
    }

    private State close(State before) {
        return desk.apply(target, new Change(UUID.randomUUID(), before.version(), before.mapping(), CLOSE,
                before.items().getLast().id(), null, null));
    }

    @Test
    void anArchivedOriginalCanBeDisprovedWithoutReopeningDecisionsBasedOnTheReplacement() {
        var initial = create(JP, plan("one", "first", "09:00"));
        var accepted = record(initial, snapshot("first", at("10:00"), at("10:01"), "one", null, "35 mm"));
        var changed = create(JP, plan("two", "next", "10:30"));
        var good = record(changed, snapshot("next", at("10:40"), at("10:41"), "two", null, "35 mm"));
        var earlier = record(good, snapshot("old", at("09:50"), at("10:50"), "one", null, "45 mm"));
        var current = plan("supply", null, null);
        var since = java.time.OffsetDateTime.parse(at("08:30")).toInstant();
        assertTrue(desk.invalidated(new DisplayDesk.Recorded(target, JP, earlier.version()), current, since).isEmpty());
        var observed = snapshot("counter", at("10:00"), at("10:55"), "one", null, "45 mm");
        var late = record(earlier, observed);
        assertEquals(Status.CONFLICT, late.items().getFirst().finding().current());
        assertEquals(Status.MATCH, late.items().getLast().finding().current());
        assertEquals(List.of(accepted.version()),
                desk.invalidated(new DisplayDesk.Recorded(target, JP, late.version()), current, since));
        assertTrue(record(late, observed).duplicate());
    }

    @Test
    void aDisputedWitnessInvalidatesTheWholeInstantButNotTheNextReading() {
        var current = plan("lot", null, null);
        var since = java.time.OffsetDateTime.parse(at("08:30")).toInstant();
        var first = record(create(JP, current), snapshot("a", at("10:00"), at("10:01"), "lot", null, "35 mm"));
        var same = java.time.OffsetDateTime.parse(at("10:00")).toInstant().toString();
        var second = record(first, snapshot("b", same, at("10:02"), "lot", null, "35 mm"));
        var later = record(second, snapshot("new", at("10:10"), at("10:11"), "lot", null, "35 mm"));
        var corrected = record(later, snapshot("a", at("09:50"), at("10:20"), "lot", null, "45 mm"));
        var event = new DisplayDesk.Recorded(target, JP, corrected.version());
        assertEquals(List.of(first.version(), second.version()), desk.invalidated(event, current, since));
        assertEquals(Status.MATCH, corrected.items().getFirst().finding().current());
    }

    private static Evidence receipt(String revision, String operation) {
        return new Evidence(Kind.ACCEPTED, Method.FILE, "合成渠道", "receipt", "1", "file/receipt",
                JP, "JP", "ja-JP", "CABLE-01", "B", IMAGE, revision, at("10:00"), at("10:01"),
                null, null, operation);
    }

    @Test
    void handoffPinsTheObservationRechecksGrantsAndNeverCreatesASecondProof() {
        var accepted = record(create(JP, plan("V2", "change-1", "10:00")), receipt("V2", "change-1"));
        assertNull(accepted.items().getFirst().observationRef());
        var events = DAY.required("observations");
        var event = observed(events.get(0), "V2");
        var saved = record(accepted, event);
        var ref = saved.items().getFirst().observationRef();
        assertNotNull(ref);
        assertEquals(ref, record(saved, event).items().getFirst().observationRef());
        var older = record(saved, observed(events.get(1), "V2"));
        login(auditor);
        var actual = desk.observation(target, JP, ref);
        assertEquals(event.observedAt(), actual.observedAt());
        assertEquals(event.receivedAt(), actual.receivedAt());
        assertEquals(saved.version(), actual.version());
        assertEquals(Status.MATCH, actual.display());
        assertEquals(IMAGE, actual.location());
        assertEquals(older.version(), desk.read(target, JP).version());
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, "L-US", ref));
        login(new Identity(UUID.randomUUID(), editor.subjectId()));
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, ref));
        login(editor);
        var newer = record(older, observed(events.get(2), "V2"));
        var next = newer.items().getFirst().observationRef();
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, ref));
        assertEquals(Status.MISMATCH, desk.observation(target, JP, next).current());
        var slot = catalog.scope(target, JP, Action.READ);
        admin(editor, db -> db.sql("delete from object_access where object_id=? and operation='READ'")
                .param(slot.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, next));
    }

    @Test
    void equivalentProofsKeepTheirOwnReferencesUntilAnActualConflict() {
        var goal = create(JP, plan("V2", "change-1", "10:00"));
        var first = record(goal, snapshot("first", at("11:00"), at("11:02"), "V2", null, "35 mm"));
        var original = desk.observation(target, JP, first.items().getFirst().observationRef());
        var second = record(first, new Evidence(Kind.OBSERVATION, Method.MANUAL, "另一份核对", "other", "2",
                "合成归档/另一份", JP, "JP", "ja-JP", "CABLE-01", "B", IMAGE, "V2",
                DAY.required("day").asString() + "T10:00:00+08:00", at("11:06"), "35 mm", Coverage.CLEAR, null));
        var current = second.items().getFirst().observationRef();
        assertNotEquals(original.reference(), current);
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, null));
        login(auditor);
        assertEquals(original, desk.observation(target, JP, original.reference()));
        assertEquals(second.version(), desk.observation(target, JP, current).version());
        assertEquals("2", desk.observation(target, JP, current).sourceRevision());
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, "L-US", original.reference()));
        login(editor);
        var conflicting = record(second, snapshot("third", at("11:00"), at("11:07"), "V2", null, "32 mm"));
        assertNull(conflicting.items().getFirst().observationRef());
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, original.reference()));
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, current));
    }

    @Test
    void identifyingARevisionDoesNotUpgradeAnEarlierUnlinkedCitation() {
        var goal = create(JP, plan("V2", "change-1", "10:00"));
        var first = record(goal, snapshot("unlinked", at("11:00"), at("11:01"), null, null, "35 mm"));
        var original = first.items().getFirst().observationRef();
        assertEquals(Status.UNVERIFIED, desk.observation(target, JP, original).display());
        var next = record(first, snapshot("identified", at("11:00"), at("11:03"), "V2", null, "35 mm"));
        assertEquals(Status.MATCH, next.items().getFirst().finding().display());
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, original));
    }

    @Test
    void receiptOnlyThenExactArrivalOrderWithExplicitClosureAndIdenticalRetry() {
        String rev = DAY.required("target").required("version").asString();
        var goal = plan(rev, "change-1", DAY.required("submitted").asString());
        var accepted = record(create(JP, goal), receipt(rev, "change-1"));
        assertEquals(Kind.ACCEPTED, accepted.items().getFirst().finding().delivery());
        assertEquals(Status.UNVERIFIED, accepted.items().getFirst().finding().display());
        assertThrows(IllegalArgumentException.class, () -> close(accepted));
        var events = DAY.required("observations");
        var correct = record(accepted, observed(events.get(0), rev));
        var done = close(correct);
        var old = record(done, observed(events.get(1), rev));
        assertTrue(old.items().getFirst().finding().closed());
        assertEquals(at("11:00"), old.items().getFirst().finding().asOf());
        var rollback = record(old, observed(events.get(2), rev));
        var duplicate = record(rollback, observed(events.get(3), rev));
        assertTrue(duplicate.duplicate());
        assertEquals(rollback.version(), duplicate.version());
        login(auditor);
        var stored = desk.read(target, JP);
        assertEquals(rollback, stored);
        var item = stored.items().getFirst();
        assertEquals(accepted.items().getFirst().id(), item.id());
        assertEquals(Status.MISMATCH, item.finding().display());
        assertEquals(1, item.finding().reopened());
        assertFalse(item.finding().closed());
        assertEquals(6, item.history().size());
        assertEquals(at("12:01"), item.history().getLast().evidence().receivedAt());
        assertTrue(item.history().stream().allMatch(s -> s.actor().equals(editor.subjectId()) && s.recordedAt() != null));
        assertEquals(0, desk.read(target, "L-US").version());
        assertEquals(0, desk.read(target, "H-A").version());
    }

    @Test
    void futureObservationCannotCloseOrOutrankARealRollback() {
        var goal = create(JP, plan("check", null, null));
        var future = snapshot("future", "2099-12-12T11:00:00+09:00", "2099-12-12T11:01:00+09:00",
                null, null, "35 mm");
        var clue = record(goal, future);
        var item = clue.items().getFirst();
        assertNull(item.observationRef());
        assertEquals(Status.UNVERIFIED, item.finding().display());
        assertNull(item.finding().asOf());
        assertTrue(item.finding().missing());
        assertTrue(item.history().getLast().note().contains("入库"));
        assertThrows(IllegalArgumentException.class, () -> close(clue));
        assertTrue(record(clue, future).duplicate());
        var actual = record(clue, observed(DAY.required("observations").get(2), null));
        assertEquals(actual, desk.read(target, JP));
        var result = actual.items().getFirst().finding();
        assertEquals(Status.MISMATCH, result.display());
        assertEquals(at("12:00"), result.asOf());
        assertFalse(result.closed());
        assertEquals(0, result.reopened());
        var revised = create(JP, plan("V2", "change", "10:00"));
        for (var entry : revised.items()) assertEquals(Status.MISMATCH, entry.finding().current());
    }

    @Test
    void futureReceiptDoesNotDisputeOrReserveAnOriginalAndOffsetsCompareAsInstants() {
        var goal = create(JP, plan("check", null, null));
        var invalid = record(goal, snapshot("view", at("11:00"), "2099-12-12T11:01:00Z", null, null, "35 mm"));
        assertFalse(invalid.items().getFirst().finding().eligible());
        var valid = snapshot("view", at("11:00"), "2026-12-12T02:00:00Z", null, null, "35 mm");
        var done = close(record(invalid, valid));
        var retry = snapshot("view", "2026-12-12T02:00:00Z", at("11:02"), null, null, "35 mm");
        assertTrue(record(done, retry).duplicate());
        var late = record(done, observed(DAY.required("observations").get(1), null));
        var ignored = record(late, snapshot("view", "2099-12-12T11:00:00Z", at("12:01"), null, null, "45 mm"));
        assertEquals(done.items().getFirst().finding(), ignored.items().getFirst().finding());
        assertEquals(ignored, desk.read(target, JP));
    }

    @Test
    void reversedArrivalCanBeCorrectedWithoutReservingOrDisputingTheOriginal() {
        var goal = create(JP, plan("check", null, null));
        var invalid = snapshot("view", at("11:00"), at("10:00"), null, null, "35 mm");
        var clue = record(goal, invalid);
        assertEquals(Status.UNVERIFIED, clue.items().getFirst().finding().current());
        assertTrue(record(clue, invalid).duplicate());
        var corrected = snapshot("view", at("11:00"), at("11:01"), null, null, "35 mm");
        var valid = record(clue, corrected);
        assertFalse(valid.duplicate());
        assertEquals(Status.MATCH, valid.items().getFirst().finding().current());
        var done = close(valid);
        var impossible = record(done, snapshot("view", at("11:00"), at("10:00"), null, null, "45 mm"));
        assertEquals(done.items().getFirst().finding(), impossible.items().getFirst().finding());
        assertEquals(impossible, desk.read(target, JP));
        var actual = record(impossible, snapshot("view", at("11:00"), at("11:01"), null, null, "45 mm"));
        assertEquals(Status.CONFLICT, actual.items().getFirst().finding().current());
        assertEquals(1, actual.items().getFirst().finding().reopened());
    }

    @Test
    void absentAndEmptyOptionalIdentifiersAreTheSameOriginalButAnActualDifferenceReopensOnce() {
        var goal = create(JP, plan("check", null, null));
        var original = snapshot("view", at("11:00"), at("11:01"), null, null, "35 mm");
        var done = close(record(goal, original));
        for (var variant : List.of(
                snapshot("view", at("11:00"), at("11:01"), "", "", "35 mm"),
                snapshot("view", at("11:00"), at("11:01"), null, "", "35 mm"),
                snapshot("view", at("11:00"), at("11:05"), "", null, "35 mm"))) {
            var replay = record(done, variant);
            assertTrue(replay.duplicate());
            assertEquals(done.version(), replay.version());
            assertEquals(done.items(), replay.items());
            assertEquals(done, desk.read(target, JP));
        }
        var changed = snapshot("view", at("11:00"), at("11:01"), "", "", "45 mm");
        var conflict = record(done, changed);
        var result = conflict.items().getFirst().finding();
        assertEquals(Status.CONFLICT, result.display());
        assertFalse(result.closed());
        assertEquals(1, result.reopened());
        assertTrue(record(conflict, changed).duplicate());
        assertEquals(conflict, desk.read(target, JP));
    }

    @Test
    void oldLedgerKeepsItsVersionButInvalidClosesAndEquivalentReplaysStayInHistory() {
        var id = create(JP, plan("check", null, null)).items().getFirst().id();
        // Both dates are in the past today. The first observation was in the future at ingestion.
        seedLegacy(new Change(UUID.randomUUID(), 1, JP, RECORD, id, null,
                snapshot("early", at("12:00"), at("12:01"), null, null, "35 mm")), "10:00");
        seedLegacy(new Change(UUID.randomUUID(), 2, JP, CLOSE, id, null, null), "10:01");
        var initial = desk.read(target, JP);
        assertEquals(Status.UNVERIFIED, initial.items().getFirst().finding().current());
        assertFalse(initial.items().getFirst().finding().closed());
        assertThrows(IllegalArgumentException.class, () -> close(initial));

        var original = snapshot("view", at("11:00"), at("11:01"), null, null, "35 mm");
        var done = close(record(initial, original));
        seedLegacy(new Change(UUID.randomUUID(), done.version(), JP, RECORD, id, null,
                snapshot("view", at("11:00"), at("11:01"), "", "", "35 mm")), "12:02");
        var restored = desk.read(target, JP);
        assertEquals(6, restored.version());
        var item = restored.items().getFirst();
        assertEquals(6, item.history().size());
        assertEquals(done.items().getFirst().finding(), item.finding());
        assertFalse(item.history().getLast().disputed());
        assertTrue(record(restored, original).duplicate());
        var back = record(restored, observed(DAY.required("observations").get(2), null));
        assertEquals(Status.MISMATCH, back.items().getFirst().finding().current());
        assertEquals(1, back.items().getFirst().finding().reopened());
    }

    private void seedLegacy(Change entry, String recorded) {
        admin(editor, db -> db.sql("""
                insert into display_record (merchant_id,store_id,workspace,object_id,mapping,version,request_id,
                    actor_id,target_id,command,body,recorded_at)
                values (?,?,'PRODUCT',?,?,?,?,?,?,?,cast(? as jsonb),cast(? as timestamptz))
                """).params(target.merchantId(), target.storeId(), target.objectId(), JP, entry.version() + 1,
                entry.requestId(), editor.subjectId(), entry.targetId(), entry.action().name(),
                json.writeValueAsString(entry), at(recorded)).update());
    }

    @Test
    void originalArrivalOrderDoesNotInventAClosureOrARevision() {
        var first = create(JP, plan(DAY.required("target").required("version").asString(),
                "submitted", DAY.required("submitted").asString()));
        var snapshots = DAY.required("observations");
        var correct = record(first, observed(snapshots.get(0), null));
        var late = record(correct, observed(snapshots.get(1), null));
        var rollback = record(late, observed(snapshots.get(2), null));
        var found = rollback.items().getFirst().finding();
        var observation = desk.observation(target, JP, rollback.items().getFirst().observationRef());
        assertNull(observation.observedRevision());
        assertEquals(Status.MISMATCH, observation.current());
        assertEquals(Status.UNVERIFIED, observation.display());
        assertEquals(Status.MATCH, late.items().getFirst().finding().current());
        assertEquals(Status.MISMATCH, found.current());
        assertEquals(Status.UNVERIFIED, found.display());
        assertEquals(Kind.UNKNOWN, found.delivery());
        assertEquals(0, found.reopened());
        assertTrue(record(rollback, observed(snapshots.get(3), null)).duplicate());
    }

    @Test
    void identifiableRevisionAndConflictingProofsInTheSecondWindow() {
        var fixture = input("F34").required("fixture");
        var actions = fixture.required("actions");
        var snapshots = fixture.required("observations");
        create(JP, plan("V1", actions.get(0).get(0).asString(), actions.get(0).get(1).asString()));
        var second = create(JP, plan("V2", actions.get(1).get(0).asString(), actions.get(1).get(1).asString()));
        var late = record(second, observed(snapshots.get(0), "V1"));
        assertEquals(Status.MATCH, late.items().getFirst().finding().display());
        assertEquals(Status.UNVERIFIED, late.items().getLast().finding().display());
        assertTrue(record(late, observed(snapshots.get(1), "V1")).duplicate());
        var one = record(late, observed(snapshots.get(2), "V2"));
        assertEquals(Status.MATCH, one.items().getLast().finding().display());
        var both = record(one, observed(snapshots.get(3), "V2"));
        assertEquals(Status.CONFLICT, both.items().getLast().finding().display());
        assertEquals(Status.MATCH, both.items().getFirst().finding().display());
    }

    @Test
    void twoWindowsAreNotRevisionProofAndContradictionsPreserveBothDecisions() {
        var input = input("F34").required("fixture");
        var actions = input.required("actions");
        var events = input.required("observations");
        for (int i = 0; i < actions.size(); i++) {
            create(JP, plan("R" + i, actions.get(i).get(0).asString(), actions.get(i).get(1).asString()));
        }
        var first = record(desk.read(target, JP), observed(events.get(0), null));
        assertEquals(Status.MATCH, first.items().getFirst().finding().current());
        assertEquals(Status.UNVERIFIED, first.items().getFirst().finding().display());
        assertEquals(Status.UNVERIFIED, first.items().getLast().finding().current());
        assertTrue(record(first, observed(events.get(1), null)).duplicate());
        var one = record(first, observed(events.get(2), null));
        assertEquals(Status.MATCH, one.items().getLast().finding().current());
        var both = record(one, observed(events.get(3), null));
        assertEquals(Status.CONFLICT, both.items().getLast().finding().current());
        var history = desk.read(target, JP).items().getLast().history();
        assertEquals(Status.MATCH, history.get(history.size() - 2).after().current());
        assertEquals(Status.CONFLICT, history.getLast().after().current());
        assertEquals(at("11:00"), both.items().getFirst().finding().asOf());
    }

    @Test
    void currentOnlyAndSubmissionGoalHaveIndependentOutcomes() {
        var sample = input("F33").required("fixture").required("observation");
        create(JP, plan("V2", "no-receipt", "10:00"));
        var page = create(JP, plan("check", null, null));
        var result = record(page, new Evidence(Kind.OBSERVATION, Method.MANUAL, sample.required("source").asString(),
                "view", "r1", "synthetic/page", sample.required("map").asString(), sample.required("market").asString(),
                sample.required("locale").asString(), "CABLE-01", sample.required("edition").asString(), IMAGE,
                null, sample.required("time").asString(), at("11:01"), sample.required("observed_mm").asInt() + " mm",
                Coverage.CLEAR, null));
        var read = close(result);
        assertTrue(read.items().getLast().finding().closed());
        assertFalse(read.items().getFirst().finding().eligible());
        assertEquals(Kind.UNKNOWN, read.items().getFirst().finding().delivery());
        assertEquals(Status.MATCH, read.items().getFirst().finding().current());
    }

    @Test
    void frozenInventoryIncludesASeparateMissingShopAndOnlyOneMismatch() {
        // A third authorized shop for the same B product, distinct from the US refill listing.
        var shopId = UUID.randomUUID();
        var listingId = UUID.randomUUID();
        admin(editor, db -> {
            db.sql("""
                    insert into object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    select ?,?,?,'PRODUCT',?,'SUMMARY',op from (values ('READ'),('EDIT'),('REVIEW')) actions(op)
                    """).params(editor.merchantId(), editor.subjectId(), shopId, listingId).update();
            db.sql("""
                    insert into product_listing values (?,?,'PRODUCT',?,'L-OTHER','CABLE-01','B','US',?,?)
                    """).params(target.merchantId(), target.storeId(), target.objectId(), shopId, listingId).update();
        });
        var field = new Position(Media.FIELD, "description", null);
        var unclear = new Position(Media.IMAGE, "image-3", "0,0,400,300");
        var subtitle = new Position(Media.SUBTITLE, "demo-clip", "1500,3700");
        var places = List.of(IMAGE, IMAGE, field, unclear, subtitle);
        var shops = List.of(JP, "L-US", "H-A", JP, "L-OTHER");
        var ids = new java.util.ArrayList<UUID>();
        for (int i = 0; i < shops.size(); i++) {
            var plan = new Target(places.get(i), shops.get(i).equals(JP) ? "ja-JP" : "en-US",
                    "scope", i == 2 ? "45 mm" : "35 mm", i == 2 ? "A#2" : "B#2", Goal.CURRENT, null, null);
            ids.add(create(shops.get(i), plan).items().getLast().id());
        }
        for (int i = 0; i < 4; i++) {
            String shop = shops.get(i);
            var state = desk.read(target, shop);
            var listing = catalog.require(target, shop, Action.READ);
            var evidence = new Evidence(Kind.OBSERVATION, Method.FILE, "获准存量", "row" + i, "v1", "file/" + i,
                    shop, listing.market(), shop.equals(JP) ? "ja-JP" : "en-US", listing.sku(), listing.variant(),
                    places.get(i), null, at("09:00"), at("11:05"), i == 1 ? "35 mm" : "45 mm",
                    i == 3 ? Coverage.UNREADABLE : Coverage.CLEAR, null);
            desk.apply(target, new Change(UUID.randomUUID(), state.version(), shop, RECORD, ids.get(i), null, evidence));
        }
        var state = desk.read(target, JP);
        assertEquals(Status.MISMATCH, state.items().getFirst().finding().display());
        assertEquals(Status.UNCLEAR, state.items().getLast().finding().display());
        assertEquals(1, state.coverage().stream().mapToInt(DisplayDesk.CoverageRow::mismatch).sum());
        assertEquals(2, state.coverage().stream().mapToInt(DisplayDesk.CoverageRow::match).sum());
        assertEquals(1, state.coverage().stream().mapToInt(DisplayDesk.CoverageRow::pending).sum());
        assertEquals(List.of("L-OTHER"), state.coverage().stream().filter(r -> r.missing() > 0)
                .map(r -> r.listing().mapping()).toList());
        login(auditor);
        assertTrue(desk.read(target, JP).coverage().stream().noneMatch(r -> r.listing().mapping().equals("L-OTHER")));
    }

    @Test
    void noForeignOriginalInLocalHistoryOrDedupIndex() {
        var state = create("L-US", plan("US", null, null));
        var foreign = observed(DAY.required("observations").get(0), "JP");
        assertThrows(IllegalArgumentException.class, () -> record(state, foreign));
        assertEquals(state, desk.read(target, "L-US"));
    }

    @Test
    void existingProofIsReusedButOldImagesCannotCloseCurrentAfterAReplacement() {
        var scope = create(JP, plan("check", null, null));
        var evidence = observed(DAY.required("observations").get(0), "V2");
        close(record(scope, evidence));
        var changed = create(JP, plan("V2", "one", "10:00"));
        assertEquals(Status.MATCH, changed.items().getLast().finding().display());
        var citation = changed.items().getLast().observationRef();
        assertEquals(2, desk.observation(target, JP, citation).version());
        assertTrue(record(changed, evidence).duplicate());
        var replaced = create(JP, plan("V3", "two", "11:30"));
        assertTrue(replaced.items().stream().allMatch(i -> i.observationRef() == null));
        assertThrows(AccessDeniedException.class, () -> desk.observation(target, JP, citation));
        assertFalse(replaced.items().getFirst().finding().closed());
        assertEquals(Status.UNVERIFIED, replaced.items().getFirst().finding().current());
        var newer = create(JP, plan("new-check", null, null));
        assertFalse(newer.items().getLast().finding().eligible());
        assertEquals(Status.MATCH, newer.items().get(1).finding().display());
        assertEquals(newer, desk.read(target, JP));
    }

    @Test
    void oldEvidenceCannotBypassTheLastChangeByChoosingCurrentOnly() {
        create(JP, plan("V3", "two", "11:30"));
        var scope = create(JP, plan("check", null, null));
        var late = record(scope, observed(DAY.required("observations").get(0), "V2"));
        assertThrows(IllegalArgumentException.class, () -> close(late));
    }

    @Test
    void repetitionsBindTheirRequestIdWithoutAdvancingTheEvidenceVersion() {
        var state = create(JP, plan("check", null, null));
        var goal = state.items().getFirst().id();
        var proof = observed(DAY.required("observations").get(0), null);
        var first = new Change(UUID.randomUUID(), 1, JP, RECORD, goal, null, proof);
        var saved = close(desk.apply(target, first));
        var retry = new Change(UUID.randomUUID(), saved.version(), JP, RECORD, goal, null, proof);
        assertTrue(desk.apply(target, retry).duplicate());
        var rollback = observed(DAY.required("observations").get(2), null);
        var altered = new Change(retry.requestId(), saved.version(), JP, RECORD, goal, null, rollback);
        assertThrows(Conflict.class, () -> desk.apply(target, altered));
        assertEquals(saved, desk.read(target, JP));
        var changed = record(saved, rollback);
        assertEquals(4, changed.version());
        assertEquals(2, desk.apply(target, first).version());
        assertEquals(Status.MATCH, desk.apply(target, first).items().getFirst().finding().current());
        assertEquals(3, desk.apply(target, retry).version());
        assertEquals(changed, desk.read(target, JP));
    }

    @Test
    void disputedOriginalCannotRemainEffectiveAtAnotherPosition() {
        var first = create(JP, plan("check", null, null));
        var original = observed(DAY.required("observations").get(0), null);
        close(record(first, original));
        var different = new Position(Media.IMAGE, "image-3", "40,80,310,90");
        var next = create(JP, new Target(different, "ja-JP", "check", "35 mm", "guide#2", Goal.CURRENT, null, null));
        var altered = new Evidence(Kind.OBSERVATION, Method.MANUAL, original.source(), original.event(), "1",
                original.reference(), JP, "JP", "ja-JP", "CABLE-01", "B", different, null, at("11:00"), at("12:00"),
                "35 mm", Coverage.CLEAR, null);
        var marked = record(next, altered);
        assertEquals(marked, desk.read(target, JP));
        for (var item : marked.items()) {
            assertEquals(Status.CONFLICT, item.finding().current());
            assertFalse(item.finding().closed());
        }
    }

    @Test
    void sameSourceDifferentContentRequiresReviewEvenWhenTheSecondTimeIsEarlier() {
        var scope = create(JP, plan("check", null, null));
        var evidence = observed(DAY.required("observations").get(0), "V2");
        var saved = close(record(scope, evidence));
        var altered = new Evidence(Kind.OBSERVATION, Method.MANUAL, evidence.source(), evidence.event(), "1",
                evidence.reference(), JP, "JP", "ja-JP", "CABLE-01", "B", IMAGE, "V2", at("10:59"), at("12:00"),
                "45 mm", Coverage.CLEAR, null);
        var result = record(saved, altered);
        assertNull(result.items().getFirst().observationRef());
        assertThrows(AccessDeniedException.class,
                () -> desk.observation(target, JP, saved.items().getFirst().observationRef()));
        var finding = result.items().getFirst().finding();
        assertEquals(Status.CONFLICT, finding.current());
        assertFalse(finding.closed());
        assertEquals(1, finding.reopened());
        assertTrue(record(result, altered).duplicate());
        assertEquals(result, desk.read(target, JP));
    }

    @Test
    void afterClosureContradictionsReturnToReviewOnce() {
        var scope = create(JP, plan("check", null, null));
        var pair = input("F34").required("fixture").required("observations");
        var first = close(record(scope, observed(pair.get(2), null)));
        var both = record(first, observed(pair.get(3), null)).items().getFirst();
        assertEquals(Status.CONFLICT, both.finding().current());
        assertFalse(both.finding().closed());
        assertEquals(1, both.finding().reopened());
    }

    @Test
    void exactGrantsRecheckedEvenOnRetries() {
        var command = new Change(UUID.randomUUID(), 0, JP, CREATE, null, plan("check", null, null), null);
        var first = desk.apply(target, command);
        assertTrue(desk.apply(target, command).duplicate());
        assertThrows(Conflict.class, () -> desk.apply(target, new Change(command.requestId(), 0, JP, CREATE,
                null, plan("changed", null, null), null)));
        login(auditor);
        assertEquals(first, desk.read(target, JP));
        assertThrows(AccessDeniedException.class, () -> desk.apply(target, command));
        login(new Identity(UUID.randomUUID(), editor.subjectId()));
        assertThrows(AccessDeniedException.class, () -> desk.read(target, JP));
        login(editor);
        var slot = catalog.scope(target, JP, Action.READ);
        admin(editor, db -> db.sql("delete from object_access where object_id=? and operation='READ'")
                .param(slot.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> desk.read(target, JP));
        assertThrows(AccessDeniedException.class, () -> desk.apply(target, command));
        assertTrue(desk.read(target, "L-US").coverage().stream().noneMatch(row -> JP.equals(row.listing().mapping())));
    }

    @Test
    void twoSessionsCannotTakeTheSameVersion() throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> writer = () -> {
            login(editor);
            try {
                barrier.await(10, TimeUnit.SECONDS);
                desk.apply(target, new Change(UUID.randomUUID(), 0, JP, CREATE, null,
                        plan(UUID.randomUUID().toString(), null, null), null));
                return true;
            } catch (Conflict stale) {
                return false;
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.of(writer, writer), 30, TimeUnit.SECONDS);
            assertNotEquals(results.getFirst().get(), results.getLast().get());
        }
        assertEquals(1, desk.read(target, JP).version());
    }
}
