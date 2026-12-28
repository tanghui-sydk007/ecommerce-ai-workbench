package io.github.aiops.workbench.demo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.cases.CorrectionRules.DisplayState;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.content.DisplayReview;
import io.github.aiops.workbench.content.DisplaySource.*;
import org.junit.jupiter.api.Test;

import static io.github.aiops.workbench.demo.UsDisplay.*;
import static org.junit.jupiter.api.Assertions.*;

class UsDisplayTest {
    private static final Instant START = Instant.parse("2026-12-20T01:06:00Z");
    private static final String AT = "2026-12-24T10:00:00-08:00";

    private static DisplayDesk.Item item(Position place, String locale, String at, String value) {
        // A product editor's expected value could itself be the old batch limit.
        var target = new Target(place, locale, "example", "35 mm", "产品原件", Goal.CURRENT, null, null);
        var finding = new DisplayReview.Finding(Kind.UNKNOWN, null, DisplayReview.Status.MATCH,
                DisplayReview.Status.MATCH, value, at, false, true, false, 0);
        var evidence = new Evidence(Kind.OBSERVATION, Method.FILE, "display", "observation", "1",
                "file/observed", MAPPING, "US", locale, "CABLE-01", "B", place, null, at, at, value, Coverage.CLEAR, null);
        var step = new DisplayDesk.Step(4, UUID.randomUUID(), Instant.now(), DisplayDesk.Command.RECORD,
                evidence, "已核", finding, false, false);
        return new DisplayDesk.Item(UUID.randomUUID(), target, finding, null, List.of(step), null);
    }

    private static Observation projectItems(DisplayDesk.Item... items) {
        return project(new DisplayDesk.State(MAPPING, 12, List.of(), List.of(items), false), "32 mm", START);
    }

    @Test
    void sameReadingUsesTheActualSupplyLimitAndWindow() {
        var actual = item(POSITION, LOCALE, AT, "35 mm");
        var page = new DisplayDesk.State(MAPPING, 7, List.of(), List.of(actual), false);
        var supply = new Supply("LOT-1", "35 mm", START, 1, null);
        assertTrue(supply.matches(supply.key(), "LOT-1", "35 mm", START));
        assertFalse(supply.matches(supply.key(), "LOT-2", "35 mm", START));
        assertFalse(supply.matches(supply.key(), "LOT-1", "35 mm", START.plusSeconds(1)));
        assertEquals("35 mm", supply.suggestion().expected());
        assertNull(new Supply(null, null, START, 2, "混供").suggestion());
        var active = project(page, supply.expected(), supply.since());
        assertEquals(actual.id(), active.locationId());
        assertTrue(active.status().currentVerified());
        assertEquals(DisplayState.MISMATCH, project(page, "31 mm", START).status().currentDisplay());
        var later = project(page, "35 mm", Instant.parse("2026-12-25T00:00:00Z"));
        assertNull(later.reference());
        assertFalse(later.status().currentVerified());
    }

    @Test
    void matchesOnlyTheAuthorizedPositionAfterSupplyChanged() {
        var wrongSlot = new Position(Media.IMAGE, "image-3", POSITION.region());
        var wrongRegion = new Position(Media.IMAGE, POSITION.slot(), "0,0,1,1");
        var other = item(POSITION, LOCALE, AT, "32 mm");
        var history = new DisplayDesk.Item(other.id(), other.target(), other.finding(), Instant.now(), other.history(), null);
        var ignored = projectItems(item(wrongSlot, LOCALE, AT, "32 mm"), item(wrongRegion, LOCALE, AT, "32 mm"),
                item(POSITION, "ja-JP", AT, "32 mm"), item(POSITION, LOCALE, "2026-12-20T09:05:30+08:00", "32 mm"),
                history);
        assertFalse(ignored.status().currentVerified());
        assertNull(ignored.reference());
        assertFalse(project(new DisplayDesk.State("L-JP", 5, List.of(), List.of(other), false), "32 mm", START).status().currentVerified());
    }

    @Test
    void actualReadingWinsOverProductTargetAndTracksTheObservationRatherThanLedgerHead() {
        var old = item(POSITION, LOCALE, AT, "35 mm");
        assertEquals(DisplayState.MISMATCH, projectItems(old).status().currentDisplay());
        var corrected = item(POSITION, LOCALE, "2026-12-24T10:01:00-08:00", "32 mm");
        var linked = projectItems(corrected, old);
        assertTrue(linked.status().currentVerified());
        assertFalse(linked.status().changeVerified());
        assertFalse(linked.status().submissionVerified());
        assertEquals(4, linked.version());
        assertEquals("file/observed", linked.reference());
        var conflict = projectItems(old, item(POSITION, LOCALE, AT, "32 mm"));
        assertEquals(DisplayState.CONFLICT, conflict.status().currentDisplay());
        assertFalse(conflict.status().currentVerified());
        assertNull(conflict.reference());
        var untraceable = new DisplayDesk.Item(corrected.id(), corrected.target(), corrected.finding(), null, List.of(), null);
        assertFalse(projectItems(untraceable).status().currentVerified());
    }
}
