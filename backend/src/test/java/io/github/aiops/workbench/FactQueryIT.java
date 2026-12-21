package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactQuery.Query;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.facts.FactSupply.Change;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class FactQueryIT {
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-01T00:00:00+08:00");
    private static final OffsetDateTime SWITCH = OffsetDateTime.parse("2026-12-20T09:06:00+08:00");
    private static final String US = "L-US", JP = "L-JP", OLD = "LOT-1", NEW = "LOT-2";
    private final Identity editor = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity reviewer = new Identity(editor.merchantId(), UUID.randomUUID());
    private final ObjectKey target = new ObjectKey(editor.merchantId(), UUID.randomUUID(),
            Workspace.PRODUCT, UUID.randomUUID());
    private UUID first, second, historical;

    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
    @Autowired FactSupply supply;
    @Autowired FactQuery query;
    @Autowired Catalog catalog;
    @Autowired Revisions revisions;
    @Autowired Flyway flyway;

    @BeforeEach
    void start() {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var admin = JdbcClient.create(source);
            ProductFixture.provision(admin, editor, target);
            ProductFixture.provision(admin, reviewer, target);
        });
        login(editor);
        var rows = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 0, "说明.csv",
                FactParser.Format.CSV, """
                record,mapping,lot,attribute,value,unit,level,qualifiers
                guide,L-US,LOT-1,thickness,15-35,mm,product,含两端
                spec,L-US,LOT-2,thickness,15-32,mm,product,含两端
                old,H-A,,thickness,15-45,mm,product,含两端
                """, null)).candidates();
        first = rows.getFirst().id();
        second = rows.get(1).id();
        historical = rows.getLast().id();
        login(reviewer);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private Change change(String mapping, long version, OffsetDateTime from, OffsetDateTime until,
                          UUID evidence, String... lots) {
        return new Change(UUID.randomUUID(), version, mapping, List.of(lots), from, until, evidence, "已核对供货记录");
    }

    private void approve(String mapping, long version, UUID row, String lot, OffsetDateTime from, Purpose purpose) {
        reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), version, 1, row, mapping, lot,
                FactReviews.ActionType.APPROVE, FactReviews.Part.FULL, List.of(purpose), from, null,
                "已核实说明书与批次", null));
    }

    private FactQuery.Result current(String mapping, OffsetDateTime at) {
        return query.resolve(target, new Query(mapping, "thickness", Purpose.ANSWER, at, Use.CURRENT, null));
    }

    private static String value(FactQuery.Result result) {
        assertEquals("", result.pending());
        assertEquals(1, result.decisions().size());
        return result.decisions().getFirst().value();
    }

    @Test
    void approvalDoesNotMoveStockAndProofNeverFallsBackToCurrentSupply() {
        approve(US, 0, first, OLD, START, Purpose.ANSWER);
        approve(US, 1, second, NEW, SWITCH.minusMinutes(1), Purpose.ANSWER);
        approve(JP, 0, first, OLD, START, Purpose.ANSWER);
        assertFalse(current(US, SWITCH).pending().isEmpty());
        supply.update(target, change(US, 0, START, null, first, OLD));
        supply.update(target, change(JP, 0, START, null, first, OLD));
        supply.update(target, change(US, 1, SWITCH, null, second, NEW));
        login(editor);
        long begin = System.nanoTime();
        var before = current(US, SWITCH.minusSeconds(30));
        var after = current(US, SWITCH);
        System.out.printf("Supply queries 09:05:30 / 09:06 in %.1f ms%n", (System.nanoTime() - begin) / 1e6);
        assertEquals("[15,35]", value(before));
        assertEquals(SWITCH, before.window().until());
        assertEquals("[15,35]", value(current(US, SWITCH.minusNanos(1000))));
        assertEquals("[15,32]", value(after));
        assertEquals(SWITCH, after.window().from());
        assertEquals("[15,35]", value(current(JP, SWITCH)));
        var proof = catalog.proofs(target).stream().filter(p -> p.mapping().equals(US) && p.lot().equals(OLD))
                .findFirst().orElseThrow();
        var owned = new Query(US, "thickness", Purpose.ANSWER, SWITCH, Use.OWNED, proof.id());
        assertEquals("[15,35]", value(query.resolve(target, owned)));
        assertThrows(AccessDeniedException.class, () -> query.resolve(target,
                new Query(JP, "thickness", Purpose.ANSWER, SWITCH, Use.OWNED, proof.id())));
        var missing = query.resolve(target, new Query(US, "thickness", Purpose.ANSWER, SWITCH, Use.OWNED, null));
        assertTrue(missing.decisions().isEmpty());
        assertTrue(missing.pending().contains("证明"));
        assertTrue(query.resolve(target, new Query(US, "thickness", Purpose.CONTENT, SWITCH, Use.CURRENT, null))
                .decisions().isEmpty());
    }

    @Test
    void mixedWindowAndRetractionKeepBothSidesAndOriginalOffsets() {
        var midnight = OffsetDateTime.parse("2026-12-21T00:00:00+09:00");
        var next = midnight.plusDays(1);
        approve(JP, 0, first, OLD, START, Purpose.ANSWER);
        supply.update(target, change(JP, 0, START, null, first, OLD));
        var mixed = change(JP, 1, midnight, next, second, OLD, NEW);
        var state = supply.update(target, mixed);
        assertEquals(state, supply.update(target, mixed));
        assertEquals(3, state.windows().size());
        assertEquals(2, state.history().size());
        assertEquals(midnight, state.windows().getFirst().until());
        assertEquals(next, state.windows().getLast().from());
        assertEquals("[15,35]", value(current(JP, midnight.minusSeconds(1))));
        assertFalse(current(JP, midnight).pending().isEmpty());
        approve(JP, 1, second, NEW, START, Purpose.ANSWER);
        var both = current(JP, midnight.withOffsetSameInstant(ZoneOffset.UTC));
        assertEquals("", both.pending());
        assertEquals(List.of("[15,35]", "[15,32]"),
                both.decisions().stream().map(FactReviews.Decision::value).toList());
        supply.update(target, change(JP, 2, midnight, next, second));
        assertTrue(current(JP, midnight).lots().isEmpty());
        assertEquals("[15,35]", value(current(JP, next)));
        assertThrows(FactSupply.Conflict.class, () -> supply.update(target, new Change(mixed.requestId(), 1,
                JP, List.of(NEW), midnight, next, second, mixed.reason())));
        assertThrows(FactSupply.Conflict.class, () -> supply.update(target, change(JP, 1, START, null, first, OLD)));
    }

    @Test
    void historyCannotBeSoldAndWithdrawnSupplyCannotBeUsed() {
        approve("H-A", 0, historical, "", START, Purpose.INTERNAL);
        assertEquals("[15,45]", value(query.resolve(target, new Query("H-A", "thickness", Purpose.INTERNAL,
                SWITCH, Use.HISTORY, null))));
        assertThrows(AccessDeniedException.class, () -> current("H-A", SWITCH));
        assertThrows(AccessDeniedException.class, () -> query.resolve(target,
                new Query("H-A", "thickness", Purpose.CONTENT, SWITCH, Use.HISTORY, null)));
        assertThrows(IllegalArgumentException.class, () -> supply.update(target, change(US, 0, START, null, first, NEW)));
        assertThrows(IllegalArgumentException.class, () -> supply.update(target, change(US, 0, START, null, historical, OLD)));
        supply.update(target, change(US, 0, START, null, first, OLD));
        var history = revisions.history(target);
        revisions.withdraw(history.get(1).source(), new Revisions.Change(UUID.randomUUID(), history.getLast().revision(),
                Revisions.Reason.RETRACTED));
        assertFalse(supply.read(target, US).windows().getFirst().active());
        assertTrue(current(US, SWITCH).pending().contains("撤回"));

        var shop = catalog.scope(target, US, Action.READ);
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var admin = JdbcClient.create(source);
            ProductFixture.provision(admin, reviewer, target);
            admin.sql("delete from object_access where store_id = ? and object_id = ? and operation = 'READ'")
                    .params(shop.storeId(), shop.objectId()).update();
        });
        assertThrows(AccessDeniedException.class, () -> current(US, SWITCH));
        assertThrows(AccessDeniedException.class, () -> supply.read(target, US));
        assertTrue(current(JP, SWITCH).lots().isEmpty());
    }

    @Test
    void concurrentUpdatesForOneVersionCommitOnce() throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> write = () -> {
            login(reviewer);
            try {
                barrier.await(10, TimeUnit.SECONDS);
                supply.update(target, change(US, 0, START, null, first, OLD));
                return true;
            } catch (FactSupply.Conflict stale) {
                return false;
            } finally {
                logout();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(write);
            var right = pool.submit(write);
            assertFalse(left.get(15, TimeUnit.SECONDS).equals(right.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(1, supply.read(target, US).version());
    }
}
