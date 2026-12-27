package io.github.aiops.workbench;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.advice.AnswerPreview.Conclusion;
import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CopyDesk.Operation;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CutoverChecklist;
import io.github.aiops.workbench.content.CutoverChecklist.Action;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** Step only the server clock. The client cannot backdate a delivery or override shop permissions. */
class R1aCutoverIT extends R1aFixture {
    private static final String US = "L-US", JP = "L-JP";
    @Autowired CopyDesk copies;
    @Autowired AnswerPreview answers;
    @Autowired Assignments tasks;
    @MockitoBean Clock clock;

    private void at(OffsetDateTime time) {
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenReturn(time.toInstant());
    }

    private CopyDesk.State deliver(String mapping) {
        var draft = US.equals(mapping)
                ? new Draft("Model B cable organizer", "", "Fits desk thicknesses of 15–35 mm.",
                    "Check the edge profile, underside and clearance.")
                : new Draft("デスク用ケーブルホルダー B型", "", "天板厚15〜35 mmに対応。",
                    "天板の縁、裏面の構造、取り付けスペースもご確認ください。");
        copies.apply(target, new CopyDesk.Change(UUID.randomUUID(), mapping, 0, Operation.SAVE, draft, null));
        var saved = copies.apply(target, new CopyDesk.Change(UUID.randomUUID(), mapping, 1, Operation.EXPORT, null, null));
        assertTrue(copies.download(target, mapping, saved.deliveries().getFirst().id()).body().contains(draft.spec()));
        return saved;
    }

    private void prepare(OffsetDateTime time) {
        at(time);
        approved();
        admin(editor, db -> db.sql("insert into copy_policy values (?, false)").param(editor.merchantId()).update());
    }

    private void schedule(String shop, OffsetDateTime effective, OffsetDateTime switchAt) {
        uploadGuide("B2");
        var batch = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(),
                "stock-change.csv", FactParser.Format.CSV, "record,mapping,lot,attribute,value\nshipment,"
                + shop + ",LOT-2,note,新批到货", null));
        login(auditor);
        var prior = reviews.read(target, shop);
        assertEquals(2, prior.version());
        reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), prior.version(), batch.version(),
                row("B2#2").id(), shop, "LOT-2", FactReviews.ActionType.APPROVE, FactReviews.Part.FULL,
                List.of(Purpose.CONTENT, Purpose.ANSWER), effective, null, "仅新批厚度变化，沿用其他安装限制", null));
        supply.update(target, new FactSupply.Change(UUID.randomUUID(), 1, shop, List.of("LOT-2"), switchAt, null,
                batch.batches().getFirst().rows().getFirst().id(), "确认新批起供时间"));
        login(editor);
    }

    private void check(String mapping, OffsetDateTime time, Use use, UUID proof, Conclusion outcome, String ref, String value) {
        var answer = answers.ask(target, new AnswerPreview.Question(mapping, use, proof, time, "zh-CN", "35 mm"));
        if (use == Use.HISTORY) assertNull(answer.reply());
        var reply = use == Use.HISTORY ? answer.internalReply() : answer.reply();
        assertEquals(outcome, reply.conclusion());
        assertEquals(1, answer.basis().decisions().size());
        var decision = answer.basis().decisions().getFirst();
        assertEquals(row(ref).id(), decision.rowId());
        assertEquals(value, decision.value());
        if (outcome == Conclusion.FIT) assertFalse(reply.conditions().isEmpty());
    }

    private void blocked(CopyDesk.State old) {
        var mapping = old.mapping();
        var current = copies.read(target, mapping);
        assertFalse(current.exportReady());
        assertEquals(List.of("spec"), current.deliveries().getFirst().affectedFields());
        assertThrows(CopyDesk.Conflict.class,
                () -> copies.download(target, mapping, old.deliveries().getFirst().id()));
        assertThrows(CopyDesk.Conflict.class, () -> copies.apply(target, new CopyDesk.Change(
                UUID.randomUUID(), mapping, current.version(), Operation.EXPORT, null, null)));
        assertEquals(current.version(), copies.read(target, mapping).version());
    }

    @Test
    void checklistUsesSupplyInstantAndNeverRewritesEitherShop() {
        var now = OffsetDateTime.parse(context().required("clock").asString());
        prepare(now);
        var us = deliver(US);
        deliver(JP);
        var jp = copies.read(target, JP);
        var switchAt = now.plusMinutes(6);
        schedule(US, now.plusMinutes(5), switchAt);
        at(switchAt.minusSeconds(30));
        var before = copies.cutover(target);
        assertEquals(2, before.shops().size());
        assertEquals(8, before.shops().stream().flatMap(s -> s.rows().stream())
                .filter(r -> r.action() == Action.KEEP).count());
        at(switchAt);
        var after = copies.cutover(target);
        var first = after.shops().getFirst();
        assertEquals(US, first.listing().mapping());
        assertEquals(List.of("LOT-2"), first.supply().lots());
        assertEquals(switchAt.toInstant(), first.supply().from().toInstant());
        assertEquals(List.of(Action.KEEP, Action.KEEP, Action.CHANGE, Action.KEEP),
                first.rows().stream().map(CutoverChecklist.Row::action).toList());
        var spec = first.rows().get(2);
        assertEquals("spec", spec.field());
        assertEquals("[15,35]", spec.saved().getFirst().value());
        assertEquals("[15,32]", spec.current().getFirst().value());
        assertEquals(us.draft().spec(), spec.text());
        assertEquals(before.shops().getLast(), after.shops().getLast());
        assertEquals(jp, copies.read(target, JP));
        assertEquals(us.version(), copies.read(target, US).version());
        assertEquals(us.draft(), copies.read(target, US).draft());
    }

    @Test
    void missingOrMixedEvidenceCannotAuthorizeAReplacement() {
        var now = OffsetDateTime.parse(context().required("clock").asString());
        prepare(now);
        assertTrue(copies.cutover(target).shops().stream().flatMap(s -> s.rows().stream())
                .allMatch(r -> r.action() == Action.NEEDS_EVIDENCE));
        deliver(US);
        schedule(US, now, now.plusMinutes(1));
        login(auditor);
        var window = supply.read(target, US).windows().getLast();
        supply.update(target, new FactSupply.Change(UUID.randomUUID(), 2, US, List.of("LOT-1", "LOT-2"),
                now.plusMinutes(2), null, window.evidenceId(), "旧批和新批同时供货"));
        login(editor);
        at(now.plusMinutes(3));
        var shop = copies.cutover(target).shops().getFirst();
        assertEquals(Action.NEEDS_EVIDENCE, shop.rows().get(2).action());
        assertEquals(Action.KEEP, shop.rows().getFirst().action());
        var grant = catalog.scope(target, JP, io.github.aiops.workbench.security.AccessControl.Action.READ);
        admin(editor, db -> db.sql("delete from object_access where object_id=? and operation='READ'")
                .param(grant.objectId()).update());
        assertEquals(List.of(US), copies.cutover(target).shops().stream().map(s -> s.listing().mapping()).toList());
    }

    @Test
    void e22USReplacementDoesNotChangeJapanOldOrdersOrInternalHistory() {
        var steps = params("E22");
        var approval = steps.required("approval");
        prepare(OffsetDateTime.parse(context().required("clock").asString()));
        var us = deliver(US);
        var jp = deliver(JP);
        var id = jp.deliveries().getFirst().id();
        var original = copies.download(target, JP, id);
        at(OffsetDateTime.parse(approval.required("approved_at").asString()));
        var switchAt = OffsetDateTime.parse(steps.required("stock_at").asString());
        schedule(US, OffsetDateTime.parse(approval.required("scope").required("effective_from").asString()), switchAt);
        var readAt = OffsetDateTime.parse(steps.required("read_at").asString());
        at(readAt);
        blocked(us);
        check(US, readAt, Use.CURRENT, null, Conclusion.OUTSIDE, "B2#2", "[15,32]");
        check(JP, readAt, Use.CURRENT, null, Conclusion.FIT, "B1#2", "[15,35]");
        assertEquals(original, copies.download(target, JP, id));
        var old = catalog.proofs(target).stream().filter(p -> p.mapping().equals(US) && p.lot().equals("LOT-1"))
                .findFirst().orElseThrow();
        check(US, readAt, Use.OWNED, old.id(), Conclusion.FIT, "B1#2", "[15,35]");
        check("H-A", readAt, Use.HISTORY, null, Conclusion.FIT, "A1#2", "[15,45]");
    }

    @Test
    void f05OnlyThicknessNeedsReviewAndBothEntrancesLeadToTheSameAssignment() {
        var now = OffsetDateTime.parse(context().required("clock").asString());
        prepare(now);
        var peer = new Identity(editor.merchantId(), UUID.randomUUID());
        provision(peer);
        var deadline = now.plusHours(2).toInstant();
        tasks.initialize(target, editor.subjectId(), deadline, true);
        var lot = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(),
                "finish.csv", FactParser.Format.CSV,
                "record,mapping,lot,attribute,value,level\nfinish,L-JP,LOT-1,color,黑色,product\n", null));
        login(auditor);
        reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), 2, lot.version(),
                lot.candidates().stream().filter(r -> r.recordKey().equals("finish")).findFirst().orElseThrow().id(),
                JP, "LOT-1", FactReviews.ActionType.APPROVE, FactReviews.Part.FULL,
                List.of(Purpose.CONTENT), now, null, "旧批外观已核对", null));
        login(editor);
        var us = deliver(US);
        var color = copies.apply(target, new CopyDesk.Change(UUID.randomUUID(), JP, 0, Operation.SAVE,
                new Draft("ケーブルホルダー B型", "カラーはブラックです。", "", ""), null));
        assertTrue(color.exportReady());
        schedule(US, now, now.plusMinutes(6));
        at(now.plusMinutes(7));
        blocked(us);
        assertEquals(color, copies.read(target, JP));
        tasks.initialize(target, editor.subjectId(), deadline, true);
        assertEquals(List.of(tasks.get(target)), tasks.visible());
        tasks.transfer(target, peer.subjectId(), new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.HANDOFF));
        login(peer);
        var task = tasks.get(target);
        assertEquals(List.of(task), tasks.visible());
        assertEquals(peer.subjectId(), task.ownerId());
        assertEquals(deadline, task.dueAt());
        assertEquals(2, tasks.history(target).size());
        assertEquals(List.of("spec"), copies.read(target, US).deliveries().getFirst().affectedFields());
        assertTrue(copies.read(target, JP).exportReady());
    }

    @Test
    void f26JapanUsesTheSameMidnightForTheAnswerAndDelivery() {
        var approved = OffsetDateTime.parse("2026-12-20T10:00:00+09:00");
        var midnight = OffsetDateTime.parse("2026-12-21T00:00:00+09:00");
        prepare(approved);
        schedule(JP, approved, midnight);
        var before = midnight.minusSeconds(1);
        at(before);
        check(JP, before, Use.CURRENT, null, Conclusion.FIT, "B1#2", "[15,35]");
        var old = deliver(JP);
        assertEquals(before.toInstant(), old.deliveries().getFirst().at());
        at(midnight);
        check(JP, midnight, Use.CURRENT, null, Conclusion.OUTSIDE, "B2#2", "[15,32]");
        blocked(old);
        check("H-A", midnight, Use.HISTORY, null, Conclusion.FIT, "A1#2", "[15,45]");
    }
}
