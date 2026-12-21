package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CopyDesk.Change;
import io.github.aiops.workbench.content.CopyDesk.Conflict;
import io.github.aiops.workbench.content.CopyDesk.Operation;
import io.github.aiops.workbench.content.CopyDesk.State;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Action;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class CopyDeskIT {
    private static final String US = "L-US", JP = "L-JP";
    private static final Draft ENGLISH = new Draft("Model B cable organizer", "Available in black.",
            "Fits desk thicknesses of 15–35 mm.", "Check the edge profile, underside and clearance.");
    private static final Draft JAPANESE = new Draft("デスク用ケーブルホルダー B型", "カラーはブラックです。",
            "天板厚15〜35 mmに対応。", "天板の縁、裏面の構造、取り付けスペースもご確認ください。");

    private final Identity editor = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity reviewer = new Identity(editor.merchantId(), UUID.randomUUID());
    private final ObjectKey target = new ObjectKey(editor.merchantId(), UUID.randomUUID(),
            Workspace.PRODUCT, UUID.randomUUID());
    private final OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusDays(2).truncatedTo(ChronoUnit.SECONDS);
    private List<FactImports.Row> rows;

    @Autowired CopyDesk copies;
    @Autowired Catalog catalog;
    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
    @Autowired FactSupply supply;
    @Autowired Flyway flyway;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void setUp() {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var admin = JdbcClient.create(source);
            ProductFixture.provision(admin, editor, target);
            admin.sql("""
                    insert into copy_review_grant
                    select merchant_id,store_id,workspace,object_id,mapping,? from product_listing
                    where mapping in ('L-US','L-JP')
                    """).param(editor.subjectId()).update();
            ProductFixture.provision(admin, reviewer, target);
        });
        login(editor);
        rows = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 0, "说明.csv", FactParser.Format.CSV, """
                record,mapping,lot,attribute,value,unit,level,qualifiers
                old,L-US,LOT-1,thickness,15-35,mm,product,含两端
                finish,L-US,LOT-1,color,黑色,,product,
                new,L-US,LOT-2,thickness,15-32,mm,product,含两端
                coating,L-US,LOT-2,color,黑色,,product,
                other,H-A,,thickness,15-45,mm,product,含两端
                """, null)).candidates();
        approve(US, 0);
        supply(US, 0, start, 0);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void approve(String mapping, int first) {
        login(reviewer);
        for (int i = first; i < first + 2; i++) {
            var row = rows.get(i);
            reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), i, 1, row.id(), mapping, row.lot(),
                    FactReviews.ActionType.APPROVE, FactReviews.Part.FULL, List.of(FactReviews.Purpose.CONTENT),
                    start, null, "已核实说明书及颜色", null));
        }
        login(editor);
    }

    private void supply(String mapping, long version, OffsetDateTime from, int rowNumber) {
        login(reviewer);
        var row = rows.get(rowNumber);
        supply.update(target, new FactSupply.Change(UUID.randomUUID(), version, mapping, List.of(row.lot()),
                from, null, row.id(), "供货记录仅供内部核对"));
        login(editor);
    }

    private State apply(String mapping, long version, Operation operation) {
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, version, operation, null, null));
    }

    private State save(String mapping, long version, Draft draft, UUID runId) {
        return copies.apply(target, new Change(UUID.randomUUID(), mapping, version, Operation.SAVE, draft, runId));
    }

    private State deliver(String mapping, long version, Draft draft) {
        var saved = save(mapping, version, draft, null);
        assertFalse(saved.report().blocked());
        assertFalse(saved.confirmed());
        var confirmed = apply(mapping, version + 1, Operation.CONFIRM);
        assertTrue(confirmed.confirmed());
        assertTrue(confirmed.exportReady());
        return apply(mapping, version + 2, Operation.EXPORT);
    }

    @Test
    void onlyTheChangedEnglishClaimIsBlockedAndOldLinksNeverProduceNewFiles() {
        approve(JP, 0);
        supply(JP, 0, start, 0);
        var us = deliver(US, 0, ENGLISH);
        var jp = deliver(JP, 0, JAPANESE);
        var oldId = us.deliveries().getFirst().id();
        var jpId = jp.deliveries().getFirst().id();
        var first = copies.download(target, US, oldId);
        var originalJapanese = copies.download(target, JP, jpId);
        var jpAfterDownload = copies.read(target, JP);
        assertEquals(jp.version(), jpAfterDownload.version());
        assertEquals(List.of(editor.subjectId()), jpAfterDownload.deliveries().getFirst().readers());
        assertTrue(first.body().contains("仅供人工转录"));
        assertTrue(first.body().contains("en-US"));
        assertTrue(first.body().contains(ENGLISH.spec()));
        assertFalse(first.body().contains("内部"));
        assertTrue(originalJapanese.body().contains(JAPANESE.condition()));
        approve(US, 2);
        supply(US, 1, start.plusDays(3), 2);
        assertEquals(first, copies.download(target, US, oldId));
        supply(US, 2, start.plusDays(1), 2);

        long begin = System.nanoTime();
        var impact = copies.read(target, US);
        var other = copies.read(target, JP);
        long elapsed = System.nanoTime() - begin;
        assertEquals(ENGLISH, impact.draft());
        assertTrue(impact.report().blocked());
        assertFalse(impact.confirmed());
        assertEquals(List.of("spec"), impact.report().lines().stream()
                .filter(line -> line.status().equals("BLOCK")).map(line -> line.field()).toList());
        assertEquals(jpAfterDownload, other);
        assertEquals(us.report(), impact.savedReport());
        var original = impact.deliveries().getFirst();
        assertEquals(us.report(), original.report());
        assertEquals(editor.subjectId(), original.actorId());
        assertEquals(List.of("spec"), original.affectedFields());
        assertEquals(List.of(editor.subjectId()), original.readers());
        assertEquals(originalJapanese, copies.download(target, JP, jpId));
        assertThrows(Conflict.class, () -> copies.download(target, US, oldId));
        assertThrows(Conflict.class, () -> apply(US, 3, Operation.CONFIRM));
        assertThrows(Conflict.class, () -> apply(US, 3, Operation.EXPORT));
        var fixed = new Draft(ENGLISH.title(), ENGLISH.feature(), ENGLISH.spec().replace("35", "32"), ENGLISH.condition());
        var updated = deliver(US, 3, fixed);
        assertEquals(2, updated.deliveries().size());
        assertFalse(updated.deliveries().getLast().available());
        assertEquals(List.of("spec"), updated.deliveries().getLast().affectedFields());
        assertTrue(updated.deliveries().getFirst().affectedFields().isEmpty());
        var file = copies.download(target, US, updated.deliveries().getFirst().id());
        assertTrue(file.body().contains(fixed.spec()));
        assertNotEquals(first.name(), file.name());
        assertThrows(Conflict.class, () -> copies.download(target, US, oldId));
        System.out.printf("Copy impact two listings %.3f ms, missed 0/1, false blocks 0/7, preserved manual drafts 2/2%n",
                elapsed / 1e6);
    }

    @Test
    void delayedAndFailedGenerationNeverWriteDraftsOrRestoreAnOldConfirmation() {
        var timeout = apply(US, 0, Operation.TIMEOUT).runs().getFirst();
        assertEquals("TIMEOUT", timeout.status());
        assertNull(timeout.draft());
        var manual = save(US, 1, ENGLISH, null);
        assertThrows(IllegalArgumentException.class, () -> apply(JP, 0, Operation.GENERATE));
        assertEquals(manual, copies.read(target, US));
        var arrival = new Change(UUID.randomUUID(), US, 2, Operation.LATE, null, timeout.id());
        var late = copies.apply(target, arrival);
        assertEquals(late, copies.apply(target, arrival));
        assertEquals(ENGLISH, late.draft());
        assertEquals("LATE", late.runs().getFirst().status());
        assertTrue(late.runs().getFirst().draft().spec().contains("35"));
        assertThrows(Conflict.class, () -> save(US, 3, late.runs().getFirst().draft(), timeout.id()));
        var request = new Change(UUID.randomUUID(), US, 3, Operation.GENERATE, null, null);
        var generated = copies.apply(target, request);
        assertEquals(generated, copies.apply(target, request));
        assertThrows(Conflict.class, () -> copies.apply(target,
                new Change(request.requestId(), US, 3, Operation.TIMEOUT, null, null)));
        var ready = generated.runs().getFirst();
        assertEquals("READY", ready.status());
        var edited = new Draft(ENGLISH.title(), ENGLISH.feature(), ready.draft().spec(), ENGLISH.condition());
        var adopted = save(US, 4, edited, ready.id());
        assertEquals(edited, adopted.draft());
        assertEquals("STALE", adopted.runs().getFirst().status());
        assertTrue(apply(US, 5, Operation.CONFIRM).confirmed());
        var risky = new Draft(edited.title(), edited.feature(), "Guaranteed to fit every desk.", edited.condition());
        var blocked = save(US, 6, risky, null);
        assertTrue(blocked.report().blocked());
        assertFalse(blocked.confirmed());
        assertThrows(Conflict.class, () -> apply(US, 7, Operation.CONFIRM));
        assertThrows(Conflict.class, () -> apply(US, 7, Operation.EXPORT));
        transaction.executeWithoutResult(tx -> {
            catalog.require(target, US, Action.READ);
            assertEquals(2, jdbc.sql("select count(*) from generation_job where template = 'copy-v1'")
                    .query(Integer.class).single());
            assertTrue(jdbc.sql("select count(*) from copy_reference").query(Integer.class).single() > 0);
        });
    }

    @Test
    void bothTheListingAndMaterialMustStillAuthorizeDownloadsAndReplays() {
        var exported = deliver(US, 0, ENGLISH);
        var id = exported.deliveries().getFirst().id();
        assertThrows(Conflict.class, () -> copies.download(target, JP, id));
        assertThrows(AccessDeniedException.class, () -> copies.read(target, "H-A"));
        assertThrows(AccessDeniedException.class, () -> copies.read(target, "L-BOX"));
        var run = new Change(UUID.randomUUID(), US, 3, Operation.GENERATE, null, null);
        copies.apply(target, run);
        var shop = catalog.scope(target, US, Action.READ);
        revoke(shop, Action.EXPORT);
        var restricted = copies.read(target, US);
        assertTrue(restricted.confirmed());
        assertFalse(restricted.exportReady());
        assertFalse(restricted.deliveries().getFirst().available());
        assertThrows(AccessDeniedException.class, () -> apply(US, restricted.version(), Operation.EXPORT));
        assertThrows(AccessDeniedException.class, () -> copies.download(target, US, id));
        revoke(shop, Action.MODEL_INPUT);
        assertThrows(AccessDeniedException.class, () -> copies.apply(target, run));
        revoke(shop, Action.READ);
        assertThrows(AccessDeniedException.class, () -> copies.read(target, US));
        assertEquals(List.of(JP), copies.read(target, null).listings().stream().map(Catalog.Listing::mapping).toList());
        transaction.executeWithoutResult(tx -> {
            catalog.require(target, JP, Action.READ);
            assertEquals(0, jdbc.sql("select count(*) from copy_action").query(Integer.class).single());
        });
        login(reviewer);
        assertTrue(copies.download(target, US, id).body().contains(ENGLISH.spec()));
        var provided = copies.read(target, US).deliveries().getFirst();
        assertEquals(editor.subjectId(), provided.actorId());
        assertEquals(List.of(reviewer.subjectId()), provided.readers());
        login(new Identity(UUID.randomUUID(), editor.subjectId()));
        assertThrows(AccessDeniedException.class, () -> copies.download(target, US, id));
    }

    private void revoke(ObjectKey scope, Action action) {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var admin = JdbcClient.create(source);
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(editor.merchantId().toString(), editor.subjectId().toString()).query((rs, n) -> true).single();
            admin.sql("delete from object_access where store_id = ? and object_id = ? and operation = ?")
                    .params(scope.storeId(), scope.objectId(), action.name()).update();
        });
    }

    @Test
    void concurrentEditorsCannotOverwriteTheSameVersion() throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> save = () -> {
            login(editor);
            try {
                barrier.await(10, TimeUnit.SECONDS);
                save(US, 0, ENGLISH, null);
                return true;
            } catch (Conflict expected) {
                return false;
            } finally {
                logout();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var alice = pool.submit(save);
            var bob = pool.submit(save);
            assertNotEquals(alice.get(15, TimeUnit.SECONDS), bob.get(15, TimeUnit.SECONDS));
        }
        assertEquals(1, copies.read(target, US).draftVersion());
    }
}
