package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseDesk.Command;
import io.github.aiops.workbench.cases.CaseDesk.Kind;
import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.cases.CaseFeed.*;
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

    @BeforeEach
    void setup() {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), staff.toString()).query((rs, row) -> rs.getString(1)).single();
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
        return new Ticket("local", id, buyer, "order-" + id, line, "JP", at, at, ZoneId.of("Asia/Tokyo"),
                new Deadline(new Evidence(id, "期限", at), at.plusDays(1), "原期限"), staff, List.of(mail), null);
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
