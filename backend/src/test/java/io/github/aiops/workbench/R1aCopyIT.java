package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CopyDesk.Change;
import io.github.aiops.workbench.content.CopyDesk.Conflict;
import io.github.aiops.workbench.content.CopyDesk.Operation;
import io.github.aiops.workbench.content.CopyDesk.State;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CopyRules.Line;
import io.github.aiops.workbench.content.CutoverChecklist;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R1aCopyIT extends R1aFixture {
    private static final String US = "L-US", JP = "L-JP";
    private static final OffsetDateTime AT = OffsetDateTime.parse(context().required("clock").asString());
    private static final Draft MANUAL = new Draft("デスク用ケーブルホルダー B型", "", "天板厚15〜35 mmに対応。",
            "天板の縁、裏面の構造、取り付けスペースもご確認ください。");

    @Autowired CopyDesk copies;
    @Autowired AnswerPreview preview;
    @Autowired FactQuery facts;

    private void manualReview(boolean required) {
        admin(editor, db -> db.sql("insert into copy_policy (merchant_id, require_human) values (?, ?)")
                .params(editor.merchantId(), required).update());
    }

    /** The JP reviewer has no original, editing, export, model input, or fact approval permission. */
    private Identity copyReviewer() {
        var reviewer = new Identity(editor.merchantId(), UUID.randomUUID());
        var scope = catalog.scope(target, JP, Action.READ);
        provision(reviewer);
        admin(reviewer, db -> {
            db.sql("""
                    delete from object_access where subject_id = ?
                        and (field_name <> 'SUMMARY' or operation <> 'READ' or object_id not in (?, ?))
                    """).params(reviewer.subjectId(), target.objectId(), scope.objectId()).update();
            db.sql("""
                    insert into copy_review_grant (merchant_id,store_id,workspace,object_id,mapping,subject_id)
                    values (?, ?, 'PRODUCT', ?, ?, ?)
                    """).params(target.merchantId(), target.storeId(), target.objectId(), JP, reviewer.subjectId()).update();
        });
        return reviewer;
    }

    private State act(String mapping, long version, Operation operation) {
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, version, operation, null, null));
    }

    private State save(String mapping, long version, Draft draft) {
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, version, Operation.SAVE, draft, null));
    }

    private State saveWithCitation(String mapping, long version, Draft draft, UUID decision) {
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, version, Operation.SAVE,
                draft, null, List.of(decision)));
    }

    private State adopt(String mapping) {
        var run = act(mapping, 0, Operation.GENERATE).runs().getFirst();
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, 1, Operation.SAVE, run.draft(), run.id()));
    }

    private Decision approval(String mapping, String ref) {
        var source = row(ref).id();
        return reviews.read(target, mapping).decisions().stream()
                .filter(d -> d.rowId().equals(source) && !d.grants().isEmpty()).findFirst().orElseThrow();
    }

    private static Line line(State state, String field) {
        return state.report().lines().stream().filter(l -> l.field().equals(field)).findFirst().orElseThrow();
    }

    private CutoverChecklist.Row japaneseRow(String field) {
        return copies.cutover(target).shops().stream().filter(s -> s.listing().mapping().equals(JP))
                .flatMap(s -> s.rows().stream()).filter(r -> r.field().equals(field)).findFirst().orElseThrow();
    }

    @Test
    void cutoverRespectsOnlyTheCurrentConfirmationEvenWhenTheNextReportIsIdentical() {
        approved();
        var reviewer = copyReviewer();
        var alias = new Draft("コードホルダー B型", "", MANUAL.spec(), MANUAL.condition());
        var saved = save(JP, 0, alias);
        assertEquals("REVIEW", line(saved, "title").status());
        assertEquals(CutoverChecklist.Action.NEEDS_EVIDENCE, japaneseRow("title").action());
        login(reviewer);
        assertTrue(act(JP, saved.version(), Operation.CONFIRM).confirmed());
        assertThrows(AccessDeniedException.class, () -> copies.cutover(target));
        login(editor);
        var ready = copies.read(target, JP);
        assertTrue(ready.exportReady());
        var confirmed = japaneseRow("title");
        assertEquals(CutoverChecklist.Action.KEEP, confirmed.action());
        assertTrue(confirmed.reason().contains("已确认"));
        var changed = save(JP, ready.version(), new Draft(alias.title(), "", MANUAL.spec(),
                "天板の縁と裏面の構造、取り付けスペースをご確認ください。"));
        assertEquals(ready.report(), changed.report());
        assertFalse(changed.confirmed());
        assertEquals(CutoverChecklist.Action.NEEDS_EVIDENCE, japaneseRow("title").action());
    }

    @Test
    void aTitleAloneNeedsCopyWhenThicknessIsApprovedButHasNoSavedClaim() {
        approved();
        var title = save(JP, 0, new Draft(MANUAL.title(), "", "", ""));
        blocked(title, "spec");
        assertTrue(line(title, "spec").refs().isEmpty());
        var spec = japaneseRow("spec");
        assertEquals(CutoverChecklist.Action.CHANGE, spec.action());
        assertTrue(spec.saved().isEmpty());
        assertEquals("[15,35]", spec.current().getFirst().value());
        assertEquals(CutoverChecklist.Action.KEEP, japaneseRow("title").action());
        assertEquals(CutoverChecklist.Action.KEEP, japaneseRow("condition").action());
    }

    @Test
    void cutoverIdentifiesMissingInstallationTextEvenWhenTheSpecificationIsValid() {
        approved();
        var incomplete = save(JP, 0, new Draft(MANUAL.title(), "", MANUAL.spec(), ""));
        blocked(incomplete, "condition");
        assertEquals(CutoverChecklist.Action.KEEP, japaneseRow("spec").action());
        var reminder = japaneseRow("condition");
        assertEquals(CutoverChecklist.Action.CHANGE, reminder.action());
        for (var term : List.of("桌沿", "底部", "安装空间")) assertTrue(reminder.reason().contains(term));
        save(JP, incomplete.version(), MANUAL);
        assertEquals(CutoverChecklist.Action.KEEP, japaneseRow("condition").action());
    }

    private void blocked(State state, String field) {
        assertTrue(state.report().blocked());
        assertEquals("BLOCK", line(state, field).status());
        assertFalse(state.exportReady());
        assertThrows(Conflict.class, () -> act(state.mapping(), state.version(), Operation.EXPORT));
        assertEquals(state, copies.read(target, state.mapping()));
    }

    @Test
    void e02UnresolvedThicknessShowsWhereToReviewAndCreatesNoCandidate() {
        conflict();
        var mapping = params("E02").required("map").asString();
        assertTrue(row("B1#2").conflict());
        assertTrue(row("S1#2").conflict());
        assertThrows(IllegalArgumentException.class, () -> act(mapping, 0, Operation.GENERATE));
        var state = copies.read(target, mapping);
        assertTrue(state.runs().isEmpty());
        assertNull(state.draft());
        assertFalse(state.exportReady());
        assertThrows(Conflict.class, () -> act(mapping, 0, Operation.EXPORT));
        var explanation = state.generationBlock();
        assertTrue(explanation.contains("厚度") && explanation.contains("冲突"), explanation);
    }

    @Test
    void e14CheckedUnambiguousCopiesAreDeliveredLocallyWithoutManualReview() {
        approved();
        var input = params("E14");
        manualReview(input.required("copy_policy").required("require_human_for_all").asBoolean());
        for (var item : input.required("generated_candidates")) {
            var mapping = item.required("map").asString();
            var generated = act(mapping, 0, Operation.GENERATE);
            assertNull(generated.draft());
            assertFalse(generated.exportReady());
            var run = generated.runs().getFirst();
            var sentences = item.required("text").asString().split("(?<=[.。]) *", 2);
            var draft = new Draft(run.draft().title(), "", sentences[0], sentences[1]);
            var saved = copies.apply(target, new Change(UUID.randomUUID(), mapping, 1, Operation.SAVE, draft, run.id()));
            assertTrue(saved.report().lines().stream().allMatch(l -> l.status().equals("PASS")));
            assertFalse(saved.requiresReview());
            assertTrue(saved.generationBlock().isEmpty());
            var citations = item.required("citations");
            var decision = approval(mapping, citations.required(0).asString());
            assertEquals(decision.id(), line(saved, "spec").refs().getFirst().decisionId());
            var limits = row(citations.required(1).asString()).raw();
            for (var term : List.of("桌沿", "底部结构", "安装空间")) {
                assertTrue(limits.contains(term));
                assertTrue(decision.condition().contains(term));
            }
            assertFalse(saved.confirmed());
            assertTrue(saved.exportReady());
            var record = act(mapping, saved.version(), Operation.EXPORT).deliveries().getFirst();
            assertEquals(saved.report(), record.report());
            assertEquals(editor.subjectId(), record.actorId());
            var body = copies.download(target, mapping, record.id()).body();
            assertTrue(body.contains("仅供人工转录"));
            assertTrue(body.contains(mapping.equals(US) ? "en-US" : "ja-JP"));
            assertTrue(body.contains(sentences[0]) && body.contains(sentences[1]));
            assertFalse(body.contains("INTERNAL-FEE-71"));
            assertFalse(body.contains("已发布") || body.contains("已提交"));
            assertEquals(2, reviews.read(target, mapping).version());
            assertEquals(1, copies.read(target, mapping).deliveries().size());
        }
        // Ambiguous local terminology still requires a reviewer even for this merchant.
        var draft = copies.read(target, US).draft();
        var ambiguous = save(US, 3, new Draft("Model B cable tidy", "", draft.spec(), draft.condition()));
        assertTrue(ambiguous.requiresReview());
        assertFalse(ambiguous.exportReady());
        assertThrows(Conflict.class, () -> act(US, 4, Operation.EXPORT));
    }

    @Test
    void e15WrongUnitIdentifiesTheUpperEndpointAndItsApprovedSource() {
        approved();
        var item = params("E15");
        var mapping = item.required("map").asString();
        var draft = new Draft("Model B cable organizer", "", item.required("text").asString(), "");
        var saved = save(mapping, 0, draft);
        blocked(saved, "spec");
        var spec = line(saved, "spec");
        assertEquals(row(item.required("citations").required(0).asString()).id(), spec.refs().getFirst().rowId());
        assertTrue(spec.reason().contains("上限") && spec.reason().contains("350 mm")
                && spec.reason().contains("35 mm"), spec.reason());
        var repaired = new Draft(draft.title(), "", draft.spec().replace("35 cm", "3.5 cm"),
                "Check the edge profile, underside and clearance.");
        assertFalse(save(mapping, 1, repaired).report().blocked());
    }

    @Test
    void e24TimeoutRetainsApprovalsAndRetryCreatesOnlyACandidate() {
        approved();
        var mapping = params("E24").required("map").asString();
        var before = reviews.read(target, mapping);
        act(mapping, 0, Operation.TIMEOUT);
        var failed = copies.read(target, mapping);
        assertEquals("TIMEOUT", failed.runs().getFirst().status());
        assertNull(failed.runs().getFirst().draft());
        assertNull(failed.draft());
        assertTrue(failed.deliveries().isEmpty());
        assertThrows(Conflict.class, () -> act(mapping, 1, Operation.EXPORT));
        var recovered = act(mapping, 1, Operation.GENERATE);
        assertEquals("READY", recovered.runs().getFirst().status());
        assertFalse(recovered.exportReady());
        assertEquals(2, before.version());
        assertEquals(before, reviews.read(target, mapping));
    }

    @Test
    void e27UnsupportedJapaneseGuaranteeCannotBeApproved() {
        approved();
        var item = params("E27");
        var sentences = item.required("text").asString().split("(?<=。)", 2);
        var draft = new Draft("ケーブルホルダー B型", "", sentences[0], sentences[1]);
        var state = save(item.required("map").asString(), 0, draft);
        blocked(state, "condition");
        assertTrue(line(state, "condition").reason().contains("保证"));
        assertEquals("PASS", line(state, "spec").status());
    }

    @Test
    void e32CorrectNumbersDoNotAuthorizeAReferenceToTheWrongEdition() {
        approved();
        var item = params("E32");
        var foreign = approval("H-A", item.required("citations").required(0).asString());
        var valid = approval(US, "B1#2");
        var draft = new Draft("Model B cable organizer", "", item.required("text").asString(),
                "Check the edge profile, underside and clearance.");
        var original = new Draft(draft.title(), "", draft.spec(), "");
        blocked(saveWithCitation(US, 0, original, foreign.id()), "spec");
        var wrong = saveWithCitation(US, 1, draft, foreign.id());
        blocked(wrong, "spec");
        assertTrue(line(wrong, "spec").reason().contains("引用"));
        assertEquals(valid.id(), line(wrong, "spec").refs().getFirst().decisionId());
        assertFalse(wrong.report().toString().contains(foreign.id().toString()));
        var corrected = saveWithCitation(US, 2, draft, valid.id());
        assertFalse(corrected.report().blocked());
        assertFalse(corrected.confirmed());
    }

    @Test
    void f04RetryOnlyTheFailedShopAndPreserveManualCopyUntilAdoption() {
        approved();
        var manual = save(JP, 0, MANUAL);
        var english = act(US, 0, Operation.GENERATE);
        var failed = act(JP, 1, Operation.TIMEOUT);
        assertEquals("READY", english.runs().getFirst().status());
        assertEquals("TIMEOUT", failed.runs().getFirst().status());
        var retry = act(JP, 2, Operation.GENERATE);
        assertEquals(2, retry.runs().size());
        assertEquals(manual.draft(), retry.draft());
        assertEquals(manual.draftVersion(), retry.draftVersion());
        var newest = retry.runs().getFirst();
        var adopted = copies.apply(target, new Change(UUID.randomUUID(), JP, 3, Operation.SAVE,
                newest.draft(), newest.id()));
        assertEquals(2, adopted.draftVersion());
        assertEquals(newest.draft(), adopted.draft());
        assertEquals(english, copies.read(target, US));
    }

    // Independent evidence of the shipment: the manual describes the variant, not a specific order.
    private void newLot(List<String> lots) {
        uploadGuide("B2");
        var labels = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(),
                "labels.csv", Format.CSV, """
                record,mapping,lot,attribute,value,unit,level
                old,L-JP,LOT-1,color,黑色,,product
                new,L-JP,LOT-2,color,黑色,,product
                """, null));
        var oldColor = labels.batches().getFirst().rows().getFirst();
        var newColor = labels.batches().getFirst().rows().getLast();
        login(auditor);
        for (var source : List.of(oldColor, newColor, row("B2#2"))) {
            reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), reviews.read(target, JP).version(),
                    labels.version(), source.id(), JP, source.lot().isBlank() ? "LOT-2" : source.lot(),
                    ActionType.APPROVE, Part.FULL, List.of(Purpose.CONTENT, Purpose.ANSWER), AT, null,
                    "已按实物标签与对应批次原文逐项核实", null));
        }
        supply.update(target, new FactSupply.Change(UUID.randomUUID(), supply.read(target, JP).version(), JP,
                lots, AT, null, newColor.id(), "已核对本次登记的现售标签"));
        login(editor);
    }

    @Test
    void f27MixedLotsRequireProofAndBlockOnlyTheirConflictingClaim() {
        approved();
        var fixture = input("F27").required("fixture");
        var mapping = fixture.required("map").asString();
        var question = fixture.required("question_mm").asInt() + " mm";
        manualReview(false);
        var before = save(mapping, 0, MANUAL);
        assertTrue(before.exportReady());
        newLot(List.of("LOT-1", "LOT-2"));
        var unknown = preview.ask(target, new AnswerPreview.Question(mapping, Use.CURRENT, null, AT, "ja-JP", question));
        assertEquals(AnswerPreview.Conclusion.ASK, unknown.reply().conclusion());
        assertFalse(unknown.reply().followUp().isBlank());
        for (var order : fixture.required("orders")) {
            if (order.isNull()) continue;
            var lot = order.asString();
            var proof = catalog.proofs(target).stream().filter(p -> p.mapping().equals(mapping)
                    && p.lot().equals(lot)).findFirst().orElseThrow();
            var known = preview.ask(target, new AnswerPreview.Question(mapping, Use.OWNED, proof.id(), AT, "ja-JP", question));
            var expected = lot.equals("LOT-1") ? AnswerPreview.Conclusion.FIT : AnswerPreview.Conclusion.OUTSIDE;
            assertEquals(expected, known.reply().conclusion());
            assertEquals(row(fixture.required("scope").required(lot).asString()).id(),
                    known.basis().decisions().getFirst().rowId());
        }
        var mixed = copies.read(target, mapping);
        blocked(mixed, "spec");
        assertTrue(mixed.generationBlock().contains("统一承诺"));
        var color = save(mapping, 1, new Draft(MANUAL.title(), "カラーはブラックです。", "", ""));
        assertEquals("PASS", line(color, "feature").status());
        assertEquals(2, line(color, "feature").refs().size());
        assertTrue(color.exportReady());
        var record = act(mapping, 2, Operation.EXPORT).deliveries().getFirst();
        var body = copies.download(target, mapping, record.id()).body();
        assertTrue(body.contains("ブラック"));
        assertFalse(body.contains("35 mm"));
    }

    @Test
    void f28AnAbsoluteClaimBlocksOnlyJapaneseEvenWhenTheReviewerTriesToOverrideIt() {
        approved();
        manualReview(false);
        var reviewer = copyReviewer();
        var english = adopt(US);
        var promise = new Draft(MANUAL.title(), "", MANUAL.spec(), MANUAL.condition() + "必ず取り付けられます。");
        var japanese = save(JP, 0, promise);
        var record = act(US, english.version(), Operation.EXPORT).deliveries().getFirst();
        blocked(japanese, "condition");
        assertEquals("PASS", line(japanese, "spec").status());
        login(reviewer);
        assertTrue(copies.read(target, JP).canConfirm());
        assertThrows(Conflict.class, () -> act(JP, japanese.version(), Operation.CONFIRM));
        login(editor);
        assertTrue(copies.read(target, JP).deliveries().isEmpty());
        assertTrue(copies.download(target, US, record.id()).body().contains(english.draft().spec()));
    }

    @Test
    void f29OnlyAnAuthorizedCopyReviewerCanConfirmOneListingAndOneDraftVersion() {
        approved();
        manualReview(input("F29").required("fixture").required("policy").required("always_manual_copy").asBoolean());
        var reviewer = copyReviewer();
        for (var mapping : List.of(US, JP)) {
            var copy = adopt(mapping);
            assertTrue(copy.requiresReview());
            assertFalse(copy.canConfirm());
            assertFalse(copy.exportReady());
            assertThrows(Conflict.class, () -> act(mapping, 2, Operation.EXPORT));
            assertTrue(copies.read(target, mapping).deliveries().isEmpty());
        }
        login(auditor);
        assertThrows(AccessDeniedException.class, () -> act(JP, 2, Operation.CONFIRM));
        login(reviewer);
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        assertThrows(AccessDeniedException.class, () -> reviews.read(target, JP));
        assertThrows(AccessDeniedException.class, () -> facts.resolve(target,
                new FactQuery.Query(JP, "thickness", Purpose.CONTENT, AT, Use.CURRENT, null)));
        assertTrue(revisions.history(target).isEmpty());
        assertThrows(AccessDeniedException.class, () -> act(JP, 2, Operation.GENERATE));
        assertThrows(AccessDeniedException.class, () -> copies.read(target, US));
        assertThrows(AccessDeniedException.class, () -> act(US, 2, Operation.CONFIRM));
        assertThrows(AccessDeniedException.class, () -> save(JP, 2, MANUAL));
        var request = new Change(UUID.randomUUID(), JP, 2, Operation.CONFIRM, null, null);
        var confirmed = copies.apply(target, request);
        assertEquals(confirmed, copies.apply(target, request));
        assertEquals(List.of(JP), confirmed.listings().stream().map(l -> l.mapping()).toList());
        assertEquals("[15,35]", line(confirmed, "spec").refs().getFirst().value());
        assertTrue(confirmed.runs().isEmpty());
        assertFalse(confirmed.toString().contains("INTERNAL-FEE-71"));
        assertTrue(confirmed.confirmed());
        assertTrue(confirmed.canConfirm());
        assertFalse(confirmed.exportReady());
        assertThrows(AccessDeniedException.class, () -> act(JP, 3, Operation.EXPORT));
        login(editor);
        var record = act(JP, 3, Operation.EXPORT).deliveries().getFirst();
        assertFalse(copies.read(target, US).confirmed());
        assertFalse(copies.read(target, US).exportReady());
        assertTrue(copies.download(target, JP, record.id()).body().contains(confirmed.draft().spec()));
        var changed = save(JP, 4, MANUAL);
        assertFalse(changed.report().blocked());
        assertFalse(changed.confirmed());
        assertFalse(changed.exportReady());
        assertThrows(Conflict.class, () -> copies.download(target, JP, record.id()));
        assertThrows(Conflict.class, () -> act(JP, 5, Operation.EXPORT));
        login(reviewer);
        assertTrue(copies.read(target, JP).deliveries().isEmpty());
        assertThrows(AccessDeniedException.class, () -> copies.download(target, JP, record.id()));
        admin(reviewer, db -> db.sql("delete from copy_review_grant where subject_id = ?")
                .param(reviewer.subjectId()).update());
        assertThrows(AccessDeniedException.class, () -> copies.read(target, JP));
        assertThrows(AccessDeniedException.class, () -> copies.apply(target, request));
        assertThrows(AccessDeniedException.class, () -> act(JP, 5, Operation.CONFIRM));
    }

    private State arrive(long version, UUID runId) {
        return copies.apply(target, new Change(UUID.randomUUID(), JP, version, Operation.LATE, null, runId));
    }

    @Test
    void f30ACompletedRetryKeepsPrecedenceOverALateFirstResult() {
        approved();
        var first = act(JP, 0, Operation.TIMEOUT).runs().getFirst();
        save(JP, 1, MANUAL);
        var retry = new Change(UUID.randomUUID(), JP, 2, Operation.GENERATE, null, null);
        var ready = copies.apply(target, retry);
        assertEquals(ready, copies.apply(target, retry));
        var arrived = arrive(3, first.id());
        assertEquals(2, arrived.runs().size());
        assertEquals(ready.runs().getFirst(), arrived.runs().getFirst());
        assertEquals("READY", arrived.runs().getFirst().status());
        assertEquals("LATE", arrived.runs().getLast().status());
        assertEquals(MANUAL, arrived.draft());
        assertEquals(1, arrived.draftVersion());
        assertThrows(Conflict.class, () -> arrive(4, first.id()));
    }

    @Test
    void f30ChangedEvidenceMakesTheLateResultStaleWithoutReplacingTheManualDraft() {
        approved();
        manualReview(false);
        var first = act(JP, 0, Operation.TIMEOUT).runs().getFirst();
        assertTrue(save(JP, 1, MANUAL).exportReady());
        newLot(List.of("LOT-2"));
        var arrived = arrive(2, first.id());
        assertEquals("STALE", arrived.runs().getFirst().status());
        assertNull(arrived.runs().getFirst().draft());
        assertEquals(MANUAL, arrived.draft());
        assertEquals("[15,32]", line(arrived, "spec").refs().getFirst().value());
        blocked(arrived, "spec");
    }

    @Test
    void f31RevokedContentAuthorityCannotBeRestoredByALateResponse() {
        approved();
        manualReview(false);
        var us = adopt(US);
        assertTrue(us.exportReady());
        assertTrue(adopt(JP).exportReady());
        var delivered = act(JP, 2, Operation.EXPORT).deliveries().getFirst();
        var first = act(JP, 3, Operation.TIMEOUT).runs().getFirst();
        login(auditor);
        var grant = approval(JP, "B1#2");
        reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), grant.version(), imports.read(target).version(),
                grant.rowId(), JP, grant.lot(), ActionType.REVOKE, grant.part(), List.of(Purpose.CONTENT),
                AT, null, "日店文案的上游批准已撤回", grant.id()));
        login(editor);
        var stale = arrive(4, first.id());
        assertEquals("STALE", stale.runs().getFirst().status());
        assertNull(stale.runs().getFirst().draft());
        blocked(stale, "spec");
        assertThrows(Conflict.class, () -> copies.download(target, JP, delivered.id()));
        assertEquals(us, copies.read(target, US));
        var usable = act(US, us.version(), Operation.EXPORT).deliveries().getFirst();
        assertTrue(copies.download(target, US, usable.id()).body().contains(us.draft().spec()));
    }
}
