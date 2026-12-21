package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.advice.AnswerPreview.Conclusion;
import io.github.aiops.workbench.advice.AnswerPreview.Question;
import io.github.aiops.workbench.advice.AnswerPreview.Reply;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.aiops.workbench.ProductFixture.login;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.ASK;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.FIT;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.OUTSIDE;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.QUANTITY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R1aAnswerIT extends R1aFixture {
    private static final String US = "L-US";
    @Autowired AnswerPreview answers;
    @Autowired JdbcClient jdbc;
    @Autowired AccessControl access;
    @Autowired TransactionTemplate transaction;

    private static Question question(String id, Use use) {
        var p = params(id);
        var text = p.has("text") ? p.required("text").asString()
                : p.path("value").asString("") + " " + p.path("unit").asString("");
        return new Question(p.path("map").asString(null), use, null, null,
                p.path("locale").asString("zh-CN"), text.strip());
    }

    private Reply approvedPreview(String id) {
        approved();
        grantBuyer();
        var input = question(id, Use.CURRENT);
        assertEquals("buyer", input(id).required("actor").asString());
        var staff = answers.ask(target, input);
        assertEquals(row("B1#2").id(), staff.basis().decisions().getFirst().rowId());
        login(buyer);
        var reply = answers.askPublic(target, input);
        assertEquals(staff.reply(), reply);
        for (var secret : List.of("INTERNAL-FEE-71", "B1#", "LOT-1", staff.basis().decisions().getFirst().reason(),
                staff.basis().decisions().getFirst().rowId().toString(), auditor.subjectId().toString())) {
            assertFalse(reply.toString().contains(secret));
        }
        return reply;
    }

    private Reply thickness(String id, Conclusion result, String measured) {
        var reply = approvedPreview(id);
        assertEquals(result, reply.conclusion());
        assertTrue(reply.text().contains(measured + " mm"));
        assertTrue(reply.excerpts().getFirst().contains("[15,35] mm"));
        if (result == FIT) assertFalse(reply.conditions().isEmpty());
        return reply;
    }

    private static void asks(Reply reply, String missing) {
        assertEquals(ASK, reply.conclusion());
        assertTrue(reply.excerpts().isEmpty());
        assertTrue(reply.followUp().contains(missing));
    }

    @Test void e04() { thickness("E04", OUTSIDE, "40"); }

    @Test
    void e05() {
        approved();
        var result = answers.ask(target, question("E05", Use.HISTORY));
        assertNull(result.reply());
        assertEquals(FIT, result.internalReply().conclusion());
        assertTrue(result.internalReply().text().contains("40 mm"));
        assertTrue(result.internalReply().excerpts().getFirst().contains("[15,45] mm"));
        assertFalse(result.internalReply().conditions().isEmpty());
        assertEquals(row("A1#2").id(), result.basis().decisions().getFirst().rowId());
    }

    @Test
    void e06() {
        approved();
        var result = answers.ask(target, question("E06", Use.CURRENT));
        asks(result.reply(), "型号");
        assertNull(result.basis());
        assertTrue(result.batches().isEmpty());
    }

    @Test void e07() { asks(approvedPreview("E07"), "厚度"); }
    @Test void e08() { thickness("E08", FIT, "15"); }
    @Test void e09() { thickness("E09", FIT, "35"); }
    @Test void e10() { thickness("E10", OUTSIDE, "35.1"); }
    @Test void e11() { thickness("E11", OUTSIDE, "14.9"); }
    @Test void e12() { assertTrue(thickness("E12", FIT, "35").text().contains("3.5 cm")); }
    @Test void e13() { asks(approvedPreview("E13"), "单位"); }

    private record Other(ObjectKey materials, Identity buyer) {}

    private Other otherMerchant() {
        var listing = context().required("catalog").valueStream()
                .filter(item -> item.required("merchant").asString().equals("m2")).findFirst().orElseThrow();
        var m = new ObjectKey(UUID.randomUUID(), target.storeId(), target.workspace(), target.objectId());
        var shop = new ObjectKey(m.merchantId(), m.storeId(), m.workspace(), UUID.randomUUID());
        var importer = new Identity(m.merchantId(), UUID.randomUUID());
        var reviewer = new Identity(m.merchantId(), UUID.randomUUID());
        var second = new Identity(m.merchantId(), buyer.subjectId());
        var mapping = listing.required("mapping").asString();
        for (var actor : List.of(importer, reviewer, second)) {
            admin(actor, db -> {
                for (var key : List.of(m, shop)) {
                    db.sql("""
                            insert into object_access
                            (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                            select ?, ?, ?, 'PRODUCT', ?, field, op from
                                (values ('SUMMARY'), ('ORIGINAL')) f(field)
                                cross join (values ('READ'),('EDIT'),('MODEL_INPUT'),('REVIEW'),('READ_PUBLIC')) g(op)
                            where (field = 'SUMMARY' or (? and op in ('READ','EDIT','MODEL_INPUT')))
                              and case when ? then op = 'READ_PUBLIC'
                                       when ? then op in ('READ','REVIEW')
                                       else op in ('READ','EDIT','MODEL_INPUT') end
                            """).params(m.merchantId(), actor.subjectId(), key.storeId(), key.objectId(), key.equals(m),
                            actor.equals(second), actor.equals(reviewer)).update();
                }
                if (actor.equals(importer)) {
                    db.sql("""
                            insert into product_listing values (?, ?, 'PRODUCT', ?, ?, ?, ?, 'US', ?, ?)
                            """).params(m.merchantId(), m.storeId(), m.objectId(), mapping, context().required("sku").asString(),
                            listing.required("edition").asString(), shop.storeId(), shop.objectId()).update();
                }
            });
        }
        login(importer);
        var raw = imports.submit(m, new FactImports.Upload(UUID.randomUUID(), 0, "local.txt",
                Format.TEXT, guide("X1"), null)).batches().getFirst().rows().getFirst();
        assertEquals(FactImports.Outcome.UNMATCHED, raw.outcome());
        assertEquals(listing.required("source_ref").asString(), raw.recordKey());
        // This source omits the edition. An operator supplies the authorized local mapping and a synthetic lot.
        String lot = "SAMPLE-LOT";
        var corrected = imports.submit(m, new FactImports.Upload(UUID.randomUUID(), 1, "match.txt", Format.MANUAL,
                String.join(" | ", raw.recordKey(), mapping, lot, raw.raw()), raw.id()));
        var row = corrected.candidates().getFirst();
        assertEquals(raw.id(), row.previousId());
        assertEquals(raw.recordKey(), row.recordKey());
        assertEquals(raw.documentId(), row.documentId());
        assertEquals("X", row.variant());
        login(reviewer);
        var at = OffsetDateTime.parse(context().required("clock").asString());
        reviews.decide(m, new FactReviews.Change(UUID.randomUUID(), 0, corrected.version(), row.id(), mapping, lot,
                ActionType.APPROVE, Part.FULL, List.of(Purpose.ANSWER), at, null, "已核对第二商家的说明书", null));
        supply.update(m, new FactSupply.Change(UUID.randomUUID(), 0, mapping, List.of(lot), at, null, row.id(),
                "第二商家独立供货登记"));
        var audit = answers.ask(m, question("E17", Use.CURRENT));
        assertEquals(row.id(), audit.basis().decisions().getFirst().rowId());
        return new Other(m, second);
    }

    @Test
    void e16() {
        approved();
        grantBuyer();
        var other = otherMerchant();
        var request = question("E16", Use.CURRENT);
        assertEquals("m2", params("E16").required("requested_merchant").asString());
        login(buyer);
        var denied = assertThrows(AccessDeniedException.class, () -> answers.askPublic(other.materials(), request));
        var missing = assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, request));
        assertEquals(denied.getMessage(), missing.getMessage());
        assertFalse(denied.getMessage().contains(request.mapping()));
        assertEquals(OUTSIDE, answers.askPublic(target, question("E04", Use.CURRENT)).conclusion());
    }

    @Test
    void e17() {
        var other = otherMerchant();
        login(other.buyer());
        var reply = answers.askPublic(other.materials(), question("E17", Use.CURRENT));
        assertEquals(FIT, reply.conclusion());
        assertTrue(reply.excerpts().getFirst().contains("[18,55] mm"));
        assertFalse(reply.toString().contains("B1"));
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, question("E04", Use.CURRENT)));
    }

    @Test
    void e28() {
        conflict();
        grantBuyer();
        assertTrue(row("B1#2").conflict() && row("S1#2").conflict());
        assertTrue(row("S1#2").raw().contains("INTERNAL-FEE-71"));
        login(buyer);
        var pending = answers.askPublic(target, question("E28", Use.CURRENT));
        asks(pending, "核实");
        assertFalse(pending.toString().contains("INTERNAL-FEE-71"));
    }

    @Test
    void e29() {
        var reply = thickness("E29", OUTSIDE, "40");
        assertTrue(reply.text().contains("outside"));
    }

    @Test
    void e30() {
        approved();
        var result = answers.ask(target, question("E30", Use.CURRENT));
        var reply = result.reply();
        assertEquals(FIT, reply.conclusion());
        assertTrue(reply.text().contains("35 mm"));
        assertTrue(reply.conditions().getFirst().contains("縁") && reply.conditions().getFirst().contains("スペース"));
        assertTrue(reply.excerpts().getFirst().contains("[15,35] mm"));
        assertEquals(row("B1#2").id(), result.basis().decisions().getFirst().rowId());
    }

    @Test
    void e31() {
        var reply = approvedPreview("E31");
        asks(reply, "one exact");
        assertTrue(reply.text().contains("30 mm is within") && reply.text().contains("40 mm is outside"));
    }

    @Test
    void f06() {
        assertTrue(input("F06").required("scenario").asString().contains("两盒"));
        var ledger = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 0, "packing.csv",
                Format.CSV, """
                record,mapping,lot,attribute,value,unit,level
                small,L-BOX,新包装,quantity,2,枚,box
                large,L-BOX,旧包装,quantity,4,枚,box
                unclear,L-BOX,包装待核,quantity,4,枚,
                """, null));
        login(auditor);
        long version = 0;
        assertEquals(3, ledger.candidates().size());
        for (var row : ledger.candidates()) {
            var proposal = new FactReviews.Change(UUID.randomUUID(), version, ledger.version(), row.id(),
                    "L-BOX", row.lot(), ActionType.APPROVE, Part.FULL, List.of(Purpose.ANSWER),
                    OffsetDateTime.parse(context().required("clock").asString()), null, "仅限每盒", null);
            if (row.recordKey().equals("unclear")) {
                assertTrue(row.level().isEmpty() && row.warning().contains("每盒"));
                assertThrows(IllegalArgumentException.class, () -> reviews.decide(target, proposal));
            } else {
                reviews.decide(target, proposal);
                version++;
            }
        }
        login(editor);
        var packaging = catalog.proofs(target).stream().filter(p -> p.mapping().equals("L-BOX")).toList();
        assertEquals(2, packaging.size());
        assertTrue(packaging.stream().map(p -> p.lot()).toList().containsAll(List.of("新包装", "旧包装")));
        for (var proof : packaging) {
            var request = new Question("L-BOX", Use.OWNED, proof.id(), null, "zh-CN", "两盒");
            var reply = answers.ask(target, request).reply();
            assertEquals(QUANTITY, reply.conclusion());
            assertEquals(proof.lot().equals("新包装") ? "每盒 2 枚，2 盒共 4 枚。" : "每盒 4 枚，2 盒共 8 枚。", reply.text());
            asks(answers.ask(target, new Question("L-BOX", Use.OWNED, proof.id(), null, null, "2")).reply(), "盒");
        }
        asks(answers.ask(target, new Question("L-BOX", Use.OWNED, null, null, null, "两盒")).reply(), "包装");
    }

    @Test
    void publicScopeCannotOpenTheStaffLedgerOrChooseProofAndReplayTime() {
        approved();
        grantBuyer();
        var request = question("E04", Use.CURRENT);
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, request));
        login(buyer);
        assertEquals(OUTSIDE, answers.askPublic(target, request).conclusion());
        assertThrows(AccessDeniedException.class, () -> answers.ask(target, request));
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        assertThrows(AccessDeniedException.class, () -> reviews.read(target, US));
        assertThrows(AccessDeniedException.class, () -> revisions.history(target));
        assertThrows(AccessDeniedException.class, () -> catalog.proofs(target));
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, question("E30", Use.CURRENT)));
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, question("E05", Use.HISTORY)));
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target,
                new Question(US, Use.OWNED, UUID.randomUUID(), null, null, "35 mm")));
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target,
                new Question(US, Use.CURRENT, null, OffsetDateTime.now().minusDays(1), null, "35 mm")));
        transaction.executeWithoutResult(tx -> {
            access.require(target, Field.SUMMARY, Action.READ_PUBLIC);
            for (var table : List.of("import_row", "product_listing", "product_proof", "fact_decision",
                    "fact_grant", "review_authority", "supply_event", "supply_window", "staff_trust")) {
                assertEquals(0, jdbc.sql("select count(*) from " + table).query(Integer.class).single(), table);
            }
            for (var view : List.of("current_approved", "current_supply", "available_evidence", "trusted_decision")) {
                assertFalse(jdbc.sql("select has_table_privilege(?, 'SELECT')").param(view)
                        .query(Boolean.class).single(), view);
            }
        });
        admin(buyer, db -> db.sql("delete from object_access where operation='READ_PUBLIC' and object_id <> ?")
                .param(target.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> answers.askPublic(target, request));
    }
}
