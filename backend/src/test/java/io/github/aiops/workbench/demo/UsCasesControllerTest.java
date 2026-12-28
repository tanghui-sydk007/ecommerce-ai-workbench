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
        return new Row(item, "line", "message", null, null, 7, handling.assignment(), null, null, null, false, false,
                editable, false, handling.canEnd(outcomeAvailable), false, List.of(), false, 0, null, List.of(),
                null, null, false, false);
    }

    private static Change end(long version, long assignment, int cycle) {
        return new Change(UUID.randomUUID(), Operation.END, version, assignment, cycle, 0);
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
        assertDoesNotThrow(() -> vacant.requireCurrent(new Change(UUID.randomUUID(), Operation.CLAIM, 7, 3, 0, 0)));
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
