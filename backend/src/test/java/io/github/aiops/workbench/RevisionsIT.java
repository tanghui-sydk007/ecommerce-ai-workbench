package io.github.aiops.workbench;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Anchor;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.Conflict;
import io.github.aiops.workbench.evidence.Revisions.DataClass;
import io.github.aiops.workbench.evidence.Revisions.Location;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.evidence.Revisions.Source;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RevisionsIT {
    private final UUID merchant = UUID.randomUUID();
    private final UUID store = UUID.randomUUID();
    private final Identity alice = new Identity(merchant, UUID.randomUUID());
    private final Identity bob = new Identity(merchant, UUID.randomUUID());
    private final ObjectKey product = new ObjectKey(merchant, store, Workspace.PRODUCT, UUID.randomUUID());
    private final ObjectKey inquiry = new ObjectKey(merchant, store, Workspace.CASE, product.objectId());
    private final ObjectKey manual = new ObjectKey(merchant, store, Workspace.PRODUCT, UUID.randomUUID());
    private final Source old = new Source(manual, UUID.randomUUID(), 1, DataClass.TEST);
    private final Source updated = new Source(manual, old.documentId(), 2, DataClass.TEST);
    private final Location page = new Location(Anchor.PAGE, 2);
    private final Change cite = change(0, Reason.REVIEW);

    @Autowired Revisions revisions;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired AccessControl access;
    @Autowired Flyway flyway;

    private static Change change(long expected, Reason reason) {
        return new Change(UUID.randomUUID(), expected, reason);
    }

    private static void login(Identity actor) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void grants(Identity user, ObjectKey object, Field field, Action... actions) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(user.merchantId().toString(), user.subjectId().toString())
                    .query((rs, row) -> rs.getString(1)).single();
            admin.sql("delete from object_access where store_id = ? and workspace = ? and object_id = ? and field_name = ?")
                    .params(object.storeId(), object.workspace().name(), object.objectId(), field.name()).update();
            for (Action action : actions) {
                admin.sql("""
                        insert into object_access
                            (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                        values (?, ?, ?, ?, ?, ?, ?)
                        """).params(user.merchantId(), user.subjectId(), object.storeId(), object.workspace().name(),
                        object.objectId(), field.name(), action.name()).update();
            }
        });
    }

    @Test
    @Order(1)
    @DirtiesContext
    void writeBothWorkspacesAndCloseApplication() {
        grants(alice, manual, Field.ORIGINAL, Action.READ, Action.EDIT, Action.MODEL_INPUT);
        grants(alice, product, Field.SUMMARY, Action.READ, Action.EDIT, Action.MODEL_INPUT);
        grants(alice, inquiry, Field.SUMMARY, Action.READ, Action.EDIT, Action.MODEL_INPUT);
        login(alice);
        var register = change(0, Reason.RECEIVED);
        assertEquals(1, revisions.register(old, register));
        assertEquals(1, revisions.register(old, register));
        assertEquals(1, revisions.cite(product, old, page, cite));
        assertEquals(1, revisions.cite(inquiry, old, page, cite));
        assertEquals(Purpose.CUSTOMER_REPLY, revisions.forModel(inquiry, 1).purpose());
        assertThrows(Conflict.class, () -> revisions.cite(product, old, new Location(Anchor.PAGE, 3), cite));
        assertThrows(Conflict.class, () -> revisions.cite(product, old, page, change(0, Reason.CORRECTION)));
        assertThrows(Conflict.class, () -> revisions.cite(product, updated, page, change(1, Reason.REVIEW)));
        assertEquals(2, revisions.register(updated, change(1, Reason.CORRECTION)));
        assertEquals(2, revisions.cite(product, updated, page, change(1, Reason.CORRECTION)));
        assertEquals(1, revisions.cite(product, old, page, cite));
        assertThrows(AccessDeniedException.class, () -> revisions.forModel(product, 1));

        var retract = change(2, Reason.RETRACTED);
        assertEquals(3, revisions.withdraw(old, retract));
        assertEquals(3, revisions.withdraw(old, retract));
        assertThrows(Conflict.class, () -> revisions.cite(inquiry, old, page, change(1, Reason.REVIEW)));
        assertThrows(Conflict.class, () -> revisions.register(old, change(3, Reason.RECEIVED)));
        assertEquals(2, revisions.history(product).size());
        assertEquals(1, revisions.history(inquiry).size());
        grants(alice, manual, Field.ORIGINAL, Action.EDIT);
        assertThrows(AccessDeniedException.class, () -> revisions.cite(product, old, page, cite));
        grants(alice, manual, Field.ORIGINAL, Action.READ);
        grants(alice, product, Field.SUMMARY, Action.READ);
        assertThrows(AccessDeniedException.class, () -> revisions.cite(product, old, page, cite));
    }

    // Only identifiers survive the Spring restart. Bob gets a different session and a new connection pool.
    @Test
    @Order(2)
    void readAsSuccessorAfterRestart() {
        grants(bob, manual, Field.ORIGINAL, Action.READ);
        grants(bob, manual, Field.SUMMARY, Action.READ);
        grants(bob, product, Field.SUMMARY, Action.READ, Action.MODEL_INPUT);
        grants(bob, inquiry, Field.SUMMARY, Action.READ, Action.MODEL_INPUT);
        login(bob);
        var history = revisions.history(product);
        assertEquals(2, history.size());
        var original = history.getFirst();
        assertEquals(alice.subjectId(), original.actorId());
        assertEquals(cite.requestKey(), original.requestKey());
        assertEquals(Reason.REVIEW, original.reason());
        assertEquals(Purpose.SPEC_REVIEW, original.purpose());
        assertEquals(old, original.source());
        assertEquals(page, original.location());
        assertTrue(original.withdrawn());
        assertFalse(history.getLast().withdrawn());
        assertEquals(updated, history.getLast().source());
        assertEquals(Reason.CORRECTION, history.getLast().reason());
        assertEquals(Purpose.CUSTOMER_REPLY, revisions.history(inquiry).getFirst().purpose());
        var withdrawn = revisions.history(manual).getLast();
        assertEquals(Revisions.Operation.WITHDRAW, withdrawn.operation());
        assertEquals(Reason.RETRACTED, withdrawn.reason());
        assertEquals(alice.subjectId(), withdrawn.actorId());
        assertEquals(old, withdrawn.source());
        assertThrows(AccessDeniedException.class, () -> revisions.forModel(product, 2));
        grants(bob, manual, Field.ORIGINAL, Action.READ, Action.MODEL_INPUT);
        assertEquals(updated, revisions.forModel(product, 2).source());
        for (int i = 0; i < 10; i++) revisions.history(product);
        long[] nanos = new long[30];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            assertEquals(history, revisions.history(product));
            nanos[i] = System.nanoTime() - start;
            assertThrows(AccessDeniedException.class, () -> revisions.forModel(inquiry, 1));
        }
        Arrays.sort(nanos);
        System.out.printf("Revision history P95 = %.3f ms, duplicate writes 0, withdrawn references used 0/30%n",
                nanos[28] / 1e6);
        grants(bob, manual, Field.ORIGINAL);
        assertTrue(revisions.history(product).isEmpty());
        assertThrows(AccessDeniedException.class, () -> revisions.forModel(product, 2));
        grants(bob, inquiry, Field.SUMMARY);
        assertThrows(AccessDeniedException.class, () -> revisions.history(inquiry));
    }

    @Test
    void tenantBoundaryAlsoAppliesWithoutServicePredicates() {
        var other = new Identity(UUID.randomUUID(), alice.subjectId());
        var target = new ObjectKey(other.merchantId(), store, Workspace.PRODUCT, product.objectId());
        var owner = new ObjectKey(other.merchantId(), store, Workspace.PRODUCT, manual.objectId());
        var source = new Source(owner, old.documentId(), 1, DataClass.TEST);
        grants(other, owner, Field.ORIGINAL, Action.READ, Action.EDIT);
        grants(other, target, Field.SUMMARY, Action.READ, Action.EDIT);
        login(other);
        assertThrows(AccessDeniedException.class, () -> revisions.history(product));
        assertThrows(AccessDeniedException.class, () -> revisions.cite(target, old, page, cite));
        assertEquals(1, revisions.register(source, change(0, Reason.RECEIVED)));
        assertEquals(1, revisions.cite(target, source, page, cite));
        assertEquals(source, revisions.history(target).getFirst().source());
        transaction.executeWithoutResult(status -> {
            access.require(target, Field.SUMMARY, Action.READ);
            assertEquals(2, jdbc.sql("select count(*) from audit_entry").query(Integer.class).single());
            assertEquals(1, jdbc.sql("select count(*) from source_rev").query(Integer.class).single());
            assertFalse(jdbc.sql("select has_table_privilege(current_user, 'audit_entry', 'UPDATE,DELETE')")
                    .query(Boolean.class).single());
        });
        assertEquals(0, jdbc.sql("select count(*) from audit_entry").query(Integer.class).single());
    }

    @Test
    void dependentOperationsMustHoldATransactionAndUseTheirOwnGrant() {
        var target = new ObjectKey(merchant, store, Workspace.CASE, UUID.randomUUID());
        login(alice);
        grants(alice, target, Field.SUMMARY, Action.READ, Action.EDIT);
        grants(alice, target, Field.ORIGINAL, Action.EDIT);
        assertThrows(IllegalTransactionStateException.class, () -> revisions.lockForRead(target));
        assertThrows(IllegalTransactionStateException.class, () -> revisions.lockForEdit(target));
        transaction.executeWithoutResult(tx -> {
            assertEquals(0, revisions.lockForRead(target));
            assertEquals(0, revisions.lockForEdit(target));
            assertEquals(0, jdbc.sql("select count(*) from object_revision where object_id = ?")
                    .param(target.objectId()).query(Integer.class).single());
        });
        revisions.register(new Source(target, UUID.randomUUID(), 1, DataClass.TEST), change(0, Reason.RECEIVED));
        transaction.executeWithoutResult(tx -> assertEquals(1, revisions.lockForEdit(target)));
        grants(alice, target, Field.SUMMARY, Action.READ);
        transaction.executeWithoutResult(tx -> assertEquals(1, revisions.lockForRead(target)));
        assertThrows(AccessDeniedException.class,
                () -> transaction.executeWithoutResult(tx -> revisions.lockForEdit(target)));
        grants(alice, target, Field.SUMMARY);
        assertThrows(AccessDeniedException.class,
                () -> transaction.executeWithoutResult(tx -> revisions.lockForRead(target)));
    }

    @Test
    void readOnlySnapshotSurvivesAConcurrentMaterialRevision() {
        var target = new ObjectKey(merchant, store, Workspace.PRODUCT, UUID.randomUUID());
        var document = UUID.randomUUID();
        login(alice);
        grants(alice, target, Field.SUMMARY, Action.READ, Action.EDIT);
        grants(alice, target, Field.ORIGINAL, Action.READ, Action.EDIT);
        revisions.register(new Source(target, document, 1, DataClass.TEST), change(0, Reason.RECEIVED));

        var snapshot = new TransactionTemplate(transaction.getTransactionManager());
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        var writer = new TransactionTemplate(transaction.getTransactionManager());
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.executeWithoutResult(tx -> {
            assertEquals(1, revisions.history(target).size());
            writer.executeWithoutResult(other -> revisions.register(
                    new Source(target, document, 2, DataClass.TEST), change(1, Reason.CORRECTION)));
            assertEquals(1, revisions.lockForRead(target));
        });
        transaction.executeWithoutResult(tx -> assertEquals(2, revisions.lockForRead(target)));
        grants(alice, target, Field.SUMMARY);
        assertThrows(AccessDeniedException.class, () -> snapshot.executeWithoutResult(tx -> revisions.lockForRead(target)));
    }

    @Test
    void oneConcurrentWriterWinsOnSeparateConnections() throws Exception {
        var target = new ObjectKey(merchant, store, Workspace.CASE, UUID.randomUUID());
        var source = new Source(target, UUID.randomUUID(), 1, DataClass.TEST);
        for (var actor : List.of(alice, bob)) {
            grants(actor, target, Field.SUMMARY, Action.READ, Action.EDIT);
            grants(actor, target, Field.ORIGINAL, Action.READ, Action.EDIT);
        }
        login(alice);
        revisions.register(source, change(0, Reason.RECEIVED));
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(writer(alice, source, barrier));
            var b = pool.submit(writer(bob, source, barrier));
            assertNotEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
        assertEquals(2, revisions.history(target).size());
    }

    private Callable<Boolean> writer(Identity actor, Source source, CyclicBarrier barrier) {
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
                    var request = new Change(cite.requestKey(), 1, Reason.REVIEW);
                    assertEquals(2, revisions.cite(source.owner(), source, page, request));
                });
                return true;
            } catch (Conflict ignored) {
                return false;
            } finally {
                logout();
            }
        };
    }

    @Test
    void registersAndReadsSandboxDataClass() {
        var target = new ObjectKey(merchant, store, Workspace.PRODUCT, UUID.randomUUID());
        grants(alice, target, Field.SUMMARY, Action.READ, Action.EDIT);
        grants(alice, target, Field.ORIGINAL, Action.READ, Action.EDIT);
        login(alice);
        var sandboxSource = new Source(target, UUID.randomUUID(), 1, DataClass.SANDBOX);
        assertEquals(1, revisions.register(sandboxSource, change(0, Reason.RECEIVED)));
        var history = revisions.history(target);
        assertEquals(1, history.size());
        assertEquals(DataClass.SANDBOX, history.getFirst().source().dataClass());
    }
}
