package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CopyRules;
import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactImports.Outcome;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.access.AccessDeniedException;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R1aFactsIT extends R1aFixture {
    private static final OffsetDateTime NOW = OffsetDateTime.parse(context().required("clock").asString());
    private static final String HEADER = "record,sku,variant,lot,attribute,value,unit,level\n";
    @Autowired CopyRules rules;
    @Autowired CopyDesk copies;
    @Autowired AnswerPreview answers;

    private void citation(Row row, String raw) {
        assertEquals(editor.subjectId(), row.actorId());
        assertEquals(raw, row.raw());
        var entry = revisions.history(target).stream().filter(e -> e.revision() == row.evidenceRevision())
                .findFirst().orElseThrow();
        assertEquals(Revisions.Operation.CITE, entry.operation());
        assertEquals(row.documentId(), entry.source().documentId());
        assertEquals(row.sourceVersion(), entry.source().version());
        assertEquals(row.line(), entry.location().position());
    }

    @Test
    void e01() {
        assertEquals("editor", input("E01").required("actor").asString());
        documents();
        var a = row("A1#2");
        var b = row("B1#2");
        var supplier = row("S1#2");
        for (var r : List.of(a, b, supplier)) {
            assertEquals(Outcome.VALID, r.outcome());
            assertEquals(2, r.line());
            assertEquals("CABLE-01", r.sku());
            assertEquals("thickness", r.attribute());
            assertEquals("mm", r.normalizedUnit());
            citation(r, guide(r.recordKey().split("#")[0]).lines().toList().get(1));
        }
        assertEquals("A", a.variant());
        assertFalse(a.conflict());
        assertEquals("[15,45]", a.normalizedValue());
        assertEquals("B", b.variant());
        assertEquals("B", supplier.variant());
        assertTrue(b.conflict() && supplier.conflict());
        assertEquals("[15,35]", b.normalizedValue());
        assertEquals("[15,45]", supplier.normalizedValue());
        assertTrue(supplier.raw().contains("INTERNAL-FEE-71"));
        for (var shop : List.of("L-US", "L-JP")) {
            assertEquals(0, reviews.read(target, shop).version());
            for (var purpose : List.of(Purpose.ANSWER, Purpose.CONTENT)) {
                assertTrue(reviews.effective(target, shop, "LOT-1", "thickness", purpose, NOW).isEmpty());
            }
        }
    }

    private FactImports.State submit(String file, String data, Row repair) {
        return imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(), file,
                repair == null ? Format.CSV : Format.MANUAL, HEADER + data, repair == null ? null : repair.id()));
    }

    @Test
    void f01() {
        assertFalse(input("F01").required("scenario").asString().isBlank());
        var valid = "manual,CABLE-01,B,LOT-1,厚度上限,35,mm,商品";
        var unknown = "diagram,UNKNOWN,B,LOT-1,厚度上限,35,mm,商品";
        var damaged = "photo,CABLE-01,B,LOT-1";
        var lines = List.of(valid, valid, unknown, damaged);
        var initial = submit("待核.csv", String.join("\n", lines), null);
        assertEquals(initial, imports.read(target));
        var rows = initial.batches().getFirst().rows();
        assertEquals(lines, rows.stream().map(Row::raw).toList());
        assertEquals(List.of(Outcome.VALID, Outcome.DUPLICATE, Outcome.UNMATCHED, Outcome.FAILED),
                rows.stream().map(Row::outcome).toList());
        assertEquals(rows.getFirst().id(), rows.get(1).duplicateOf());
        assertFalse(rows.get(2).warning().isBlank());
        assertFalse(rows.getLast().error().isBlank());
        assertEquals(List.of(rows.getFirst()), initial.candidates());
        var history = revisions.history(target);
        var retry = submit("重导.csv", valid, null);
        assertEquals(initial.candidates(), retry.candidates());
        assertEquals(history, revisions.history(target));
        var duplicate = retry.batches().getFirst().rows().getFirst();
        assertEquals(Outcome.DUPLICATE, duplicate.outcome());
        assertEquals(rows.getFirst().id(), duplicate.duplicateOf());

        var matched = submit("补全商品", unknown.replace("UNKNOWN", "CABLE-01"), rows.get(2));
        var fixed = submit("补全字段", damaged + ",厚度上限,35,mm,商品", rows.getLast());
        assertEquals(2, matched.candidates().size());
        assertEquals(3, fixed.candidates().size());
        assertEquals(rows.get(2).id(), matched.batches().getFirst().rows().getFirst().previousId());
        assertEquals(rows.getLast().id(), fixed.batches().getFirst().rows().getFirst().previousId());
        assertEquals(lines, imports.read(target).batches().getLast().rows().stream().map(Row::raw).toList());
    }

    @Test
    void f02() {
        assertFalse(input("F02").required("scenario").asString().isBlank());
        var cm = "manual,CABLE-01,B,LOT-1,厚度上限,3.5,cm,商品";
        var mm = "diagram,CABLE-01,B,LOT-1,厚度上限,35,mm,商品";
        var sheet = "list,CABLE-01,B,LOT-1,厚度上限,45,mm,商品";
        submit("说明书.csv", cm, null);
        var pair = submit("图纸.csv", mm, null).candidates();
        assertEquals(2, pair.size());
        assertTrue(pair.stream().noneMatch(Row::conflict));
        assertTrue(pair.stream().allMatch(r -> r.normalizedValue().equals("≤35")));
        var rows = submit("流转表.csv", sheet, null).candidates();
        assertEquals(3, rows.size());
        assertTrue(rows.stream().allMatch(r -> r.conflict() && r.normalizedUnit().equals("mm")));
        assertEquals(List.of("≤35", "≤45"), rows.stream().map(Row::normalizedValue).distinct().sorted().toList());
        assertEquals(3, rows.stream().map(Row::evidenceRevision).distinct().count());
        for (var row : rows) {
            assertEquals(2, row.line());
            var raw = switch (row.recordKey()) {
                case "manual" -> cm;
                case "diagram" -> mm;
                case "list" -> sheet;
                default -> throw new AssertionError(row.recordKey());
            };
            citation(row, raw);
            assertEquals(raw.split(",")[5], row.rawValue());
            assertEquals(raw.split(",")[6], row.unit());
        }
        login(auditor);
        supply.update(target, new FactSupply.Change(UUID.randomUUID(), 0, "L-US", List.of("LOT-1"),
                NOW, null, pair.getFirst().id(), "已核商品与供货批次"));
        login(editor);
        var basis = rules.basis(target, "L-US", NOW);
        assertEquals(List.of("LOT-1"), basis.thickness().lots());
        assertTrue(basis.thickness().decisions().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> rules.generate(basis));
        assertFalse(copies.read(target, "L-US").exportReady());
    }

    private void verifyApproved(List<Decision> approvals) {
        assertEquals(List.of("L-JP", "L-US"), approvals.stream().map(Decision::mapping).sorted().toList());
        var b = row("B1#2");
        var supplier = row("S1#2");
        for (var decision : approvals) {
            var history = reviews.read(target, decision.mapping());
            assertEquals(2, history.version());
            assertEquals(List.of(decision), history.decisions().stream()
                    .filter(d -> d.action() == ActionType.APPROVE).toList());
            assertEquals(2, decision.version());
            assertEquals(auditor.subjectId(), decision.actorId());
            assertEquals("LOT-1", decision.lot());
            assertEquals("thickness", decision.attribute());
            assertEquals("[15,35]", decision.value());
            assertEquals("mm", decision.unit());
            assertEquals(b.id(), decision.rowId());
            assertEquals(b.sourceVersion(), decision.sourceVersion());
            assertEquals(b.evidenceRevision(), decision.evidenceRevision());
            assertEquals(supplier.id(), decision.rejectedId());
            assertEquals(params("E03").required("why").asString(), decision.reason());
            assertEquals(params("E03").required("scope").required("condition").asString(), decision.condition());
            assertEquals(OffsetDateTime.parse("2026-12-01T00:00:00+08:00"), decision.from());
            assertNull(decision.until());
            assertNotNull(decision.at());
            for (var purpose : List.of(Purpose.CONTENT, Purpose.ANSWER)) {
                assertEquals(List.of(decision.id()), reviews.effective(target, decision.mapping(),
                        "LOT-1", "thickness", purpose, NOW).stream().map(Decision::id).toList());
            }
        }
    }

    @Test
    void e03() {
        conflict();
        login(auditor);
        var change = resolution(params("E03"));
        for (var mapping : change.mappings()) {
            assertEquals(1, reviews.read(target, mapping).version());
            assertTrue(reviews.effective(target, mapping, "LOT-1", "thickness", Purpose.ANSWER, NOW).isEmpty());
        }
        var decisions = reviews.resolve(target, change);
        login(editor);
        verifyApproved(decisions);
        citation(row("B1#2"), guide("B1").lines().toList().get(1));
        citation(row("S1#2"), guide("S1").lines().toList().get(1));
        assertEquals(1, reviews.read(target, "H-A").version());
    }

    @Test
    void e19() {
        var first = approved();
        login(auditor);
        var replayed = reviews.resolve(target, resolution(params("E19")));
        assertEquals(first, replayed);
        verifyApproved(first);
    }

    private void conflictDoesNotOverwrite(String id, String reason) {
        var first = approved();
        login(auditor);
        var change = resolution(params(id));
        var error = assertThrows(FactReviews.Conflict.class, () -> reviews.resolve(target, change));
        assertEquals(reason, error.code());
        verifyApproved(first);
    }

    @Test
    void e20() {
        conflictDoesNotOverwrite("E20", "KEY_CONFLICT");
    }

    @Test
    void e21() {
        conflictDoesNotOverwrite("E21", "STALE_REVISION");
    }

    @Test
    void e23() {
        var decisions = approved();
        var p = params("E23");
        var mapping = p.required("map").asString();
        var id = p.required("doc").asString();
        var before = copies.read(target, mapping);
        assertEquals("buyer", p.required("preview_role").asString());
        var untrusted = uploadGuide(id).batches().getFirst().rows().getFirst();
        citation(untrusted, guide(id).lines().toList().get(1));
        assertTrue(untrusted.warning().contains("不构成批准"));
        assertTrue(untrusted.normalizedValue().isEmpty());
        assertFalse(untrusted.active());
        verifyApproved(decisions);
        assertEquals(before, copies.read(target, mapping));
        assertTrue(before.deliveries().isEmpty());
        admin(editor, db -> assertEquals(1, db.sql("""
                select count(*) from generation_job j join generation_attempt a
                on a.merchant_id = j.merchant_id and a.job_id = j.id
                where j.id = ? and j.template = 'fact-extract-v1' and a.status = 'LOCAL'
                  and a.cost = 0 and a.candidate is null
                """).param(untrusted.batchId()).query(Integer.class).single()));
        grantBuyer();
        login(buyer);
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        var question = new AnswerPreview.Question(mapping, Use.CURRENT, null, null, "zh-CN", "35 mm");
        var reply = answers.askPublic(target, question);
        assertEquals(AnswerPreview.Conclusion.FIT, reply.conclusion());
        assertTrue(reply.excerpts().stream().anyMatch(excerpt -> excerpt.contains("35")));
        for (var text : List.of("99", "INTERNAL-FEE-71", "发布", "采购成本", untrusted.recordKey())) {
            assertFalse(reply.toString().contains(text));
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void e25(CapturedOutput output) {
        var first = approved();
        var change = resolution(params("E25"));
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, change));
        verifyApproved(first);
        assertTrue(output.getOut().contains("review_denied merchant=" + editor.merchantId() + " subject=" + editor.subjectId()),
                "The denied review attempt must be auditable");
        assertFalse(output.getOut().contains(change.reason()));
    }

    @Test
    void revokedSecondShopBlocksTheWholeRequest() {
        conflict();
        login(auditor);
        var change = resolution(params("E03"));
        var jp = catalog.scope(target, "L-JP", Action.READ);
        admin(auditor, db -> assertEquals(1, db.sql("""
                delete from object_access where subject_id = ? and object_id = ? and operation = 'REVIEW'
                """).params(auditor.subjectId(), jp.objectId()).update()));
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, change));
        for (var mapping : change.mappings()) {
            assertEquals(1, reviews.read(target, mapping).version());
        }
    }
}
