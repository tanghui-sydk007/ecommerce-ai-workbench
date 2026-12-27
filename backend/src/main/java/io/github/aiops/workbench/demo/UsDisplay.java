package io.github.aiops.workbench.demo;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionRules;
import io.github.aiops.workbench.cases.CorrectionRules.CorrectionStatus;
import io.github.aiops.workbench.cases.CorrectionRules.DisplayState;
import io.github.aiops.workbench.cases.CorrectionRules.SubmissionState;
import io.github.aiops.workbench.cases.CorrectionRules.TargetSpec;
import io.github.aiops.workbench.content.CopyRules;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.content.DisplaySource.Goal;
import io.github.aiops.workbench.content.DisplaySource.Media;
import io.github.aiops.workbench.content.DisplaySource.Target;
import io.github.aiops.workbench.content.DisplaySource.Position;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** The obligation is the present US image, not which submission produced it. */
@Component
@Profile("demo")
record UsDisplay(DemoAccounts accounts, Catalog catalog, AccessControl access, DisplayDesk display,
                 Assignments assignments, CopyRules rules, Clock clock)
        implements CorrectionDesk.LinkedDisplay {
    static final String MAPPING = "L-US";
    static final Position POSITION = new Position(Media.IMAGE, "image-2", "40,80,310,90");
    private static final String GOAL = "en-us-b-max/";
    private static final String LEGACY_GOAL = "en-us-b-lot-2-max";
    static final String LOCALE = "en-US";
    private static final Catalog.Listing LISTING = new Catalog.Listing(MAPPING, "CABLE-01", "B", "US");
    record Supply(String lot, String expected, Instant since, long version, String gap) {
        boolean ready() { return gap == null; }

        String key() { return CorrectionRules.normalizeGoalKey(GOAL + version + "/" + expected); }

        boolean matches(String key, String batch, String value, Instant start) {
            // Older links have no window version. They still require an exact live lot, value and start.
            return ready() && (key().equals(key) || LEGACY_GOAL.equals(key))
                    && lot.equals(batch) && expected.equals(value) && since.equals(start);
        }

        Target suggestion() {
            return ready() ? new Target(POSITION, LOCALE, lot + "-v" + version, expected,
                    "现售 " + lot + " · 供货 v" + version + " · 已审厚度上限", Goal.CURRENT, null, null) : null;
        }
    }

    // Resolve the shop at server time. A supply window is never a substitute for the ticket's label.
    Supply supply(ObjectKey material) {
        if (!visible(material)) return null;
        var basis = rules.basis(material, MAPPING, OffsetDateTime.now(clock));
        var facts = basis.thickness();
        if (facts.window() == null || facts.lots().isEmpty()) {
            return new Supply(null, null, null, 0, "待核供货，请先登记有效供货凭据");
        }
        var start = facts.window().from().toInstant();
        long version = facts.window().version();
        if (facts.lots().size() != 1) return new Supply(null, null, start, version, "混供待核，不能采用单批上限");
        var expected = CopyRules.approvedMaximum(basis);
        return new Supply(facts.lots().getFirst(), expected, start, version,
                expected == null ? "请核对本站已审的完整厚度范围" : null);
    }

    static boolean supported(String key) {
        return key.startsWith(GOAL) || LEGACY_GOAL.equals(key);
    }

    // Re-evaluate each original obligation against its own frozen window, even after another cutover.
    List<Long> invalidated(DisplayDesk.Recorded event, TargetSpec spec) {
        if (!supported(spec.goalKey())) return List.of();
        var target = new Target(POSITION, LOCALE, spec.targetRev(), spec.expectedValue(),
                "结案时核实的夹持上限", Goal.CURRENT, null, null);
        return display.invalidated(event, target, spec.changedAt());
    }

    boolean supports(ObjectKey material, String mapping) {
        return MAPPING.equals(mapping) && accounts.merchants.stream().anyMatch(m -> m.materials().equals(material));
    }

    boolean visible(ObjectKey material) {
        var merchant = accounts.merchants.stream().filter(m -> m.materials().equals(material)).findFirst();
        if (merchant.isEmpty()) return false;
        var task = merchant.get().target(Workspace.PRODUCT);
        var originals = access.visible(Workspace.PRODUCT, Field.ORIGINAL, Action.READ);
        return originals.contains(task) && originals.contains(material)
                && assignments.visible().stream().anyMatch(t -> task.equals(t.target()))
                && access.visible(Workspace.PRODUCT, Field.SUMMARY, Action.READ).contains(material)
                && catalog.visible(material).contains(LISTING)
                && UsInbox.SHOP.equals(catalog.scope(material, MAPPING, Action.READ).storeId());
    }

    public Optional<CorrectionStatus> current(UUID merchant, UUID store, TargetSpec target) {
        if (!store.equals(UsInbox.SHOP)
                || !MAPPING.equals(target.mapping()) || !POSITION.slot().equals(target.slotKey())
                || !supported(target.goalKey())) return Optional.empty();
        var material = accounts.merchants.stream().filter(m -> merchant.equals(m.id()))
                .map(DemoAccounts.Merchant::materials).findFirst();
        return Optional.of(material.map(m -> observation(m, target.expectedValue(), target.changedAt()).status())
                .orElseGet(UsDisplay::pending));
    }

    record Observation(CorrectionStatus status, long version, String reference, UUID actor,
                       boolean readable, UUID locationId, UUID observationRef) {
        static Observation missing(boolean readable) {
            return new Observation(pending(), 0, null, null, readable, null, null);
        }
    }

    Observation observation(ObjectKey material, String expected, Instant since) {
        return visible(material) ? project(display.read(material, MAPPING), expected, since)
                : Observation.missing(false);
    }

    private static CorrectionStatus pending() {
        return result(DisplayState.UNVERIFIED, null, null);
    }

    private static CorrectionStatus result(DisplayState state, String value, Instant asOf) {
        return new CorrectionStatus(state, DisplayState.UNVERIFIED, SubmissionState.UNKNOWN, value, asOf,
                state == DisplayState.MATCH, false, false, List.of());
    }

    static Observation project(DisplayDesk.State page, String expected, Instant since) {
        var result = Observation.missing(true);
        if (!MAPPING.equals(page.mapping())) return result;
        for (var item : page.items()) {
            if (item.until() != null || !POSITION.equals(item.target().location())
                    || !LOCALE.equals(item.target().locale())) continue;
            var finding = item.finding();
            if (result.locationId() == null && expected.equals(item.target().expected())) {
                result = new Observation(pending(), 0, null, null, true, item.id(), null);
            }
            if (finding.asOf() == null) continue;
            var at = OffsetDateTime.parse(finding.asOf()).toInstant();
            var latest = result.status().asOf();
            if (!at.isAfter(since) || latest != null && at.isBefore(latest)) continue;
            // Multiple goals at the same place share observations. Compare the actual value against
            // the case's frozen batch limit, independent of the product editor's target or receipt.
            var state = switch (finding.current()) {
                case CONFLICT -> DisplayState.CONFLICT;
                case MATCH, MISMATCH -> expected.equals(finding.value()) ? DisplayState.MATCH : DisplayState.MISMATCH;
                default -> DisplayState.UNVERIFIED;
            };
            if (at.equals(latest) && state != result.status().currentDisplay()) state = DisplayState.CONFLICT;
            if (state == DisplayState.CONFLICT) {
                result = new Observation(result(state, null, at), 0, null, null, true, item.id(), null);
                continue;
            }
            // A later receipt, unrelated slot or close increments the ledger. Pin the observation itself.
            var step = item.observation(LISTING);
            if (step == null) return Observation.missing(true);
            result = new Observation(result(state, finding.value(), at), step.version(), step.evidence().reference(),
                    step.actor(), true, item.id(), item.observationRef());
        }
        return result;
    }
}
