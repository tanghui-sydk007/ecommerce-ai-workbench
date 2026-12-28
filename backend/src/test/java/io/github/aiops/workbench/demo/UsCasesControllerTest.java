package io.github.aiops.workbench.demo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.cases.CaseDesk;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import static io.github.aiops.workbench.demo.UsCasesController.*;
import static org.junit.jupiter.api.Assertions.*;

class UsCasesControllerTest {
    private static final UUID ACTOR = UUID.randomUUID();

    private static Row row(boolean mine, boolean outcomeAvailable) {
        return row(mine, outcomeAvailable, true);
    }

    private static Row row(boolean mine, boolean outcomeAvailable, boolean editable) {
        var handling = new Handling(3, editable, mine);
        var item = new CaseDesk.Item(UUID.randomUUID(), "ticket", "order", "B", Instant.EPOCH, 1,
                mine ? ACTOR : null, mine, !mine, false);
        var supply = new UsDisplay.Supply("LOT-1", "35 mm", Instant.EPOCH.plusSeconds(60), 3, null);
        return new Row(item, "line", "message", null, null, 7, handling.assignment(), null, null, null, false, false,
                editable, false, handling.canEnd(outcomeAvailable), false, List.of(), false, 0, null, List.of(),
                supply, null, true, false, false, List.of());
    }

    private static Change end(long version, long assignment, int cycle) {
        return new Change(UUID.randomUUID(), Operation.END, version, assignment, cycle, 0, null);
    }

    @Test
    void anUnconfirmedLinkCannotAdoptTheLatestSupply() {
        var current = row(true, true);
        var request = UUID.randomUUID();
        var old = new UsDisplay.Supply("LOT-2", "32 mm", Instant.EPOCH, 2, null);
        var original = new Change(request, Operation.LINK, 7, 3, 0, 0, null);
        var stale = new Change(request, Operation.LINK, 7, 3, 0, 0, old.key());
        var fresh = new Change(request, Operation.LINK, 7, 3, 0, 0, current.supplyKey());
        assertTrue(current.canLink());
        assertThrows(CaseDesk.Conflict.class, () -> current.requireCurrent(original));
        assertThrows(CaseDesk.Conflict.class, () -> current.requireCurrent(stale));
        assertDoesNotThrow(() -> current.requireCurrent(fresh));
        assertEquals("LINK", original.replayAction());
        assertNotEquals(fresh.replayAction(), stale.replayAction());
        assertEquals(fresh.replayAction(), new Change(request, Operation.LINK, 7, 3, 0, 0, current.supplyKey()).replayAction());
    }

    @Test
    void currentHandlerCanRegisterOnlyAgainstTheDisplayedDecision() {
        var current = row(true, true);
        assertDoesNotThrow(() -> current.requireCurrent(end(7, 3, 0)));
        assertThrows(CaseDesk.Conflict.class, () -> current.requireCurrent(end(6, 3, 0)));
        assertThrows(CaseDesk.Conflict.class, () -> current.requireCurrent(end(7, 2, 0)));
        assertThrows(CaseDesk.Conflict.class, () -> current.requireCurrent(end(7, 3, 1)));
    }

    @Test
    void claimableTicketCannotBeHandledEvenAtTheSameAssignmentRevision() {
        var vacant = row(false, true);
        assertTrue(vacant.item().canClaim());
        assertFalse(vacant.canEnd());
        assertDoesNotThrow(() -> vacant.requireCurrent(new Change(UUID.randomUUID(), Operation.CLAIM, 7, 3, 0, 0, null)));
        assertThrows(CaseDesk.Conflict.class, () -> vacant.requireCurrent(end(7, 3, 0)));
    }

    @Test
    void acknowledgementRequiresAnEffectiveHandlerOnTheSameAssignment() {
        assertThrows(CaseDesk.Conflict.class, () -> new Handling(3, true, false).requireCurrent(3));
        assertThrows(CaseDesk.Conflict.class, () -> new Handling(4, true, true).requireCurrent(3));
    }

    @Test
    void acknowledgementDoesNotRequireTheConsumedOutcomeAgain() {
        var current = new Handling(3, true, true);
        var request = end(7, 3, 0);
        assertFalse(current.canEnd(false));
        assertDoesNotThrow(() -> current.requireCurrent(request.assignment()));
    }

    @Test
    void readOnlyRowStillDeniesRegistration() {
        var readOnly = row(true, true, false);
        assertFalse(readOnly.canEnd());
        assertThrows(AccessDeniedException.class, () -> readOnly.requireCurrent(end(7, 3, 0)));
    }

    @Test
    void unavailableOutcomeCannotBeRegisteredAsANewResult() {
        var unavailable = row(true, false);
        assertThrows(CaseDesk.Conflict.class, () -> unavailable.requireCurrent(end(7, 3, 0)));
    }
}
