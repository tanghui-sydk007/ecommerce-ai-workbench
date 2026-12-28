package io.github.aiops.workbench.demo;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseRules;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionDesk.*;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.json.JsonMapper;

import static io.github.aiops.workbench.cases.CorrectionRules.*;
import static io.github.aiops.workbench.demo.UsCasesController.*;
import static io.github.aiops.workbench.demo.UsDisplay.*;
import static io.github.aiops.workbench.demo.UsInbox.SHOP;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real demo originals and controller, with in-memory stand-ins for storage and product reads. */
class UsCasePeriodTest {
    private static final Instant START = Instant.parse("2026-12-20T01:06:00Z");
    private static final Supply BEFORE = new Supply("LOT-2", "32 mm", START, 2, null);
    private static final Supply OTHER = new Supply("LOT-1", "35 mm", START.plusSeconds(60), 3, null);
    private static final Supply RETURN = new Supply("LOT-2", "32 mm", START.plusSeconds(120), 2, null);
    private final Identity user = new Identity(UUID.randomUUID(), DemoAccounts.CS);
    private final DemoAccounts.Merchant merchant = new DemoAccounts.Merchant(user.merchantId(), "demo", "product", "case");
    private final CorrectionDesk desk = mock(CorrectionDesk.class);
    private final UsDisplay pages = mock(UsDisplay.class);
    private UsCasesController controller;
    private UUID ticket;
    private final RequirementState communication = evaluateRequirement(UUID.randomUUID(), "沟通", ProofKind.COMMUNICATION,
            true, null, RequirementStatus.OPEN, null, true, null);

    private void open(String order) {
        var feed = new UsInbox();
        var key = feed.inbox(user.merchantId()).stream().filter(k -> feed.ticket(k).order().equals(order))
                .findFirst().orElseThrow();
        ticket = key.objectId();
        var source = feed.ticket(key);
        var accounts = mock(DemoAccounts.class);
        var cases = mock(CaseDesk.class);
        var access = mock(AccessControl.class);
        var item = new CaseDesk.Item(ticket, source.ticket(), order, "B", START.plusSeconds(600000), 1,
                user.subjectId(), true, false, true);
        var detail = mock(CaseDesk.Detail.class);
        when(detail.item()).thenReturn(item);
        when(detail.assignment()).thenReturn(1L);
        when(detail.mail()).thenReturn(source.mail());
        when(detail.line()).thenReturn(source.line());
        when(detail.label()).thenReturn(source.initialLabel());
        when(accounts.merchant(user)).thenReturn(merchant);
        when(cases.canEdit(key)).thenReturn(true);
        when(cases.detail(any(), eq(key), any(), any())).thenReturn(detail);
        when(cases.queue(any(), any(), any())).thenReturn(new CaseDesk.Queue(
                new CaseRules.Counts(1, 1, 0, 1, 0, 1, 0), List.of(item), false));
        when(access.visible(any(), any(), any())).thenReturn(List.of(key));
        when(pages.visible(merchant.materials())).thenReturn(true);
        doAnswer(call -> { call.getArgument(3, Runnable.class).run(); return null; })
                .when(desk).handle(eq(key), any(), any(), any());
        controller = new UsCasesController(accounts, cases, desk, pages, mock(Assignments.class), access,
                Clock.fixed(Instant.parse("2026-12-25T12:00:00Z"), ZoneOffset.UTC));
    }

    private CorrectionView target(Supply supply, boolean verified) {
        var at = supply.since().plusSeconds(10);
        var reading = verified ? new Observation(new CorrectionStatus(DisplayState.MATCH, DisplayState.UNVERIFIED,
                SubmissionState.UNKNOWN, supply.expected(), at, true, false, false, List.of()), 4, "guide",
                DemoAccounts.OP, true, UUID.randomUUID(), UUID.randomUUID()) : Observation.missing(true);
        when(pages.observation(merchant.materials(), supply.key(), supply.lot(), supply.expected(), supply.since()))
                .thenReturn(reading);
        return new CorrectionView(new UUID(0, supply.since().getEpochSecond()), MAPPING, POSITION.slot(),
                supply.key(), supply.expected(),
                supply.lot(), null, supply.since(), DemoAccounts.OP, DemoAccounts.OP, at, 1, false, false, null, 0,
                1, reading.status(), List.of(), List.of(), false);
    }

    private RequirementState image(CorrectionView target, String reason) {
        return evaluateRequirement(UUID.randomUUID(), "图二", ProofKind.DISPLAY_CURRENT, true, target.id(),
                reason == null ? RequirementStatus.OPEN : RequirementStatus.EXCLUDED, reason, true, target.status());
    }

    private Row read(Supply supply, List<CorrectionView> targets, RequirementState... steps) {
        var requirements = List.of(steps);
        var state = new CaseClosureView(ticket, "ticket", "B", true, false, null, 0,
                evaluateClosureEligibility(requirements), requirements, List.of(), Map.of());
        when(desk.board(SHOP, null)).thenReturn(new Board(targets, List.of(state), List.of(), null));
        when(pages.supply(merchant.materials())).thenReturn(supply);
        return controller.read(user).rows().getFirst();
    }

    private Change confirm(Row row, Operation action) {
        var json = JsonMapper.builder().build();
        var key = json.valueToTree(row).get("supplyKey").asString();
        return new Change(UUID.randomUUID(), action, row.version(), 1, 0,
                row.picture() == null ? 0 : row.picture().version(), key);
    }

    private Change imageClosureAt(Instant decisionTime) {
        open("U1");
        var target = target(BEFORE, true);
        var row = read(BEFORE, List.of(target), communication, image(target, null));
        assertTrue(row.canClose());
        when(pages.display()).thenReturn(mock(DisplayDesk.class));
        when(pages.supply(eq(merchant.materials()), any(Instant.class))).thenAnswer(call -> {
            Instant at = call.getArgument(1);
            return at.isBefore(OTHER.since()) ? BEFORE : OTHER;
        });
        when(desk.resolveCase(eq(SHOP), eq(ticket), any(), any())).thenAnswer(call -> {
            Function<Instant, String> reason = call.getArgument(3);
            reason.apply(decisionTime);
            return null;
        });
        return new Change(UUID.randomUUID(), Operation.CLOSE, row.version(), row.assignment(), 0,
                row.picture().version(), null);
    }

    @Test
    void imageCanCloseUntilTheLastMicrosecondOfItsSupplyPeriod() {
        var close = imageClosureAt(OTHER.since().minusNanos(1_000));
        assertTrue(controller.change(user, ticket, close).saved());
    }

    @Test
    void imageCannotCloseIfSupplySwitchesWhileWaitingForTheClosureLock() {
        var close = imageClosureAt(OTHER.since());
        assertThrows(CaseDesk.Conflict.class, () -> controller.change(user, ticket, close));
    }

    @Test
    void aNewImageClosureRequiresProductAccessBeforeReportingAnAlreadyClosedCase() {
        var close = imageClosureAt(START.plusSeconds(30));
        assertTrue(controller.change(user, ticket, close).saved());
        doThrow(new CorrectionDesk.Conflict("Case is already closed"))
                .when(desk).resolveCase(eq(SHOP), eq(ticket), any(), any());
        var duplicate = new Change(UUID.randomUUID(), Operation.CLOSE, close.version(), close.assignment(),
                close.cycle(), close.pageVersion(), null);
        assertThrows(CorrectionDesk.Conflict.class, () -> controller.change(user, ticket, duplicate));

        when(pages.visible(merchant.materials())).thenReturn(false);
        assertThrows(AccessDeniedException.class, () -> controller.change(user, ticket, duplicate));
    }

    @Test
    void aSplitRequiresExplicitReplacementForThisCaseAndFreshProof() {
        open("U1");
        var old = target(BEFORE, true);
        var previous = image(old, null);
        var targets = List.of(old);
        var current = read(BEFORE, targets, communication, previous);
        assertTrue(current.canClose());
        assertFalse(current.canReview());
        var mixed = new Supply(null, null, OTHER.since(), 3, "混供");
        for (var blocked : List.of(OTHER, mixed)) {
            var row = read(blocked, targets, communication, previous);
            assertTrue(row.targetChanged());
            assertFalse(row.canReview());
            assertFalse(row.canClose());
            assertThrows(CaseDesk.Conflict.class, () -> controller.change(user, ticket, confirm(current, Operation.REVIEW)));
        }

        var changed = read(RETURN, targets, communication, previous);
        assertTrue(changed.canReview());
        assertFalse(changed.canClose());
        var restored = target(RETURN, false);
        when(desk.dispatch(eq(SHOP), any())).thenReturn(restored);
        var review = confirm(changed, Operation.REVIEW);
        controller.change(user, ticket, review);
        verify(desk).dispatch(eq(SHOP), argThat(r -> r.goalKey().equals(RETURN.key()) && r.changedAt().equals(RETURN.since())));
        var reason = ArgumentCaptor.forClass(ExcludeRequest.class);
        verify(desk).excludeRequirement(eq(SHOP), eq(ticket), eq(previous.requirementId()), reason.capture());
        verify(desk).addRequirement(eq(SHOP), eq(ticket), argThat(r -> restored.id().equals(r.correctionId())));
        var audit = reason.getValue().reason();
        assertTrue(audit.contains("供货 v2"));
        assertTrue(audit.contains(START.toString()) && audit.contains(RETURN.since().toString()));
        var archived = image(old, audit);
        var pending = read(RETURN, List.of(old, restored), communication, archived, image(restored, null));
        assertEquals(List.of(audit), pending.reviews());
        assertEquals(changed.version() + 1, pending.version());
        assertFalse(pending.canClose());
        assertThrows(CaseDesk.Conflict.class, () -> pending.requireCurrent(review));
        var verified = target(RETURN, true);
        var ready = read(RETURN, List.of(old, verified), communication, archived, image(verified, null));
        assertTrue(ready.canClose());
        assertFalse(ready.canReview());

        // A later return to the same lot under a new event still needs its own confirmation.
        var again = new Supply("LOT-2", "32 mm", START.plusSeconds(300), 5, null);
        var next = read(again, List.of(old, verified), communication, archived, image(verified, null));
        assertTrue(next.canReview());
        assertFalse(next.canClose());
        assertThrows(CaseDesk.Conflict.class, () -> next.requireCurrent(confirm(ready, Operation.REVIEW)));
    }

    @Test
    void unlabelledCaseCannotSilentlyAdoptAnotherLot() {
        open("U2");
        var request = confirm(read(BEFORE, List.of()), Operation.LINK);
        assertTrue(read(OTHER, List.of()).canLink());
        assertThrows(CaseDesk.Conflict.class, () -> controller.change(user, ticket, request));
        verify(desk, never()).dispatch(any(), any());
        var old = target(BEFORE, true);
        var restored = target(RETURN, true);
        var active = image(restored, null);
        var followUp = read(RETURN, List.of(old, restored), communication, image(old, "原时段已复核"), active);
        assertFalse(followUp.canClose());
        controller.change(user, ticket, new Change(UUID.randomUUID(), Operation.SPLIT, followUp.version(), 1, 0, 4, null));
        verify(desk).excludeRequirement(eq(SHOP), eq(ticket), eq(active.requirementId()), any());
        var shipping = read(RETURN, List.of(old, restored), communication, image(old, "原时段已复核"),
                image(restored, "转查错发"), evaluateRequirement(UUID.randomUUID(), "错发", ProofKind.MISSHIP,
                        true, null, RequirementStatus.OPEN, null, true, null));
        assertTrue(shipping.canVerify());
        assertEquals("转查错发", shipping.excluded());
        assertEquals(List.of("原时段已复核"), shipping.reviews());
        var hidden = read(null, List.of(old, restored), communication, image(old, "原时段已复核"),
                image(restored, "转查错发"), evaluateRequirement(UUID.randomUUID(), "错发", ProofKind.MISSHIP,
                        true, null, RequirementStatus.OPEN, null, true, null));
        assertTrue(hidden.reviews().isEmpty());
    }
}
