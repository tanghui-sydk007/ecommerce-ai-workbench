package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseDesk.Command;
import io.github.aiops.workbench.cases.CaseDesk.Kind;
import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.cases.CaseFeed.*;
import io.github.aiops.workbench.cases.Policy;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.mockito.Mockito.*;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class CaseDeskIT {
    private final UUID merchant = UUID.randomUUID(), shop = UUID.randomUUID(), staff = UUID.randomUUID();
    private final ObjectKey first = new ObjectKey(merchant, shop, Workspace.CASE, UUID.randomUUID());
    private final ObjectKey second = new ObjectKey(merchant, shop, Workspace.CASE, UUID.randomUUID());
    private final ObjectKey ledger = new ObjectKey(merchant, shop, Workspace.PRODUCT, UUID.randomUUID());
    private final OffsetDateTime at = OffsetDateTime.parse("2026-12-12T10:00:00+09:00");
    private final CaseFeed feed = mock(CaseFeed.class);
    @Autowired CaseDesk desk;
    @Autowired Flyway flyway;

    private void provision(Consumer<JdbcClient> changes) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), staff.toString()).query((rs, row) -> rs.getString(1)).single();
            changes.accept(admin);
        });
    }

    @BeforeEach
    void setup() {
        provision(admin -> {
            for (var key : List.of(first, second)) {
                admin.sql("""
                        insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                        select ?,?,?,'CASE',?,field,op from (values ('SUMMARY'),('ORIGINAL')) f(field)
                        cross join (values ('READ'),('EDIT'),('MODEL_INPUT')) actions(op)
                        """).params(merchant, staff, shop, key.objectId()).update();
            }
        });
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new Identity(merchant, staff), null, List.of()));
        when(feed.inbox(merchant)).thenReturn(List.of(first, second));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private Mail mail(String delivery, String id, int revision, String line, int mm) {
        return new Mail(delivery, id, revision, "トレー取付。天板は" + mm + " mmです。", line, at);
    }

    private Ticket ticket(String id, String buyer, String line, Mail... mail) {
        return linkedTicket(id, buyer, "order-" + id, line, mail);
    }

    private Ticket linkedTicket(String id, String buyer, String order, String line, Mail... mail) {
        return new Ticket("local", id, buyer, order, line, "JP", at, at, ZoneId.of("Asia/Tokyo"),
                new Deadline(new Evidence(id, "期限", at), at.plusDays(1), "原期限"), staff, List.of(mail), null);
    }

    private Ticket withEvents(Ticket ticket, OffsetDateTime ordered, OffsetDateTime applied) {
        return new Ticket(ticket.source(), ticket.ticket(), ticket.buyer(), ticket.order(), ticket.line(),
                ticket.market(), ordered, applied, ticket.zone(), ticket.initial(), ticket.assignee(),
                ticket.mail(), ticket.initialLabel());
    }

    private CaseDesk.Detail read(ObjectKey key) {
        return desk.detail(feed, key, ledger, null);
    }

    private CaseDesk.Detail write(ObjectKey key, Command command) {
        return desk.change(feed, key, ledger, null, command);
    }

    @Test
    void duplicateDeliveryRevisionConflictAndCollisionBetweenOrders() {
        var original = mail("one", "001", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "one buyer", "a", original,
                mail("another subscription", "001", 1, "a", 40), mail("revision", "001", 2, "a", 32),
                mail("follow", "1", 1, "a", 32)));
        when(feed.ticket(second)).thenReturn(ticket("B", "one buyer", "b", mail("other", "002", 1, "b", 40)));
        var initial = desk.sync(feed, merchant, shop);
        assertEquals(initial, desk.sync(feed, merchant, shop));
        assertEquals(2, initial.counts().orders());
        assertEquals(1, initial.counts().buyers());
        assertEquals(3, initial.counts().messages());
        assertEquals(3, read(first).mail().size());
        assertEquals("32 mm", read(first).intake().measurement());
        when(feed.ticket(first)).thenReturn(ticket("A", "one buyer", "a", mail("one", "001", 1, "a", 45),
                mail("changed", "001", 2, "a", 49)));
        when(feed.ticket(second)).thenReturn(ticket("B", "one buyer", "b", mail("moved", "001", 3, "b", 50)));
        assertEquals(initial.counts(), desk.sync(feed, merchant, shop).counts());
        assertTrue(read(first).conflict());
        assertTrue(read(second).conflict());
        assertEquals(1, read(second).mail().size());
        assertEquals("32 mm", read(first).intake().measurement());
        assertNull(read(first).advice().publicText());
    }

    @Test
    void blankBuyersAndUnresolvedLinesNeverProveAnEdition() {
        when(feed.ticket(first)).thenReturn(ticket("A", " ", "　", mail("1", "m", 1, "　", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "　", "b", mail("2", "n", 1, "another", 40)));
        var summary = desk.sync(feed, merchant, shop).counts();
        assertEquals(0, summary.buyers());
        assertEquals(2, summary.unknownBuyer());
        assertEquals(2, summary.pending());
        for (var key : List.of(first, second)) {
            var row = read(key);
            assertNull(row.line());
            assertNull(row.intake().measurement());
            assertNull(row.advice().publicText());
            when(feed.label(key)).thenReturn(new Label(row.item().order(), "　", "B", "L-JP", "LOT-1",
                    new Evidence(row.item().ticket(), "实物", at)));
            assertThrows(CaseDesk.Conflict.class, () -> write(key, new Command(UUID.randomUUID(), 1, 1, Kind.LABEL, null, null)));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "order-B")
    void completeMissingOrderOrLineAlongsideAnotherTicket(String originalOrder) {
        var a = mail("1", "m", 1, "a", 40);
        var b = mail("2", "n", 1, "b", 32);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", a));
        when(feed.ticket(second)).thenReturn(linkedTicket("B", "buyer", originalOrder, null, b));
        var before = desk.sync(feed, merchant, shop);
        assertEquals(originalOrder == null ? 1 : 0, before.counts().unlinked());
        var unresolved = read(second);
        assertNull(unresolved.line());
        assertNull(unresolved.advice().publicText());

        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", a, mail("3", "follow", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", b));
        assertAll(
                () -> desk.sync(feed, merchant, shop),
                () -> assertEquals(2, read(first).item().messages(), "sibling follow-up"),
                () -> assertEquals("b", read(second).line(), "completed line"));
        var completed = read(second);
        var queue = desk.queue(feed, merchant, shop);
        assertEquals("order-B", completed.item().order());
        assertEquals(unresolved.version() + 1, completed.version());
        assertEquals(unresolved.assignment(), completed.assignment());
        assertEquals("32 mm", completed.intake().measurement());
        assertNotNull(completed.advice().publicText());
        assertFalse(completed.conflict());
        assertTrue(queue.items().contains(completed.item()));
        assertEquals(2, queue.counts().orders());
        assertEquals(2, queue.counts().pending());
        assertEquals(0, queue.counts().unlinked());
        assertEquals(3, queue.counts().messages());
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(completed, read(second));
    }

    @Test
    void refreshOnlyTheMissingPolicyEventEvenWhenAlreadyLinked() {
        var beforeSwitch = at.minusDays(11);
        var boundary = at.minusDays(2);
        when(feed.policies("JP")).thenReturn(List.of(Policy.Event.ORDER, Policy.Event.APPLICATION).stream()
                .map(event -> new Provision(event.name(), List.of(
                        new Policy.Rule("JP", "v1", event, at.minusMonths(1), boundary, "旧"),
                        new Policy.Rule("JP", "v2", event, boundary, null, "新")))).toList());
        var original = mail("1", "m", 1, "a", 40);
        var a = ticket("A", "buyer", "a", original);
        var b = ticket("B", "other", "b", mail("2", "n", 1, "b", 32));
        when(feed.ticket(first)).thenReturn(withEvents(linkedTicket("A", "buyer", null, null, original), null, null));
        when(feed.ticket(second)).thenReturn(withEvents(b, beforeSwitch, null));
        desk.sync(feed, merchant, shop);
        assertTrue(read(first).policies().stream().allMatch(p -> p.rule() == null));
        var linked = read(second);
        assertEquals("v1", linked.policies().getFirst().rule().version());
        assertNull(linked.policies().getLast().rule());

        // The first ticket gains the order and its clock together. The second already has a link.
        when(feed.ticket(first)).thenReturn(withEvents(a, beforeSwitch, at));
        when(feed.ticket(second)).thenReturn(withEvents(b, at, at));
        var queue = desk.sync(feed, merchant, shop);
        var firstResult = read(first);
        var secondResult = read(second);
        assertAll(
                () -> assertEquals(beforeSwitch, firstResult.policies().getFirst().at()),
                () -> assertEquals(at, secondResult.policies().getLast().at()),
                () -> assertEquals(linked.version() + 1, secondResult.version()));
        for (var result : List.of(firstResult, secondResult)) {
            assertEquals(beforeSwitch, result.policies().getFirst().at());
            assertEquals("v1", result.policies().getFirst().rule().version());
            assertEquals(at, result.policies().getLast().at());
            assertEquals("v2", result.policies().getLast().rule().version());
        }
        assertEquals(queue, desk.sync(feed, merchant, shop));
        when(feed.ticket(first)).thenReturn(withEvents(a, at, beforeSwitch));
        when(feed.ticket(second)).thenReturn(withEvents(b, null, null));
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(firstResult, read(first));
        assertEquals(secondResult, read(second));
    }

    @Test
    void fillOrderThenLineWithoutChangingTheOriginalMessage() {
        var unknown = mail("1", "m", 1, null, 40);
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "　", null, unknown));
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", mail("2", "n", 1, "b", 32)));
        assertEquals(1, desk.sync(feed, merchant, shop).counts().unlinked());
        var before = read(first);
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "order-B", null, unknown));
        var orders = desk.sync(feed, merchant, shop).counts();
        assertEquals(0, orders.unlinked());
        assertEquals(1, orders.orders(), "two contacts for one order");
        assertEquals("order-B", read(first).item().order());
        assertNull(read(first).line());
        assertNull(read(first).advice().publicText());

        var linked = mail("1", "m", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "order-B", "a", linked));
        assertEquals(orders, desk.sync(feed, merchant, shop).counts());
        var after = read(first);
        assertEquals("a", after.line());
        assertFalse(after.conflict());
        assertEquals(before.mail(), after.mail(), "the original source revision stays immutable");
        assertEquals(before.version() + 2, after.version());
        assertEquals("40 mm", after.intake().measurement());
        assertNotNull(after.advice().publicText());
        assertEquals(orders, desk.sync(feed, merchant, shop).counts());
        assertEquals(after, read(first));

        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "order-X", "a", linked));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "order-B", "x", mail("3", "next", 1, "x", 40)));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        assertEquals(after, read(first));
        assertEquals(orders, desk.queue(feed, merchant, shop).counts());
    }

    @Test
    void aLineHintBeforeTheOrderCannotPoisonTheLaterConfirmedLink() {
        var original = mail("1", "m", 1, null, 40);
        var withLine = mail("1", "m", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", null, null, original));
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", mail("2", "n", 1, "b", 32)));
        var before = desk.sync(feed, merchant, shop);
        var unresolved = read(first);
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", null, "a", withLine));
        assertEquals(before, desk.sync(feed, merchant, shop));
        assertEquals(unresolved, read(first), "line alone does not establish an order");
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", withLine));
        var linked = desk.sync(feed, merchant, shop);
        var state = read(first);
        assertEquals(0, linked.counts().unlinked());
        assertEquals("order-A", state.item().order());
        assertEquals("a", state.line());
        assertFalse(state.conflict());
        assertEquals(unresolved.mail(), state.mail());
        assertEquals(linked, desk.sync(feed, merchant, shop));
        assertEquals(state, read(first));
    }

    @Test
    void linkCompletionDoesNotAuthorizeRewritingAnExcerptOrUsingAnotherLine() {
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", null, mail("1", "m", 1, null, 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", null, mail("2", "n", 1, "elsewhere", 32)));
        var before = desk.sync(feed, merchant, shop);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("1", "m", 1, "a", 45)));
        assertEquals(before.counts(), desk.sync(feed, merchant, shop).counts());
        assertTrue(read(first).conflict());
        assertNull(read(first).line());
        assertNull(read(first).advice().publicText());
        assertEquals("トレー取付。天板は40 mmです。", read(first).mail().getFirst().excerpt());

        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", mail("3", "next", 1, "b", 32)));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        assertNull(read(second).line());
        assertNull(read(second).intake().measurement());
        assertEquals(before.counts(), desk.queue(feed, merchant, shop).counts());
    }

    @Test
    void cannotCompleteAnUneditableTicketEvenIfAnotherOneIsWritable() {
        var b = mail("2", "n", 1, "b", 32);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(linkedTicket("B", "buyer", null, null, b));
        desk.sync(feed, merchant, shop);
        var before = read(second);
        provision(admin -> {
            assertEquals(1, admin.sql("""
                    delete from object_access where store_id=? and workspace='CASE' and object_id=?
                        and field_name='ORIGINAL' and operation='EDIT'
                    """).params(shop, second.objectId()).update());
        });
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", b));
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("3", "follow", 1, "a", 40)));
        clearInvocations(feed);
        var result = desk.sync(feed, merchant, shop);
        verify(feed, never()).ticket(second);
        assertEquals(1, result.counts().unlinked());
        assertEquals(2, read(first).item().messages());
        assertEquals(before, read(second));
    }

    @Test
    void trustedIdentitySupplementDoesNotOverwriteAnExistingCustomer() {
        var original = mail("2", "n", 1, "b", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "same", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", " ", "b", original));
        assertEquals(1, desk.sync(feed, merchant, shop).counts().unknownBuyer());
        when(feed.ticket(second)).thenReturn(ticket("B", "same", "b", original));
        desk.sync(feed, merchant, shop);
        var counts = desk.queue(feed, merchant, shop).counts();
        assertEquals(0, counts.unknownBuyer());
        assertEquals(1, counts.buyers());
        assertEquals(2, counts.orders());
        assertEquals(2, counts.messages());
        when(feed.ticket(second)).thenReturn(ticket("B", "other", "b", original));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        when(feed.ticket(second)).thenReturn(ticket("B", "same", "x", mail("3", "next", 1, "x", 40)));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        assertEquals(counts, desk.queue(feed, merchant, shop).counts());
    }

    @Test
    void handoffRetainsMissingMeasurementAfterAuthorizedSupplementAndReplay() {
        var unknown = new Mail("1", "m", 1, "トレー取付。天板の厚さは不明です。", "a", at);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", unknown));
        when(feed.ticket(second)).thenReturn(ticket("B", "other", "b", mail("2", "n", 1, "b", 40)));
        when(feed.label(first)).thenReturn(new Label("order-A", "a", "B", "L-JP", "LOT-1",
                new Evidence("A", "実物", at)));
        desk.sync(feed, merchant, shop);
        var state = write(first, new Command(UUID.randomUUID(), 1, 1, Kind.LABEL, null, null));
        assertEquals("B", state.item().edition());
        assertEquals("核对桌板厚度及单位", state.intake().missing());
        var release = new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF);
        desk.assign(first, null, Assignments.Operation.RELEASE, release);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("3", "m", 2, "a", 30)));
        desk.sync(feed, merchant, shop);
        desk.assign(first, null, Assignments.Operation.RELEASE, release);
        desk.assign(first, null, Assignments.Operation.CLAIM,
                new Assignments.Change(UUID.randomUUID(), 2, Assignments.Reason.REASSIGNED));
        var after = read(first);
        assertEquals("30 mm", after.intake().measurement());
        assertEquals("核对桌板厚度及单位", after.missingAtHandoff().get(2L));
        assertEquals("核对原工单结果", after.missingAtHandoff().get(3L));
        assertEquals(3, after.handoffs().size());
    }

    @Test
    void lateOutcomeCannotEndALaterQuestionOrAnotherTicket() {
        var firstMail = mail("1", "m", 1, "a", 40);
        var follow = new Mail("2", "n", 1, "もう一度確認してください。", "a", at.plusHours(1));
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", firstMail, follow));
        when(feed.ticket(second)).thenReturn(ticket("B", "buyer", "b", mail("3", "p", 1, "b", 40)));
        desk.sync(feed, merchant, shop);
        var earlier = new Evidence("A", "A/end1", at.plusMinutes(15));
        when(feed.outcome(first)).thenReturn(earlier);
        when(feed.outcome(second)).thenReturn(earlier);
        assertThrows(CaseDesk.Conflict.class, () -> write(second, end(read(second))));
        var request = end(read(first));
        var recorded = write(first, request);
        assertEquals("A/end1", recorded.history().getFirst().ref());
        assertAll(
                () -> assertFalse(recorded.item().ended(), "10:15 does not cover 11:00"),
                () -> assertFalse(write(first, request).item().ended(), "idempotent replay"),
                () -> assertFalse(desk.queue(feed, merchant, shop).items().stream().anyMatch(CaseDesk.Item::ended)));

        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/end2", at.plusMinutes(90)));
        var closed = write(first, end(read(first)));
        assertTrue(closed.item().ended());
        assertEquals(2, closed.history().size());
        assertEquals(closed, read(first));
        assertEquals(List.of(first.objectId()), desk.queue(feed, merchant, shop).items().stream()
                .filter(CaseDesk.Item::ended).map(CaseDesk.Item::id).toList());
        assertFalse(read(second).item().ended());
    }

    @Test
    void aFollowUpReopensTheTicketAndOnlyNewerEvidenceCanEndIt() {
        var original = mail("1", "m", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", original));
        when(feed.ticket(second)).thenReturn(ticket("B", "other", "b", mail("3", "p", 1, "b", 40)));
        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/end1", at.plusMinutes(15)));
        desk.sync(feed, merchant, shop);
        var request = end(read(first));
        assertTrue(write(first, request).item().ended());
        var earlier = new Mail("4", "q", 1, "補足です。", "a", at.plusMinutes(5));
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", original, earlier));
        desk.sync(feed, merchant, shop);
        assertTrue(read(first).item().ended(), "late delivery of a previously covered message");
        var follow = new Mail("2", "n", 1, "追記です。", "a", at.plusHours(1));
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", original, earlier, follow));
        desk.sync(feed, merchant, shop);
        assertFalse(read(first).item().ended());
        assertFalse(write(first, request).item().ended());
        assertEquals(1, read(first).history().size());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/end2", at.plusMinutes(90)));
        assertTrue(write(first, end(read(first))).item().ended());
    }

    private Command end(CaseDesk.Detail ticket) {
        return new Command(UUID.randomUUID(), ticket.version(), ticket.assignment(), Kind.END, null, null);
    }

    @Test
    void sameBuyerCannotShareProofAndAnAdoptionIsNotASend() {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "one", "b", mail("2", "n", 1, "b", 40)));
        desk.sync(feed, merchant, shop);
        var proof = new Evidence("A", "A/发出", at);
        when(feed.receipt(second)).thenReturn(proof);
        when(feed.label(second)).thenReturn(new Label("order-A", "a", "B", "L-JP", "LOT-1", proof));
        for (Kind kind : List.of(Kind.LABEL, Kind.RECEIPT, Kind.END)) {
            assertThrows(CaseDesk.Conflict.class, () -> write(second, new Command(UUID.randomUUID(), 1, 1, kind, null, null)));
        }
        var advice = read(second).advice();
        var adopt = new Command(UUID.randomUUID(), 1, 1, Kind.ADOPT, advice.publicText(), advice.basis());
        var saved = write(second, adopt);
        assertEquals(saved.history(), write(second, adopt).history());
        assertEquals(List.of(Kind.ADOPT), saved.history().stream().map(CaseDesk.Activity::kind).toList());
        assertThrows(CaseDesk.Conflict.class, () -> write(second, new Command(adopt.requestId(), 1, 1, Kind.DRAFT,
                advice.publicText(), advice.basis())));
        assertThrows(CaseDesk.Conflict.class, () -> write(second, new Command(UUID.randomUUID(), 1, 1, Kind.DRAFT,
                advice.publicText(), advice.basis())));
        assertFalse(read(second).item().ended());
        assertThrows(AccessDeniedException.class, () -> desk.download(feed, second));
        verify(feed, never()).attachment(any());
    }
}
