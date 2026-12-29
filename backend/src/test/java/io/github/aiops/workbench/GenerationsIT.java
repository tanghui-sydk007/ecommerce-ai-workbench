package io.github.aiops.workbench;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Anchor;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.Location;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.generation.FixedCapability;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.generation.Generations.Conflict;
import io.github.aiops.workbench.generation.Generations.Mode;
import io.github.aiops.workbench.generation.Generations.Run;
import io.github.aiops.workbench.generation.Generations.Status;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GenerationsIT {
    @Autowired Generations jobs;
    @Autowired Revisions revisions;
    @Autowired AccessControl access;
    @Autowired Flyway flyway;
    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired TransactionTemplate transaction;

    private final UUID subject = UUID.randomUUID();
    private final UUID store = UUID.randomUUID();
    private final ObjectKey inquiry = target(UUID.randomUUID(), Workspace.CASE);
    private final UUID timeout = UUID.randomUUID();

    private ObjectKey target(UUID merchant, Workspace workspace) {
        return new ObjectKey(merchant, store, workspace, UUID.randomUUID());
    }

    private void login(ObjectKey target) {
        var context = SecurityContextHolder.createEmptyContext();
        var actor = new Identity(target.merchantId(), subject);
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void provision(ObjectKey target, Consumer<JdbcClient> operation) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(target.merchantId().toString(), subject.toString()).query((rs, n) -> rs.getString(1)).single();
            operation.accept(admin);
        });
    }

    private void prepare(ObjectKey target) {
        provision(target, admin -> admin.sql("""
                insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                select ?, ?, ?, ?, ?, field, op from (values ('SUMMARY'), ('ORIGINAL')) as inputs(field)
                    cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT')) as actions(op)
                """).params(target.merchantId(), subject, target.storeId(), target.workspace().name(),
                target.objectId()).update());
        login(target);
        var capability = FixedCapability.forWorkspace(target.workspace());
        var source = capability.source(target);
        revisions.register(source, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
        revisions.cite(target, source, capability.location(), new Change(UUID.randomUUID(), 1, Reason.REVIEW));
    }

    private void setLimit(ObjectKey target, int limit) {
        provision(target, admin -> admin.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit)
                values (?, (clock_timestamp() at time zone 'UTC')::date, ?)
                """).params(target.merchantId(), limit).update());
    }

    private void assertBudget(ObjectKey target, int reserved, int spent) {
        transaction.executeWithoutResult(tx -> {
            access.require(target, Field.SUMMARY, Action.READ);
            assertEquals(1, jdbc.sql("select count(*) from generation_budget where reserved = ? and spent = ?")
                    .params(reserved, spent).query(Integer.class).single());
        });
    }

    @Test
    @Order(1)
    @DirtiesContext
    void leaveAnUnsettledAttemptAndAnEditedDraft() {
        prepare(inquiry);
        var run = jobs.start(inquiry, 2, 0, timeout, Mode.TIMEOUT).runs().getFirst();
        assertEquals(Status.UNKNOWN, run.status());
        assertNull(run.candidate());
        assertNull(run.cost());
        assertEquals(1, run.calls());
        assertBudget(inquiry, 1, 0);
        jobs.save(inquiry, 0, UUID.randomUUID(), "Ask for the label first.", null);
    }

    @Test
    @Order(2)
    void restartDoesNotReplayUnknownChargesAndLateReceiptOnlyAllowsComparison() {
        login(inquiry);
        var edited = jobs.read(inquiry);
        assertEquals("Ask for the label first.", edited.draft());
        assertEquals(edited, jobs.start(inquiry, 2, 0, timeout, Mode.TIMEOUT));
        assertThrows(Conflict.class, () -> jobs.start(inquiry, 2, 1, UUID.randomUUID(), Mode.NORMAL));
        assertBudget(inquiry, 1, 0);
        var id = edited.runs().getFirst().id();
        var receipt = jobs.late(inquiry, id);
        assertEquals(Status.LATE, receipt.runs().getFirst().status());
        assertEquals("Ask for the label first.", receipt.draft());
        assertTrue(receipt.runs().getFirst().candidate().contains("batch label"));
        assertEquals(receipt, jobs.late(inquiry, id));
        assertEquals(1, receipt.version());
        assertThrows(Conflict.class, () -> jobs.save(inquiry, 1, UUID.randomUUID(), "Replace", id));
        assertBudget(inquiry, 0, 1);
    }

    @Test
    void twoPurposesShareTheSameEnforcementAndManualAdoption() {
        var product = target(UUID.randomUUID(), Workspace.PRODUCT);
        var mail = new ObjectKey(product.merchantId(), store, Workspace.CASE, product.objectId());
        prepare(product);
        prepare(mail);
        var request = UUID.randomUUID();
        var first = jobs.start(product, 2, 0, request, Mode.NORMAL);
        var spec = first.runs().getFirst();
        assertTrue(spec.candidate().contains("15–32 mm"));
        assertEquals("B2 说明书第 2 页", spec.evidence());
        assertEquals("", first.draft());
        assertEquals(first, jobs.start(product, 2, 0, request, Mode.NORMAL));
        assertThrows(Conflict.class, () -> jobs.start(product, 2, 0, request, Mode.TIMEOUT));
        var reply = jobs.start(mail, 2, 0, request, Mode.NORMAL).runs().getFirst();
        assertTrue(reply.candidate().contains("35 mm"));
        assertTrue(reply.candidate().contains("batch label"));
        assertThrows(Conflict.class, () -> jobs.save(mail, 0, request, "Other task", spec.id()));
        var adopted = jobs.save(product, 0, request, "Edited " + spec.candidate(), spec.id());
        assertEquals(spec.id(), adopted.adoptedRunId());
        assertEquals(adopted, jobs.save(product, 0, request, adopted.draft(), spec.id()));
        assertThrows(Conflict.class, () -> jobs.save(product, 0, request, "Changed", spec.id()));
        assertThrows(Conflict.class, () -> jobs.save(product, 1, UUID.randomUUID(), "Reused", spec.id()));
        assertThrows(IllegalArgumentException.class, () -> jobs.save(product, 1, request, " ", null));
        assertThrows(IllegalArgumentException.class, () -> jobs.save(product, 1, request, "a".repeat(4001), null));
        assertBudget(product, 0, 2);
        login(target(UUID.randomUUID(), Workspace.PRODUCT));
        assertThrows(AccessDeniedException.class, () -> jobs.read(product));
        assertEquals(0, jdbc.sql("select count(*) from generation_attempt").query(Integer.class).single());
    }

    @Test
    void revokedInputPermissionAndChangedEvidenceCannotBeReused() {
        var product = target(UUID.randomUUID(), Workspace.PRODUCT);
        prepare(product);
        var request = UUID.randomUUID();
        var ready = jobs.start(product, 2, 0, request, Mode.NORMAL).runs().getFirst();
        var guard = new AtomicInteger();
        assertThrows(AccessDeniedException.class, () -> jobs.start(product, 2, 0, UUID.randomUUID(), Mode.NORMAL, () -> {
            if (guard.incrementAndGet() == 2) provision(product, admin ->
                    admin.sql("delete from object_access where field_name = 'ORIGINAL' and operation = 'MODEL_INPUT'").update());
        }));
        assertEquals(2, guard.get());
        assertThrows(AccessDeniedException.class, () -> jobs.start(product, 2, 0, request, Mode.NORMAL));
        assertThrows(AccessDeniedException.class, () -> jobs.save(product, 0, request, "Adopt", ready.id()));
        assertEquals(1, jobs.save(product, 0, request, "Manual", null).version());
        assertBudget(product, 0, 1);
        provision(product, admin -> admin.sql("delete from object_access where field_name = 'ORIGINAL'").update());
        assertThrows(AccessDeniedException.class, () -> jobs.read(product));

        var changed = target(UUID.randomUUID(), Workspace.PRODUCT);
        prepare(changed);
        var prior = jobs.start(changed, 2, 0, request, Mode.NORMAL).runs().getFirst();
        var pending = jobs.start(changed, 2, 0, UUID.randomUUID(), Mode.TIMEOUT).runs().getFirst();
        revisions.cite(changed, FixedCapability.SPEC.source(changed), new Location(Anchor.PAGE, 9),
                new Change(UUID.randomUUID(), 2, Reason.CORRECTION));
        assertThrows(AccessDeniedException.class, () -> jobs.start(changed, 3, 0, UUID.randomUUID(), Mode.NORMAL));
        assertThrows(Conflict.class, () -> jobs.save(changed, 0, request, "Outdated", prior.id()));
        var stale = jobs.late(changed, pending.id());
        assertTrue(stale.runs().stream().allMatch(run -> run.status() == Status.STALE && run.candidate() == null));
        assertBudget(changed, 0, 2);
    }

    @Test
    void zeroBudgetAndDisconnectedRedisAllowManualFallbackOnly() {
        var product = target(UUID.randomUUID(), Workspace.PRODUCT);
        prepare(product);
        setLimit(product, 0);
        var none = jobs.start(product, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst();
        assertEquals(Status.NO_BUDGET, none.status());
        assertEquals(0, none.calls());
        assertBudget(product, 0, 0);

        var mail = target(UUID.randomUUID(), Workspace.CASE);
        prepare(mail);
        var disabled = jobs.start(mail, 2, 0, UUID.randomUUID(), Mode.DISABLED).runs().getFirst();
        assertEquals(Status.DISABLED, disabled.status());
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        factory.stop();
        try {
            var paused = jobs.start(mail, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst();
            assertEquals(Status.PAUSED, paused.status());
            jobs.save(mail, 0, UUID.randomUUID(), "Manual fallback", null);
            var state = jobs.read(mail);
            assertEquals("Manual fallback", state.draft());
            assertTrue(state.runs().stream().allMatch(run -> run.calls() == 0 && run.cost() == 0));
        } finally {
            factory.start();
        }
        assertEquals(Status.PAUSED, jobs.read(mail).runs().getFirst().status());
    }

    @Test
    void exhaustedRatePermitDoesNotChargeOrResubmitWhenTheCacheIsLost() {
        var mail = target(UUID.randomUUID(), Workspace.CASE);
        prepare(mail);
        var key = "workbench:demo:" + mail.merchantId() + ":REPLY";
        redis.opsForHash().putAll(key, Map.of("tokens", "0", "last", "9999999999"));
        redis.expire(key, Duration.ofMinutes(1));
        var request = UUID.randomUUID();
        var paused = jobs.start(mail, 2, 0, request, Mode.NORMAL);
        assertEquals(Status.PAUSED, paused.runs().getFirst().status());
        assertEquals(0, paused.runs().getFirst().calls());
        redis.delete(key);
        assertEquals(paused, jobs.start(mail, 2, 0, request, Mode.NORMAL));
        assertEquals(Status.READY, jobs.start(mail, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst().status());
        assertBudget(mail, 0, 1);
    }

    @Test
    void lastSingleUnitAtIntegerLimitSettlesThenRejectsWithoutOverflow() {
        var product = target(UUID.randomUUID(), Workspace.PRODUCT);
        prepare(product);
        provision(product, admin -> admin.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit, spent)
                values (?, (clock_timestamp() at time zone 'UTC')::date, ?, ?)
                """).params(product.merchantId(), Integer.MAX_VALUE, Integer.MAX_VALUE - 1).update());
        var last = jobs.start(product, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst();
        assertEquals(Status.READY, last.status());
        assertEquals(1, last.cost());
        var refused = jobs.start(product, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst();
        assertEquals(Status.NO_BUDGET, refused.status());
        assertEquals(0, refused.cost());
        assertBudget(product, 0, Integer.MAX_VALUE);
    }

    @Test
    void concurrentWritersClaimTheLastUnitAndDuplicateOnlyOnce() throws Exception {
        var first = target(UUID.randomUUID(), Workspace.CASE);
        var second = target(first.merchantId(), Workspace.PRODUCT);
        prepare(first);
        prepare(second);
        setLimit(first, 1);
        var key = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            var a = pool.submit(() -> attempt(first, key, barrier));
            var b = pool.submit(() -> attempt(second, key, barrier));
            assertEquals(Set.of(Status.READY, Status.NO_BUDGET),
                    Set.of(a.get(15, TimeUnit.SECONDS).status(), b.get(15, TimeUnit.SECONDS).status()));
            assertBudget(first, 0, 1);

            var same = target(UUID.randomUUID(), Workspace.PRODUCT);
            prepare(same);
            var c = pool.submit(() -> attempt(same, key, barrier));
            var d = pool.submit(() -> attempt(same, key, barrier));
            assertEquals(c.get(15, TimeUnit.SECONDS), d.get(15, TimeUnit.SECONDS));
            assertEquals(1, jobs.read(same).runs().size());
            assertBudget(same, 0, 1);
        }
    }

    private Run attempt(ObjectKey target, UUID key, CyclicBarrier barrier) {
        login(target);
        try {
            return jobs.start(target, 2, 0, key, Mode.NORMAL, new Runnable() {
                boolean first = true;
                public void run() {
                    if (!first) return;
                    first = false;
                    jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                }
            }).runs().getFirst();
        } finally {
            logout();
        }
    }

    @Test
    void measureSynchronousAcceptanceIncludingTheFixedResponse() {
        var product = target(UUID.randomUUID(), Workspace.PRODUCT);
        prepare(product);
        for (int i = 0; i < 10; i++) jobs.start(product, 2, 0, UUID.randomUUID(), Mode.NORMAL);
        long[] nanos = new long[30];
        for (int i = 0; i < nanos.length; i++) {
            var request = UUID.randomUUID();
            long begin = System.nanoTime();
            var result = jobs.start(product, 2, 0, request, Mode.NORMAL);
            nanos[i] = System.nanoTime() - begin;
            assertEquals(Status.READY, result.runs().getFirst().status());
            assertEquals(result, jobs.start(product, 2, 0, request, Mode.NORMAL));
        }
        Arrays.sort(nanos);
        var runs = jobs.read(product).runs();
        assertEquals(40, runs.size());
        assertEquals(1, runs.stream().filter(r -> r.status() == Status.READY).count());
        assertEquals(39, runs.stream().filter(r -> r.status() == Status.STALE).count());
        assertTrue(runs.stream().allMatch(r -> r.calls() == 1 && r.cost() == 1));
        assertBudget(product, 0, 40);
        System.out.printf("Generation P95 = %.3f ms, failed 0/30, duplicate attempts 0/30, simulated units 30%n",
                nanos[28] / 1e6);
    }
}
