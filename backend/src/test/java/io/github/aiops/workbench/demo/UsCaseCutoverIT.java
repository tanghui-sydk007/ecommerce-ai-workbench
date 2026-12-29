package io.github.aiops.workbench.demo;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import io.github.aiops.workbench.InfrastructureIT;
import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionRules.CorrectionStatus;
import io.github.aiops.workbench.cases.CorrectionRules.DisplayState;
import io.github.aiops.workbench.cases.CorrectionRules.SubmissionState;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Identity;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.aiops.workbench.ProductFixture.login;
import static io.github.aiops.workbench.demo.UsCasesController.*;
import static io.github.aiops.workbench.demo.UsDisplay.*;
import static io.github.aiops.workbench.demo.UsInbox.SHOP;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class UsCaseCutoverIT {
    private static final Instant SWITCH = Instant.parse("2026-12-24T12:00:00Z");
    private static final Supply ORIGINAL = new Supply("LOT-2", "32 mm", SWITCH.minusSeconds(600), 2, null);
    private static final Supply NEXT = new Supply("LOT-1", "35 mm", SWITCH, 3, null);
    private static final Supply RETURN = new Supply("LOT-2", "32 mm", SWITCH.plusSeconds(600), 4, null);

    private final Identity user = new Identity(UUID.randomUUID(), DemoAccounts.CS);
    private final DemoAccounts.Merchant merchant = new DemoAccounts.Merchant(user.merchantId(), "demo", "product", "case");
    private final AtomicReference<Instant> now = new AtomicReference<>(SWITCH.minusSeconds(60));
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean Clock clock;
    @MockitoBean UsDisplay pages;
    private UsCasesController controller;
    private UUID ticket;
    private TransactionTemplate tx;

    private Supply supply(Instant at) {
        return at.isBefore(SWITCH) ? ORIGINAL : at.isBefore(RETURN.since()) ? NEXT : RETURN;
    }

    @BeforeEach
    void prepare(@Autowired Flyway flyway, @Autowired CaseDesk cases, @Autowired CorrectionDesk corrections,
                 @Autowired Assignments assignments, @Autowired AccessControl access) {
        var feed = new UsInbox();
        ticket = feed.inbox(user.merchantId()).stream().filter(k -> feed.ticket(k).order().equals("U1"))
                .findFirst().orElseThrow().objectId();
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            for (var actor : List.of(DemoAccounts.CS, DemoAccounts.OP)) {
                admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                        .params(user.merchantId().toString(), actor.toString()).query((rs, n) -> true).single();
                admin.sql("""
                        insert into object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                        select ?,?,?,'CASE',?,field,op from (values ('SUMMARY'),('ORIGINAL')) f(field)
                        cross join (values ('READ'),('EDIT')) actions(op)
                        """).params(user.merchantId(), actor, SHOP, ticket).update();
            }
        });
        when(clock.instant()).thenAnswer(call -> now.get());
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        var accounts = mock(DemoAccounts.class);
        when(accounts.merchant(user)).thenReturn(merchant);
        var material = merchant.materials();
        when(pages.visible(material)).thenReturn(true);
        when(pages.display()).thenReturn(mock(DisplayDesk.class));
        when(pages.supply(material)).thenAnswer(call -> supply(now.get()));
        when(pages.supply(eq(material), any(Instant.class))).thenAnswer(call -> supply(call.getArgument(1)));
        // Each confirmed period has its own matching display evidence.
        for (var period : List.of(ORIGINAL, RETURN)) {
            var match = new CorrectionStatus(DisplayState.MATCH, DisplayState.UNVERIFIED, SubmissionState.UNKNOWN,
                    period.expected(), period.since().plusSeconds(1), true, false, false, List.of());
            when(pages.current(eq(user.merchantId()), eq(SHOP), argThat(spec -> spec != null && spec.goalKey().equals(period.key()))))
                    .thenReturn(Optional.of(match));
            when(pages.observation(material, period.key(), period.lot(), period.expected(), period.since()))
                    .thenReturn(new Observation(match, period.version(), "guide", DemoAccounts.OP, true,
                            UUID.randomUUID(), UUID.randomUUID()));
        }
        login(user);
        tx = new TransactionTemplate(transactions);
        controller = new UsCasesController(accounts, cases, corrections, pages, assignments, access, clock);
        cases.sync(feed, user.merchantId(), SHOP);
        submit(command(Operation.END));
        submit(command(Operation.LINK));
        assertTrue(row().canClose());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private Row row() {
        return tx.execute(status -> controller.read(user).rows().getFirst());
    }

    private Change command(Operation action) {
        var row = row();
        return new Change(UUID.randomUUID(), action, row.version(), row.assignment(), row.history().size(),
                row.picture() == null ? 0 : row.picture().version(), action == Operation.LINK || action == Operation.REVIEW ? row.supplyKey() : null);
    }

    private void submit(Change change) {
        tx.executeWithoutResult(status -> assertTrue(controller.change(user, ticket, change).saved()));
    }

    private void assertLedger(Change close, int expectedBasis) {
        tx.executeWithoutResult(status -> {
            var current = row(); // Bind the same tenant and actor for the RLS-protected reads below.
            assertEquals(expectedBasis > 0, current.closed());
            assertEquals(expectedBasis == 0 ? 0 : 1, current.history().size());
            assertEquals(expectedBasis, db.sql("select count(*) from case_closure_basis where object_id=? and store_id=?")
                    .params(ticket, SHOP).query(Integer.class).single());
            assertEquals(expectedBasis == 0 ? List.of() : List.of("CASE_INBOX", "CLOSE_CASE"),
                    db.sql("select operation from case_correction_request where request_id=? order by operation")
                            .param(close.requestId()).query(String.class).list());
        });
    }

    private void closeAfterWait(Change close, Instant releaseAt) throws Exception {
        var waiter = new CompletableFuture<Integer>();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var result = tx.execute(status -> {
                db.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                        .param("case-closure/" + user.merchantId() + "/" + SHOP + "/" + ticket)
                        .query((rs, n) -> true).single();
                var pending = pool.submit(() -> {
                    login(user);
                    try {
                        tx.executeWithoutResult(worker -> {
                            waiter.complete(db.sql("select pg_backend_pid()").query(Integer.class).single());
                            submit(close);
                        });
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
                await().pollInSameThread().atMost(15, SECONDS).until(() -> waiter.isDone() && db.sql("""
                        select exists(select from pg_locks where pid=? and locktype='advisory'
                          and not granted and pg_backend_pid() = any(pg_blocking_pids(pid)))
                        """).param(waiter.join()).query(Boolean.class).single());
                now.set(releaseAt);
                return pending;
            });
            result.get(15, SECONDS);
        }
    }

    @Test
    void closesOneMicrosecondBeforeSwitchAndReplaysAfterIt() throws Exception {
        var close = command(Operation.CLOSE);
        var last = SWITCH.minus(1, ChronoUnit.MICROS);
        closeAfterWait(close, last);
        var history = row().history();
        assertEquals(1, history.size());
        assertEquals(last, history.getFirst().closedAt());
        now.set(SWITCH);
        submit(close);
        assertEquals(history, row().history());
        assertLedger(close, 2);
        when(pages.visible(merchant.materials())).thenReturn(false);
        assertThrows(AccessDeniedException.class, () -> submit(close));
    }

    @Test
    void switchDuringWaitRejectsWithoutWritingAndAllowsFreshReview() {
        var close = command(Operation.CLOSE);
        var failure = assertThrows(ExecutionException.class, () -> closeAfterWait(close, SWITCH));
        assertInstanceOf(CaseDesk.Conflict.class, failure.getCause());
        assertTrue(row().targetChanged());
        assertLedger(close, 0);
        assertThrows(CaseDesk.Conflict.class, () -> submit(close));
        now.set(RETURN.since().plusSeconds(10));
        submit(command(Operation.REVIEW));
        var fresh = command(Operation.CLOSE);
        submit(fresh);
        submit(fresh);
        assertLedger(fresh, 3); // Communication, excluded old image, and newly verified image.
        var history = row().history();
        assertEquals(1, history.size());
        assertEquals(now.get(), history.getFirst().closedAt());
        assertTrue(history.getFirst().reason().contains("供货 v4"));
    }
}
