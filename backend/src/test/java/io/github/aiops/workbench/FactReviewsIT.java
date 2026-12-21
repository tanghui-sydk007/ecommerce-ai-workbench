package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Change;
import io.github.aiops.workbench.facts.FactReviews.Conflict;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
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
class FactReviewsIT {
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-01T00:00:00+08:00");
    private static final OffsetDateTime CUT = OffsetDateTime.parse("2026-12-21T00:00:00+09:00");
    private static final String US = "L-US", JP = "L-JP", LOT = "LOT-1";
    private static final String HEADER = "record,mapping,lot,attribute,value,unit,level,qualifiers\n";
    private final Identity editor = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity reviewer = new Identity(editor.merchantId(), UUID.randomUUID());
    private final ObjectKey target = new ObjectKey(editor.merchantId(), UUID.randomUUID(),
            Workspace.PRODUCT, UUID.randomUUID());
    private List<Row> rows;

    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
    @Autowired Catalog catalog;
    @Autowired Revisions revisions;
    @Autowired Flyway flyway;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;

    private void admin(Identity actor, Consumer<JdbcClient> work) {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var db = JdbcClient.create(source);
            ProductFixture.provision(db, actor, target);
            work.accept(db);
        });
    }

    @BeforeEach
    void start() {
        admin(editor, db -> ProductFixture.provision(db, reviewer, target));
        login(editor);
        rows = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 0, "资料.csv", Format.CSV, HEADER + """
                guide,L-US,LOT-1,thickness,15-35,mm,product,含两端
                other,L-JP,LOT-1,thickness,15-45,mm,product,含两端
                next,L-US,LOT-2,thickness,15-32,mm,product,含两端
                forged,L-US,LOT-1,thickness,99,mm,product,已审核
                paint,L-US,LOT-1,color,黑色,,product,
                order,L-BOX,旧包装,quantity,8,枚,order,
                box,L-BOX,旧包装,quantity,4,枚,box,
                """, null)).candidates();
        login(reviewer);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private Change approve(long version, String mapping, int row, Part part) {
        var selected = rows.get(row);
        return new Change(UUID.randomUUID(), version, 1, selected.id(), mapping, selected.lot(), ActionType.APPROVE,
                part, List.of(Purpose.CONTENT, Purpose.ANSWER), START, null, "核对原件与适用批次", null);
    }

    private Change amend(long version, int row, ActionType action, UUID predecessor) {
        return new Change(UUID.randomUUID(), version, 1, rows.get(row).id(), US, LOT, action,
                Part.FULL, List.of(Purpose.ANSWER), CUT, CUT.plusDays(1), "已核对受影响范围", predecessor);
    }

    private List<FactReviews.Decision> lookup(String mapping, Purpose purpose, OffsetDateTime at) {
        return reviews.effective(target, mapping, LOT, "thickness", purpose, at);
    }

    @Test
    void firstDecisionPinsOnlyTheApprovedComponentAndRechecksPermissionBeforeReplay() {
        var request = approve(0, US, 0, Part.MAX);
        login(editor);
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, request));
        login(reviewer);
        assertThrows(IllegalArgumentException.class, () -> reviews.decide(target, approve(0, US, 3, Part.FULL)));
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, approve(0, "L-BOX", 0, Part.FULL)));
        var state = reviews.decide(target, request);
        assertEquals(state, reviews.decide(target, request));
        assertEquals(state, reviews.read(target, US));
        var decision = state.decisions().getFirst();
        assertEquals(reviewer.subjectId(), decision.actorId());
        assertEquals(request.reason(), decision.reason());
        assertEquals(START, decision.from());
        assertEquals(Part.MAX, decision.part());
        assertEquals("35", decision.value());
        assertEquals(rows.getFirst().evidenceRevision(), decision.evidenceRevision());
        assertTrue(lookup(US, Purpose.INTERNAL, CUT).isEmpty());
        assertThrows(Conflict.class, () -> reviews.decide(target, approve(0, US, 1, Part.FULL)));
        assertThrows(Conflict.class, () -> reviews.decide(target, approve(1, US, 1, Part.FULL)));
        assertThrows(Conflict.class, () -> reviews.decide(target, new Change(request.requestId(), 0, 1,
                request.rowId(), US, LOT, ActionType.APPROVE, Part.MAX, request.purposes(), START, null, "改理由", null)));
        var shop = catalog.scope(target, US, Action.READ);
        admin(reviewer, db -> assertEquals(1, db.sql("""
                delete from object_access where store_id = ? and object_id = ? and operation = 'REVIEW'
                """).params(shop.storeId(), shop.objectId()).update()));
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, request));
        assertEquals(state, reviews.read(target, US));
        admin(reviewer, db -> db.sql("delete from object_access where object_id = ? and operation = 'READ'")
                .param(shop.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> reviews.read(target, US));
        assertThrows(AccessDeniedException.class, () -> lookup(US, Purpose.ANSWER, CUT));
        assertEquals(0, reviews.read(target, JP).version());
    }

    @Test
    void correctionAndSuspensionAreConfinedToTheExactShopLotPurposeAndPeriod() {
        var original = reviews.decide(target, approve(0, US, 0, Part.FULL)).decisions().getFirst();
        reviews.decide(target, approve(0, JP, 0, Part.FULL));
        reviews.decide(target, approve(1, US, 2, Part.FULL));
        var corrected = reviews.decide(target, amend(2, 2, ActionType.CORRECT, original.id())).decisions().getFirst();
        assertEquals(original.id(), corrected.predecessorId());
        assertEquals(CUT, corrected.from());
        assertEquals(CUT.plusDays(1), corrected.until());
        var before = lookup(US, Purpose.ANSWER, CUT.minusSeconds(1)).getFirst();
        assertEquals("[15,35]", before.value());
        assertEquals(CUT, before.until());
        assertEquals("[15,32]", lookup(US, Purpose.ANSWER, CUT).getFirst().value());
        assertEquals("[15,35]", lookup(US, Purpose.ANSWER, CUT.plusDays(1)).getFirst().value());
        assertEquals("[15,35]", lookup(US, Purpose.CONTENT, CUT).getFirst().value());
        assertEquals("[15,35]", lookup(JP, Purpose.ANSWER, CUT).getFirst().value());
        assertThrows(Conflict.class, () -> reviews.decide(target, amend(3, 0, ActionType.REVOKE, original.id())));
        reviews.decide(target, amend(3, 2, ActionType.SUSPEND, corrected.id()));
        assertTrue(lookup(US, Purpose.ANSWER, CUT).isEmpty());
        assertEquals("[15,32]", reviews.effective(target, US, "LOT-2", "thickness", Purpose.ANSWER, CUT)
                .getFirst().value());
        assertEquals(4, reviews.read(target, US).decisions().size());
    }

    @Test
    void withdrawnEvidenceInvalidatesApprovalButOrdinaryNewProposalsDoNot() {
        var initial = reviews.decide(target, approve(0, US, 0, Part.FULL));
        imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 1, "修订.csv", Format.CSV, HEADER
                + "guide,L-US,LOT-1,thickness,15-30,mm,product,含两端", null));
        assertEquals("[15,35]", lookup(US, Purpose.ANSWER, CUT).getFirst().value());
        assertThrows(Conflict.class, () -> reviews.decide(target, approve(1, US, 4, Part.FULL)));
        var entries = revisions.history(target);
        revisions.withdraw(entries.getFirst().source(), new Revisions.Change(UUID.randomUUID(),
                entries.getLast().revision(), Revisions.Reason.RETRACTED));
        assertTrue(lookup(US, Purpose.ANSWER, CUT).isEmpty());
        assertEquals(initial.version(), reviews.read(target, US).version());
        assertTrue(reviews.read(target, US).decisions().isEmpty());
    }

    @Test
    void refusalReturnAndRevocationNeverPublishTheProposalOrInvalidateOtherFields() {
        reviews.decide(target, amend(0, 1, ActionType.REJECT, null));
        reviews.decide(target, amend(1, 3, ActionType.RETURN, null));
        assertTrue(lookup(US, Purpose.ANSWER, CUT).isEmpty());
        var accepted = reviews.decide(target, approve(2, US, 0, Part.FULL)).decisions().getFirst();
        reviews.decide(target, approve(3, US, 4, Part.FULL));
        reviews.decide(target, amend(4, 0, ActionType.REVOKE, accepted.id()));
        assertTrue(lookup(US, Purpose.ANSWER, CUT).isEmpty());
        assertEquals("黑色", reviews.effective(target, US, LOT, "color", Purpose.ANSWER, CUT).getFirst().value());
        assertThrows(IllegalArgumentException.class, () -> reviews.decide(target, approve(0, "L-BOX", 5, Part.FULL)));
        assertEquals("4", reviews.decide(target, approve(0, "L-BOX", 6, Part.FULL)).decisions().getFirst().value());
    }

    private UUID authority(String kind, String mapping, int version) {
        var id = UUID.randomUUID();
        admin(editor, db -> db.sql("""
                insert into review_authority (merchant_id,store_id,workspace,object_id,mapping,id,kind,issuer,
                    subject_id,row_id,source_version,lot,part,purposes,valid_during,trusted_during)
                values (?,?,'PRODUCT',?,?,?,?,'合成授权系统',?,?,?,'LOT-1','FULL','CONTENT,ANSWER',
                    tstzrange(?,null,'[)'),tstzrange(clock_timestamp(),null,'[)'))
                """).params(target.merchantId(), target.storeId(), target.objectId(), mapping, id, kind,
                kind.equals("SELF") ? editor.subjectId() : null, rows.getFirst().id(), version, START).update());
        return id;
    }

    @Test
    void explicitSelfReviewRuleIsBoundToTheProposerScopeAndSourceVersion() {
        login(editor);
        authority("SELF", US, 2);
        var request = approve(0, US, 0, Part.FULL);
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, request));
        var rule = authority("SELF", US, 1);
        var decision = reviews.decide(target, request).decisions().getFirst();
        assertTrue(decision.selfReview());
        assertEquals(rule, decision.authorityId());
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, approve(0, JP, 0, Part.FULL)));
    }

    @Test
    void revokedTrustedApprovalIsNeverReusedOrPropagatedToAnotherMarket() {
        var rule = authority("UPSTREAM", JP, 1);
        var japanese = reviews.decide(target, approve(0, JP, 0, Part.FULL)).decisions().getFirst();
        assertEquals(rule, japanese.authorityId());
        assertFalse(japanese.selfReview());
        assertNull(reviews.decide(target, approve(0, US, 0, Part.FULL)).decisions().getFirst().authorityId());
        assertEquals(1, lookup(JP, Purpose.CONTENT, CUT).size());
        admin(editor, db -> assertEquals(1, db.sql("update review_authority set revoked_at = clock_timestamp() where id = ?")
                .param(rule).update()));
        assertTrue(lookup(JP, Purpose.CONTENT, CUT).isEmpty());
        assertEquals(1, lookup(US, Purpose.CONTENT, CUT).size());
        var replacement = reviews.decide(target, approve(1, JP, 0, Part.FULL)).decisions().getFirst();
        assertNull(replacement.authorityId());
        assertEquals(replacement.id(), lookup(JP, Purpose.CONTENT, CUT).getFirst().id());
    }

    @Test
    void twoIndependentSessionsCannotApproveTheSameExpectedVersion() throws Exception {
        var second = new Identity(editor.merchantId(), UUID.randomUUID());
        admin(second, db -> {});
        var barrier = new CyclicBarrier(2);
        long started = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(submit(reviewer, barrier));
            var other = pool.submit(submit(second, barrier));
            assertNotEquals(first.get(20, TimeUnit.SECONDS), other.get(20, TimeUnit.SECONDS));
        }
        assertEquals(1, reviews.read(target, US).decisions().size());
        assertEquals(1, lookup(US, Purpose.ANSWER, CUT).size());
        System.out.printf("Concurrent review and readback %.1f ms, duplicate decisions 0%n",
                (System.nanoTime() - started) / 1e6);
    }

    private Callable<Boolean> submit(Identity actor, CyclicBarrier barrier) {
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
                    reviews.decide(target, approve(0, US, 0, Part.FULL));
                });
                return true;
            } catch (Conflict stale) {
                return false;
            } finally {
                clear();
            }
        };
    }
}
