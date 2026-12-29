package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseDesk.Command;
import io.github.aiops.workbench.cases.CaseDesk.Kind;
import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.cases.CaseFeed.*;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.Policy;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
    private final UUID merchant = UUID.randomUUID(), staff = UUID.randomUUID();
    private final ObjectKey ledger = new ObjectKey(merchant, UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
    // ProductFixture's L-JP is listed in a different shop from the material ledger.
    private final UUID shop = UUID.nameUUIDFromBytes((ledger + "/jp").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private final ObjectKey first = new ObjectKey(merchant, shop, Workspace.CASE, new UUID(0, 1));
    private final ObjectKey second = new ObjectKey(merchant, shop, Workspace.CASE, new UUID(0, 2));
    private final OffsetDateTime at = OffsetDateTime.parse("2026-12-12T10:00:00+09:00");
    private final CaseFeed feed = mock(CaseFeed.class);
    @Autowired CaseDesk desk;
    @Autowired CorrectionDesk corrections;
    @Autowired Assignments assignments;
    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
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

    @ParameterizedTest
    @ValueSource(strings = {"取り付けの件は解決しました。今は返品の申請方法だけを知りたいです。",
            "取り付けはもう不要です。領収書を再発行してください。",
            "取り付けは不要になりました。領収書を再発行してください。",
            "取り付けの質問ではありません。領収書を再発行してください。"})
    void topicChangeInvalidatesAnEarlierLabelRequest(String question) {
        var initial = mail("1", "m", 1, "a", 40);
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", initial));
        desk.sync(feed, merchant, shop);
        var advice = read(first).advice();
        assertTrue(advice.publicText().contains("ラベル"));
        write(first, new Command(UUID.randomUUID(), 1, 1, Kind.DRAFT, advice.publicText(), advice.basis()));
        var changed = new Mail("2", "n", 1, question, "a", at.plusHours(1));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", changed));
        desk.sync(feed, merchant, shop);
        var after = read(first);
        assertAll(() -> assertNull(after.advice().publicText()), () -> assertTrue(after.advice().next().contains("人工")),
                () -> assertTrue(after.history().getFirst().stale()), () -> assertNull(after.history().getFirst().draft()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, new Command(UUID.randomUUID(),
                        after.version(), 1, Kind.ADOPT, advice.publicText(), advice.basis()))));
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE,
                new Assignments.Change(UUID.randomUUID(), after.assignment(), Assignments.Reason.HANDOFF));
        var released = read(first);
        var missing = released.missingAtHandoff().get(released.assignment());
        assertTrue(missing.contains("当前诉求") && !missing.contains("标签"), missing);
    }

    @ParameterizedTest
    @ValueSource(strings = {"取り付けはまだ必要です。", "設置は不要ではありません。", "もう一度ご確認ください。"})
    void stillNeedsInstallationWithoutLabel(String text) {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        var original = read(first);
        assertTrue(original.advice().publicText().contains("ラベル"));
        write(first, useAnswer(original, Kind.DRAFT, original));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", new Mail("2", "n", 1, text, "a", at.plusMinutes(1))));
        desk.sync(feed, merchant, shop);
        var pending = read(first);
        assertEquals(original.advice(), pending.advice());
        assertFalse(pending.history().getFirst().stale());
        var adopted = write(first, useAnswer(pending, Kind.ADOPT, original));
        assertEquals(Kind.ADOPT, adopted.history().getLast().kind());
        assertEquals(adopted, read(first));
    }

    @Test
    void futureProofCannotCountAsSentOrSuppressANormalQuestion() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        var future = OffsetDateTime.parse("2135-06-08T11:00:00+09:00");
        when(feed.receipt(first)).thenReturn(new Evidence("A", "future/sent", future));
        when(feed.outcome(first)).thenReturn(new Evidence("A", "future/end", future));
        assertAll(() -> assertFalse(read(first).receiptAvailable()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first,
                        new Command(UUID.randomUUID(), read(first).version(), 1, Kind.RECEIPT, null, null))),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, end(read(first)))),
                () -> assertTrue(read(first).history().isEmpty()), () -> {
                    var follow = new Mail("2", "n", 1, "再確認をお願いします。", "a", at.plusHours(1));
                    when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", follow));
                    assertFalse(desk.sync(feed, merchant, shop).items().getFirst().ended());
                });
        when(feed.receipt(first)).thenReturn(new Evidence("A", "sent", at.plusMinutes(5)));
        var sent = write(first, new Command(UUID.randomUUID(), read(first).version(), 1, Kind.RECEIPT, null, null));
        assertEquals("sent", sent.history().getFirst().ref());
        assertFalse(sent.item().ended());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "end", at.plusHours(2)));
        assertTrue(write(first, end(sent)).item().ended());
    }

    @Test
    void aFutureObservationAlreadyInHistoryIsNotASendOrEnd() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        provision(admin -> {
            for (var kind : List.of("RECEIPT", "END")) {
                admin.sql("""
                        insert into case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,
                            digest,kind,source_ref,observed_at)
                        values(?,?,?,?,?,gen_random_uuid(),'legacy',?,?,timestamptz '2135-06-08 10:00:00+09')
                        """).params(merchant, shop, first.objectId(), "END".equals(kind) ? 3 : 2, staff, kind, kind).update();
            }
            admin.sql("update case_contact set revision=3 where merchant_id=? and store_id=? and object_id=?")
                    .params(merchant, shop, first.objectId()).update();
        });
        var current = read(first);
        assertFalse(current.item().ended());
        assertTrue(current.history().isEmpty());
        assertFalse(desk.queue(feed, merchant, shop).items().getFirst().ended());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "eligible", at.plusHours(1)));
        assertTrue(write(first, end(current)).item().ended());
    }

    @Test
    void concurrentFollowUpCannotSplitTheDetailSnapshot() throws Exception {
        var initial = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(initial);
        desk.sync(feed, merchant, shop);
        when(feed.outcome(first)).thenReturn(new Evidence("A", "end", at.plusMinutes(5)));
        var before = write(first, end(read(first)));
        assertTrue(before.item().ended());
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var reader = mock(CaseFeed.class);
        when(reader.ticket(first)).thenAnswer(call -> {
            entered.countDown();
            assertTrue(resume.await(12, TimeUnit.SECONDS));
            return initial;
        });
        var actor = SecurityContextHolder.getContext().getAuthentication();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var paused = pool.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(actor);
                try {
                    return desk.detail(reader, first, ledger, null);
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var later = new Mail("2", "n", 1, "再確認をお願いします。", "a", at.plusHours(1));
                when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", later));
                desk.sync(feed, merchant, shop);
            } finally {
                resume.countDown();
            }
            var during = paused.get(10, TimeUnit.SECONDS);
            var after = read(first);
            assertEquals(2, after.mail().size());
            assertEquals(3, after.version());
            assertFalse(after.item().ended());
            assertTrue(during.equals(before) || during.equals(after),
                    "ended/count/mail/revision: " + during.item().ended() + "/" + during.item().messages()
                            + "/" + during.mail().size() + "/" + during.version());
        }
    }

    @Test
    void aRejectedMessageDoesNotConsumeTheDeliveryNumberEither() {
        var a = mail("D", "M", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", a));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("D2", "M", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        assertTrue(read(second).conflict());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("D2", "new", 1, "a", 40)));
        assertEquals(2, desk.sync(feed, merchant, shop).counts().messages());
        assertFalse(read(first).conflict());
    }

    @Test
    void aRejectedDeliveryCannotReserveANewMessage() {
        var a = mail("D", "a1", 1, "a", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", a));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("D", "M", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        assertTrue(read(second).conflict());
        assertEquals(0, read(second).item().messages());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", a, mail("D2", "M", 1, "a", 32),
                mail("D3", "ok", 1, "a", 32)));
        var repaired = desk.sync(feed, merchant, shop);
        assertEquals(3, read(first).item().messages());
        assertFalse(read(first).conflict());
        assertEquals(3, repaired.counts().messages());
        assertEquals(repaired, desk.sync(feed, merchant, shop));
        assertEquals(0, read(second).item().messages());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBuyerConflictOnlyRejectsItsOwnTicket(boolean badFirst) {
        var a = mail("1", "m", 1, "a", 40);
        var b = mail("2", "n", 1, "b", 32);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", a));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", b));
        desk.sync(feed, merchant, shop);
        var before = read(second);
        when(feed.inbox(merchant)).thenReturn(badFirst ? List.of(second, first) : List.of(first, second));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", a, mail("3", "p", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "other", "b", b, mail("4", "q", 1, "b", 32)));
        for (int i = 0; i < 2; i++) {
            assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
            var disputed = read(second);
            assertTrue(disputed.conflict());
            assertEquals(before.version(), disputed.version());
            assertEquals(before.mail(), disputed.mail());
            assertEquals(before.history(), disputed.history());
            assertEquals(2, read(first).item().messages());
            assertEquals(3, desk.queue(feed, merchant, shop).counts().messages());
        }
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", b, mail("4", "q", 1, "b", 32)));
        assertEquals(4, desk.sync(feed, merchant, shop).counts().messages());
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
        assertEquals(3, read(first).mail().size());
        assertEquals(1, read(second).mail().size());
        assertNull(read(first).intake());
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
        when(feed.ticket(second)).thenReturn(withEvents(b, null, at));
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
        // A changed non-null source time disputes that event. Omitting it is still a harmless replay.
        assertTrue(read(first).policies().stream().allMatch(p -> p.rule() == null));
        assertEquals(firstResult.version() + 1, read(first).version());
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
        assertTrue(read(first).conflict());
        when(feed.ticket(first)).thenReturn(linkedTicket("A", "buyer", "order-B", "a", linked));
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
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("3", "m", 2, "a", 30)));
        desk.sync(feed, merchant, shop);
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        desk.assign(feed, first, ledger, null, Assignments.Operation.CLAIM,
                new Assignments.Change(UUID.randomUUID(), 2, Assignments.Reason.REASSIGNED));
        var after = read(first);
        assertEquals("30 mm", after.intake().measurement());
        assertEquals("核对桌板厚度及单位", after.missingAtHandoff().get(2L));
        assertEquals(after.advice().next(), after.missingAtHandoff().get(3L));
        assertTrue(after.advice().next().contains("获权"));
        assertEquals(3, after.handoffs().size());
    }

    private void assertCommunicationEnded(ObjectKey key, boolean expected) {
        var item = desk.queue(feed, merchant, key.storeId()).items().stream()
                .filter(row -> row.id().equals(key.objectId())).findFirst().orElseThrow();
        var closure = corrections.board(key.storeId(), null).cases().stream()
                .filter(row -> row.caseId().equals(key.objectId())).findFirst().orElseThrow();
        assertAll(() -> assertEquals(expected, item.ended(), "queue"),
                () -> assertEquals(expected, closure.communicationEnded(), "closure board"));
    }

    @Test
    void endCoversSimultaneousMailButNotTheNextMicrosecondInTheSameShop() {
        var other = new ObjectKey(merchant, UUID.randomUUID(), Workspace.CASE, first.objectId());
        provision(admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                select merchant_id,subject_id,?,workspace,object_id,field_name,operation from object_access
                where merchant_id=? and subject_id=? and store_id=? and workspace='CASE' and object_id=?
                """).params(other.storeId(), merchant, staff, shop, first.objectId()).update());
        when(feed.inbox(merchant)).thenReturn(List.of(first, other));
        var original = mail("1", "m", 1, "a", 40);
        for (var key : List.of(first, other)) {
            when(feed.ticket(key)).thenReturn(ticket("A", "buyer", "a", original));
            desk.sync(feed, merchant, key.storeId());
        }
        when(feed.outcome(first)).thenReturn(new Evidence("A", "end", at));
        write(first, end(read(first)));
        assertCommunicationEnded(first, true);
        assertCommunicationEnded(other, false);

        var later = new Mail("2", "n", 1, "追記", "a", at.plusNanos(1_000));
        for (var key : List.of(other, first)) {
            when(feed.ticket(key)).thenReturn(ticket("A", "buyer", "a", original, later));
            desk.sync(feed, merchant, key.storeId());
            assertCommunicationEnded(first, key.equals(other));
        }
    }

    @Test
    void bothViewsIgnorePrematureEndRecordsAndFutureMail() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "buyer", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        var future = at.plusYears(100);
        provision(admin -> {
            // Separate the creation-time and statement-time limits on historical evidence.
            admin.sql("""
                    insert into case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,
                        digest,kind,source_ref,observed_at,created_at)
                    values(?,?,?,2,?,gen_random_uuid(),'early','END','early',?,?),
                          (?,?,?,3,?,gen_random_uuid(),'future','END','future',?,?)
                    """).params(merchant, shop, first.objectId(), staff, at.plusMinutes(1), at,
                            merchant, shop, first.objectId(), staff, future, future).update();
            admin.sql("update case_contact set revision=3 where merchant_id=? and store_id=? and object_id=?")
                    .params(merchant, shop, first.objectId()).update();
        });
        assertCommunicationEnded(first, false);
        when(feed.outcome(first)).thenReturn(new Evidence("A", "valid", at.plusMinutes(5)));
        write(first, end(read(first)));
        provision(admin -> admin.sql("""
                insert into case_message(merchant_id,store_id,object_id,source,external_message,
                    source_rev,excerpt,digest,received_at)
                values(?,?,?,'local','m',2,'追記','future',?)
                """).params(merchant, shop, first.objectId(), future).update());
        assertCommunicationEnded(first, true);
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
        assertCommunicationEnded(first, false);
        assertAll(
                () -> assertFalse(recorded.item().ended(), "10:15 does not cover 11:00"),
                () -> assertFalse(write(first, request).item().ended(), "idempotent replay"),
                () -> assertFalse(desk.queue(feed, merchant, shop).items().stream().anyMatch(CaseDesk.Item::ended)));

        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/end2", at.plusMinutes(90)));
        var closed = write(first, end(read(first)));
        assertTrue(closed.item().ended());
        assertCommunicationEnded(first, true);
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
        assertFalse(read(first).outcomeAvailable());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/late", at.plusMinutes(30)));
        assertFalse(read(first).outcomeAvailable());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "A/end2", at.plusMinutes(90)));
        assertTrue(read(first).outcomeAvailable());
        assertTrue(write(first, end(read(first))).item().ended());
        assertFalse(read(first).outcomeAvailable());
    }

    private Command end(CaseDesk.Detail ticket) {
        return new Command(UUID.randomUUID(), ticket.version(), ticket.assignment(), Kind.END, null, null);
    }

    @Test
    void currentRevisionDeterminesTheLineOnFullReplay() {
        var old = mail("1", "m", 1, null, 40);
        var current = mail("2", "m", 2, "a", 32);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", current, old));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("3", "n", 1, "b", 32)));
        var synced = desk.sync(feed, merchant, shop);
        assertEquals("a", read(first).line());
        assertEquals("32 mm", read(first).intake().measurement());
        assertEquals(2, synced.counts().messages());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", old, current));
        assertEquals(synced, desk.sync(feed, merchant, shop));
        assertEquals("a", read(first).line());
    }

    @Test
    void sameRevisionCanContainBothOriginalAndSupplementOnFirstSync() {
        var unknown = mail("1", "m", 1, "　", 40);
        var linked = mail("2", "m", 1, "b", 40);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", unknown, linked));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "c", mail("3", "p", 1, "c", 32)));
        var synced = desk.sync(feed, merchant, shop);
        var state = read(first);
        assertEquals("b", state.line());
        assertEquals("40 mm", state.intake().measurement());
        assertEquals(1, state.mail().size());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", linked, unknown));
        assertEquals(synced, desk.sync(feed, merchant, shop));
        assertEquals(state, read(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", mail("4", "other", 1, null, 32)));
        desk.sync(feed, merchant, shop);
        assertNull(read(first).line());
        assertNull(read(first).advice().publicText());
        assertNull(desk.extract(feed, first).measurement());
    }

    @Test
    void aFollowUpCannotLendItsLineToAnotherMessage() {
        var unknown = mail("1", "m", 1, null, 40);
        var question = new Mail("2", "n", 1, "もう一度ご確認ください。", "b", at.plusHours(1));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", unknown, question));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "c", mail("3", "p", 1, "c", 32)));
        desk.sync(feed, merchant, shop);
        assertNull(read(first).intake().measurement());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", question));
        desk.sync(feed, merchant, shop);
        assertNull(read(first).intake().measurement());
        assertNull(desk.extract(feed, first).measurement());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "b", mail("1", "m", 1, "b", 40)));
        desk.sync(feed, merchant, shop);
        assertEquals("40 mm", read(first).intake().measurement());
    }

    @Test
    void oldUnlinkedDeliveryDoesNotRollbackAnotherTicketsFollowUp() {
        var old = linkedTicket("A", "one", null, null, mail("1", "m", 1, null, 40));
        when(feed.ticket(first)).thenReturn(old);
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        var complete = read(first);
        when(feed.ticket(first)).thenReturn(old);
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("3", "p", 1, "b", 32)));
        var queue = desk.sync(feed, merchant, shop);
        assertEquals(3, queue.counts().messages());
        assertEquals(2, read(second).item().messages());
        assertEquals(complete, read(first));
        assertEquals(queue, desk.sync(feed, merchant, shop));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "other", mail("1", "m", 1, "other", 40)));
        assertThrows(CaseDesk.Conflict.class, () -> desk.sync(feed, merchant, shop));
        assertTrue(read(first).conflict());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        assertEquals(complete, read(first));
    }

    private Label label(String ticket, String line, String mapping, String lot, String proof) {
        return new Label("order-" + ticket, line, "B", mapping, lot, new Evidence(ticket, proof, at));
    }

    private Ticket withLabel(Ticket ticket, Label label) {
        return new Ticket(ticket.source(), ticket.ticket(), ticket.buyer(), ticket.order(), ticket.line(),
                ticket.market(), ticket.ordered(), ticket.applied(), ticket.zone(), ticket.initial(), ticket.assignee(),
                ticket.mail(), label);
    }

    @Test
    void aCollisionWithoutAnyAcceptedMailMustNotCountACustomerOrderOrLabel() {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(withLabel(ticket("B", "two", "b", mail("2", "m", 1, "b", 40)),
                label("B", "b", "L-JP", "LOT-1", "B/proof")));
        var counts = desk.sync(feed, merchant, shop).counts();
        assertTrue(read(second).conflict());
        assertEquals(0, read(second).item().messages());
        assertAll(() -> assertEquals(1, counts.messages()), () -> assertEquals(1, counts.orders()),
                () -> assertEquals(1, counts.buyers()), () -> assertEquals(0, counts.verifiedB()),
                () -> assertEquals(1, counts.pending()));
        assertEquals(counts, desk.sync(feed, merchant, shop).counts());
    }

    @Test
    void trustedInitialLabelCanArriveAfterTheLinkAndCannotDrift() {
        var a = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        when(feed.ticket(first)).thenReturn(a);
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        var before = read(first);
        var evidence = label("A", "a", "L-JP", "LOT-1", "A/proof");
        when(feed.ticket(first)).thenReturn(withLabel(a, evidence));
        assertNull(read(first).label());
        var queue = desk.sync(feed, merchant, shop);
        var after = read(first);
        assertEquals(evidence, after.label());
        assertEquals(before.version() + 1, after.version());
        assertEquals(1, queue.counts().verifiedB());
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(after, read(first));
        when(feed.ticket(first)).thenReturn(withLabel(a, label("A", "a", "L-JP", "LOT-2", "A/proof")));
        assertNull(read(first).label());
        assertNull(read(first).advice().publicText());
    }

    @Test
    void changedLiveLabelsCannotReplaceAnInitialOrManualProofOnRead() {
        var a = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        var initial = label("A", "a", "L-JP", "LOT-1", "A/proof");
        var manual = label("B", "b", "L-JP", "LOT-1", "B/proof");
        when(feed.ticket(first)).thenReturn(withLabel(a, initial));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        when(feed.label(second)).thenReturn(manual);
        desk.sync(feed, merchant, shop);
        var verified = write(second, new Command(UUID.randomUUID(), 1, 1, Kind.LABEL, null, null));
        assertEquals(manual, verified.label());
        assertEquals(initial, read(first).label());
        when(feed.ticket(first)).thenReturn(withLabel(a, label("A", "a", "L-JP", "LOT-2", "A/proof")));
        when(feed.label(second)).thenReturn(label("B", "b", "L-JP", "LOT-2", "B/proof2"));
        assertAll(() -> assertNull(read(first).label()), () -> assertNull(read(second).label()),
                () -> assertEquals(verified.history(), read(second).history()));
        when(feed.label(second)).thenReturn(label("B", "b", "L-JP", "LOT-1", "B/changed"));
        assertNull(read(second).label());
        when(feed.label(second)).thenReturn(new Label("order-B", "b", "B", "L-JP", "LOT-1",
                new Evidence("B", "B/proof", at.plusMinutes(1))));
        assertNull(read(second).label());
        when(feed.label(second)).thenReturn(label("B", "b", "L-US", "LOT-1", "B/proof"));
        assertNull(read(second).label());
        when(feed.label(second)).thenReturn(manual);
        assertEquals(verified, read(second));
    }

    private Ticket installation() {
        return withLabel(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)),
                label("A", "a", "L-JP", "LOT-1", "A/proof"));
    }

    private Command useAnswer(CaseDesk.Detail state, Kind kind, CaseDesk.Detail source) {
        return new Command(UUID.randomUUID(), state.version(), state.assignment(), kind,
                source.advice().publicText(), source.advice().basis());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFutureLabelCannotSupportAnAnswerOnFirstSyncOrSupplement(boolean supplement) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var normal = installation();
        var future = new Label("order-A", "a", "B", "L-JP", "LOT-1",
                new Evidence("A", "A/proof", OffsetDateTime.parse("2135-06-08T00:00:00+09:00")));
        if (supplement) {
            when(feed.ticket(first)).thenReturn(withLabel(normal, null));
            desk.sync(feed, merchant, shop);
            when(feed.label(first)).thenReturn(future);
            assertThrows(CaseDesk.Conflict.class, () -> write(first,
                    new Command(UUID.randomUUID(), 1, 1, Kind.LABEL, null, null)));
        }
        when(feed.ticket(first)).thenReturn(withLabel(normal, future));
        var queue = desk.sync(feed, merchant, shop);
        var before = read(first);
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(before, read(first));
        // A generic request for a label may be adopted, a range claim must never be.
        if (!before.advice().citations().isEmpty()) write(first, useAnswer(before, Kind.ADOPT, before));
        assertAll(() -> assertEquals(0, queue.counts().verifiedB()), () -> assertEquals(1, queue.counts().pending()),
                () -> assertNull(before.label()), () -> assertTrue(before.advice().citations().isEmpty()),
                () -> assertTrue(read(first).history().isEmpty()),
                () -> assertFalse(String.valueOf(before.advice().publicText()).contains("範囲外")));
        when(feed.ticket(first)).thenReturn(normal);
        var verified = desk.sync(feed, merchant, shop);
        assertEquals(1, verified.counts().verifiedB());
        var after = read(first);
        assertEquals(normal.initialLabel(), after.label());
        assertTrue(after.advice().publicText().contains("範囲外"));
        assertEquals(verified, desk.sync(feed, merchant, shop));
        assertEquals(after, read(first));
        when(feed.ticket(first)).thenReturn(withLabel(normal, future));
        assertNull(read(first).label());
        assertThrows(CaseDesk.Conflict.class, () -> write(first, useAnswer(after, Kind.ADOPT, after)));
        when(feed.ticket(first)).thenReturn(normal);
        var adopt = useAnswer(after, Kind.ADOPT, after);
        var saved = write(first, adopt);
        assertEquals(saved, write(first, adopt));
        assertEquals(Kind.ADOPT, read(first).history().getLast().kind());
    }

    private Ticket withDeadline(Ticket t, Deadline deadline) {
        return new Ticket(t.source(), t.ticket(), t.buyer(), t.order(), t.line(), t.market(), t.ordered(), t.applied(),
                t.zone(), deadline, t.assignee(), t.mail(), t.initialLabel());
    }

    @Test
    void aPreviouslyStoredFutureLabelIsStillUnverifiedOnRead() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var a = installation();
        when(feed.ticket(first)).thenReturn(a);
        assertEquals(1, desk.sync(feed, merchant, shop).counts().verifiedB());
        var future = at.plusYears(100);
        provision(admin -> admin.sql("""
                update case_order_ref set label_observed_at=? where merchant_id=? and store_id=? and object_id=?
                """).params(future, merchant, shop, first.objectId()).update());
        when(feed.ticket(first)).thenReturn(withLabel(a, new Label("order-A", "a", "B", "L-JP", "LOT-1",
                new Evidence("A", "A/proof", future))));
        assertNull(read(first).label());
        assertNull(read(first).advice().publicText());
        assertEquals(0, desk.queue(feed, merchant, shop).counts().verifiedB());
        assertEquals(0, desk.sync(feed, merchant, shop).counts().verifiedB());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other", "future", "blank", "undated", "absent"})
    void invalidInitialDeadlineCannotCreateAnAssignmentOrBlockAnotherTicket(String fault) {
        var proof = switch (fault) {
            case "other" -> new Evidence("B", "B/proof", at);
            case "future" -> new Evidence("A", "A/proof", at.plusYears(100));
            case "blank" -> new Evidence("A", "  ", at);
            case "undated" -> new Evidence("A", "A/proof", null);
            default -> null;
        };
        var a = installation();
        var bad = withDeadline(a, new Deadline(proof, at.plusDays(8), "工单约定"));
        when(feed.ticket(first)).thenReturn(bad);
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        assertThrows(CaseDesk.SyncConflict.class, () -> desk.sync(feed, merchant, shop));
        assertThrows(AccessDeniedException.class, () -> assignments.get(first));
        assertEquals(List.of(second), assignments.visible().stream().map(Assignments.Task::target).toList());
        var good = read(second);
        assertEquals(at.plusDays(1).toInstant(), good.item().due());
        assertEquals(good.item().due(), assignments.get(second).dueAt());
        var futureDue = at.plusYears(100);
        when(feed.ticket(first)).thenReturn(withDeadline(a, new Deadline(new Evidence("A", "A/proof", at),
                futureDue, "工单约定")));
        var queue = desk.sync(feed, merchant, shop);
        assertEquals(2, queue.counts().messages());
        assertEquals(futureDue.toInstant(), read(first).originalDue());
        assertEquals(futureDue.toInstant(), assignments.get(first).dueAt());
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(good, read(second));
    }

    @Test
    void handoffKeepsPendingPublicReviewAfterApprovalAndReplay() {
        var reviewer = new Identity(merchant, staff);
        provision(admin -> ProductFixture.provision(admin, reviewer, ledger));
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(installation());
        desk.sync(feed, merchant, shop);
        var pending = read(first).advice();
        assertTrue(pending.next().contains("审核"));
        assertNull(pending.publicText());
        var release = new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF);
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        assertEquals(pending.next(), read(first).missingAtHandoff().get(2L));
        approveRanges();
        assertNotNull(read(first).advice().publicText());
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        desk.assign(feed, first, ledger, null, Assignments.Operation.CLAIM,
                new Assignments.Change(UUID.randomUUID(), 2, Assignments.Reason.REASSIGNED));
        assertEquals(pending.next(), read(first).missingAtHandoff().get(2L));
        assertFalse(read(first).missingAtHandoff().get(3L).contains("审核"));
    }

    @Test
    void onlyAnInstallationQuestionNeedsALabelAtHandoff() {
        var delivery = new Mail("1", "m", 1, "いつ発送されますか。", "a", at);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", delivery));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        for (var key : List.of(first, second)) {
            desk.assign(feed, key, ledger, null, Assignments.Operation.RELEASE,
                    new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF));
        }
        var shipping = read(first);
        assertTrue(shipping.advice().next().contains("人工"));
        assertEquals("补实物款式与批次标签", read(second).missingAtHandoff().get(2L));
        assertEquals(shipping.advice().next(), shipping.missingAtHandoff().get(2L));
        assertEquals(shipping.advice().next(), desk.extract(feed, first).missing());
    }

    @Test
    void handoffMustNotGuessAProductOrInferAnIntentWithoutAccess() {
        when(feed.ticket(first)).thenReturn(installation());
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        provision(admin -> admin.sql("""
                delete from object_access where merchant_id=? and store_id=? and object_id=? and subject_id=?
                    and workspace='CASE' and operation='MODEL_INPUT'
                """).params(merchant, shop, second.objectId(), staff).update());
        desk.sync(feed, merchant, shop);
        var release = new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF);
        var foreign = new ObjectKey(UUID.randomUUID(), shop, Workspace.PRODUCT, ledger.objectId());
        assertThrows(AccessDeniedException.class, () ->
                desk.assign(feed, first, foreign, null, Assignments.Operation.RELEASE, release));
        assertTrue(read(first).item().mine());
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        assertTrue(read(first).missingAtHandoff().get(2L).contains("获权"));
        desk.assign(feed, second, ledger, null, Assignments.Operation.RELEASE,
                new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF));
        var restricted = read(second);
        assertNull(restricted.intake());
        assertThrows(AccessDeniedException.class, () -> desk.extract(feed, second));
        assertTrue(restricted.missingAtHandoff().get(2L).contains("人工"));
        assertFalse(restricted.missingAtHandoff().get(2L).contains("标签"));
        verify(feed, never()).currentPage(any());
    }

    @Test
    void noAttachmentStillAllowsMailButNeverAnotherTicketsFile() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(installation());
        desk.sync(feed, merchant, shop);
        provision(admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                select ?,?,?,'CASE',?,'ATTACHMENT',op from (values ('READ'),('EXPORT')) actions(op)
                """).params(merchant, staff, shop, first.objectId()).update());
        var empty = read(first);
        assertEquals(installation().mail().getFirst().excerpt(), empty.mail().getFirst().excerpt());
        assertNull(empty.attachment());
        assertFalse(empty.canDownload());
        assertThrows(AccessDeniedException.class, () -> desk.download(feed, first));
        when(feed.attachment(first)).thenReturn(new Attachment("B", "other", "other"));
        assertThrows(AccessDeniedException.class, () -> read(first));
        assertThrows(AccessDeniedException.class, () -> desk.download(feed, first));
        var attachment = new Attachment("A", "mine", "synthetic");
        when(feed.attachment(first)).thenReturn(attachment);
        assertTrue(read(first).canDownload());
        assertEquals(attachment, desk.download(feed, first));
    }

    @Test
    void aMissingPolicyStartLeavesTheRestOfTheDetailAvailable() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(installation());
        var incomplete = new Policy.Rule("JP", "v1", Policy.Event.ORDER, null, null, "依据");
        var complete = new Policy.Rule("JP", "v2", Policy.Event.APPLICATION, at, null, "申请依据");
        when(feed.policies("JP")).thenReturn(List.of(new Provision("下单", List.of(incomplete)),
                new Provision("申请", List.of(complete))));
        desk.sync(feed, merchant, shop);
        var state = read(first);
        assertEquals(installation().mail().getFirst().excerpt(), state.mail().getFirst().excerpt());
        assertNull(state.policies().getFirst().rule());
        assertEquals(complete, state.policies().getLast().rule());
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどの40mmは画像の数値です。自分の天板はこれから測ります。",
            "取り付けできました。返品を希望します。", "取り付けできました。返品したいです。"})
    void supersededAdviceCannotBeAdoptedEvenWithACurrentRevision(String newQuestion) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var a = installation();
        when(feed.ticket(first)).thenReturn(a);
        desk.sync(feed, merchant, shop);
        var before = read(first);
        assertTrue(before.advice().publicText().contains("範囲外"));
        var draft = write(first, useAnswer(before, Kind.DRAFT, before));
        var adopt = useAnswer(draft, Kind.ADOPT, before);
        write(first, adopt);
        var next = new Mail("2", "n", 1, newQuestion, "a", at.plusHours(1));
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a", next), a.initialLabel()));
        desk.sync(feed, merchant, shop);
        var state = read(first);
        assertAll(() -> assertNull(state.intake().measurement()), () -> assertNull(state.advice().publicText()),
                () -> assertTrue(state.advice().next().contains("人工")),
                () -> assertTrue(state.history().stream().allMatch(h -> h.stale() && h.draft() == null)),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, useAnswer(state, Kind.ADOPT, before))));
        assertEquals(state, write(first, adopt));
        assertEquals(state, read(first));
    }

    private static Stream<Arguments> changedEvidence() {
        return Stream.of(true, false).flatMap(revision -> Stream.of(
                Arguments.of(revision, false, "45mmは画像の数値で、天板はまだ測っていません。", "厚度及单位"),
                Arguments.of(revision, false, "45mmは画像の数値です。天板はまだ測っていません。", "厚度及单位"),
                Arguments.of(revision, false, "別の机にも取り付けられますか？", "厚度及单位"),
                Arguments.of(revision, false, "先ほどの数字は横幅のことです。", "厚度及单位"),
                Arguments.of(revision, false, "取り付けの質問ではありません。領収書を再発行してください。", "当前诉求"),
                Arguments.of(revision, false, "先ほどの数字は、横幅です。", "厚度及单位"),
                Arguments.of(revision, false, "先ほどの数字は、推測です。", "厚度及单位"),
                Arguments.of(revision, false, "先ほどの数値は厚さではなく、天板の横幅です。", "厚度及单位"),
                Arguments.of(revision, false, "先ほどの数字は、カタログから引用しました。", "厚度及单位"),
                Arguments.of(revision, false, "取り付けの質問は取り下げます。領収書を再発行してください。", "当前诉求"),
                Arguments.of(revision, false, "先ほどお伝えしたのは横幅です。厚みを測ったことはありません。", "厚度及单位"),
                Arguments.of(revision, false, "先ほどの数字は推測で、実測値ではありません。", "厚度及单位"),
                Arguments.of(revision, false, "取り付けはもう大丈夫です。欠品しているネジを送ってください。", "当前诉求"),
                Arguments.of(revision, false, "今は、領収書の再発行だけお願いします。", "当前诉求"),
                Arguments.of(revision, false, "先ほどの数字はカタログから引用しました。手元の板はまだ測っていません。", "厚度及单位"),
                Arguments.of(revision, false, "天板はまだ測っておりません。先ほどの数値は推測です。", "厚度及单位"),
                Arguments.of(revision, false, "設置は終わりました。今は領収書の再発行だけお願いします。", "当前诉求"),
                Arguments.of(revision, true, "先日取り付けたときの写真を添付します。", "当前诉求")));
    }

    private CaseDesk.Detail receive(Mail message) {
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a", message), installation().initialLabel()));
        desk.sync(feed, merchant, shop);
        return read(first);
    }

    @ParameterizedTest
    @MethodSource("changedEvidence")
    void withdrawalOrSupersedingRequestSurvivesHandoffAndReplay(boolean revision, boolean afterReturn,
                                                               String text, String missing) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var initial = receive(installation().mail().getFirst());
        assertTrue(initial.advice().publicText().contains("範囲外"));
        var save = useAnswer(initial, Kind.DRAFT, initial);
        write(first, save);
        var reminder = receive(new Mail("d2", "reminder", 1, "もう一度ご確認ください。", "a", at.plusMinutes(1)));
        assertEquals(initial.advice(), reminder.advice());
        assertFalse(reminder.history().getFirst().stale());
        if (afterReturn) {
            var changed = receive(new Mail("d3", "return", 1, "返品を希望します。", "a", at.plusMinutes(2)));
            assertNull(changed.advice().publicText());
            assertTrue(changed.history().getFirst().stale());
        }
        var event = new Mail("d4", revision ? "reminder" : "follow", revision ? 2 : 1, text, "a", at.plusMinutes(3));
        var current = receive(event);
        assertEquals(current, receive(event));
        assertEquals(current, write(first, save));
        assertAll(() -> assertNull(current.intake().measurement()), () -> assertTrue(current.intake().needsReview()),
                () -> assertNull(current.advice().publicText()), () -> assertNull(current.advice().basis()),
                () -> assertTrue(current.history().getFirst().stale()), () -> assertNull(current.history().getFirst().draft()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, useAnswer(current, Kind.ADOPT, initial))));
        assertEquals(current, read(first));
        var release = new Assignments.Change(UUID.randomUUID(), current.assignment(), Assignments.Reason.HANDOFF);
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        var released = read(first);
        var snapshot = released.missingAtHandoff().get(released.assignment());
        assertEquals(current.advice().next(), snapshot);
        assertTrue(snapshot.contains(missing), snapshot);
        if (afterReturn) assertFalse(snapshot.contains("厚度"));
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        assertEquals(released, read(first));
        var resumed = receive(new Mail("d5", "question", 1, "取り付けについて再度質問です。天板は32mmです。",
                "a", at.plusMinutes(4)));
        assertEquals("32 mm", resumed.intake().measurement());
        assertTrue(resumed.advice().publicText().contains("32 mm"));
        assertEquals(released.missingAtHandoff(), resumed.missingAtHandoff());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void supplementalLabelIsVerifiedByItsOwnProof(boolean wrongInitial) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var original = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        var wrong = label("B", "a", "L-JP", "LOT-1", "B/proof");
        when(feed.ticket(first)).thenReturn(wrongInitial ? withLabel(original, wrong) : original);
        desk.sync(feed, merchant, shop);
        var before = read(first);
        assertNull(before.label());
        var verifyLabel = new Command(UUID.randomUUID(), before.version(), before.assignment(), Kind.LABEL, null, null);
        when(feed.label(first)).thenReturn(wrong);
        assertThrows(CaseDesk.Conflict.class, () -> write(first, verifyLabel));
        var valid = label("A", "a", "L-JP", "LOT-1", "A/manual");
        when(feed.label(first)).thenReturn(valid);
        var after = write(first, verifyLabel);
        assertEquals("A/manual", after.history().getFirst().ref());
        assertEquals(valid, after.label());
        assertTrue(after.advice().publicText().contains("範囲外"));
        assertEquals(after, write(first, verifyLabel));
        assertEquals(1, desk.sync(feed, merchant, shop).counts().verifiedB());
        assertEquals(after, read(first));
        when(feed.label(first)).thenReturn(new Label(valid.order(), valid.line(), valid.edition(), valid.mapping(),
                valid.lot(), new Evidence("A", valid.proof().reference(), at.plusMinutes(1))));
        assertNull(read(first).label());
        assertEquals(0, desk.queue(feed, merchant, shop).counts().verifiedB());
        assertEquals(after.history(), read(first).history());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSupplementedLineCannotBeChangedByReplayingTheUnlinkedRevision(boolean newDelivery) {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var missing = ticket("A", "one", null, mail("1", "m", 1, null, 31));
        when(feed.ticket(first)).thenReturn(missing);
        desk.sync(feed, merchant, shop);
        assertNull(read(first).line());
        var linked = ticket("A", "one", "a", mail("1", "m", 1, "a", 31));
        when(feed.ticket(first)).thenReturn(linked);
        desk.sync(feed, merchant, shop);
        var active = read(first);
        assertEquals("a", active.line());
        assertEquals("31 mm", active.intake().measurement());
        assertEquals(2, active.version());
        var before = newDelivery ? write(first, useAnswer(active, Kind.DRAFT, active)) : active;
        for (var replay : List.of(missing, linked)) {
            when(feed.ticket(first)).thenReturn(replay);
            desk.sync(feed, merchant, shop);
            assertEquals(before, read(first));
        }
        String delivery = newDelivery ? "new-delivery" : "1";
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail(delivery, "m", 1, "b", 31)));
        desk.sync(feed, merchant, shop);
        var disputed = read(first);
        var old = useAnswer(disputed, Kind.ADOPT, active);
        assertAll(() -> assertTrue(disputed.conflict()), () -> assertNull(disputed.advice().publicText()),
                () -> assertTrue(disputed.history().stream().allMatch(CaseDesk.Activity::stale)),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, old)));
        assertEquals(before.version() + 1, disputed.version());
        assertEquals(before.mail(), disputed.mail());
        assertEquals(before.history().size(), disputed.history().size());
        desk.sync(feed, merchant, shop);
        assertThrows(CaseDesk.Conflict.class, () -> write(first, old));
        assertEquals(disputed, read(first));
    }

    @ParameterizedTest
    @ValueSource(strings = {"引き続き同じトレーの件です。", "同じ机にも取り付けられますか？",
            "先ほどの数字は横幅のことではなく、厚さです。"})
    void continuingTheSameQuestionKeepsTheOriginalAnswerAndOneAdoption(String question) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var original = receive(installation().mail().getFirst());
        write(first, useAnswer(original, Kind.DRAFT, original));
        var next = receive(new Mail("2", "follow", 1, question, "a", at.plusMinutes(1)));
        assertEquals("40 mm", next.intake().measurement());
        assertEquals(original.advice(), next.advice());
        var adopt = useAnswer(next, Kind.ADOPT, original);
        var saved = write(first, adopt);
        assertEquals(saved, write(first, adopt));
        assertEquals(List.of(Kind.DRAFT, Kind.ADOPT), read(first).history().stream().map(CaseDesk.Activity::kind).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other", "future", "missing", "valid"})
    void onlyObservedEvidenceForTheRequestedMappingCanReachTheDetail(String scenario) {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(installation());
        var page = new Observation(scenario.equals("other") ? "L-US" : "L-JP", "image-2", "45 mm", "35 mm",
                switch (scenario) {
                    case "future" -> at.plusYears(100);
                    case "missing" -> null;
                    default -> at;
                });
        when(feed.currentPage("L-JP")).thenReturn(page);
        desk.sync(feed, merchant, shop);
        var advice = read(first).advice();
        assertEquals(scenario.equals("valid") ? page : null, advice.page());
        assertTrue(advice.publicText().contains("範囲外"));
        assertTrue(advice.next().contains("购买时页面"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aKnownPolicyClockIsIndependentOfVersionCoverage(boolean covered) {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var ordered = at.minusMonths(2);
        when(feed.ticket(first)).thenReturn(withEvents(installation(), ordered, null));
        var rule = new Policy.Rule("JP", "v1", Policy.Event.ORDER, covered ? ordered : at.minusMonths(1), null, "手册");
        var application = new Policy.Rule("JP", "v2", Policy.Event.APPLICATION, ordered, null, "手册");
        when(feed.policies("JP")).thenReturn(List.of(new Provision("下单", List.of(rule)),
                new Provision("申请", List.of(application)), new Provision("不明", List.of(rule, application))));
        desk.sync(feed, merchant, shop);
        var policies = read(first).policies();
        assertEquals(Policy.Event.ORDER, policies.get(0).event());
        assertEquals(ordered, policies.get(0).at());
        assertEquals(covered ? rule : null, policies.get(0).rule());
        assertEquals(Policy.Event.APPLICATION, policies.get(1).event());
        assertNull(policies.get(1).at());
        assertNull(policies.get(1).rule());
        assertEquals(Policy.Event.UNKNOWN, policies.get(2).event());
        assertNull(policies.get(2).at());
        assertNull(policies.get(2).rule());
    }

    @Test
    void aPublishableAnswerDoesNotResolvePurchaseEvidenceAtHandoff() {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var before = receive(installation().mail().getFirst());
        assertTrue(before.advice().publicText().contains("範囲外"));
        assertTrue(before.advice().next().contains("购买时页面与责任"));
        var release = new Assignments.Change(UUID.randomUUID(), before.assignment(), Assignments.Reason.MISSING_PROOF);
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        var after = read(first);
        assertEquals(before.advice().next(), after.missingAtHandoff().get(after.assignment()));
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE, release);
        assertEquals(after, read(first));
    }

    private void approveRanges() {
        approve(FactReviews.Part.FULL);
    }

    private void approve(FactReviews.Part part) {
        var editor = new Identity(merchant, UUID.randomUUID());
        var reviewer = new Identity(merchant, staff);
        provision(admin -> {
            ProductFixture.provision(admin, editor, ledger);
            ProductFixture.provision(admin, reviewer, ledger);
        });
        ProductFixture.login(editor);
        var row = imports.submit(ledger, new FactImports.Upload(UUID.randomUUID(), 0, "guide.csv",
                FactParser.Format.CSV, """
                record,mapping,lot,attribute,value,unit,level,qualifiers
                guide,L-US,LOT-1,thickness,15-35,mm,product,含两端
                """, null)).candidates().getFirst();
        ProductFixture.login(reviewer);
        for (var mapping : List.of("L-JP", "L-US")) {
            reviews.decide(ledger, new FactReviews.Change(UUID.randomUUID(), 0, 1, row.id(), mapping, "LOT-1",
                    FactReviews.ActionType.APPROVE, part, List.of(FactReviews.Purpose.ANSWER),
                    at.minusYears(3), null, "已核实说明书与批次", null));
        }
    }

    @Test
    void jpTicketCannotUseAnAuthorizedUSListingWithTheSameVariantAndLot() {
        approveRanges();
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)),
                label("A", "a", "L-US", "LOT-1", "A/proof")));
        when(feed.ticket(second)).thenReturn(withLabel(ticket("B", "two", "b", mail("2", "n", 1, "b", 40)),
                label("B", "b", "L-JP", "LOT-1", "B/proof")));
        desk.sync(feed, merchant, shop);
        var verified = read(second);
        var reply = verified.advice();
        assertTrue(reply.publicText().contains("範囲外"));
        assertNull(read(first).advice().publicText());
        assertTrue(read(first).advice().citations().isEmpty());
        var draft = write(second, new Command(UUID.randomUUID(), verified.version(), verified.assignment(),
                Kind.DRAFT, reply.publicText(), reply.basis()));
        when(feed.ticket(second)).thenReturn(withLabel(ticket("B", "two", "b", mail("2", "n", 1, "b", 40)),
                label("B", "b", "L-JP", "LOT-2", "B/proof")));
        var drift = read(second);
        assertEquals(draft.version(), drift.version());
        assertTrue(drift.history().getLast().stale());
        assertNull(drift.history().getLast().draft());
        assertThrows(CaseDesk.Conflict.class, () -> write(second, new Command(UUID.randomUUID(), drift.version(),
                drift.assignment(), Kind.ADOPT, reply.publicText(), reply.basis())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"customer", "order", "market", "full", "delta"})
    void disputedIdentityCannotAuthorizeFreshProof(String field) {
        approveRanges();
        var original = installation();
        when(feed.ticket(first)).thenReturn(original);
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 30)));
        when(feed.policies("JP")).thenReturn(List.of(new Provision("order", List.of(
                new Policy.Rule("JP", "v1", Policy.Event.ORDER, at, null, "manual")))));
        when(feed.receipt(first)).thenReturn(new Evidence("A", "sent", at.plusMinutes(10)));
        when(feed.outcome(first)).thenReturn(new Evidence("A", "ended", at.plusMinutes(15)));
        when(feed.correction(first)).thenReturn(new Deadline(new Evidence("A", "new", at.plusHours(1)),
                at.plusYears(2), "延长"));
        desk.sync(feed, merchant, shop);
        var before = read(first);
        var other = read(second);
        String line = field.equals("full") || field.equals("delta") ? "b" : "a";
        var extra = mail("3", "q", 1, line, 40);
        var changed = new Ticket("local", "A", field.equals("customer") ? "other" : "one",
                field.equals("order") ? "another" : "order-A", line, field.equals("market") ? "US" : "JP",
                at, at, original.zone(), original.initial(), staff,
                field.equals("full") ? List.of(original.mail().getFirst(), extra) : List.of(extra),
                original.initialLabel());
        when(feed.ticket(first)).thenReturn(changed);
        var rejected = false;
        try {
            desk.sync(feed, merchant, shop);
        } catch (CaseDesk.SyncConflict expected) {
            rejected = true;
        }
        var disputed = read(first);
        var kinds = List.of(Kind.RECEIPT, Kind.END, Kind.DEADLINE);
        int writes = 0;
        for (var kind : kinds) {
            try {
                write(first, proofCommand(read(first), kind));
                writes++;
            } catch (CaseDesk.Conflict expected) {
                // All three proof sources still echo the right ticket number.
            }
        }
        System.out.printf("identity=%s conflict=%s messages=%d writes=%d ended=%s%n", field, disputed.conflict(),
                disputed.item().messages(), writes, read(first).item().ended());
        assertTrue(rejected);
        assertTrue(disputed.conflict());
        assertFalse(disputed.receiptAvailable() || disputed.correctionAvailable());
        assertNull(disputed.advice().publicText());
        assertTrue(disputed.policies().stream().noneMatch(p -> p.rule() != null));
        assertEquals(0, writes);
        assertEquals(before.version(), read(first).version());
        assertEquals(before.history(), read(first).history());
        assertEquals(before.item().due(), read(first).item().due());
        assertEquals(other, read(second));
        when(feed.ticket(first)).thenReturn(linkedTicket("A", null, null, null, original.mail().getFirst()));
        assertFalse(read(first).receiptAvailable());
        assertThrows(CaseDesk.Conflict.class, () -> write(first, end(read(first))));
        when(feed.ticket(first)).thenReturn(original);
        desk.sync(feed, merchant, shop);
        assertEquals(before, read(first));
        for (var kind : kinds) {
            var cmd = proofCommand(read(first), kind);
            assertEquals(write(first, cmd), write(first, cmd));
        }
        assertTrue(read(first).item().ended());
        assertEquals(at.plusYears(2).toInstant(), assignments.get(first).dueAt());
        assertEquals(3, read(first).history().size());
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a",
                new Mail("3", "q", 1, "もう一度ご確認ください。", "a", at.plusHours(2))), original.initialLabel()));
        desk.sync(feed, merchant, shop);
        assertFalse(read(first).item().ended());
        assertEquals(2, read(first).mail().size());
    }

    private Command proofCommand(CaseDesk.Detail state, Kind kind) {
        return new Command(UUID.randomUUID(), state.version(), state.assignment(), kind, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"full", "delta", "together", "same"})
    void newMessageMayBelongToAnotherLineOfTheSameOrder(String shape) {
        var a = "J1-1";
        boolean same = shape.equals("same");
        var c1 = mail("d1", "C1", 1, a, 40);
        var c2 = new Mail("d2", "C2", 1, "画像は45mmです。", a, at.plusMinutes(10));
        var c3 = new Mail("d3", "C3", 1, "もう一度ご確認ください。", a, at.plusMinutes(20));
        var c4 = mail("d4", "C4", 1, "J2-1", 30);
        var c5 = new Mail("d5", "C5", 1, "同じトレーについてです。", same ? a : "J1-2", at.plusMinutes(40));
        var proof = new Label("J1", a, "B", "L-JP", "LOT-1", new Evidence("T1", "first line", at));
        var original = withLabel(linkedTicket("T1", "one", "J1", a, c1, c2, c3), proof);
        var all = withLabel(linkedTicket("T1", "one", "J1", same ? a : null, c1, c2, c3, c5), proof);
        when(feed.ticket(first)).thenReturn(shape.equals("together") ? all : original);
        when(feed.ticket(second)).thenReturn(linkedTicket("T2", "two", "J2", "J2-1", c4));
        when(feed.outcome(first)).thenReturn(new Evidence("T1", "T1/closed", at.plusHours(1)));
        when(feed.outcome(second)).thenReturn(new Evidence("T2", "T2/closed", at.plusHours(1)));
        desk.sync(feed, merchant, shop);
        var closed = write(first, end(read(first)));
        var other = write(second, end(read(second)));
        when(feed.ticket(first)).thenReturn(shape.equals("delta")
                ? withLabel(linkedTicket("T1", "one", "J1", null, c5), proof) : all);
        var queue = desk.sync(feed, merchant, shop);
        var result = read(first);
        assertEquals(queue, desk.sync(feed, merchant, shop));
        assertEquals(result, read(first));
        assertEquals(other, read(second));
        long lines = Stream.of(result, other).flatMap(t -> t.mail().stream()
                .map(m -> List.of(t.item().order(), m.line()))).distinct().count();
        long ended = queue.items().stream().filter(CaseDesk.Item::ended).count();
        System.out.printf("M09 %s messages=%d lines=%d orders=%d ended=%d conflict=%s%n", shape,
                queue.counts().messages(), lines, queue.counts().orders(), ended, result.conflict());
        assertAll(() -> assertEquals(5, queue.counts().messages()), () -> assertEquals(same ? 2 : 3, lines),
                () -> assertEquals(2, queue.counts().orders()), () -> assertEquals(2, ended),
                () -> assertEquals(2, assignments.visible().size()), () -> assertFalse(result.conflict()),
                () -> assertEquals(closed.history(), result.history()), () -> assertEquals(4, result.mail().size()),
                () -> assertEquals(c5.line(), result.mail().getLast().line()));
        if (same) {
            assertEquals(a, result.line());
            assertEquals(proof, result.label());
            assertEquals("40 mm", result.intake().measurement());
        } else {
            assertNull(result.line());
            assertNull(result.label());
            assertNull(result.advice().publicText());
            assertNull(desk.extract(feed, first).measurement());
            assertEquals(0, queue.counts().verifiedB());
            when(feed.ticket(first)).thenReturn(all);
            assertEquals(queue, desk.sync(feed, merchant, shop));
            assertEquals(result, read(first));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void missingTicketLineDoesNotAuthorizeRebindingAnExistingMessage(int revision) {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        var initial = read(first);
        when(feed.ticket(first)).thenReturn(ticket("A", "one", null, mail("2", "m", revision, "b", 40)));
        desk.sync(feed, merchant, shop);
        var after = read(first);
        assertTrue(after.conflict());
        assertEquals(initial.mail(), after.mail());
        assertThrows(CaseDesk.Conflict.class, () -> write(first, end(after)));
        desk.sync(feed, merchant, shop);
        assertEquals(after, read(first));
    }

    @Test
    void additionalLineCannotUseAnEarlierAnswerOrRebindAfterAnOmission() {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(installation());
        desk.sync(feed, merchant, shop);
        var original = read(first);
        write(first, useAnswer(original, Kind.DRAFT, original));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", null, mail("2", "other", 1, "b", 30)));
        desk.sync(feed, merchant, shop);
        var mixed = read(first);
        assertAll(() -> assertFalse(mixed.conflict()), () -> assertEquals(2, mixed.item().messages()),
                () -> assertNull(mixed.label()), () -> assertTrue(mixed.advice().citations().isEmpty()),
                () -> assertNull(mixed.advice().publicText()), () -> assertTrue(mixed.history().getFirst().stale()),
                () -> assertNull(desk.extract(feed, first).measurement()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, useAnswer(mixed, Kind.ADOPT, original))));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", null, mail("3", "other", 2, null, 32)));
        desk.sync(feed, merchant, shop);
        var omitted = read(first);
        assertFalse(omitted.conflict());
        assertNull(omitted.line());
        when(feed.ticket(first)).thenReturn(ticket("A", "one", null, mail("4", "other", 3, "a", 32)));
        desk.sync(feed, merchant, shop);
        assertTrue(read(first).conflict());
        assertEquals(omitted.mail(), read(first).mail());
    }

    @ParameterizedTest
    @ValueSource(strings = {"partial", "separate", "all"})
    void repeatedPartialLinksConverge(String shape) {
        var m = mail("1", "m", 1, "a", 31);
        var n = mail("2", "n", 1, "a", 31);
        var emptyM = mail("1", "m", 1, null, 31);
        var emptyN = mail("2", "n", 1, null, 31);
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", null, emptyM, emptyN));
        desk.sync(feed, merchant, shop);
        if (!shape.equals("all")) {
            when(feed.ticket(first)).thenReturn(shape.equals("partial") ? ticket("A", "one", "a", m, emptyN)
                    : ticket("A", "one", "a", m));
            desk.sync(feed, merchant, shop);
            assertNull(read(first).line());
        }
        when(feed.ticket(first)).thenReturn(shape.equals("all") ? ticket("A", "one", "a", m, n)
                : ticket("A", "one", "a", n));
        desk.sync(feed, merchant, shop);
        var linked = read(first);
        assertEquals("a", linked.line());
        assertEquals(2, linked.mail().size());
        assertFalse(linked.conflict());
        for (var replay : List.of(ticket("A", "one", null, emptyM, emptyN), ticket("A", "one", "a", m, n))) {
            when(feed.ticket(first)).thenReturn(replay);
            desk.sync(feed, merchant, shop);
            assertEquals(linked, read(first));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"market", "zone", "message", "messageSpaces", "delivery", "deliverySpaces"})
    void invalidSourceFieldsAreIsolatedAndRecoverable(String fault) {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 30)));
        var valid = mail("2", "n", 1, "b", 35);
        var b = fault.equals("market") || fault.equals("zone") ? ticket("B", "two", "b", valid)
                : ticket("B", "two", "b", valid, mail("3", "o", 1, "b", 35));
        String blank = fault.endsWith("Spaces") ? "  " : "";
        var messages = b.mail().stream().map(m -> mail(fault.startsWith("delivery") ? blank : m.delivery(),
                fault.startsWith("message") ? blank : m.message(), 1, "b", 35)).toList();
        when(feed.ticket(second)).thenReturn(new Ticket(b.source(), b.ticket(), b.buyer(), b.order(), b.line(),
                fault.equals("market") ? null : b.market(), at, at, fault.equals("zone") ? null : b.zone(),
                b.initial(), staff, messages, null));
        for (int i = 0; i < 2; i++) {
            assertAll(() -> assertThrows(CaseDesk.SyncConflict.class, () -> desk.sync(feed, merchant, shop)),
                    () -> assertEquals(1, desk.queue(feed, merchant, shop).counts().messages(), "messages"),
                    () -> assertEquals(1, assignments.visible().size(), "assignments"));
        }
        when(feed.ticket(second)).thenReturn(b);
        var restored = desk.sync(feed, merchant, shop);
        assertEquals(1 + b.mail().size(), restored.counts().messages());
        assertEquals(2, assignments.visible().size());
        assertEquals(b.mail().size(), read(second).mail().size());
        assertEquals(restored, desk.sync(feed, merchant, shop));
    }

    @Test
    void discardConsumesOnlyTheCurrentDraft() {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var initial = receive(mail("1", "m", 1, "a", 40));
        var saved = write(first, useAnswer(initial, Kind.DRAFT, initial));
        var discard = proofCommand(saved, Kind.DISCARD);
        var dropped = write(first, discard);
        assertEquals(dropped, write(first, discard));
        var next = write(first, useAnswer(dropped, Kind.DRAFT, initial));
        var adopted = write(first, useAnswer(next, Kind.ADOPT, initial));
        assertEquals(4, adopted.history().size());
        assertAll(() -> assertThrows(CaseDesk.Conflict.class, () -> write(first, proofCommand(adopted, Kind.DISCARD))),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, proofCommand(read(first), Kind.DISCARD))),
                () -> assertEquals(adopted, write(first, discard)), () -> assertEquals(adopted, read(first)));
    }

    @Test
    void receiptAvailabilityTracksUnrecordedProofAcrossReopening() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var firstMail = receive(installation().mail().getFirst());
        assertFalse(firstMail.receiptAvailable());
        when(feed.receipt(first)).thenReturn(new Evidence("A", "first", at.plusMinutes(10)));
        when(feed.outcome(first)).thenReturn(new Evidence("A", "closed", at.plusMinutes(15)));
        assertTrue(read(first).receiptAvailable());
        var sent = write(first, proofCommand(firstMail, Kind.RECEIPT));
        assertTrue(write(first, end(sent)).item().ended());
        var again = receive(new Mail("2", "q", 1, "もう一度ご確認ください。", "a", at.plusMinutes(30)));
        assertFalse(again.item().ended());
        when(feed.receipt(first)).thenReturn(new Evidence("A", "second", at.plusHours(4)));
        assertTrue(read(first).receiptAvailable());
        var cmd = proofCommand(again, Kind.RECEIPT);
        var secondSend = write(first, cmd);
        assertEquals(List.of("first", "closed", "second"), secondSend.history().stream().map(CaseDesk.Activity::ref).toList());
        assertEquals(secondSend, write(first, cmd));
        assertEquals(secondSend, read(first));
        assertFalse(secondSend.item().ended());
        assertAll(() -> assertFalse(sent.receiptAvailable()), () -> assertFalse(again.receiptAvailable()),
                () -> assertFalse(secondSend.receiptAvailable()));
    }

    @Test
    void sameMarketAndAuthorizedListingAreNotEnoughForAnotherShop() {
        approveRanges();
        var otherShop = UUID.randomUUID();
        var wrong = new ObjectKey(merchant, otherShop, Workspace.CASE, UUID.randomUUID());
        var own = new ObjectKey(merchant, otherShop, Workspace.CASE, UUID.randomUUID());
        provision(admin -> {
            for (var key : List.of(wrong, own)) {
                admin.sql("""
                        insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                        select merchant_id,subject_id,?,workspace,?,field_name,operation from object_access
                        where store_id=? and object_id=? and subject_id=?
                        """).params(otherShop, key.objectId(), shop, first.objectId(), staff).update();
            }
            var listing = UUID.randomUUID();
            admin.sql("""
                    insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    values (?,?,?,'PRODUCT',?,'SUMMARY','READ')
                    """).params(merchant, staff, otherShop, listing).update();
            admin.sql("""
                    insert into product_listing values (?,?,'PRODUCT',?,'L-JP-2','CABLE-01','B','JP',?,?)
                    """).params(merchant, ledger.storeId(), ledger.objectId(), otherShop, listing).update();
            admin.sql("""
                    insert into product_proof(merchant_id,store_id,workspace,object_id,mapping,lot,label)
                    values (?,?,'PRODUCT',?,'L-JP-2','LOT-1','实物标签')
                    """).params(merchant, ledger.storeId(), ledger.objectId()).update();
        });
        when(feed.inbox(merchant)).thenReturn(List.of(first, wrong, own));
        when(feed.ticket(first)).thenReturn(installation());
        when(feed.ticket(wrong)).thenReturn(installation());
        when(feed.ticket(own)).thenReturn(withLabel(ticket("B", "two", "b", mail("2", "n", 1, "b", 40)),
                label("B", "b", "L-JP-2", "LOT-1", "B/proof")));
        desk.sync(feed, merchant, shop);
        desk.sync(feed, merchant, otherShop);
        var allowed = read(first);
        var mismatched = read(wrong);
        assertEquals(1, allowed.advice().citations().size());
        assertEquals(0, read(own).advice().citations().size());
        assertAll(() -> assertEquals(0, mismatched.advice().citations().size()),
                () -> assertNull(mismatched.advice().publicText()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(wrong, useAnswer(mismatched, Kind.ADOPT, allowed))));
        assertTrue(read(wrong).history().isEmpty());
        assertEquals(1, write(first, useAnswer(allowed, Kind.ADOPT, allowed)).history().size());
    }

    @Test
    void futureMailCannotReopenOrSupplyAMeasurement() {
        approveRanges();
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var firstMail = receive(installation().mail().getFirst());
        when(feed.outcome(first)).thenReturn(new Evidence("A", "end", at.plusMinutes(15)));
        var closed = write(first, end(firstMail));
        var correction = "40mmではありません。実測は30mmです。";
        var future = new Mail("2", "q", 1, correction, "a", at.plusYears(100));
        assertThrows(CaseDesk.SyncConflict.class, () -> receive(future));
        var kept = read(first);
        assertTrue(kept.item().ended(), "unexpected reopen at " + kept.intake().measurement());
        assertEquals(closed, kept);
        var reopened = receive(new Mail("2", "q", 1, correction, "a", at.plusMinutes(30)));
        assertFalse(reopened.item().ended());
        assertEquals("30 mm", reopened.intake().measurement());
        assertEquals(2, reopened.mail().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"future", "orphan"})
    void policyRequiresAnObservedAndAttributableEvent(String fault) {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var input = mail("1", "m", 1, "a", 40);
        var future = fault.equals("future");
        var initial = future ? withEvents(ticket("A", "one", "a", input), at.plusYears(5), at.plusYears(104))
                : linkedTicket("A", "one", null, null, input);
        when(feed.ticket(first)).thenReturn(initial);
        when(feed.policies("JP")).thenReturn(Stream.of(Policy.Event.ORDER, Policy.Event.APPLICATION).map(event ->
                new Provision(event.name(), List.of(new Policy.Rule("JP", "v1", event, at, at.plusYears(1), "old"),
                        new Policy.Rule("JP", "v2", event, at.plusYears(1), null, "future")))).toList());
        desk.sync(feed, merchant, shop);
        var matches = read(first).policies();
        assertAll(() -> assertNull(matches.getFirst().rule()),
                () -> assertEquals(!future, matches.getLast().rule() != null));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", input));
        var restored = desk.sync(feed, merchant, shop);
        assertEquals(restored, desk.sync(feed, merchant, shop));
        assertEquals(List.of("v1", "v1"), read(first).policies().stream().map(p -> p.rule().version()).toList());
    }

    @Test
    void maximumOnlyLeavesBoundaryAndRangePendingAtHandoff() {
        approve(FactReviews.Part.MAX);
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var within = receive(mail("1", "m", 1, "a", 30));
        assertEquals("35", within.advice().citations().getFirst().value());
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE,
                new Assignments.Change(UUID.randomUUID(), within.assignment(), Assignments.Reason.MISSING_PROOF));
        var pending = read(first);
        var snapshot = pending.missingAtHandoff().get(pending.assignment());
        assertAll(() -> assertTrue(within.advice().next().contains("上限")),
                () -> assertFalse(within.advice().resolved()),
                () -> assertTrue(snapshot.contains("完整范围") && snapshot.contains("边界"), snapshot));
        var outside = receive(mail("2", "m", 2, "a", 40));
        assertTrue(outside.advice().publicText().contains("範囲外"));
        assertTrue(outside.advice().resolved());
        assertTrue(receive(new Mail("3", "m", 3, "トレー取り付けの相談です。", "a", at))
                .advice().next().contains("厚度及单位"));
        assertEquals(pending.missingAtHandoff(), read(first).missingAtHandoff());
    }

    @Test
    void oversizeExcerptIsIsolatedAndCanBeCorrected() {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 30)));
        var excerpt = "あ".repeat(499) + "📦";
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", new Mail("2", "n", 1, excerpt + "字", "b", at)));
        var attempts = new java.util.ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            try {
                desk.sync(feed, merchant, shop);
                fail("the invalid ticket must be reported");
            } catch (CaseDesk.SyncConflict error) {
                attempts.add("rejected");
            } catch (org.springframework.dao.DataIntegrityViolationException error) {
                attempts.add("database error");
            }
            attempts.add(desk.queue(feed, merchant, shop).counts().messages() + "/" + assignments.visible().size());
        }
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", new Mail("2", "n", 1, excerpt, "b", at)));
        var restored = desk.sync(feed, merchant, shop);
        assertEquals(2, restored.counts().messages());
        assertEquals(2, assignments.visible().size());
        assertEquals(restored, desk.sync(feed, merchant, shop));
        System.out.println("501 attempts messages/tasks=" + attempts + " corrected=2/2");
        assertEquals(List.of("rejected", "1/1", "rejected", "1/1"), attempts);
        assertEquals(1, read(first).mail().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentBatchesAreIndependentOfInboxOrder(boolean reverse) throws Exception {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 30)));
        assertEquals(2, desk.sync(feed, merchant, shop).counts().messages());
        var firstKeys = ConcurrentHashMap.<ObjectKey>newKeySet();
        var gate = new CyclicBarrier(2);
        var batches = Stream.of("x", "y").map(batch -> {
            var source = mock(CaseFeed.class);
            when(source.inbox(merchant)).thenReturn(reverse && batch.equals("y")
                    ? List.of(second, first) : List.of(first, second));
            var visits = new java.util.concurrent.atomic.AtomicInteger();
            when(source.ticket(any())).thenAnswer(call -> {
                ObjectKey key = call.getArgument(0);
                int visit = visits.incrementAndGet();
                if (visit == 1) firstKeys.add(key);
                // If the first locks differ, wait for both before trying the second lock.
                if (visit == 1 || visit == 2 && firstKeys.size() == 2) gate.await(10, TimeUnit.SECONDS);
                var id = key.equals(first) ? "A" : "B";
                var line = key.equals(first) ? "a" : "b";
                return ticket(id, key.equals(first) ? "one" : "two", line, mail(batch + id, batch + id, 1, line, 30));
            });
            return source;
        }).toList();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = batches.stream().map(source -> pool.submit(() -> {
                ProductFixture.login(new Identity(merchant, staff));
                try {
                    desk.sync(source, merchant, shop);
                    return "ok";
                } catch (RuntimeException error) {
                    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                        if (cause instanceof java.sql.SQLException sql) return sql.getSQLState();
                    }
                    throw error;
                } finally {
                    SecurityContextHolder.clearContext();
                }
            })).toList();
            var statuses = List.of(results.getFirst().get(15, TimeUnit.SECONDS), results.getLast().get(15, TimeUnit.SECONDS));
            var before = desk.queue(feed, merchant, shop).counts().messages();
            batches.forEach(source -> desk.sync(source, merchant, shop));
            var after = desk.queue(feed, merchant, shop).counts().messages();
            System.out.printf("reverse=%s results=%s messages=%d replay=%d%n", reverse, statuses, before, after);
            assertEquals(List.of("ok", "ok"), statuses);
            assertEquals(6, before);
            assertEquals(6, after);
            assertEquals(3, read(first).mail().size());
            assertEquals(3, read(second).mail().size());
        }
    }

    private Command reschedule() {
        var ticket = read(first);
        return new Command(UUID.randomUUID(), ticket.version(), ticket.assignment(), Kind.DEADLINE, null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void observedPolicyTimeChangeNeedsConfirmationEvenAfterReplay(boolean bodyConflict) {
        var boundary = at.minusDays(2);
        var before = at.minusDays(11);
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.policies("JP")).thenReturn(List.of(Policy.Event.ORDER, Policy.Event.APPLICATION).stream()
                .map(event -> new Provision(event.name(), List.of(
                        new Policy.Rule("JP", "v1", event, at.minusMonths(1), boundary, "旧"),
                        new Policy.Rule("JP", "v2", event, boundary, null, "新")))).toList());
        var firstMail = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        var followUp = bodyConflict ? ticket("A", "one", "a", mail("1", "m", 1, "a", 35))
                : ticket("A", "one", "a", mail("2", "n", 1, "a", 40));
        when(feed.ticket(first)).thenReturn(withEvents(firstMail, before, at));
        desk.sync(feed, merchant, shop);
        assertEquals("v1", read(first).policies().getFirst().rule().version());
        when(feed.ticket(first)).thenReturn(withEvents(followUp, boundary.plusDays(1), at));
        desk.sync(feed, merchant, shop);
        var changed = read(first);
        assertEquals(bodyConflict ? 1 : 2, changed.item().messages());
        assertEquals(bodyConflict, changed.conflict());
        assertNull(changed.policies().getFirst().rule());
        assertTrue(changed.policies().getFirst().timeDisputed());
        assertFalse(changed.policies().getLast().timeDisputed());
        assertEquals("v2", changed.policies().getLast().rule().version());
        desk.sync(feed, merchant, shop);
        assertEquals(changed, read(first));
        when(feed.ticket(first)).thenReturn(withEvents(firstMail, before, null));
        desk.sync(feed, merchant, shop);
        assertNull(read(first).policies().getFirst().rule());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void labelDriftInvalidatesEveryCurrentReadAndHandoff(boolean variant) {
        var a = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        var verified = label("A", "a", "L-JP", "LOT-1", "old");
        var changed = variant ? new Label("order-A", "a", "A", "L-JP", "LOT-1", verified.proof())
                : label("A", "a", "L-JP", "LOT-2", "other");
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(withLabel(a, verified));
        assertEquals(1, desk.sync(feed, merchant, shop).counts().verifiedB());
        assertEquals("", desk.extract(feed, first).missing());
        when(feed.ticket(first)).thenReturn(withLabel(a, changed));
        var drift = read(first);
        assertNull(drift.label());
        var queue = desk.queue(feed, merchant, shop);
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE,
                new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.MISSING_PROOF));
        assertAll(() -> assertNull(drift.item().edition()), () -> assertEquals(0, queue.counts().verifiedB()),
                () -> assertEquals(1, queue.counts().pending()), () -> assertEquals(drift.item(), queue.items().getFirst()),
                () -> assertEquals(drift.intake(), desk.extract(feed, first)),
                () -> assertEquals(drift.intake().missing(), read(first).missingAtHandoff().get(2L)));
        assertEquals(0, desk.sync(feed, merchant, shop).counts().verifiedB());
        when(feed.ticket(first)).thenReturn(withLabel(a, verified));
        assertEquals(verified, read(first).label());
        assertEquals(1, desk.sync(feed, merchant, shop).counts().verifiedB());
        assertEquals(drift.intake().missing(), read(first).missingAtHandoff().get(2L));
    }

    @Test
    void aChangedManualLabelCannotBeReboundOrCountedAsCurrent() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.label(first)).thenReturn(label("A", "a", "L-JP", "LOT-1", "old"));
        desk.sync(feed, merchant, shop);
        var original = write(first, new Command(UUID.randomUUID(), 1, 1, Kind.LABEL, null, null));
        assertEquals(1, desk.queue(feed, merchant, shop).counts().verifiedB());
        when(feed.label(first)).thenReturn(label("A", "a", "L-JP", "LOT-2", "different"));
        assertEquals(0, desk.sync(feed, merchant, shop).counts().verifiedB());
        var changed = read(first);
        assertTrue(changed.labelChanged());
        assertEquals(original.history(), changed.history());
        assertNull(changed.item().edition());
        assertTrue(desk.extract(feed, first).missing().contains("标签"));
        assertThrows(CaseDesk.Conflict.class, () -> write(first,
                new Command(UUID.randomUUID(), changed.version(), 1, Kind.LABEL, null, null)));
        desk.sync(feed, merchant, shop);
        assertEquals(changed, read(first));
    }

    @Test
    void closedHandoffPreservesBothClosureAndMissingLabel() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        desk.sync(feed, merchant, shop);
        when(feed.outcome(first)).thenReturn(new Evidence("A", "end", at.plusHours(1)));
        var closed = write(first, end(read(first)));
        assertTrue(closed.item().ended());
        desk.assign(feed, first, ledger, null, Assignments.Operation.RELEASE,
                new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.ABSENCE));
        var text = read(first).missingAtHandoff().get(2L);
        assertTrue(text.contains("沟通已结束") && text.contains("标签"), text);
    }

    @Test
    void assignmentsShareTheEffectiveDeadlineWithoutLosingTheOriginal() {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        var current = new Deadline(new Evidence("A", "later", at.plusHours(2)), at.plusDays(3), "延至15日");
        when(feed.correction(first)).thenReturn(current);
        var request = reschedule();
        var latest = write(first, request);
        assertEquals(latest, write(first, request));
        assertEquals(at.plusDays(1).toInstant(), latest.originalDue());
        assertEquals(1, latest.history().size());
        var due = latest.item().due();
        assertEquals(current.due().toInstant(), due);
        var tasks = assignments.visible();
        assertAll(() -> assertEquals(due, assignments.get(first).dueAt()),
                () -> assertEquals(first, tasks.getLast().target()), () -> assertEquals(due, tasks.getLast().dueAt()),
                () -> assertEquals(at.plusDays(1).toInstant(), assignments.get(second).dueAt()));
        provision(admin -> admin.sql("""
                delete from object_access where store_id=? and workspace='CASE' and object_id=?
                    and field_name='ORIGINAL' and operation='READ'
                """).params(shop, first.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> assignments.get(first));
        assertEquals(List.of(second), assignments.visible().stream().map(Assignments.Task::target).toList());
        assertThrows(AccessDeniedException.class, () -> desk.extract(feed, first));
    }

    @Test
    void deadlineAndReasonStayWithTheLatestObservedProof() {
        when(feed.ticket(first)).thenReturn(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)));
        when(feed.ticket(second)).thenReturn(ticket("B", "two", "b", mail("2", "n", 1, "b", 32)));
        desk.sync(feed, merchant, shop);
        var current = new Deadline(new Evidence("A", "A/noon", at.plusHours(2)), at.plusDays(3), "中午改期");
        var old = new Deadline(new Evidence("A", "A/old", at.plusHours(1)), at.plusDays(2), "早间旧证");
        var fresh = new Deadline(new Evidence("A", "A/new", at.plusHours(3)), at.plusDays(2), "下午提前");
        when(feed.correction(first)).thenReturn(current);
        assertTrue(read(first).correctionAvailable());
        var request = reschedule();
        var latest = write(first, request);
        assertFalse(latest.correctionAvailable());
        assertEquals("中午改期", latest.correctionReason());
        when(feed.correction(first)).thenReturn(old);
        assertAll(() -> assertEquals(latest, read(first)), () -> assertEquals(latest, write(first, request)),
                () -> assertThrows(CaseDesk.Conflict.class, () -> write(first, reschedule())),
                () -> assertEquals(current.due().toInstant(), read(first).item().due()));
        assertTrue(desk.queue(feed, merchant, shop).items().contains(latest.item()));
        when(feed.correction(first)).thenReturn(new Deadline(
                new Evidence("A", "A/same-time", at.plusHours(2)), at.plusDays(1), "同一时点"));
        assertFalse(read(first).correctionAvailable());
        assertThrows(CaseDesk.Conflict.class, () -> write(first, reschedule()));
        when(feed.correction(first)).thenReturn(fresh);
        assertTrue(read(first).correctionAvailable());
        var earlier = write(first, reschedule());
        assertEquals("下午提前", earlier.correctionReason());
        assertEquals(fresh.due().toInstant(), earlier.item().due());
        assertEquals(2, earlier.history().size());
        assertEquals(earlier, write(first, request));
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

    @Test
    void nonCaseWorkspaceGrantCannotBypassCaseAuthorization() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var a = ticket("A", "one", "a", mail("1", "m", 1, "a", 40));
        when(feed.ticket(first)).thenReturn(a);
        desk.sync(feed, merchant, shop);
        var productAlias = new ObjectKey(merchant, shop, Workspace.PRODUCT, first.objectId());
        var foreignLedger = new ObjectKey(UUID.randomUUID(), shop, Workspace.PRODUCT, ledger.objectId());
        when(feed.ticket(productAlias)).thenReturn(a);
        when(feed.attachment(any())).thenReturn(new Attachment("A", "photo.txt", "raw"));
        provision(admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                select ?,?,?,'PRODUCT',?,field,op from (values ('SUMMARY'),('ORIGINAL'),('ATTACHMENT')) f(field)
                cross join (values ('READ'),('EDIT'),('EXPORT'),('MODEL_INPUT')) actions(op)
                """).params(merchant, staff, shop, first.objectId()).update());
        var endCmd = new Command(UUID.randomUUID(), 1, 1, Kind.END, null, null);
        var release = new Assignments.Change(UUID.randomUUID(), 1, Assignments.Reason.HANDOFF);
        assertAll(
                () -> assertThrows(AccessDeniedException.class, () -> desk.detail(feed, productAlias, ledger, null)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.assign(feed, productAlias, ledger, null,
                        Assignments.Operation.RELEASE, release)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.export(productAlias)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.download(feed, productAlias)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.extract(feed, productAlias)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.change(feed, productAlias, ledger, null, endCmd)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.change(feed, first, first, null, endCmd)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.change(feed, first, foreignLedger, null, endCmd)),
                () -> assertThrows(AccessDeniedException.class, () -> desk.export(first)));
        provision(admin -> admin.sql("""
                insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                values (?,?,?,'CASE',?,'ORIGINAL','EXPORT')
                """).params(merchant, staff, shop, first.objectId()).update());
        assertTrue(desk.export(first).contains("A"));
    }

    @Test
    void messageRevisionConflictBlocksExtractAndDoesNotMisreportLabelChanged() {
        when(feed.inbox(merchant)).thenReturn(List.of(first));
        var verified = label("A", "a", "L-JP", "LOT-1", "proof");
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a", mail("1", "m", 1, "a", 40)), verified));
        desk.sync(feed, merchant, shop);
        var clean = read(first);
        assertAll(() -> assertFalse(clean.conflict()), () -> assertEquals(verified, clean.label()),
                () -> assertFalse(clean.labelChanged()),
                () -> assertEquals("40 mm", desk.extract(feed, first).measurement()));
        when(feed.ticket(first)).thenReturn(withLabel(ticket("A", "one", "a", mail("1", "m", 1, "a", 35)), verified));
        desk.sync(feed, merchant, shop);
        var disputed = read(first);
        assertAll(() -> assertTrue(disputed.conflict()), () -> assertNull(disputed.label()),
                () -> assertFalse(disputed.labelChanged()), () -> assertNull(disputed.intake()),
                () -> assertThrows(CaseDesk.Conflict.class, () -> desk.extract(feed, first)));
    }
}
