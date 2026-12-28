package io.github.aiops.workbench;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.assignment.Assignments.Change;
import io.github.aiops.workbench.assignment.Assignments.Conflict;
import io.github.aiops.workbench.assignment.Assignments.Reason;
import io.github.aiops.workbench.evidence.Revisions;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class AssignmentsIT {
    private final UUID merchant = UUID.randomUUID();
    private final Identity alice = new Identity(merchant, UUID.randomUUID());
    private final Identity bob = new Identity(merchant, UUID.randomUUID());
    private final ObjectKey product = new ObjectKey(merchant, UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
    private final ObjectKey inquiry = new ObjectKey(merchant, product.storeId(), Workspace.CASE, product.objectId());
    private final Instant due = Instant.parse("2030-05-01T08:30:00Z");

    @Autowired Assignments assignments;
    @Autowired Revisions revisions;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired Flyway flyway;

    private static Change change(long expected, Reason reason) {
        return new Change(UUID.randomUUID(), expected, reason);
    }

    private static void login(Identity actor) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @BeforeEach
    void start() {
        grants(alice, product, true, true, true);
        grants(bob, product, true, true, true);
        login(alice);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void provision(Identity actor, Consumer<JdbcClient> changes) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(actor.merchantId().toString(), actor.subjectId().toString())
                    .query((rs, row) -> rs.getString(1)).single();
            changes.accept(admin);
        });
    }

    private void grants(Identity actor, ObjectKey target, boolean read, boolean edit, boolean original) {
        provision(actor, admin -> {
            admin.sql("delete from object_access where store_id = ? and workspace = ? and object_id = ?")
                    .params(target.storeId(), target.workspace().name(), target.objectId()).update();
            admin.sql("""
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select ?, ?, ?, ?, ?, field, op from (values
                        ('SUMMARY', 'READ', ?), ('SUMMARY', 'EDIT', ?), ('ORIGINAL', 'READ', ?), ('ORIGINAL', 'EDIT', ?)
                    ) as rules(field, op, allowed) where allowed
                    """).params(actor.merchantId(), actor.subjectId(), target.storeId(), target.workspace().name(),
                    target.objectId(), read, edit, original, original).update();
        });
    }

    // Deliberately leave both SUMMARY grants and their creation times untouched.
    private void originalRead(Identity actor, boolean allow) {
        String sql = allow ? """
                insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                values (?, ?, ?, 'PRODUCT', ?, 'ORIGINAL', 'READ')
                """ : """
                delete from object_access where merchant_id = ? and subject_id = ? and store_id = ?
                    and workspace = 'PRODUCT' and object_id = ? and field_name = 'ORIGINAL' and operation = 'READ'
                """;
        provision(actor, admin -> assertEquals(1, admin.sql(sql)
                .params(actor.merchantId(), actor.subjectId(), product.storeId(), product.objectId()).update()));
    }

    @Test
    void originalReadRequiredForBothCurrentAndNextOwner() {
        assignments.initialize(product, alice.subjectId(), due, true);
        originalRead(bob, false);
        assertFalse(assignments.canReceive(product, bob.subjectId()));
        assertThrows(AccessDeniedException.class,
                () -> assignments.transfer(product, bob.subjectId(), change(1, Reason.HANDOFF)));
        assertTrue(assignments.get(product).mine());
        originalRead(bob, true);
        assertTrue(assignments.canReceive(product, bob.subjectId()));
        originalRead(alice, false);
        assertTrue(assignments.visible().isEmpty());
        assertThrows(AccessDeniedException.class, () -> assignments.get(product));
        assertThrows(AccessDeniedException.class, () -> assignments.history(product));
        assertThrows(AccessDeniedException.class,
                () -> transaction.executeWithoutResult(status -> assignments.requireOwner(product)));
        assertThrows(AccessDeniedException.class, () -> assignments.claim(product, change(1, Reason.REASSIGNED)));
        login(bob);
        assertTrue(assignments.get(product).canClaim());
        originalRead(alice, true);
        assertNull(assignments.get(product).ownerId());
        assertEquals(2, assignments.claim(product, change(1, Reason.REASSIGNED)));
        assertEquals(alice.subjectId(), assignments.history(product).getLast().previousOwnerId());
        assertTrue(assignments.get(product).mine());
    }

    @Test
    void aHandlerWhoCanOnlyReadTheOriginalCannotBlockTheNextEligibleEditor() {
        grants(alice, inquiry, true, true, true);
        grants(bob, inquiry, true, true, true);
        assignments.initialize(inquiry, alice.subjectId(), due, true, true);
        login(bob);
        assertFalse(assignments.get(inquiry).canClaim());
        assertThrows(Conflict.class, () -> assignments.claim(inquiry, change(1, Reason.HANDOFF)));
        provision(alice, admin -> assertEquals(1, admin.sql("""
                delete from object_access where store_id=? and workspace='CASE' and object_id=?
                and field_name='ORIGINAL' and operation='EDIT'
                """).params(inquiry.storeId(), inquiry.objectId()).update()));
        login(alice);
        assertNull(assignments.get(inquiry).ownerId());
        assertFalse(assignments.get(inquiry).canClaim());
        assertThrows(AccessDeniedException.class,
                () -> transaction.executeWithoutResult(status -> assignments.requireOwner(inquiry)));
        login(bob);
        assertTrue(assignments.get(inquiry).canClaim());
        var claim = change(1, Reason.HANDOFF);
        assertEquals(2, assignments.claim(inquiry, claim));
        assertEquals(2, assignments.claim(inquiry, claim));
        assertEquals(alice.subjectId(), assignments.history(inquiry).getLast().previousOwnerId());
        assertEquals(bob.subjectId(), assignments.get(inquiry).ownerId());
    }

    @Test
    void oneRecordPerWorkspaceWithVisibleEvidenceAndReplay() {
        grants(alice, inquiry, true, true, false);
        grants(bob, inquiry, true, true, false);
        var source = new Revisions.Source(product, UUID.randomUUID(), 1, Revisions.DataClass.TEST);
        revisions.register(source, new Revisions.Change(UUID.randomUUID(), 0, Revisions.Reason.RECEIVED));
        for (var target : List.of(product, inquiry)) {
            revisions.cite(target, source, new Revisions.Location(Revisions.Anchor.PAGE, 2),
                    new Revisions.Change(UUID.randomUUID(), target.equals(product) ? 1 : 0, Revisions.Reason.REVIEW));
            assignments.initialize(target, alice.subjectId(), due);
            assignments.initialize(target, bob.subjectId(), due.plusSeconds(60));
        }
        assertEquals(2, assignments.visible().size());
        assertTrue(assignments.visible().stream().allMatch(Assignments.Task::mine));
        assertEquals(Reason.SPEC_REVIEW, assignments.get(product).reason());
        assertEquals(Reason.MISSING_PROOF, assignments.get(inquiry).reason());
        assertEquals(2L, assignments.history(product).getFirst().evidenceRevision());
        transaction.executeWithoutResult(status -> {
            assignments.requireOwner(product);
            assertTrue(assignments.canReceive(product, bob.subjectId()));
            assertEquals(alice.subjectId().toString(),
                    jdbc.sql("select current_setting('workbench.subject')").query(String.class).single());
        });
        var handoff = change(1, Reason.HANDOFF);
        assertEquals(2, assignments.transfer(inquiry, bob.subjectId(), handoff));
        assertEquals(2, assignments.transfer(inquiry, bob.subjectId(), handoff));
        assertThrows(Conflict.class, () -> assignments.transfer(inquiry, UUID.randomUUID(), handoff));
        assertThrows(Conflict.class, () -> assignments.transfer(inquiry, bob.subjectId(),
                new Change(handoff.requestKey(), 1, Reason.ABSENCE)));
        assertThrows(AccessDeniedException.class, () -> assignments.release(inquiry, change(2, Reason.ABSENCE)));
        assertThrows(AccessDeniedException.class,
                () -> transaction.executeWithoutResult(status -> assignments.requireOwner(inquiry)));
        login(bob);
        assertFalse(assignments.get(product).mine());
        assertTrue(assignments.get(inquiry).mine());
        assertEquals(due, assignments.get(inquiry).dueAt());
        var history = assignments.history(inquiry);
        assertEquals(2, history.size());
        assertEquals(Reason.MISSING_PROOF, history.getFirst().reason());
        assertEquals(alice.subjectId(), history.getLast().actorId());
        assertEquals(bob.subjectId(), history.getLast().ownerId());
        assertEquals(1L, history.getLast().evidenceRevision());
        grants(bob, product, true, true, false);
        assertNull(assignments.history(inquiry).getLast().evidenceRevision());
        var release = change(2, Reason.CORRECTION);
        assertEquals(3, assignments.release(inquiry, release));
        assertEquals(3, assignments.release(inquiry, release));
        assertEquals(Reason.CORRECTION, assignments.get(inquiry).reason());
        assertTrue(assignments.get(inquiry).canClaim());
        assertThrows(Conflict.class, () -> assignments.claim(inquiry, change(2, Reason.REASSIGNED)));
        grants(bob, inquiry, false, false, false);
        assertThrows(AccessDeniedException.class, () -> assignments.release(inquiry, release));
    }

    @Test
    void revokedOwnerCannotKeepOrSilentlyRegainTheAssignment() {
        assignments.initialize(product, alice.subjectId(), due);
        grants(bob, product, true, false, false);
        assertFalse(assignments.canReceive(product, bob.subjectId()));
        assertThrows(AccessDeniedException.class,
                () -> assignments.transfer(product, bob.subjectId(), change(1, Reason.HANDOFF)));
        grants(alice, product, false, false, false);
        assertThrows(AccessDeniedException.class, () -> assignments.get(product));
        assertThrows(AccessDeniedException.class, () -> assignments.history(product));
        assertTrue(assignments.visible().isEmpty());
        login(bob);
        assertNull(assignments.get(product).ownerId());
        assertFalse(assignments.get(product).canClaim());
        assertThrows(AccessDeniedException.class, () -> assignments.claim(product, change(1, Reason.REASSIGNED)));
        grants(bob, product, false, false, false);
        assertTrue(assignments.visible().isEmpty());
        grants(alice, product, true, true, false);
        grants(bob, product, true, true, false);
        assertNull(assignments.get(product).ownerId());
        assertTrue(assignments.get(product).canClaim());
        var claim = change(1, Reason.REASSIGNED);
        assertEquals(2, assignments.claim(product, claim));
        assertEquals(2, assignments.claim(product, claim));
        assertEquals(due, assignments.get(product).dueAt());
        assertEquals(alice.subjectId(), assignments.history(product).getLast().previousOwnerId());
        transaction.executeWithoutResult(status -> assignments.requireOwner(product));
        login(alice);
        assertThrows(Conflict.class, () -> assignments.claim(product, change(2, Reason.REASSIGNED)));
        assertThrows(AccessDeniedException.class, () -> assignments.release(product, change(2, Reason.ABSENCE)));
    }

    @Test
    void sameObjectNumberAndActorAcrossMerchantsStayIsolated() {
        assignments.initialize(product, alice.subjectId(), due);
        var other = new Identity(UUID.randomUUID(), alice.subjectId());
        var target = new ObjectKey(other.merchantId(), product.storeId(), product.workspace(), product.objectId());
        grants(other, target, true, true, false);
        login(other);
        assertTrue(assignments.visible().isEmpty());
        assertThrows(AccessDeniedException.class, () -> assignments.get(product));
        assignments.initialize(target, null, due);
        assertEquals(target, assignments.visible().getFirst().target());
        assertFalse(assignments.get(target).mine());
        transaction.executeWithoutResult(status -> {
            assignments.get(target);
            assertEquals(1, jdbc.sql("select count(*) from assignment").query(Integer.class).single());
            assertEquals(1, jdbc.sql("select count(*) from assignment_event").query(Integer.class).single());
            assertFalse(jdbc.sql("select has_table_privilege(current_user, 'assignment_event', 'UPDATE,DELETE')")
                    .query(Boolean.class).single());
        });
        assertEquals(0, jdbc.sql("select count(*) from assignment").query(Integer.class).single());
    }

    @Test
    void twoIndependentSessionsClaimExactlyOnce() throws Exception {
        assignments.initialize(product, null, due);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(claimant(alice, barrier));
            var b = pool.submit(claimant(bob, barrier));
            assertNotEquals(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
        var current = assignments.get(product);
        assertEquals(2, assignments.history(product).size());
        assertTrue(List.of(alice.subjectId(), bob.subjectId()).contains(current.ownerId()));
        for (int i = 0; i < 10; i++) assignments.get(assignments.visible().getFirst().target());
        long[] nanos = new long[30];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            var queue = assignments.visible();
            assertEquals(1, queue.size());
            assertEquals(current, assignments.get(queue.getFirst().target()));
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        System.out.printf("Assignment list + detail P95 = %.3f ms, duplicate 0/30, lost 0/30%n", nanos[28] / 1e6);
    }

    private Callable<Boolean> claimant(Identity actor, CyclicBarrier barrier) {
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
                    assertEquals(2, assignments.claim(product, change(1, Reason.REASSIGNED)));
                });
                return true;
            } catch (Conflict ignored) {
                return false;
            } finally {
                logout();
            }
        };
    }
}
