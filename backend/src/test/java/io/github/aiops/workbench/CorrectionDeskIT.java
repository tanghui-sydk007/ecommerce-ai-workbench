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

import io.github.aiops.workbench.assignment.Assignments;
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
import org.springframework.dao.DataAccessException;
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
    private final UUID productOps = UUID.randomUUID();
    private final UUID readOnlyUser = UUID.randomUUID();
    private final UUID outsider = UUID.randomUUID();
    private final UUID shop = UUID.randomUUID();
    private final UUID otherShop = UUID.randomUUID();
    private final UUID case1 = new UUID(0, 1001);
    private final UUID case2 = new UUID(0, 1002);
    private final UUID prod1 = new UUID(0, 2001);

    @Autowired CorrectionDesk corrections;
    @Autowired Assignments assignments;
    @Autowired Flyway flyway;
    @Autowired JdbcClient runtimeJdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager runtimeTx;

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
        // PRODUCT-only operations user: holds PRODUCT SUMMARY READ/EDIT in shop, ZERO CASE grants.
        provision(merchant, productOps, admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                values (?,?,?,'PRODUCT',?,'SUMMARY','READ'),
                       (?,?,?,'PRODUCT',?,'SUMMARY','EDIT')
                """).params(merchant, productOps, shop, prod1, merchant, productOps, shop, prod1).update());

        // Read-only user: holds CASE SUMMARY READ only (no EDIT, no ORIGINAL).
        provision(merchant, readOnlyUser, admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                values (?,?,?,'CASE',?,'SUMMARY','READ')
                """).params(merchant, readOnlyUser, shop, case1).update());

        // Initialize real assignments first (case_contact references assignment), then seed case rows.
        actAs(merchant, staffA);
        assignments.initialize(new ObjectKey(merchant, shop, Workspace.CASE, case1), staffA, T12, true);
        assignments.initialize(new ObjectKey(merchant, shop, Workspace.CASE, case2), staffB, T12, true);
        provision(merchant, staffA, admin -> {
            seedCase(admin, case1, "T-JP-1", "J1", "B", "L-JP", 3);
            seedCase(admin, case2, "T-JP-2", "J2", "B", "L-JP", 1);
        });
    }

    private void seedCase(JdbcClient admin, UUID objectId, String ticket, String orderRef,
                          String edition, String mapping, int messages) {
        admin.sql("""
                insert into case_contact (merchant_id,store_id,object_id,source,ticket_key,order_key,edition,messages,revision)
                values (?,?,?,'jp-desk',?,?,?,?,1)
                """).params(merchant, shop, objectId, "tk-" + ticket, "ord-" + orderRef, edition, messages).update();
        admin.sql("""
                insert into case_order_ref (
                    merchant_id,store_id,object_id,ticket,order_ref,line_ref,market,source_zone,
                    due_at,deadline_ref,deadline_observed_at,label_edition,label_mapping
                ) values (?,?,?,?,?,?,'JP','Asia/Tokyo',?,'dl-1',?,?,?)
                """).params(merchant, shop, objectId, ticket, orderRef, orderRef + "-1",
                OffsetDateTime.parse("2026-12-13T10:00:00+09:00"),
                OffsetDateTime.parse("2026-12-12T09:00:00+09:00"), edition, mapping).update();
    }

    private void recordCommunicationEnd(UUID objectId, UUID actor, String ref, OffsetDateTime observedAt) {
        provision(merchant, actor, admin -> admin.sql("""
                insert into case_activity (
                    merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,source_ref,observed_at
                ) values (?,?,?,(select coalesce(max(revision),0)+1 from case_activity where merchant_id=? and store_id=? and object_id=?),
                          ?,?,?,'END',?,?)
                """).params(merchant, shop, objectId, merchant, shop, objectId, actor, UUID.randomUUID(),
                "end-" + ref, ref, observedAt).update());
    }

    private void recordCommunicationEnd(UUID objectId, UUID actor, String ref) {
        recordCommunicationEnd(objectId, actor, ref, OffsetDateTime.parse("2026-12-12T10:30:00+09:00"));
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
                        UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                        "35 mm", "V2", "change-1", T10, staffA, staffB, T12));
            });
            Future<CorrectionView> f2 = pool.submit(() -> {
                actAs(merchant, staffB);
                barrier.await(5, TimeUnit.SECONDS);
                return corrections.dispatch(shop, new DispatchRequest(
                        UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                        "35 mm", "V2", "change-1", T10, staffB, staffA, T12));
            });
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            System.out.println("Concurrent shared correction dispatch (2 threads): " + elapsedMs + " ms, duplicate=0");

            assertEquals(r1.id(), r2.id(), "Concurrent dispatch for same target must converge on one correction");
            assertTrue(r1.reused() ^ r2.reused(), "Exactly one thread creates and the other reuses");

            actAs(merchant, staffA);
            var otherSlot = corrections.dispatch(shop, new DispatchRequest(
                    UUID.randomUUID(), "L-JP", "image-3", "img2-35mm",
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
    void prd54WalkthroughMisshipSplitLateScreenshotAndSingleReopenByProductOpsActor() {
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));

        // Initial board sees both open L-JP B cases as candidate common-cause hint.
        var initialBoard = corrections.board(shop, 100);
        assertEquals(1, initialBoard.candidates().size());
        assertEquals("L-JP", initialBoard.candidates().getFirst().mapping());

        // Case 1 (owned by staffA) needs COMMUNICATION + DISPLAY_CHANGE + SUBMISSION.
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, staffA, staffA, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), staffA, staffB, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "submit", ProofKind.SUBMISSION, true, corr.id(), staffA, staffB, T12));

        // Regression (HIGH-2): staffB does NOT own case1 -> cannot add/exclude/close case1.
        actAs(merchant, staffB);
        assertThrows(AccessDeniedException.class, () -> corrections.addRequirement(shop, case1,
                new RequirementRequest(UUID.randomUUID(), "hijack", ProofKind.COMMUNICATION, true, null, staffB, staffB, T12)));

        // Case 2 (owned by staffB) initially linked to same image-2 correction + COMMUNICATION.
        corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, staffB, staffB, T12));
        var case2BeforeSplit = corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "img-curr", ProofKind.DISPLAY_CURRENT, true, corr.id(), staffB, staffA, T12));
        UUID case2ImgReqId = case2BeforeSplit.requirements().stream()
                .filter(r -> "img-curr".equals(r.itemKey())).findFirst().orElseThrow().requirementId();

        // 1. Communication ends on Case 1 while image is unverified -> Case 1 MUST stay open.
        actAs(merchant, staffA);
        recordCommunicationEnd(case1, staffA, "end-j1");
        assertThrows(Conflict.class, () -> corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "试图提前结案", null, null)));

        // 2. Case 2 confirmed MISSHIP -> exclude Case 2's image requirement, verify MISSHIP, close Case 2.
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

        // Once Case 2 is closed/MISSHIP, candidates no longer propose Case 1 + Case 2 as a shared page-mismatch group.
        actAs(merchant, staffA);
        var afterSplitBoard = corrections.board(shop, 100);
        assertEquals(1, afterSplitBoard.corrections().size());
        assertFalse(afterSplitBoard.corrections().getFirst().closed());
        assertEquals(1, afterSplitBoard.corrections().getFirst().linkedCaseCount());
        assertTrue(afterSplitBoard.candidates().isEmpty(), "Closed MISSHIP Case 2 must drop out of common-cause candidates");

        // 3. 10:00 ACCEPTED channel receipt -> submission verified, display still UNVERIFIED -> Case 1 still cannot close.
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.ACCEPTED, "jp-channel", "acc-10", "1",
                null, "V2", "change-1", Coverage.CLEAR, "receipt/acc-10", T10, T10.plusSeconds(20)));
        assertThrows(Conflict.class, () -> corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "仅有回执未核前台", null, null)));

        // 4. 11:00 clear observation 35 mm (V2, change-1) -> explicit human close of correction & Case 1.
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

        // Regression: closed case rejects requirement mutations until reopened.
        assertThrows(Conflict.class, () -> corrections.addRequirement(shop, case1,
                new RequirementRequest(UUID.randomUUID(), "extra", ProofKind.COMMUNICATION, true, null, staffA, staffA, T12)));

        // 5. 11:05 arrives late 09:00 screenshot (45 mm) -> history only, MUST NOT regress or reopen!
        var afterLate09 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-09-late", "1",
                "45 mm", "V1", null, Coverage.CLEAR, "shot/obs-09.png", T09, T11_05));
        assertTrue(afterLate09.closed());
        assertEquals(0, afterLate09.reopenCount());

        // 6. CRITICAL-1 regression: PRODUCT-only operations user (ZERO CASE grants!) records 12:00 regression TWICE ->
        // Must reopen shared correction ONCE and Case 1 ONCE without leaking Case 1 to productOps!
        actAs(merchant, productOps);
        var opsBoardBefore = corrections.board(shop, null);
        assertTrue(opsBoardBefore.cases().isEmpty(), "PRODUCT-only user must never see CASE records");

        var afterRegress1 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12-a", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12-a.png", T12, T12.plusSeconds(10)));
        assertFalse(afterRegress1.closed());
        assertEquals(1, afterRegress1.reopenCount());

        var afterRegress2 = corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12-b", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12-b.png", T12_05, T12_05.plusSeconds(10)));
        assertEquals(1, afterRegress2.reopenCount(), "Same closure cycle must reopen at most once");

        actAs(merchant, staffA);
        var finalBoard = corrections.board(shop, 100);
        var finalCase1 = finalBoard.cases().stream().filter(c -> c.caseId().equals(case1)).findFirst().orElseThrow();
        var finalCase2 = finalBoard.cases().stream().filter(c -> c.caseId().equals(case2)).findFirst().orElseThrow();

        assertFalse(finalCase1.closed(), "Case 1 depended on image-2 and must reopen once even when regression came from PRODUCT-only actor");
        assertEquals(1, finalCase1.reopenCount());
        assertTrue(finalCase1.communicationEnded(), "Case 1 customer communication end stays valid on image reopen");

        assertTrue(finalCase2.closed(), "Case 2 excluded image-2 as MISSHIP and must remain CLOSED");
        assertEquals(0, finalCase2.reopenCount());

        assertEquals(2, finalBoard.feedbackRate().observedOrders());
        assertEquals(new BigDecimal("2.00"), finalBoard.feedbackRate().ratePercent());
        assertEquals("KNOWN", finalBoard.feedbackRate().denominatorStatus());
    }

    @Test
    void prdI05BypassesTargetUpdateReverificationAndPostEndCustomerFollowupBlocked() {
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));

        // Duplicate itemKey cannot shadow an existing mandatory requirement.
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), staffA, staffB, T12));
        assertThrows(Conflict.class, () -> corrections.addRequirement(shop, case1,
                new RequirementRequest(UUID.randomUUID(), "img-v2", ProofKind.COMMUNICATION, false, null, staffA, staffA, T12)));

        // Verify correction at rev 1, then updateTarget keeping changedAt=T10 -> pre-update evidence MUST NOT satisfy rev 2!
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.ACCEPTED, "jp-channel", "acc-1", "1",
                null, "V2", "change-1", Coverage.CLEAR, "receipt/acc-1", T10, T10.plusSeconds(10)));
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-1", "1",
                "35 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-1.png", T11, T11.plusSeconds(10)));
        var closedCase1 = corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "首轮核实完成", null, null));
        assertTrue(closedCase1.closed());

        // Attempt to bypass verification by calling updateTarget with expectedValue='35 mm', clearing operationRef, keeping T10:
        var updated = corrections.updateTarget(shop, corr.id(), new TargetUpdateRequest(
                UUID.randomUUID(), corr.revision(), "img2-35mm", "35 mm", "V2", null, T10, "调整目标范围须重新核验"));
        assertFalse(updated.status().changeVerified(), "Pre-update evidence must be invalidated by target_revision bump");
        assertFalse(updated.status().currentVerified());
        assertTrue(updated.status().timeline().stream().allMatch(EvidenceEvaluation::historyOnly));

        // Dependent closed Case 1 must also reopen when target changes!
        var reopenedCase1 = corrections.board(shop, null).cases().stream()
                .filter(c -> c.caseId().equals(case1)).findFirst().orElseThrow();
        assertFalse(reopenedCase1.closed(), "Target update must reopen dependent closed case");
        assertEquals(1, reopenedCase1.reopenCount());

        // Post-END customer follow-up message resets communicationEnded to false and blocks RESOLVED closure.
        actAs(merchant, staffB);
        corrections.addRequirement(shop, case2, new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, staffB, staffB, T12));
        recordCommunicationEnd(case2, staffB, "end-before-followup", OffsetDateTime.parse("2026-12-12T10:30:00+09:00"));
        provision(merchant, staffB, admin -> {
            admin.sql("""
                    insert into case_message_owner (merchant_id,store_id,object_id,source,external_message)
                    values (?,?,?,'jp-desk','msg-after-end')
                    """).params(merchant, shop, case2).update();
            admin.sql("""
                    insert into case_message (
                        merchant_id,store_id,object_id,source,external_message,source_rev,excerpt,digest,received_at
                    ) values (?,?,?,'jp-desk','msg-after-end',1,'追加のお問い合わせです','dig-msg-2',?)
                    """).params(merchant, shop, case2, OffsetDateTime.parse("2026-12-12T11:00:00+09:00")).update();
        });
        var case2View = corrections.board(shop, null).cases().stream()
                .filter(c -> c.caseId().equals(case2)).findFirst().orElseThrow();
        assertFalse(case2View.communicationEnded(), "Follow-up buyer message after END must clear communicationEnded");
        assertThrows(Conflict.class, () -> corrections.closeCase(shop, case2,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "忽略追问强行结案", null, null)));
    }

    @Test
    void reopenWhenNewerActiveCorrectionExistsAndUpdateTargetGoalCollisionHandleCleanly() {
        var corr1 = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", null, T10, staffA, staffB, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr1.id(), staffA, staffB, T12));
        corrections.recordEvidence(shop, corr1.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-11", "1",
                "35 mm", "V2", null, Coverage.CLEAR, "shot/obs-11.png", T11, T11.plusSeconds(10)));
        corrections.closeCorrection(shop, corr1.id(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "首轮闭环", null, null));
        corrections.closeCase(shop, case1,
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "案件首轮闭环", null, null));

        // A newer active correction corr2 is dispatched for the exact same (L-JP, image-2, img2-35mm).
        var corr2 = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                "35 mm", "V3", null, T11_05, staffA, staffB, T12));
        assertNotEquals(corr1.id(), corr2.id());

        // Regression evidence arrives on closed corr1 -> MUST NOT crash with HTTP 500 / unique violation!
        var reopenedCorr1 = corrections.recordEvidence(shop, corr1.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12", "1",
                "45 mm", "V2", null, Coverage.CLEAR, "shot/obs-12.png", T12, T12.plusSeconds(10)));
        assertEquals(1, reopenedCorr1.reopenCount());
        assertTrue(reopenedCorr1.closed(), "Superseded correction must remain closed so only corr2 is active");
        assertTrue(reopenedCorr1.superseded(), "Superseded reopened correction must report superseded=true");
        var case1After = corrections.board(shop, null).cases().stream()
                .filter(c -> c.caseId().equals(case1)).findFirst().orElseThrow();
        assertFalse(case1After.closed(), "Dependent Case 1 must still reopen when corr1 is superseded by corr2");

        // updateTarget colliding with an existing active goalKey throws Conflict (409), never HTTP 500.
        var otherGoal = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-alt",
                "30 mm", "V3", null, T11_05, staffA, staffB, T12));
        assertThrows(Conflict.class, () -> corrections.updateTarget(shop, otherGoal.id(),
                new TargetUpdateRequest(UUID.randomUUID(), otherGoal.revision(), "img2-35mm",
                        "35 mm", "V3", null, T12, "碰撞已有活跃目标")));
    }

    @Test
    void concurrentCloseCaseAndRecordEvidenceNeverLeaveClosedCaseOnRegressedEvidence() throws Exception {
        var corr = corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", null, T10, staffA, staffB, T12));
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), staffA, staffB, T12));
        corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-11", "1",
                "35 mm", "V2", null, Coverage.CLEAR, "shot/obs-11.png", T11, T11.plusSeconds(10)));

        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> closeFuture = pool.submit(() -> {
                actAs(merchant, staffA);
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    corrections.closeCase(shop, case1,
                            new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "并发结案", null, null));
                    return true;
                } catch (Conflict ignored) {
                    return false;
                }
            });
            Future<CorrectionView> regressFuture = pool.submit(() -> {
                actAs(merchant, productOps);
                barrier.await(5, TimeUnit.SECONDS);
                return corrections.recordEvidence(shop, corr.id(), new EvidenceInput(
                        UUID.randomUUID(), EvidenceKind.OBSERVATION, "manual-qa", "obs-12", "1",
                        "45 mm", "V2", null, Coverage.CLEAR, "shot/obs-12.png", T12, T12.plusSeconds(5)));
            });
            boolean closedFirst = closeFuture.get(15, TimeUnit.SECONDS);
            regressFuture.get(15, TimeUnit.SECONDS);

            actAs(merchant, staffA);
            var finalCase1 = corrections.board(shop, null).cases().stream()
                    .filter(c -> c.caseId().equals(case1)).findFirst().orElseThrow();
            assertFalse(finalCase1.closed(), "Case 1 must NEVER end up closed on top of committed 45 mm regression");
            if (closedFirst) {
                assertEquals(1, finalCase1.reopenCount(), "If close committed first, regression must have reopened it once");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void tenantStoreRevocationRlsAndIdempotencyEnforced() {
        UUID reqId = UUID.randomUUID();
        var first = corrections.dispatch(shop, new DispatchRequest(
                reqId, "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));

        // Same requestId + same payload replays cleanly.
        var replayed = corrections.dispatch(shop, new DispatchRequest(
                reqId, "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", "change-1", T10, staffA, staffB, T12));
        assertEquals(first.id(), replayed.id());

        // Same requestId + different payload (including different ownerId) -> Conflict (409).
        assertThrows(Conflict.class, () -> corrections.dispatch(shop, new DispatchRequest(
                reqId, "L-JP", "image-2", "img2-35mm",
                "35 mm", "V2", "change-1", T10, staffB, staffB, T12)));

        // Cross-merchant outsider denied.
        actAs(otherMerchant, outsider);
        assertThrows(AccessDeniedException.class, () -> corrections.board(shop, 100));
        assertThrows(AccessDeniedException.class, () -> corrections.recordEvidence(shop, first.id(),
                new EvidenceInput(UUID.randomUUID(), EvidenceKind.OBSERVATION, "spoof", "e1", "1",
                        "35 mm", "V2", "change-1", Coverage.CLEAR, "ref/spoof", T11, T11)));

        // Cross-store isolation within same merchant: staffA has no grants in otherShop.
        actAs(merchant, staffA);
        assertThrows(AccessDeniedException.class, () -> corrections.board(otherShop, null));

        // CloseRequest rejects residualRisk/reviewCondition on non-UNRESOLVED_STOPPED.
        assertThrows(IllegalArgumentException.class, () -> new CloseRequest(
                UUID.randomUUID(), ClosureResult.RESOLVED, "ok", "leftover-risk", null));

        // Nominating an out-of-store / cross-merchant ownerId or verifierId is rejected by correction_subject_eligible.
        assertThrows(IllegalArgumentException.class, () -> corrections.dispatch(shop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-9", "img9-35mm",
                "35 mm", "V2", null, T10, outsider, staffA, T12)));

        // Direct runtime-role RLS negative tests: SUMMARY READ-only user cannot INSERT into ledgers or invoke reopen helper.
        assertThrows(DataAccessException.class, () -> new TransactionTemplate(runtimeTx).executeWithoutResult(st -> {
            runtimeJdbc.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), readOnlyUser.toString()).query((rs, n) -> rs.getString(1)).single();
            runtimeJdbc.sql("""
                    insert into case_correction_evidence (
                        merchant_id,store_id,correction_id,evidence_id,kind,source,event_key,source_rev,
                        digest,evidence_ref,observed_at,received_at,actor_id,request_id
                    ) values (?,?,?,?,'OBSERVATION','s','k','1','d','r',?,?,?,?)
                    """).params(merchant, shop, first.id(), UUID.randomUUID(),
                    OffsetDateTime.parse("2026-12-12T11:00:00+09:00"),
                    OffsetDateTime.parse("2026-12-12T11:01:00+09:00"),
                    readOnlyUser, UUID.randomUUID()).update();
        }), "Read-only runtime actor must be blocked by RESTRICTIVE FOR INSERT RLS on case_correction_evidence");

        assertThrows(DataAccessException.class, () -> new TransactionTemplate(runtimeTx).executeWithoutResult(st -> {
            runtimeJdbc.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), readOnlyUser.toString()).query((rs, n) -> rs.getString(1)).single();
            runtimeJdbc.sql("select reopen_invalidated_case_closures(?, ?, cast(null as uuid), false, false, false, 'unauthorized')")
                    .params(shop, first.id()).query(Integer.class).single();
        }), "Read-only runtime actor must be blocked from calling reopen_invalidated_case_closures");

        // Attach a requirement and close case1 BEFORE revoking ORIGINAL READ, then verify RLS hides both
        // from board.cases(), linkedCaseCount, and direct runtime-role SELECT on case_requirement & case_closure.
        corrections.addRequirement(shop, case1, new RequirementRequest(
                UUID.randomUUID(), "img-before-revoke", ProofKind.DISPLAY_CHANGE, true, first.id(), staffA, staffA, T12));
        corrections.closeCase(shop, case1, new CloseRequest(
                UUID.randomUUID(), ClosureResult.UNRESOLVED_STOPPED, "暂止", "渠道未回执", "补齐回执后复查"));
        assertEquals(1, corrections.board(shop, null).corrections().getFirst().linkedCaseCount());

        provision(merchant, staffA, admin -> admin.sql("""
                delete from object_access
                where merchant_id = ? and subject_id = ? and store_id = ?
                  and workspace = 'CASE' and object_id = ? and field_name = 'ORIGINAL'
                """).params(merchant, staffA, shop, case1).update());
        actAs(merchant, staffA);
        var boardAfterRevoke = corrections.board(shop, null);
        assertTrue(boardAfterRevoke.cases().stream().noneMatch(c -> c.caseId().equals(case1)),
                "Revoking ORIGINAL READ must exclude case1 from board.cases()");
        assertEquals(0, boardAfterRevoke.corrections().getFirst().linkedCaseCount(),
                "Revoking ORIGINAL READ must exclude case1 from linkedCaseCount via requirement_scope RLS");
        new TransactionTemplate(runtimeTx).executeWithoutResult(st -> {
            runtimeJdbc.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), staffA.toString()).query((rs, n) -> rs.getString(1)).single();
            int visibleReqs = runtimeJdbc.sql("select count(*) from case_requirement where object_id = ?")
                    .param(case1).query(Integer.class).single();
            int visibleClosures = runtimeJdbc.sql("select count(*) from case_closure where case_object_id = ?")
                    .param(case1).query(Integer.class).single();
            assertEquals(0, visibleReqs, "Direct SELECT on case_requirement must return 0 after ORIGINAL revoke");
            assertEquals(0, visibleClosures, "Direct SELECT on case_closure must return 0 after ORIGINAL revoke");
        });
        assertThrows(AccessDeniedException.class, () -> corrections.addRequirement(shop, case1,
                new RequirementRequest(UUID.randomUUID(), "after-revoke", ProofKind.COMMUNICATION, true, null, staffA, staffA, T12)));
    }
}
