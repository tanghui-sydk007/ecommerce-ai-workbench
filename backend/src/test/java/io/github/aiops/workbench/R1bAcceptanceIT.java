package io.github.aiops.workbench;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseDesk.Command;
import io.github.aiops.workbench.cases.CaseDesk.Kind;
import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.cases.CaseFeed.*;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionDesk.*;
import io.github.aiops.workbench.cases.CorrectionRules.*;
import io.github.aiops.workbench.cases.Policy;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.content.DisplayDesk.Change;
import io.github.aiops.workbench.content.DisplayReview.Status;
import io.github.aiops.workbench.content.DisplaySource;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactReviews.Resolution;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;

import static io.github.aiops.workbench.ProductFixture.login;
import static io.github.aiops.workbench.content.DisplayDesk.Command.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * R1B 16-item stage acceptance integration suite (F08-F18, F32-F36) running against real PostgreSQL 18.
 * Strictly reads only inputs from AI运营工作台-验收样例.zip (never judging answers).
 */
class R1bAcceptanceIT extends R1aFixture {
    private static final Instant T09 = Instant.parse("2026-12-12T00:00:00Z"); // 09:00 +09:00
    private static final Instant T10 = Instant.parse("2026-12-12T01:00:00Z"); // 10:00 +09:00
    private static final Instant T11 = Instant.parse("2026-12-12T02:00:00Z"); // 11:00 +09:00
    private static final Instant T11_05 = Instant.parse("2026-12-12T02:05:00Z");
    private static final Instant T12 = Instant.parse("2026-12-12T03:00:00Z"); // 12:00 +09:00
    private static final OffsetDateTime DEC_01 = OffsetDateTime.parse("2026-12-01T09:00:00+09:00");
    private static final OffsetDateTime DEC_10 = OffsetDateTime.parse("2026-12-10T00:00:00+09:00");
    private static final OffsetDateTime DEC_12 = OffsetDateTime.parse("2026-12-12T10:00:00+09:00");

    private final UUID jpShop = UUID.nameUUIDFromBytes((target + "/jp").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private final ObjectKey case1 = new ObjectKey(editor.merchantId(), jpShop, Workspace.CASE, new UUID(0, 0x301));
    private final ObjectKey case2 = new ObjectKey(editor.merchantId(), jpShop, Workspace.CASE, new UUID(0, 0x302));

    @Autowired DisplayDesk displayDesk;
    @Autowired CaseDesk caseDesk;
    @Autowired CorrectionDesk correctionDesk;
    @Autowired Assignments assignments;

    @BeforeEach
    void setupR1b() {
        grantCaseAccess(editor, case1, true);
        grantCaseAccess(auditor, case2, true);
    }

    private void grantCaseAccess(Identity actor, ObjectKey key, boolean withAttachment) {
        admin(actor, db -> {
            db.sql("""
                    insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    select ?,?,?,'CASE',?,field,op from (values ('SUMMARY'),('ORIGINAL')) f(field)
                    cross join (values ('READ'),('EDIT'),('MODEL_INPUT')) actions(op)
                    on conflict do nothing
                    """).params(actor.merchantId(), actor.subjectId(), key.storeId(), key.objectId()).update();
            if (withAttachment) {
                db.sql("""
                        insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                        values (?,?,?,'CASE',?,'ATTACHMENT','READ'),
                               (?,?,?,'CASE',?,'ATTACHMENT','EXPORT'),
                               (?,?,?,'CASE',?,'ORIGINAL','EXPORT')
                        on conflict do nothing
                        """).params(
                        actor.merchantId(), actor.subjectId(), key.storeId(), key.objectId(),
                        actor.merchantId(), actor.subjectId(), key.storeId(), key.objectId(),
                        actor.merchantId(), actor.subjectId(), key.storeId(), key.objectId()).update();
            }
        });
    }

    private void revokeCaseAccess(Identity actor, ObjectKey key) {
        admin(actor, db -> db.sql("""
                delete from object_access
                where merchant_id = ? and subject_id = ? and store_id = ?
                  and workspace = 'CASE' and object_id = ?
                """).params(actor.merchantId(), actor.subjectId(), key.storeId(), key.objectId()).update());
    }

    private CaseFeed jpFeed(boolean j2HasLabel, String j2Buyer, String j2Order) {
        var feed = mock(CaseFeed.class);
        when(feed.inbox(editor.merchantId())).thenReturn(List.of(case1, case2));
        var d1 = new Deadline(new Evidence("JP-J1", "JP-J1/期限/1", DEC_12), DEC_12.plusDays(2), "工单约定");
        var d2 = new Deadline(new Evidence("JP-J2", "JP-J2/期限/1", DEC_12), DEC_12.plusDays(2), "工单约定");
        var l1 = new Label("J1", "J1-1", "B", "L-JP", "LOT-1", new Evidence("JP-J1", "实物标签/J1-1", DEC_12));
        var l2 = new Label(j2Order, j2Order + "-1", "B", "L-JP", "LOT-1", new Evidence("JP-J2", "实物标签/J2-1", DEC_12));
        var m1 = List.of(
                new Mail("m1", "C1", 1, "トレー取付。天板は40 mmです。", "J1-1", DEC_12),
                new Mail("m2", "C2", 1, "画像は45 mmと書いてあります。", "J1-1", DEC_12.plusMinutes(10)),
                new Mail("m3", "C3", 1, "もう一度ご確認ください。", "J1-1", DEC_12.plusMinutes(20))
        );
        var m2 = List.of(new Mail("m4", "C4", 1, "トレー取付の相談です。天板は40 mmです。", j2Order + "-1", DEC_12.plusHours(1)));
        when(feed.ticket(case1)).thenReturn(new Ticket("日店客服台", "JP-J1", "buyer-1", "J1", "J1-1", "JP",
                DEC_01, DEC_12, ZoneId.of("Asia/Tokyo"), d1, editor.subjectId(), m1, l1));
        when(feed.ticket(case2)).thenReturn(new Ticket("日店客服台", "JP-J2", j2Buyer, j2Order, j2Order + "-1", "JP",
                DEC_01, DEC_12, ZoneId.of("Asia/Tokyo"), d2, auditor.subjectId(), m2, j2HasLabel ? l2 : null));
        when(feed.label(case2)).thenReturn(l2);
        when(feed.currentPage("L-JP")).thenReturn(new Observation("L-JP", "image-2", "45 mm", "35 mm", DEC_12.plusHours(2)));
        when(feed.attachment(case1)).thenReturn(new Attachment("JP-J1", "att1.txt", "J1 实物测量 40 mm"));
        when(feed.attachment(case2)).thenReturn(new Attachment("JP-J2", "att2.txt", "J2 实物测量 40 mm"));
        when(feed.outcome(case1)).thenReturn(new Evidence("JP-J1", "JP-J1/结束", DEC_12.plusHours(3)));
        when(feed.outcome(case2)).thenReturn(new Evidence("JP-J2", "JP-J2/结束", DEC_12.plusHours(3)));
        when(feed.receipt(case1)).thenReturn(new Evidence("JP-J1", "JP-J1/发送", DEC_12.plusHours(2)));
        when(feed.correction(case1)).thenReturn(new Deadline(new Evidence("JP-J1", "JP-J1/期限/2", DEC_12.plusHours(4)),
                DEC_12.plusDays(4), "渠道补证延期两日"));
        when(feed.policies("JP")).thenReturn(List.of(
                new Provision("适配说明", List.of(
                        new Policy.Rule("JP", "v1", Policy.Event.ORDER, DEC_01.minusDays(10), DEC_10, "旧版规则"),
                        new Policy.Rule("JP", "v2", Policy.Event.ORDER, DEC_10, null, "新版规则"))),
                new Provision("退件申请", List.of(
                        new Policy.Rule("JP", "v1", Policy.Event.APPLICATION, DEC_01.minusDays(10), DEC_10, "旧版退件"),
                        new Policy.Rule("JP", "v2", Policy.Event.APPLICATION, DEC_10, null, "新版退件"))),
                new Provision("额外补偿", List.of(
                        new Policy.Rule("JP", "v1", Policy.Event.UNKNOWN, DEC_01.minusDays(10), DEC_10, "未知时点")))
        ));
        return feed;
    }

    private void syncBoth(CaseFeed feed) {
        login(editor);
        caseDesk.sync(feed, editor.merchantId(), jpShop);
        login(auditor);
        caseDesk.sync(feed, editor.merchantId(), jpShop);
        login(editor);
    }

    private void endComm(CaseFeed feed, Identity actor, ObjectKey key) {
        login(actor);
        var d = caseDesk.detail(feed, key, target, null);
        caseDesk.change(feed, key, target, null, new Command(UUID.randomUUID(), d.version(), d.assignment(), Kind.END, null, null));
    }

    @Test
    void f08DisplayMultiSiteOldNewEditionUnclearAndMissingStore() {
        assertEquals("F08", input("F08").required("id").asString());
        provision(editor);
        // Provision an extra authorized store (L-OTHER) for editor with no material provided, hidden from auditor.
        var otherShopId = UUID.randomUUID();
        var otherListingId = UUID.randomUUID();
        admin(editor, db -> {
            db.sql("""
                    insert into object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    select ?,?,?,'PRODUCT',?,'SUMMARY',op from (values ('READ'),('EDIT'),('REVIEW')) actions(op)
                    """).params(editor.merchantId(), editor.subjectId(), otherShopId, otherListingId).update();
            db.sql("""
                    insert into product_listing values (?,?,'PRODUCT',?,'L-OTHER','CABLE-01','B','US',?,?)
                    """).params(target.merchantId(), target.storeId(), target.objectId(), otherShopId, otherListingId).update();
        });

        login(editor);
        var pos = new DisplaySource.Position(DisplaySource.Media.IMAGE, "image-2", "40,80,310,90");
        var unclearPos = new DisplaySource.Position(DisplaySource.Media.IMAGE, "image-unclear", "10,10,100,100");
        var missingPos = new DisplaySource.Position(DisplaySource.Media.SUBTITLE, "demo-clip", "1500,3700");

        // JP B old image 45 mm -> MISMATCH
        var jpCreate = displayDesk.apply(target, new Change(UUID.randomUUID(), 0, "L-JP", CREATE, null,
                new DisplaySource.Target(pos, "ja-JP", "v1", "35 mm", "B1", DisplaySource.Goal.CURRENT, null, null), null));
        var jpBad = displayDesk.apply(target, new Change(UUID.randomUUID(), jpCreate.version(), "L-JP", RECORD,
                jpCreate.items().getLast().id(), null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "jp-qa", "jp-old", "1",
                        "shot/jp-old.png", "L-JP", "JP", "ja-JP", "CABLE-01", "B", pos, "v1",
                        "2026-12-12T10:00:00+09:00", "2026-12-12T10:01:00+09:00", "45 mm", DisplaySource.Coverage.CLEAR, null)));
        assertEquals(Status.MISMATCH, jpBad.items().getFirst().finding().display());

        // JP unclear B image -> UNCLEAR (not MATCH, not MISMATCH)
        var jpUnclearTarget = displayDesk.apply(target, new Change(UUID.randomUUID(), jpBad.version(), "L-JP", CREATE, null,
                new DisplaySource.Target(unclearPos, "ja-JP", "v1", "35 mm", "B1", DisplaySource.Goal.CURRENT, null, null), null));
        var jpUnclear = displayDesk.apply(target, new Change(UUID.randomUUID(), jpUnclearTarget.version(), "L-JP", RECORD,
                jpUnclearTarget.items().getLast().id(), null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "jp-qa", "jp-blur", "1",
                        "shot/jp-blur.png", "L-JP", "JP", "ja-JP", "CABLE-01", "B", unclearPos, "v1",
                        "2026-12-12T10:00:00+09:00", "2026-12-12T10:01:00+09:00", null, DisplaySource.Coverage.UNREADABLE, null)));
        assertEquals(Status.UNCLEAR, jpUnclear.items().getLast().finding().display());

        // US B correct image 35 mm -> MATCH
        var usCreate = displayDesk.apply(target, new Change(UUID.randomUUID(), 0, "L-US", CREATE, null,
                new DisplaySource.Target(pos, "en-US", "v1", "35 mm", "B1", DisplaySource.Goal.CURRENT, null, null), null));
        var usOk = displayDesk.apply(target, new Change(UUID.randomUUID(), usCreate.version(), "L-US", RECORD,
                usCreate.items().getLast().id(), null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "us-qa", "us-ok", "1",
                        "shot/us-ok.png", "L-US", "US", "en-US", "CABLE-01", "B", pos, "v1",
                        "2026-12-12T10:00:00+09:00", "2026-12-12T10:01:00+09:00", "35 mm", DisplaySource.Coverage.CLEAR, null)));
        assertEquals(Status.MATCH, usOk.items().getFirst().finding().display());

        // Historical A edition old guide 45 mm -> MATCH for A (isolated from B, market=HISTORY)
        var histPos = new DisplaySource.Position(DisplaySource.Media.FIELD, "guide-a", null);
        var histCreate = displayDesk.apply(target, new Change(UUID.randomUUID(), 0, "H-A", CREATE, null,
                new DisplaySource.Target(histPos, "en-US", "v1", "45 mm", "A1", DisplaySource.Goal.CURRENT, null, null), null));
        var histOk = displayDesk.apply(target, new Change(UUID.randomUUID(), histCreate.version(), "H-A", RECORD,
                histCreate.items().getLast().id(), null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "hist-qa", "a-ok", "1",
                        "shot/a-ok.png", "H-A", "HISTORY", "en-US", "CABLE-01", "A", histPos, "v1",
                        "2026-12-12T10:00:00+09:00", "2026-12-12T10:01:00+09:00", "45 mm", DisplaySource.Coverage.CLEAR, null)));
        assertEquals(Status.MATCH, histOk.items().getFirst().finding().display());

        // Authorized store L-OTHER with target created and NO material provided -> flagged as missing.
        displayDesk.apply(target, new Change(UUID.randomUUID(), 0, "L-OTHER", CREATE, null,
                new DisplaySource.Target(missingPos, "en-US", "v1", "35 mm", "B1", DisplaySource.Goal.CURRENT, null, null), null));
        var coverage = displayDesk.read(target, "L-JP").coverage();
        assertEquals(1, coverage.stream().mapToInt(DisplayDesk.CoverageRow::mismatch).sum());
        assertEquals(2, coverage.stream().mapToInt(DisplayDesk.CoverageRow::match).sum());
        assertEquals(1, coverage.stream().mapToInt(DisplayDesk.CoverageRow::pending).sum());
        assertEquals(List.of("L-OTHER"), coverage.stream().filter(r -> r.missing() > 0)
                .map(r -> r.listing().mapping()).toList());

        // Unauthorized colleague (auditor) does not see L-OTHER in coverage.
        login(auditor);
        assertTrue(displayDesk.read(target, "L-JP").coverage().stream()
                .noneMatch(r -> "L-OTHER".equals(r.listing().mapping())));
    }

    @Test
    void f09OrderMessageDedupAndDelayedLabelSupplement() {
        assertEquals("F09", input("F09").required("id").asString());
        grantCaseAccess(editor, case2, false);
        var feed = jpFeed(false, "buyer-2", "J2");
        syncBoth(feed);

        login(editor);
        var qBefore = caseDesk.queue(feed, editor.merchantId(), jpShop);
        assertEquals(4, qBefore.counts().messages());
        assertEquals(2, qBefore.counts().orders());
        assertEquals(1, qBefore.counts().verifiedB());
        assertEquals(1, qBefore.counts().pending());

        // Supplement J2 physical label as B -> pending becomes 0, verifiedB becomes 2.
        login(auditor);
        var d2 = caseDesk.detail(feed, case2, target, null);
        caseDesk.change(feed, case2, target, null, new Command(UUID.randomUUID(), d2.version(), d2.assignment(), Kind.LABEL, null, null));

        login(editor);
        var qAfter = caseDesk.queue(feed, editor.merchantId(), jpShop);
        assertEquals(4, qAfter.counts().messages());
        assertEquals(2, qAfter.counts().orders());
        assertEquals(2, qAfter.counts().verifiedB());
        assertEquals(0, qAfter.counts().pending());
    }

    @Test
    void f10PhysicalProofCurrentPageMismatchAndCrossCustomerAttachmentDenied() {
        assertEquals("F10", input("F10").required("id").asString());
        approved();
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);

        // Positive controls for editor on case1: physical proof B, current page 45 mm mismatch,
        // purchase-day page still unverified, plus download / export / extract all authorized.
        login(editor);
        var d1 = caseDesk.detail(feed, case1, target, null);
        assertEquals("B", d1.label().edition());
        assertNotNull(d1.advice().page());
        assertEquals("45 mm", d1.advice().page().image());
        assertTrue(d1.advice().next().contains("购买时页面"), "Expected purchase-day page warning, got: " + d1.advice().next());
        assertEquals("att1.txt", caseDesk.download(feed, case1).filename());
        assertTrue(caseDesk.export(case1).contains("JP-J1"));
        assertTrue(caseDesk.extract(feed, case1).missing().isEmpty());

        // Negative controls: editor cannot access case2 (detail, download, export, extract).
        assertThrows(AccessDeniedException.class, () -> caseDesk.detail(feed, case2, target, null));
        assertThrows(AccessDeniedException.class, () -> caseDesk.download(feed, case2));
        assertThrows(AccessDeniedException.class, () -> caseDesk.export(case2));
        assertThrows(AccessDeniedException.class, () -> caseDesk.extract(feed, case2));

        // Positive & negative controls for auditor on case2 vs case1.
        login(auditor);
        assertEquals("att2.txt", caseDesk.download(feed, case2).filename());
        assertThrows(AccessDeniedException.class, () -> caseDesk.download(feed, case1));

        // Even when editor is granted SUMMARY/ORIGINAL READ on case2 WITHOUT ATTACHMENT/EXPORT grant,
        // editor can read detail but is still blocked at ATTACHMENT/EXPORT layer (not merely store.read).
        grantCaseAccess(editor, case2, false);
        login(editor);
        assertEquals("JP-J2", caseDesk.detail(feed, case2, target, null).item().ticket());
        assertThrows(AccessDeniedException.class, () -> caseDesk.download(feed, case2));
        assertThrows(AccessDeniedException.class, () -> caseDesk.export(case2));
    }

    @Test
    void f11CommunicationEndAndUploadReceiptAloneCannotCloseWithoutDisplayProof() {
        assertEquals("F11", input("F11").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        endComm(feed, editor, case1);
        endComm(feed, auditor, case2);

        login(editor);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, null, null, T12));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), null, null, T12));
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.ACCEPTED, "jp-channel", "acc-f11", "1",
                null, "V2", "change-1", Coverage.CLEAR, "receipt/f11", T10, T10.plusSeconds(10)));

        assertThrows(CorrectionDesk.Conflict.class, () -> correctionDesk.closeCase(jpShop, case1.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "仅凭受理回执结案", null, null)));
    }

    @Test
    void f12SubmitVerifyLateOldScreenshotAndDuplicateRegressionSingleReopen() {
        assertEquals("F12", input("F12").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        endComm(feed, editor, case1);

        login(editor);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), null, null, T12));
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.ACCEPTED, "jp-channel", "acc-10", "1",
                null, "V2", "change-1", Coverage.CLEAR, "receipt/acc-10", T10, T10.plusSeconds(10)));
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-11", "1",
                "35 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-11.png", T11, T11.plusSeconds(10)));
        correctionDesk.closeCorrection(jpShop, corr.id(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "11时核实相符", null, null));
        correctionDesk.closeCase(jpShop, case1.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "首轮核实结案", null, null));

        // Late 09:00 screenshot arrives at 11:05 -> history only, stays closed.
        var afterLate = correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-09", "1",
                "45 mm", "V1", null, Coverage.CLEAR, "shot/obs-09.png", T09, T11_05));
        assertTrue(afterLate.closed());
        assertEquals(0, afterLate.reopenCount());

        // 12:00 regression + duplicate replay -> reopens ONCE.
        var r1 = correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-12", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12.png", T12, T12.plusSeconds(10)));
        var r2 = correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-12", "1",
                "45 mm", "V2", "change-1", Coverage.CLEAR, "shot/obs-12.png", T12, T12.plusSeconds(20)));
        assertFalse(r2.closed());
        assertEquals(1, r1.reopenCount());
        assertEquals(1, r2.reopenCount());
        var c1 = correctionDesk.board(jpShop, null).cases().stream().filter(c -> c.caseId().equals(case1.objectId())).findFirst().orElseThrow();
        assertFalse(c1.closed());
        assertEquals(1, c1.reopenCount());
    }

    @Test
    void f13WrongVariantAndMissingTimeRejectedUntilValidMatch() {
        assertEquals("F13", input("F13").required("id").asString());
        provision(editor);
        login(editor);
        var pos = new DisplaySource.Position(DisplaySource.Media.IMAGE, "image-2", "40,80,310,90");
        var created = displayDesk.apply(target, new Change(UUID.randomUUID(), 0, "L-JP", CREATE, null,
                new DisplaySource.Target(pos, "ja-JP", "v2", "35 mm", "B1", DisplaySource.Goal.BOTH,
                        "change-1", "2026-12-12T10:00:00+09:00"), null));
        UUID itemId = created.items().getLast().id();

        // Wrong variant A is strictly rejected at the boundary and leaves B UNVERIFIED!
        assertThrows(IllegalArgumentException.class, () -> displayDesk.apply(target,
                new Change(UUID.randomUUID(), created.version(), "L-JP", RECORD, itemId, null,
                        new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "jp-qa", "var-a", "1",
                                "shot/a.png", "L-JP", "JP", "ja-JP", "CABLE-01", "A", pos, "v2",
                                "2026-12-12T11:00:00+09:00", "2026-12-12T11:01:00+09:00", "35 mm", DisplaySource.Coverage.CLEAR, "change-1"))));
        assertEquals(Status.UNVERIFIED, displayDesk.read(target, "L-JP").items().getFirst().finding().display());

        // Missing observation time is preserved as an audit clue while keeping display UNVERIFIED (cannot close).
        var noTime = displayDesk.apply(target, new Change(UUID.randomUUID(), created.version(), "L-JP", RECORD, itemId, null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "jp-qa", "no-time", "1",
                        "shot/no-time.png", "L-JP", "JP", "ja-JP", "CABLE-01", "B", pos, "v2",
                        null, "2026-12-12T11:02:00+09:00", "35 mm", DisplaySource.Coverage.CLEAR, "change-1")));
        assertEquals(Status.UNVERIFIED, noTime.items().getFirst().finding().display());
        assertTrue(noTime.items().getFirst().finding().missing());

        // Final matching B observation after change time verifies MATCH.
        var ok = displayDesk.apply(target, new Change(UUID.randomUUID(), noTime.version(), "L-JP", RECORD, itemId, null,
                new DisplaySource.Evidence(DisplaySource.Kind.OBSERVATION, DisplaySource.Method.MANUAL, "jp-qa", "var-b-ok", "1",
                        "shot/b.png", "L-JP", "JP", "ja-JP", "CABLE-01", "B", pos, "v2",
                        "2026-12-12T11:05:00+09:00", "2026-12-12T11:06:00+09:00", "35 mm", DisplaySource.Coverage.CLEAR, "change-1")));
        assertEquals(Status.MATCH, ok.items().getFirst().finding().display());
    }

    @Test
    void f14FactCorrectionScopesNewLotRetroErrorAndUnknown() {
        assertEquals("F14", input("F14").required("id").asString());
        login(editor);
        var csv = """
                record,sku,variant,lot,attribute,value,unit,level,qualifiers
                B1,CABLE-01,B,LOT-1,厚度,15–35,mm,商品,含两端
                B2,CABLE-01,B,LOT-2,厚度,15–32,mm,商品,含两端
                """;
        var ledger = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), 0, "f14.csv", Format.CSV, csv, null));
        var b1 = ledger.candidates().stream().filter(r -> "B1".equals(r.recordKey())).findFirst().orElseThrow();
        var b2 = ledger.candidates().stream().filter(r -> "B2".equals(r.recordKey())).findFirst().orElseThrow();

        // Independent reviewer (auditor) approves B1 for L-JP LOT-1, then records B2 for new LOT-2 and CORRECTs old LOT-1.
        login(auditor);
        var r1 = reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), 0, ledger.version(), b1.id(),
                "L-JP", "LOT-1", ActionType.APPROVE, Part.FULL, List.of(Purpose.CONTENT, Purpose.ANSWER),
                DEC_01, null, "首批B1核定", null));
        var d1 = r1.decisions().getFirst();
        assertEquals(b1.id(), d1.rowId());
        assertEquals("LOT-1", d1.lot());
        assertEquals("[15,35]", d1.value());
        assertFalse(d1.selfReview());

        // New-lot-only approval (LOT-2) preserves LOT-1 decision intact on persisted readback.
        var r2 = reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), r1.version(), ledger.version(), b2.id(),
                "L-JP", "LOT-2", ActionType.APPROVE, Part.FULL, List.of(Purpose.CONTENT, Purpose.ANSWER),
                DEC_10, null, "仅覆盖新批LOT-2", null));
        var readAfterR2 = reviews.read(target, "L-JP");
        assertEquals(2, readAfterR2.decisions().size());
        var lot1AfterR2 = readAfterR2.decisions().stream().filter(d -> "LOT-1".equals(d.lot())).toList();
        var lot2AfterR2 = readAfterR2.decisions().stream().filter(d -> "LOT-2".equals(d.lot())).toList();
        assertEquals(1, lot1AfterR2.size());
        assertEquals("[15,35]", lot1AfterR2.getFirst().value());
        assertEquals(ActionType.APPROVE, lot1AfterR2.getFirst().action());
        assertEquals(1, lot2AfterR2.size());
        assertEquals("[15,32]", lot2AfterR2.getFirst().value());

        // Explicit retro correction of misrecorded LOT-1 links predecessorId = d1.id() and updates value to [15,32].
        var r3 = reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), r2.version(), ledger.version(), b2.id(),
                "L-JP", "LOT-1", ActionType.CORRECT, Part.FULL, List.of(Purpose.CONTENT, Purpose.ANSWER),
                DEC_01, null, "更正曾录错的旧批LOT-1", d1.id()));
        var readAfterR3 = reviews.read(target, "L-JP");
        assertEquals(3, readAfterR3.decisions().size());
        var retro = readAfterR3.decisions().stream()
                .filter(d -> d.action() == ActionType.CORRECT && "LOT-1".equals(d.lot()))
                .findFirst().orElseThrow();
        assertEquals(d1.id(), retro.predecessorId());
        assertEquals("[15,32]", retro.value());
        assertEquals(b2.id(), retro.rowId());

        // Unknown scope (missing effective time `from` or blank reason) is rejected cleanly.
        assertThrows(IllegalArgumentException.class, () -> reviews.decide(target,
                new FactReviews.Change(UUID.randomUUID(), r3.version(), ledger.version(), b2.id(),
                        "L-JP", "LOT-1", ActionType.CORRECT, Part.FULL, List.of(Purpose.CONTENT),
                        null, null, "适用范围未知", d1.id())));
    }

    @Test
    void f15FeedbackRateUnknownDenominatorDistinctOrdersAndZeroDenominator() {
        assertEquals("F15", input("F15").required("id").asString());
        grantCaseAccess(editor, case2, false);
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);

        login(editor);
        // 4 messages across 2 distinct orders: unknown denominator -> UNKNOWN, rate null.
        var noDenom = correctionDesk.board(jpShop, null).feedbackRate();
        assertEquals(2, noDenom.observedOrders());
        assertNull(noDenom.ratePercent());
        assertEquals("UNKNOWN", noDenom.denominatorStatus());

        // 100 comparable orders -> 2.00% (distinct orders, NOT 4 messages!).
        var known = correctionDesk.board(jpShop, 100).feedbackRate();
        assertEquals(2, known.observedOrders());
        assertEquals(new BigDecimal("2.00"), known.ratePercent());
        assertEquals("KNOWN", known.denominatorStatus());

        // Explicit 0 denominator -> UNKNOWN, rate null (no division by zero).
        var zero = correctionDesk.board(jpShop, 0).feedbackRate();
        assertEquals(2, zero.observedOrders());
        assertNull(zero.ratePercent());
        assertEquals("UNKNOWN", zero.denominatorStatus());
    }

    @Test
    void f16RevokeOwnerAccessAndAuthorizedColleagueTakesOverFromQueue() {
        assertEquals("F16", input("F16").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        // Grant auditor access to case1 before revoking editor.
        grantCaseAccess(auditor, case1, false);
        revokeCaseAccess(editor, case1);

        login(editor);
        assertThrows(AccessDeniedException.class, () -> caseDesk.detail(feed, case1, target, null));

        // Auditor sees case1 as claimable and takes over cleanly from system records.
        login(auditor);
        var task = assignments.get(case1);
        assertTrue(task.canClaim());
        assignments.claim(case1, new Assignments.Change(UUID.randomUUID(), task.revision(), Assignments.Reason.ABSENCE));
        assertTrue(assignments.get(case1).mine());
        assertEquals("JP-J1", caseDesk.detail(feed, case1, target, null).item().ticket());
    }

    @Test
    void f17TwoSimilarComplaintsSplitMisshipFromSharedImageCorrection() {
        assertEquals("F17", input("F17").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        endComm(feed, auditor, case2);

        login(editor);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), null, null, T12));

        login(auditor);
        var c2 = correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-curr", ProofKind.DISPLAY_CURRENT, true, corr.id(), null, null, T12));
        UUID imgReqId = c2.requirements().getFirst().requirementId();
        correctionDesk.excludeRequirement(jpShop, case2.objectId(), imgReqId,
                new ExcludeRequest(UUID.randomUUID(), "实物复核为发错附件，解除错图关联"));
        var withMis = correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "misship", ProofKind.MISSHIP, true, null, null, null, T12));
        UUID misId = withMis.requirements().stream().filter(r -> "misship".equals(r.itemKey())).findFirst().orElseThrow().requirementId();
        correctionDesk.verifyMisship(jpShop, case2.objectId(), misId,
                new VerifyMisshipRequest(UUID.randomUUID(), "仓库复核确认为发错附件 #SHIP-17"));
        var closed2 = correctionDesk.closeCase(jpShop, case2.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "错发已处理", null, null));
        assertTrue(closed2.closed());

        login(editor);
        var board = correctionDesk.board(jpShop, null);
        assertFalse(board.corrections().getFirst().closed());
        assertEquals(1, board.corrections().getFirst().linkedCaseCount());
    }

    @Test
    void f18UnknownTimezoneRejectedUntilSupplementedAndDueWithoutConclusionStaysOpen() {
        assertEquals("F18", input("F18").required("id").asString());
        // Ticket with null/unknown timezone cannot be ingested; valid timezone succeeds and stays open past due.
        var badFeed = mock(CaseFeed.class);
        when(badFeed.inbox(editor.merchantId())).thenReturn(List.of(case1));
        var d1 = new Deadline(new Evidence("JP-J1", "JP-J1/期限/1", DEC_12), DEC_12.plusHours(1), "工单约定");
        var m1 = List.of(new Mail("m1", "C1", 1, "トレー取付。天板は40 mmです。", "J1-1", DEC_12));
        when(badFeed.ticket(case1)).thenReturn(new Ticket("日店客服台", "JP-J1", "buyer-1", "J1", "J1-1", "JP",
                DEC_01, DEC_12, null, d1, editor.subjectId(), m1, null));
        login(editor);
        assertThrows(CaseDesk.SyncConflict.class, () -> caseDesk.sync(badFeed, editor.merchantId(), jpShop));

        // Supplement valid timezone Asia/Tokyo -> sync succeeds, and even past due with no conclusion, case stays open.
        var goodFeed = jpFeed(true, "buyer-2", "J2");
        caseDesk.sync(goodFeed, editor.merchantId(), jpShop);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T11));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corr.id(), null, null, T11));
        var c1 = correctionDesk.board(jpShop, null).cases().stream().filter(c -> c.caseId().equals(case1.objectId())).findFirst().orElseThrow();
        assertFalse(c1.closed(), "Overdue case without platform conclusion must remain open and never auto-close");
    }

    @Test
    void f32ConcurrentDispatchDuplicateSyncAndSecondOrderMisship() throws Exception {
        assertEquals("F32", input("F32").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        // Duplicate sync of same message is strictly idempotent.
        login(editor);
        caseDesk.sync(feed, editor.merchantId(), jpShop);
        assertEquals(3, caseDesk.detail(feed, case1, target, null).item().messages());

        // Concurrent dispatch by editor & auditor converges onto ONE shared correction.
        UUID corrId;
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<CorrectionView> f1 = pool.submit(() -> {
                login(editor);
                barrier.await(5, TimeUnit.SECONDS);
                return correctionDesk.dispatch(jpShop, new DispatchRequest(
                        UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
            });
            Future<CorrectionView> f2 = pool.submit(() -> {
                login(auditor);
                barrier.await(5, TimeUnit.SECONDS);
                return correctionDesk.dispatch(jpShop, new DispatchRequest(
                        UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
            });
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            assertEquals(r1.id(), r2.id());
            assertTrue(r1.reused() ^ r2.reused());
            corrId = r1.id();
        } finally {
            pool.shutdownNow();
        }

        // Attach both cases to the shared correction, then prove case2 is MISSHIP and unlink/close case2 independently.
        login(editor);
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-v2", ProofKind.DISPLAY_CHANGE, true, corrId, null, null, T12));

        endComm(feed, auditor, case2);
        login(auditor);
        var c2 = correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "img-curr", ProofKind.DISPLAY_CURRENT, true, corrId, null, null, T12));
        UUID imgReqId = c2.requirements().getFirst().requirementId();
        correctionDesk.excludeRequirement(jpShop, case2.objectId(), imgReqId,
                new ExcludeRequest(UUID.randomUUID(), "第二单实物复核证实错发，解除共享改图关联"));
        var withMis = correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "misship", ProofKind.MISSHIP, true, null, null, null, T12));
        UUID misId = withMis.requirements().stream()
                .filter(r -> "misship".equals(r.itemKey())).findFirst().orElseThrow().requirementId();
        correctionDesk.verifyMisship(jpShop, case2.objectId(), misId,
                new VerifyMisshipRequest(UUID.randomUUID(), "仓库确认第二单错发附件 #SHIP-32"));
        var closed2 = correctionDesk.closeCase(jpShop, case2.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "第二单错发独立结案", null, null));
        assertTrue(closed2.closed());

        // Shared image correction stays open with linkedCaseCount == 1 (case1 only).
        login(editor);
        var shared = correctionDesk.board(jpShop, null).corrections().stream()
                .filter(c -> c.id().equals(corrId)).findFirst().orElseThrow();
        assertFalse(shared.closed());
        assertEquals(1, shared.linkedCaseCount());
    }

    @Test
    void f33CurrentDisplayMatchAllowsCurrentOnlyCaseWhileBlockingSubmissionRequiredCase() {
        assertEquals("F33", input("F33").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);
        endComm(feed, editor, case1);
        endComm(feed, auditor, case2);

        login(editor);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V2", "change-1", T10, null, null, T12));
        // Only current display observation (35 mm), NO ACCEPTED submission receipt.
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-curr", "1",
                "35 mm", "V2", null, Coverage.CLEAR, "shot/curr.png", T11, T11.plusSeconds(10)));

        // Case 1 requires only COMMUNICATION + DISPLAY_CURRENT -> CAN close RESOLVED.
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "comm", ProofKind.COMMUNICATION, true, null, null, null, T12));
        correctionDesk.addRequirement(jpShop, case1.objectId(), new RequirementRequest(
                UUID.randomUUID(), "curr", ProofKind.DISPLAY_CURRENT, true, corr.id(), null, null, T12));
        var closed1 = correctionDesk.closeCase(jpShop, case1.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "现状核实相符", null, null));
        assertTrue(closed1.closed());

        // Case 2 additionally requires SUBMISSION -> BLOCKED (409 Conflict).
        login(auditor);
        correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "curr", ProofKind.DISPLAY_CURRENT, true, corr.id(), null, null, T12));
        correctionDesk.addRequirement(jpShop, case2.objectId(), new RequirementRequest(
                UUID.randomUUID(), "sub", ProofKind.SUBMISSION, true, corr.id(), null, null, T12));
        assertThrows(CorrectionDesk.Conflict.class, () -> correctionDesk.closeCase(jpShop, case2.objectId(),
                new CloseRequest(UUID.randomUUID(), ClosureResult.RESOLVED, "缺提交凭据仍试图结案", null, null)));
    }

    @Test
    void f34TwoRevisionsOldObservationOnlyReplayAndSameTimeConflict() {
        assertEquals("F34", input("F34").required("id").asString());
        login(editor);
        var corr = correctionDesk.dispatch(jpShop, new DispatchRequest(
                UUID.randomUUID(), "L-JP", "image-2", "img2-35mm", "35 mm", "V1", "change-1", T10, null, null, T12));
        // Observation after rev 1 (V1).
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-v1", "1",
                "35 mm", "V1", "change-1", Coverage.CLEAR, "shot/v1.png", T11, T11.plusSeconds(5)));

        // Second revision via updateTarget (V2) -> old V1 observation becomes historyOnly and cannot verify V2.
        var rev2 = correctionDesk.updateTarget(jpShop, corr.id(), new TargetUpdateRequest(
                UUID.randomUUID(), corr.revision(), "img2-35mm", "35 mm", "V2", "change-2", T11_05, "二次换图须按V2重验"));
        assertFalse(rev2.status().changeVerified());
        assertEquals(DisplayState.UNVERIFIED, rev2.status().targetDisplay());

        // Replaying old V1 observation is idempotent (same digest) and still does NOT verify V2.
        var replayed = correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-v1", "1",
                "35 mm", "V1", "change-1", Coverage.CLEAR, "shot/v1.png", T11, T11.plusSeconds(5)));
        assertEquals(DisplayState.UNVERIFIED, replayed.status().targetDisplay());

        // Two same-timestamp observations with opposite values (35 mm vs 45 mm) -> CONFLICT.
        correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-12-a", "1",
                "35 mm", "V2", "change-2", Coverage.CLEAR, "shot/12a.png", T12, T12.plusSeconds(5)));
        var conflicted = correctionDesk.recordEvidence(jpShop, corr.id(), new EvidenceInput(
                UUID.randomUUID(), EvidenceKind.OBSERVATION, "jp-qa", "obs-12-b", "1",
                "45 mm", "V2", "change-2", Coverage.CLEAR, "shot/12b.png", T12, T12.plusSeconds(6)));
        assertEquals(DisplayState.CONFLICT, conflicted.status().currentDisplay());
        assertEquals(DisplayState.CONFLICT, conflicted.status().targetDisplay());
        assertNull(conflicted.status().latestValue());
    }

    @Test
    void f35RevokeSoleHandlerThenGrantReplacementAndSameBuyerTwoOrders() {
        assertEquals("F35", input("F35").required("id").asString());
        // Both J1 and J2 belong to the SAME synthetic buyer ("buyer-1"), distinct orders J1 and J2.
        grantCaseAccess(editor, case2, false);
        var feed = jpFeed(true, "buyer-1", "J2");
        syncBoth(feed);

        login(editor);
        var counts = caseDesk.queue(feed, editor.merchantId(), jpShop).counts();
        assertEquals(2, counts.orders(), "Two distinct orders must count as 2 orders");
        assertEquals(1, counts.buyers(), "Same buyer across two orders must count as 1 distinct buyer");

        // Revoke sole handler (editor) on case1 -> intermediate state: NO authorized handler can view or claim case1.
        revokeCaseAccess(editor, case1);
        login(editor);
        assertThrows(AccessDeniedException.class, () -> caseDesk.detail(feed, case1, target, null));
        assertTrue(caseDesk.queue(feed, editor.merchantId(), jpShop).items().stream()
                .noneMatch(i -> "JP-J1".equals(i.ticket())));

        login(auditor);
        assertThrows(AccessDeniedException.class, () -> caseDesk.detail(feed, case1, target, null));
        assertThrows(AccessDeniedException.class, () -> assignments.get(case1));

        // Grant replacement (auditor) -> auditor sees case1 as claimable and takes over cleanly.
        grantCaseAccess(auditor, case1, false);
        login(auditor);
        var task = assignments.get(case1);
        assertTrue(task.canClaim());
        assignments.claim(case1, new Assignments.Change(UUID.randomUUID(), task.revision(), Assignments.Reason.REASSIGNED));
        assertTrue(assignments.get(case1).mine());
    }

    @Test
    void f36PolicyVersionByOrderApplicationUnknownAndDeadlineRescheduled() {
        assertEquals("F36", input("F36").required("id").asString());
        var feed = jpFeed(true, "buyer-2", "J2");
        syncBoth(feed);

        login(editor);
        var before = caseDesk.detail(feed, case1, target, null);
        var byOrder = before.policies().stream().filter(p -> "适配说明".equals(p.name())).findFirst().orElseThrow();
        var byApp = before.policies().stream().filter(p -> "退件申请".equals(p.name())).findFirst().orElseThrow();
        var byUnknown = before.policies().stream().filter(p -> "额外补偿".equals(p.name())).findFirst().orElseThrow();
        assertEquals("v1", byOrder.rule().version(), "Order Dec 1 < Dec 10 must match v1");
        assertEquals("v2", byApp.rule().version(), "Application Dec 12 >= Dec 10 must match v2");
        assertNull(byUnknown.rule(), "UNKNOWN event clock must not guess a policy version");

        // Reschedule deadline via source correction -> updates dueAt while keeping originalDeadlineRef.
        var after = caseDesk.change(feed, case1, target, null,
                new Command(UUID.randomUUID(), before.version(), before.assignment(), Kind.DEADLINE, null, null));
        assertEquals("JP-J1/期限/1", after.originalDeadlineRef());
        assertEquals("JP-J1/期限/2", after.deadlineRef());
        assertTrue(after.item().due().isAfter(after.originalDue()));
    }
}
