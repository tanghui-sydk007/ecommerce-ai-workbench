package io.github.aiops.workbench;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactImports.Conflict;
import io.github.aiops.workbench.facts.FactImports.Outcome;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.facts.FactImports.Upload;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class FactImportsIT {
    private static final String HEADER = "record,sku,variant,lot,attribute,value,unit,level,qualifiers\n";
    private static final String FIRST = "guide,CABLE-01,B,lot1,thickness,3.5,cm,product,";
    private static final String MIXED = HEADER + FIRST + "\n" + FIRST + "\n" + """
            photo,CABLE-01,B,lot1,thickness,35,mm,product,
            old,CABLE-01,A,lot1,thickness,45,mm,product,
            supplier,CABLE-01,B,lot2,thickness,15.5,mm,product,
            carton,REFILL-01,盒装,X,quantity,4,枚,box,
            order,REFILL-01,盒装,X,quantity,8,枚,order,
            unit,CABLE-01,B,lot1,thickness,99,,product,
            negative,CABLE-01,B,lot1,thickness,40,mm,product,不支持
            claim,CABLE-01,B,lot1,thickness,60,mm,product,已审核
            unknown,CABLE-01,,lot1,thickness,35,mm,product,
            broken,row
            """;
    private final Identity alice = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity bob = new Identity(alice.merchantId(), UUID.randomUUID());
    private final ObjectKey target = new ObjectKey(alice.merchantId(), UUID.randomUUID(),
            Workspace.PRODUCT, UUID.randomUUID());

    @Autowired FactImports imports;
    @Autowired Revisions revisions;
    @Autowired AccessControl access;
    @Autowired Flyway flyway;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;

    private static Upload csv(long version, String body) {
        return new Upload(UUID.randomUUID(), version, "商品.csv", Format.CSV, body, null);
    }

    private static Upload repair(long version, Row row, String body) {
        return new Upload(UUID.randomUUID(), version, "补交", Format.MANUAL, HEADER + body, row.id());
    }

    private static void login(Identity actor) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    private void provision(Identity actor, boolean originalRead, boolean model) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(actor.merchantId().toString(), actor.subjectId().toString())
                    .query((rs, row) -> rs.getString(1)).single();
            admin.sql("delete from object_access where store_id = ? and object_id = ?")
                    .params(target.storeId(), target.objectId()).update();
            admin.sql("""
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select ?, ?, ?, 'PRODUCT', ?, field, op from (values
                        ('SUMMARY', 'READ', true), ('SUMMARY', 'EDIT', true),
                        ('ORIGINAL', 'EDIT', true), ('ORIGINAL', 'READ', ?),
                        ('SUMMARY', 'MODEL_INPUT', true), ('ORIGINAL', 'MODEL_INPUT', ?)
                    ) as rules(field, op, allowed) where allowed
                    """).params(actor.merchantId(), actor.subjectId(), target.storeId(), target.objectId(),
                    originalRead, model).update();
        });
    }

    @BeforeEach
    void start() {
        provision(alice, true, true);
        login(alice);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void mixedFileKeepsEveryAttemptAndOnlyComparableValuesConflict() {
        var upload = csv(0, MIXED);
        long start = System.nanoTime();
        var initial = imports.submit(target, upload);
        long elapsed = System.nanoTime() - start;
        assertEquals(initial, imports.read(target));
        assertEquals(initial, imports.submit(target, upload));
        assertEquals(9, initial.candidates().size());
        assertTrue(initial.candidates().stream().noneMatch(Row::conflict));
        var batch = initial.batches().getFirst();
        var rows = batch.rows();
        assertEquals(12, rows.size());
        assertEquals(1, batch.version());
        assertEquals(alice.subjectId(), batch.actorId());
        assertEquals("3.5", rows.getFirst().rawValue());
        assertEquals("35", rows.getFirst().normalizedValue());
        assertEquals("35", rows.get(2).normalizedValue());
        assertEquals("15.5", rows.get(4).normalizedValue());
        assertEquals(Outcome.DUPLICATE, rows.get(1).outcome());
        assertEquals(rows.getFirst().id(), rows.get(1).duplicateOf());
        assertEquals(rows.getFirst().evidenceRevision(), rows.get(1).evidenceRevision());
        assertTrue(rows.subList(7, 10).stream().allMatch(r -> !r.warning().isEmpty() && r.normalizedValue().isEmpty()));
        assertEquals(Outcome.UNMATCHED, rows.get(10).outcome());
        assertEquals(Outcome.FAILED, rows.getLast().outcome());
        assertFalse(rows.getLast().error().isBlank());
        var history = revisions.history(target);
        assertEquals(22, history.size());
        for (var row : rows) {
            assertEquals(MIXED.lines().toList().get(row.line() - 1), row.raw());
            var source = history.get((int) row.evidenceRevision() - 1);
            assertEquals(Revisions.Operation.CITE, source.operation());
            assertEquals(row.documentId(), source.source().documentId());
            assertEquals(row.sourceVersion(), source.source().version());
            if (row.active()) assertEquals(row.line(), source.location().position());
        }
        var duplicate = imports.submit(target, csv(1, MIXED));
        assertEquals(initial.candidates(), duplicate.candidates());
        assertTrue(duplicate.batches().getFirst().rows().stream().allMatch(r -> r.outcome() == Outcome.DUPLICATE));
        assertEquals(history, revisions.history(target));
        var changed = imports.submit(target, csv(2, MIXED.replace("photo,CABLE-01,B,lot1,thickness,35",
                "photo,CABLE-01,B,lot1,thickness,36")));
        assertEquals(2, changed.candidates().stream().filter(Row::conflict).count());
        var latest = changed.batches().getFirst().rows().get(2);
        assertEquals(rows.get(2).documentId(), latest.documentId());
        assertEquals(rows.get(2).id(), latest.previousId());
        assertEquals(2, latest.sourceVersion());
        assertFalse(changed.batches().getLast().rows().get(2).current());
        assertEquals(changed.candidates(), imports.submit(target, csv(3, MIXED)).candidates());
        assertEquals(24, revisions.history(target).size());
        transaction.executeWithoutResult(status -> {
            imports.read(target);
            assertEquals(2, jdbc.sql("""
                    select count(*) from generation_attempt a join generation_job j
                    on j.merchant_id = a.merchant_id and j.id = a.job_id
                    where a.status = 'LOCAL' and a.cost = 0 and j.template = 'fact-extract-v1'
                    """).query(Integer.class).single());
        });
        System.out.printf("Fact import 12 rows %.3f ms, duplicates 1 then 12, misplaced candidate citations 0/9%n",
                elapsed / 1e6);
    }

    @Test
    void sameBatchCorrectionKeepsBothCitationsAndRejectsMixedOwners() {
        var body = HEADER + FIRST + "\n" + FIRST.replace("3.5", "3.6") + "\n" + FIRST;
        var state = imports.submit(target, csv(0, body));
        var rows = state.batches().getFirst().rows();
        assertEquals(List.of(rows.get(1)), state.candidates());
        assertEquals(rows.getFirst().id(), rows.get(1).previousId());
        assertEquals(rows.getFirst().id(), rows.getLast().duplicateOf());
        assertEquals(2, rows.getLast().evidenceRevision());
        var history = revisions.history(target);
        assertEquals(4, history.size());
        assertEquals(Revisions.Reason.CORRECTION, history.get(2).reason());
        assertEquals(3, history.getLast().location().position());
        var location = history.getLast().location();
        var next = new Revisions.Registration(new Revisions.Source(target, UUID.randomUUID(), 1,
                Revisions.DataClass.DEMO), location);
        var other = new ObjectKey(UUID.randomUUID(), target.storeId(), target.workspace(), target.objectId());
        var foreign = new Revisions.Registration(new Revisions.Source(other, UUID.randomUUID(), 1,
                Revisions.DataClass.DEMO), location);
        assertThrows(AccessDeniedException.class, () -> transaction.executeWithoutResult(status ->
                revisions.registerAndCite(target, 4, List.of(next, foreign))));
        var duplicate = new Revisions.Registration(history.getFirst().source(), location);
        assertThrows(Revisions.Conflict.class, () -> transaction.executeWithoutResult(status ->
                revisions.registerAndCite(target, 4, List.of(next, duplicate))));
        assertEquals(history, revisions.history(target));
        assertEquals(5, revisions.register(next.source(),
                new Revisions.Change(UUID.randomUUID(), 4, Revisions.Reason.RECEIVED)));
    }

    @Test
    void attributesAndMeasurementLevelsOfOneRecordStayIndependent() {
        var color = "guide,CABLE-01,B,lot1,color,黑色,,product,";
        var body = HEADER + FIRST + "\n" + color + "\n" + """
                guide,CABLE-01,B,lot1,quantity,4,枚,box,
                guide,CABLE-01,B,lot1,quantity,8,枚,order,
                broken,one
                broken,two
                """;
        var first = imports.submit(target, csv(0, body));
        var rows = first.batches().getFirst().rows();
        assertEquals(6, rows.size());
        assertTrue(rows.stream().allMatch(Row::current));
        assertEquals(4, first.candidates().size());
        assertTrue(first.candidates().stream().noneMatch(Row::conflict));
        assertNotEquals(rows.get(4).documentId(), rows.get(5).documentId());
        assertThrows(Conflict.class, () -> imports.submit(target, repair(1, rows.getFirst(), color)));
        var changed = imports.submit(target, csv(1, body.replace("4,枚,box", "6,枚,box")));
        assertEquals(4, changed.candidates().size());
        assertEquals(rows.get(2).id(), changed.candidates().getFirst().previousId());
        assertEquals(5, changed.batches().getFirst().rows().stream()
                .filter(r -> r.outcome() == Outcome.DUPLICATE).count());
        var repaired = imports.submit(target, repair(2, rows.get(4), color.replace("guide", "fixed")));
        assertEquals(rows.get(4).id(), repaired.candidates().getFirst().previousId());
        assertTrue(repaired.batches().getLast().rows().get(5).current());
    }

    @Test
    void repairAndWithdrawalPreserveHistoryWithoutRestoringSupersededRows() {
        var upload = csv(0, MIXED);
        var rows = imports.submit(target, upload).batches().getFirst().rows();
        provision(bob, true, false);
        login(bob);
        var fix = repair(1, rows.getLast(), FIRST.replace("guide", "fixed"));
        var corrected = imports.submit(target, fix);
        var latest = corrected.candidates().getFirst();
        assertEquals(bob.subjectId(), latest.actorId());
        assertEquals(rows.getLast().id(), latest.previousId());
        assertEquals(2, latest.sourceVersion());
        assertEquals(Outcome.FAILED, corrected.batches().getLast().rows().getLast().outcome());
        assertFalse(corrected.batches().getLast().rows().getLast().current());
        assertEquals(corrected, imports.submit(target, fix));
        assertThrows(Conflict.class, () -> imports.submit(target, repair(2, rows.getLast(), FIRST)));
        assertThrows(Conflict.class, () -> imports.submit(target, repair(2, rows.get(10), FIRST)));
        var mapped = imports.submit(target, repair(2, rows.get(10), FIRST.replace("guide", "unknown")));
        assertEquals(11, mapped.candidates().size());
        assertEquals(rows.get(10).documentId(), mapped.candidates().getFirst().documentId());
        var edit = repair(3, rows.getFirst(), FIRST.replace("3.5", "3.2"));
        var changed = imports.submit(target, edit);
        var last = revisions.history(target).getLast();
        assertEquals(changed.candidates().getFirst().evidenceRevision(), last.revision());
        revisions.withdraw(last.source(), new Revisions.Change(UUID.randomUUID(), last.revision(), Revisions.Reason.RETRACTED));
        var visible = imports.submit(target, edit);
        assertEquals(4, visible.version());
        assertTrue(visible.batches().getFirst().rows().isEmpty());
        assertTrue(visible.candidates().stream().noneMatch(r -> r.documentId().equals(last.source().documentId())));
        assertThrows(Conflict.class, () -> imports.submit(target, repair(4, changed.candidates().getFirst(), FIRST)));
    }

    @Test
    void grantsPrecedeReplayAndIdenticalNamesAreIsolatedByMerchant() {
        var upload = csv(0, HEADER + FIRST);
        var saved = imports.submit(target, upload);
        assertThrows(Conflict.class, () -> imports.submit(target, csv(0, MIXED)));
        assertThrows(Conflict.class, () -> imports.submit(target, new Upload(upload.requestId(), 0, upload.fileName(),
                Format.CSV, MIXED, null)));
        assertThrows(IllegalArgumentException.class, () -> imports.submit(target,
                new Upload(UUID.randomUUID(), 1, "a", Format.CSV, MIXED, saved.candidates().getFirst().id())));
        assertEquals(saved, imports.read(target));
        provision(alice, true, false);
        assertThrows(AccessDeniedException.class, () -> imports.submit(target, upload));
        assertEquals(saved, imports.read(target));
        var manual = new Upload(UUID.randomUUID(), 1, "手工", Format.MANUAL, "m | L-JP | lot1 | 厚度 35 mm", null);
        assertEquals(2, imports.submit(target, manual).version());
        provision(alice, false, true);
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        assertThrows(AccessDeniedException.class, () -> imports.submit(target, manual));
        transaction.executeWithoutResult(status -> {
            access.require(target, AccessControl.Field.SUMMARY, AccessControl.Action.READ);
            assertEquals(0, jdbc.sql("select count(*) from import_row").query(Integer.class).single());
        });
        var other = new Identity(UUID.randomUUID(), alice.subjectId());
        var product = new ObjectKey(other.merchantId(), target.storeId(), target.workspace(), target.objectId());
        provision(other, true, true);
        login(other);
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        assertEquals(0, imports.read(product).version());
        var separate = imports.submit(product, upload);
        assertNotEquals(saved.candidates().getFirst().documentId(), separate.candidates().getFirst().documentId());
        transaction.executeWithoutResult(status -> {
            imports.read(product);
            assertEquals(1, jdbc.sql("select count(*) from import_row").query(Integer.class).single());
            assertFalse(jdbc.sql("select has_table_privilege(current_user, 'import_row', 'UPDATE,DELETE')")
                    .query(Boolean.class).single());
        });
    }

    @Test
    void concurrentFirstImportsUseOneHeadAndOneRevisionChain() throws Exception {
        provision(bob, true, true);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(submitter(alice, barrier));
            var second = pool.submit(submitter(bob, barrier));
            assertNotEquals(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        }
        assertEquals(1, imports.read(target).version());
        assertEquals(2, revisions.history(target).size());
    }

    private Callable<Boolean> submitter(Identity actor, CyclicBarrier barrier) {
        return () -> {
            login(actor);
            try {
                transaction.executeWithoutResult(status -> {
                    jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                    assertEquals(1, imports.submit(target, csv(0, HEADER + FIRST)).version());
                });
                return true;
            } catch (Conflict stale) {
                return false;
            } finally {
                logout();
            }
        };
    }
}
