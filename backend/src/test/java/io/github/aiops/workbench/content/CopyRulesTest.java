package io.github.aiops.workbench.content;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.content.CopyRules.Basis;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CopyRules.Line;
import io.github.aiops.workbench.content.CopyRules.Reference;
import io.github.aiops.workbench.content.CopyRules.Report;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.Catalog.Listing;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Grant;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class CopyRulesTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-20T09:06:00+08:00");
    private static final Listing US = new Listing("L-US", "CABLE-01", "B", "US");
    private static final Listing JP = new Listing("L-JP", "CABLE-01", "B", "JP");
    private static final Listing OLD = new Listing("H-A", "CABLE-01", "A", "HISTORY");
    private static final Draft ENGLISH = new Draft("Model B cable organizer", "Available in black.",
            "Fits desk thicknesses of 15–35 mm.", "Check the edge profile, underside and clearance.");
    private static final Draft JAPANESE = new Draft("デスク用ケーブルホルダー B型", "カラーはブラックです。",
            "天板厚15〜35 mmに対応。", "天板の縁、裏面の構造、取り付けスペースもご確認ください。");
    private final Catalog catalog = mock(Catalog.class);
    private final FactQuery query = mock(FactQuery.class);
    private final CopyRules rules = new CopyRules(catalog, query);

    private static Decision decision(Listing listing, String lot, String attribute, String value, Part part) {
        var since = NOW.minusHours(1);
        return new Decision(UUID.randomUUID(), 2, UUID.randomUUID(), since.toInstant(), UUID.randomUUID(), 1,
                4, listing.mapping(), lot, attribute, part, value, attribute.equals("color") ? "" : "mm",
                "product", ActionType.APPROVE, List.of(Purpose.CONTENT), since, null, "内部审核理由", null,
                List.of(new Grant(Purpose.CONTENT, since, null)), null, false);
    }

    private static FactQuery.Result result(Listing listing, String attribute, Decision... decisions) {
        var lots = Arrays.stream(decisions).map(Decision::lot).toList();
        var window = new FactSupply.Window(UUID.randomUUID(), 1, listing.mapping(), lots, NOW, null,
                UUID.randomUUID(), "内部供货记录", NOW.toInstant(), UUID.randomUUID(), true);
        return new FactQuery.Result(listing.mapping(), attribute, Purpose.CONTENT, NOW, FactQuery.Use.CURRENT,
                1, lots, List.of(decisions), lots.isEmpty() ? "缺少批准" : "", window, null);
    }

    private static Basis basis(Listing listing, String lot, String range) {
        return new Basis(listing, result(listing, "thickness", decision(listing, lot, "thickness", range, Part.FULL)),
                result(listing, "color", decision(listing, lot, "color", "黑色", Part.FULL)));
    }

    private static List<String> blocked(Report report) {
        var fields = report.lines().stream().filter(l -> l.status().equals("BLOCK")).map(Line::field).toList();
        assertEquals(!fields.isEmpty(), report.blocked());
        return fields;
    }

    @Test
    void onlyAuthorizedCurrentlySuppliedContentIsQueried() {
        var target = new ObjectKey(UUID.randomUUID(), UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
        var expected = basis(US, "a", "[15,35]");
        when(catalog.require(target, US.mapping(), Action.READ)).thenReturn(US);
        when(catalog.require(target, OLD.mapping(), Action.READ)).thenReturn(OLD);
        when(query.resolve(target, new FactQuery.Query(US.mapping(), "thickness", Purpose.CONTENT, NOW,
                FactQuery.Use.CURRENT, null))).thenReturn(expected.thickness());
        when(query.resolve(target, new FactQuery.Query(US.mapping(), "color", Purpose.CONTENT, NOW,
                FactQuery.Use.CURRENT, null))).thenReturn(expected.color());
        assertThrows(AccessDeniedException.class, () -> rules.basis(target, OLD.mapping(), NOW));
        verifyNoMoreInteractions(query);
        assertEquals(expected, rules.basis(target, US.mapping(), NOW));
    }

    @Test
    void templatesAndHandwrittenAlternativesShareExactlyTheEvidenceForEachPosition() {
        for (var listing : List.of(US, JP)) {
            var basis = basis(listing, "LOT-1", "[15,35]");
            var generated = rules.generate(basis);
            var manual = listing.equals(US) ? ENGLISH : JAPANESE;
            assertNotEquals(manual, generated);
            var report = rules.assess(basis, manual);
            assertEquals(report, rules.assess(basis, generated));
            assertTrue(report.lines().stream().allMatch(l -> l.status().equals("PASS")));
            assertEquals(List.of("title", "feature", "spec", "condition"), report.lines().stream().map(Line::field).toList());
            assertEquals(basis.color().decisions().getFirst().id(), report.lines().get(1).refs().getFirst().decisionId());
            var ref = report.lines().get(2).refs().getFirst();
            var decision = basis.thickness().decisions().getFirst();
            assertEquals(decision.rowId(), ref.rowId());
            assertEquals(decision.evidenceRevision(), ref.evidenceRevision());
            assertEquals(decision.mapping(), ref.mapping());
            assertEquals("LOT-1", ref.lot());
            assertTrue(report.lines().getFirst().refs().isEmpty());
            assertTrue(report.lines().getLast().refs().isEmpty());
            assertFalse(report.toString().contains("内部审核理由"));
        }
    }

    @Test
    void bothUnitsAndDecimalsAreComparedWithoutRoundingOrLosingAnEndpoint() {
        var us = basis(US, "a", "[15.5,35]");
        var jp = basis(JP, "a", "[15.5,35]");
        for (String spec : List.of("Fits desk thicknesses of 1.55–3.5 cm.",
                "Suitable for desks 15.50 mm to 3.5 cm thick.", "Compatible desk thickness: 15.5–35 mm.")) {
            assertFalse(rules.assess(us, new Draft(ENGLISH.title(), "", spec, ENGLISH.condition())).blocked());
        }
        assertFalse(rules.assess(jp, new Draft(JAPANESE.title(), "", "天板厚１５．５～３５ ｍｍに対応。",
                JAPANESE.condition())).blocked());
        for (String spec : List.of("Suitable for desks 15.5 mm to 35 cm thick.", "For desks 15–35 mm thick.",
                "For desks 15.5–35.01 mm thick.", "For desks 15.5–35 thick.", "For desks 15.5–35 mm thick. Or 45.",
                "For desks 15.5–3⁵ mm thick.", "For desks 15.5–35 mm thick, guaranteed to fit.")) {
            var report = rules.assess(us, new Draft(ENGLISH.title(), "", spec, ENGLISH.condition()));
            assertEquals(List.of("spec"), blocked(report), spec);
        }
    }

    @Test
    void aKnownTermCanBeReviewedButCannotExcuseMissingConditionsOrUnsupportedClaims() {
        var us = basis(US, "a", "[15,35]");
        var jp = basis(JP, "a", "[15,35]");
        var alias = new Draft("Model B cable tidy", ENGLISH.feature(), ENGLISH.spec(), ENGLISH.condition());
        var review = rules.assess(us, alias);
        assertFalse(review.blocked());
        assertEquals("REVIEW", review.lines().getFirst().status());
        assertEquals(List.of("condition"), blocked(rules.assess(us,
                new Draft(alias.title(), alias.feature(), alias.spec(), "Check the edge profile."))));
        assertEquals(List.of("condition"), blocked(rules.assess(jp,
                new Draft(JAPANESE.title(), JAPANESE.feature(), JAPANESE.spec(), JAPANESE.condition() + "必ず取り付けられます。"))));
        var bad = new Draft("Model A cable organizer", "Black finish. Wholesale cost $7.", ENGLISH.spec(), "");
        assertEquals(List.of("title", "feature", "condition"), blocked(rules.assess(us, bad)));
        assertEquals(4, blocked(rules.assess(us, JAPANESE)).size());
        assertTrue(rules.assess(us, new Draft(ENGLISH.title(), null, null, null)).blocked());
        assertThrows(IllegalArgumentException.class, () -> new Draft("A\nB", "", "", ""));
        assertThrows(IllegalArgumentException.class, () -> new Draft("", "A".repeat(301), "", ""));
    }

    @Test
    void maximumOnlyOpenIntervalsAndOtherListingsCannotAuthorizeAClosedRange() {
        var valid = basis(US, "a", "[15,35]");
        for (var cited : List.of(decision(US, "a", "thickness", "35", Part.MAX),
                decision(US, "a", "thickness", "[15,35)", Part.FULL),
                decision(US, "a", "thickness", "≤35", Part.FULL),
                decision(OLD, "a", "thickness", "[15,35]", Part.FULL))) {
            var basis = new Basis(US, result(US, "thickness", cited), valid.color());
            assertThrows(IllegalArgumentException.class, () -> rules.generate(basis));
            assertEquals(List.of("spec"), blocked(rules.assess(basis, ENGLISH)));
        }
        var missing = new Basis(US, valid.thickness(), result(US, "color"));
        assertEquals("", rules.generate(missing).feature());
        assertEquals(List.of("feature"), blocked(rules.assess(missing, ENGLISH)));
    }

    @Test
    void mixedSupplyRequiresUnanimousApprovalAndStableReferencesRegardlessOfOrder() {
        var first = decision(US, "a", "thickness", "[15,35]", Part.FULL);
        var second = decision(US, "b", "thickness", "[15,35]", Part.FULL);
        var next = decision(US, "b", "thickness", "[15,32]", Part.FULL);
        var colors = result(US, "color", decision(US, "a", "color", "黑色", Part.FULL),
                decision(US, "b", "color", "black", Part.FULL));
        var approved = new Basis(US, result(US, "thickness", first, second), colors);
        var reversed = new Basis(US, result(US, "thickness", second, first), colors);
        var report = rules.assess(approved, ENGLISH);
        assertFalse(report.blocked());
        assertEquals(report, rules.assess(reversed, ENGLISH));
        assertEquals(List.of("a", "b"), report.lines().get(2).refs().stream().map(Reference::lot).toList());
        var mixed = new Basis(US, result(US, "thickness", next, first), colors);
        assertEquals(List.of("spec"), blocked(rules.assess(mixed, ENGLISH)));
        assertThrows(IllegalArgumentException.class, () -> rules.generate(mixed));
        assertFalse(rules.assess(mixed, new Draft(ENGLISH.title(), ENGLISH.feature(), "", "")).blocked());
    }

    @Test
    void switchOnlyBlocksTheChangedClaimAndNeverMutatesTheOtherMarketsManualCopy() {
        var old = basis(US, "LOT-1", "[15,35]");
        var changed = basis(US, "LOT-2", "[15,32]");
        var japan = basis(JP, "LOT-1", "[15,35]");
        var first = rules.assess(old, ENGLISH);
        var manual = rules.assess(japan, JAPANESE);
        assertFalse(first.blocked());
        long start = System.nanoTime();
        var current = rules.assess(changed, ENGLISH);
        var unchanged = rules.assess(japan, JAPANESE);
        long elapsed = System.nanoTime() - start;
        assertEquals(List.of("spec"), blocked(current));
        assertEquals("LOT-2", current.lines().get(1).refs().getFirst().lot());
        assertEquals("[15,32]", current.lines().get(2).refs().getFirst().value());
        assertEquals(manual, unchanged);
        assertFalse(unchanged.blocked());
        System.out.printf("Local copy rules, 8 positions %.3f ms, missed 0/1, false blocks 0/7%n", elapsed / 1e6);
    }
}
