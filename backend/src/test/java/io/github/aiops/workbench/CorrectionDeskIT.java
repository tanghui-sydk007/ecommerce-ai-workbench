package io.github.aiops.workbench;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionDesk.*;
import io.github.aiops.workbench.cases.CorrectionRules.*;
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

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class CorrectionDeskIT {
    private static final Instant T09 = Instant.parse("2026-12-12T00:00:00Z"); // 09:00 +09:00
    private static final Instant T10 = Instant.parse("2026-12-12T01:00:00Z"); // 10:00 +09:00
    private static final Instant T11 = Instant.parse("2026-12-12T02:00:00Z"); // 11:00 +09:00
    private static final Instant T11_05 = Instant.parse("2026-12-12T02:05:00Z");
    private static final Instant T12 = Instant.parse("2026-12-12T03:00:00Z"); // 12:00 +09:00
    private static final Instant T12_05 = Instant.parse("2026-12-12T03:05:00Z");

    private final UUID merchant = UUID.randomUUID();
    private final UUID otherMerchant = UUID.randomUUID();
    private final UUID staffA = UUID.randomUUID();
    private final UUID staffB = UUID.randomUUID();
    private final UUID outsider = UUID.randomUUID();
    private final UUID shop = UUID.randomUUID();
    private final UUID case1 = new UUID(0, 1001);
    private final UUID case2 = new UUID(0, 1002);

    @Autowired CorrectionDesk corrections;
    @Autowired Flyway flyway;

    private void provision(UUID tenant, UUID subject, Consumer<JdbcClient> changes) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(tenant.toString(), subject.toString()).query((rs, row) -> rs.getString(1)).single();
            changes.accept(admin);
        });
    }

    private void actAs(UUID tenant, UUID subject) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(new Identity(tenant, subject), null, List.of()));
    }

    @BeforeEach
    void setup() {
        for (UUID actor : List.of(staffA, staffB)) {
            provision(merchant, actor, admin -> {
                for (UUID cid : List.of(case1, case2)) {
                    admin.sql("""
                            insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                            select ?,?,?,'CASE',?,field,op from (values ('SUMMARY'),('ORIGINAL')) f(field)
                            cross join (values ('READ'),('EDIT')) actions(op)
                            """).params(merchant, actor, shop, cid).update();
                }
            });
        }
        provision(merchant, staffA, admin -> {
            seedCase(admin, case1, "T-JP-1", "J1", "B", 3);
            seedCase(admin, case2, "T-JP-2", "J2", "B", 1);
        });
        actAs(merchant, staffA);
    }

    private void seedCase(JdbcClient admin, UUID objectId, String ticket, String orderRef, String edition, int messages) {
        admin.sql("""
                insert into assignment (merchant_id,store_id,workspace,object_id,due_at,requires_original,revision)
                values (?,?,'CASE',?,?,true,1)
                """).params(merchant, shop, objectId, OffsetDateTime.parse("2026-12-13T10:00:00+09:00")).update();
        admin.sql("""
                insert into case_contact (merchant_id,store_id,object_id,source,ticket_key,order_key,edition,messages,revision)
                values (?,?,?,'jp-desk',?,?,?,?,1)
                """).params(merchant, shop, objectId, "tk-" + ticket, "ord-" + orderRef, edition, messages).update();
        admin.sql("""
                insert into case_order_ref (
                    merchant_id,store_id,object_id,ticket,order_ref,line_ref,market,source_zone,
                    due_at,deadline_ref,deadline_observed_at
                ) values (?,?,?,?,?,?,'JP','Asia/Tokyo',?,'dl-1',?)
                """).params(merchant, shop, objectId, ticket, orderRef, orderRef + "-1",
                OffsetDateTime.parse("2026-12-13T10:00:00+09:00"),
                OffsetDateTime.parse("2026-12-12T09:00:00+09:00")).update();
    }

    private void recordCommunicationEnd(UUID objectId, UUID actor, String ref) {
        provision(merchant, actor, admin -> admin.sql("""
                insert into case_activity (
                    merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,source_ref,observed_at
                ) values (?,?,?,(select coalesce(max(revision),0)+1 from case_activity where merchant_id=? and store_id=? and object_id=?),
                          ?,?,?,'END',?,?)
                """).params(merchant, shop, objectId, merchant, shop, objectId, actor, UUID.randomUUID(),
                "end-" + ref, ref, OffsetDateTime.parse("2026-12-12T10:30:00+09:00")).update());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void concurrentDispatchCreatesExactlyOneSharedCorrectionAndSeparateSlotCreatesAnother() throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            long startNs = System.nanoTime();
            Future<CorrectionView> f1 = pool.submit(() -> {
                actAs(merchant, staffA);
                barrier.await(5, TimeUnit.SECONDS);
                return corrections.dispatch(shop, new DispatchRequest(
                        UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                        "35 mm", "V2", "change-1", T10, staffA, staffB, T12));
            });
            Future<CorrectionView> f2 = pool.submit(() -> {
                actAs(merchant, staffB);
                barrier.await(5, TimeUnit.SECONDS);
                return corrections.dispatch(shop, new DispatchRequest(
                        UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                        "35 mm", "V2", "change-1", T10, staffB, staffA, T12));
            });
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            System.out.println("Concurrent shared correction dispatch (2 threads): " + elapsedMs + " ms, duplicate=0");

            assertEquals(r1.id(), r2.id(), "Concurrent dispatch for same target must converge on one correction");
            assertTrue(r1.reused() ^ r2.reused(), "Exactly one thread creates and the other reuses");

            // Distinct slot creates a separate correction target verified independently.
            actAs(merchant, staffA);
            var otherSlot = corrections.dispatch(shop, new DispatchRequest(
                    UUID.randomUUID(), "L-JP", "image-3", "thickness-max-35mm",
                    "35 mm", "V2", "change-2", T10, staffA, staffB, T12));
            assertNotEquals(r1.id(), otherSlot.id());
            assertFalse(otherSlot.reused());

            var board = corrections.board(shop, 100);
            assertEquals(2, board.corrections().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void prd54WalkthroughMisshipSplitLateScreenshotAndSingleReopenOnDoubleRegression() {
        // Dispatch shared JP image-2 correction.
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));

        // Attach per-case requirements: Case 1 needs COMMUNICATION + DISPLAY_CHANGE + SUBMISSION.
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, staffA, staffA, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), staffA, staffB, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "submit", ProofKind.SUBMISSION, true, corr.id(), staffA, staffB, T12));

        // Case 2 initially linked to same image-2 correction + COMMUNICATION.
        corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, staffB, staffB, T12));
        var case2BeforeSplit = corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "img-curr", ProofKind.DISPLAY_CURRENT, true, corr.id(), staffB, staffA, T12));
        UUID case2ImgReqId = case2BeforeSplit.requirements().stream()
                .filter(r -> "img-curr".equals(r.itemKey())).findFirst().orElseThrow().requirementId();

        // 1. Communication ends on Case 1 while image is unverified -> Case 1 MUST stay open (cannot close RESOLVED).
        recordCommunicationEnd(case1, staffA, "end-j1");
        assertThrows(Conflict.class, () -> corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "试图提前结案", null, null)));

        // 2. Case 2 confirmed MISSHIP -> exclude Case 2's image requirement, verify MISSHIP, close Case 2.
        // Shared image-2 correction MUST remain intact for Case 1.
        actAs(merchant, staffB);
        corrections.excludeRequirement(shop, case2, case2ImgReqId,
                new ExcludeRequest(UUID.randomUUID(), "第二单实物核实为错发，解除与错图改版关联"));
        var case2WithMisship = corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "misship", ProofKind.MISSHIP, true, null, staffB, staffB, T12));
        UUID misshipReqId = case2WithMisship.requirements().stream()
                .filter(r -> "misship".equals(r.itemKey())).findFirst().orElseThrow().requirementId();
        corrections.verifyMisship(shop, case2, misshipReqId,
                new VerifyMisshipRequest(UUID.randomUUID(), "已核实仓库错发批次凭证 #SHIP-2"));
        recordCommunicationEnd(case2, staffB, "end-j2");
        var closedCase2 = corrections.closeCase(shop, case2,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "错发核实与客户沟通均完成", null, null));
        assertTrue(closedCase2.closed());
        assertEquals(ClosureResult.RESOLVED, closedCase2.activeClosureResult());

        // Verify shared correction still active and still linked to Case 1.
        actAs(merchant, staffA);
        var afterSplitBoard = corrections.board(shop, 100);
        assertEquals(1, afterSplitBoard.corrections().size());
        assertFalse(afterSplitBoard.corrections().getFirst().closed());
        assertEquals(1, afterSplitBoard.corrections().getFirst().linkedCaseCount());

        // 3. 10:00 ACCEPTED channel receipt -> submission verified, display still UNVERIFIED -> Case 1 still cannot close.
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.ACCEPTED, "jp-channel", "acc-10", "1",
                null, "V2", "change-1", Coverage.CLEAR, "receipt/acc-10", T10, T10.plusSeconds(20)));
        assertThrows(Conflict.class, () -> corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "仅有回执未核前台", null, null)));

        // 4. 11:00 clear observation 35 mm (V2, change-1) -> eligible -> explicit human close of correction & Case 1.
        var after11 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-11", "1",
                "35 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-11.png", T11, T11.plusSeconds(15)));
        assertFalse(after11.closed(), "Evidence arrival must never auto-close without explicit human closure");
        assertTrue(after11.status().changeVerified());

        var closedCorr = corrections.closeCorrection(shop, corr.id(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "日店图二已核实更新为 35 mm", null, null));
        assertTrue(closedCorr.closed());
        var closedCase1 = corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "沟通、受理与图二改版全部核实", null, null));
        assertTrue(closedCase1.closed());
        assertEquals(0, closedCase1.reopenCount());

        // 5. 11:05 arrives late 09:00 screenshot (45 mm) -> history only, MUST NOT regress or reopen!
        var afterLate09 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-09-late", "1",
                "45 mm", "V1", null, Coverage.CLEAR, "shot/obs-09.png", T09, T11_05));
        assertTrue(afterLate09.closed());
        assertEquals(0, afterLate09.reopenCount());

        // 6. 12:00 credible regression (45 mm) arrives TWICE (two distinct evidence records) ->
        // reopens shared correction ONCE and Case 1 ONCE; Case 2 (MISSHIP) stays CLOSED; Case 1 communication stays ENDED!
        var afterRegress1 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12-a", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12-a.png", T12, T12.plusSeconds(10)));
        assertFalse(afterRegress1.closed());
        assertEquals(1, afterRegress1.reopenCount());

        var afterRegress2 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12-b", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12-b.png", T12_05, T12_05.plusSeconds(10)));
        assertFalse(afterRegress2.closed());
        assertEquals(1, afterRegress2.reopenCount(), "Second regression evidence must NOT reopen same cycle twice");

        var finalBoard = corrections.board(shop, 100);
        var c1Final = finalBoard.cases().stream().filter(c -> case1.equals(c.caseId())).findFirst().orElseThrow();
        var c2Final = finalBoard.cases().stream().filter(c -> case2.equals(c.caseId())).findFirst().orElseThrow();

        assertFalse(c1Final.closed(), "Case 1 must be reopened");
        assertEquals(1, c1Final.reopenCount(), "Case 1 must reopen exactly once despite two regression proofs");
        assertTrue(c1Final.communicationEnded(), "Customer communication END evidence must remain intact");

        assertTrue(c2Final.closed(), "Case 2 (MISSHIP) must stay closed unaffected by image-2 regression");
        assertEquals(ClosureResult.RESOLVED, c2Final.activeClosureResult());
        assertEquals(0, c2Final.reopenCount());

        // Feedback rate: 2 distinct orders / 100 comparable orders = 2.00% (despite 4 messages total).
        assertEquals(2, finalBoard.feedbackRate().observedOrders());
        assertEquals(new BigDecimal("2.00"), finalBoard.feedbackRate().ratePercent());
        assertEquals("KNOWN", finalBoard.feedbackRate().denominatorStatus());

        // Without denominator: rate is null, observedOrders still 2.
        var noDenom = corrections.board(shop, null);
        assertEquals(2, noDenom.feedbackRate().observedOrders());
        assertNull(noDenom.feedbackRate().ratePercent());
        assertEquals("UNKNOWN", noDenom.feedbackRate().denominatorStatus());
    }

    @Test
    void targetUpdateRequiresReasonAndInvalidatesPriorObservation() {
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-11", "1",
                "35 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-11.png", T11, T11.plusSeconds(10)));

        // Stale revision rejected.
        assertThrows(Conflict.class, () -> corrections.updateTarget(shop, corr.id(), new TargetUpdateRequest(
                UUID.randomUUID(), 99, "thickness-max-32mm", "32 mm", "V3", "change-2", T12, "新批调整上限")));

        // Valid target change requires reason and forces re-verification (old 11:00 obs predates T12 change).
        var updated = corrections.updateTarget(shop, corr.id(), new TargetUpdateRequest(
                UUID.randomUUID(), 1, "thickness-max-32mm", "32 mm", "V3", "change-2", T12, "新批调整上限为 32 mm"));
        assertEquals(2, updated.revision());
        assertEquals("32 mm", updated.expectedValue());
        assertFalse(updated.status().changeVerified(), "Changing target must force re-verification");
    }

    @Test
    void unresolvedStoppedRequiresRiskAndConditionAndCrossMerchantIsBlocked() {
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), staffA, staffB, T12));

        // UNRESOLVED_STOPPED without risk/condition rejected by request validation.
        assertThrows(IllegalArgumentException.class, () -> new CloseRequest(
                UUID.randomUUID(), ClosureResult.UNRESOLVED_STOPPED, "渠道暂不支持", null, null));

        var stopped = corrections.closeCase(shop, case1, new CloseRequest(
                UUID.randomUUID(), ClosureResult.UNRESOLVED_STOPPED, "渠道活动锁定图片无法更新",
                "活动期内仍展示 45 mm", "活动结束后 24 小时内复核改图"));
        assertTrue(stopped.closed());
        assertEquals(ClosureResult.UNRESOLVED_STOPPED, stopped.activeClosureResult());

        // Cross-merchant and unauthorized actor are strictly blocked.
        actAs(otherMerchant, outsider);
        assertThrows(AccessDeniedException.class, () -> corrections.board(shop, 100));
        assertThrows(AccessDeniedException.class, () -> corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "thickness-max-35mm",
                "35 mm", "V2", "change-1", T10, outsider, outsider, T12)));
        assertThrows(AccessDeniedException.class, () -> corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-x", "1",
                "35 mm", "V2", "change-1", Coverage.CLEAR, "shot/x.png", T11, T11.plusSeconds(5))));
    }
}
