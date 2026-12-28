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
import io.github.aiops.workbench.facts.FactSupply;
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
                 Assignments assignments, CopyRules rules, FactSupply windows, Clock clock)
        implements CorrectionDesk.LinkedDisplay {
    static final String MAPPING = "L-US";
    static final Position POSITION = new Position(Media.IMAGE, "image-2", "40,80,310,90");
    private static final String GOAL = "en-us-b-max/";
    private static final String LEGACY_GOAL = "en-us-b-lot-2-max";
    static final String LOCALE = "en-US";
    private static final Catalog.Listing LISTING = new Catalog.Listing(MAPPING, "CABLE-01", "B", "US");
    record Supply(String lot, String expected, Instant since, long version, String gap) {
        boolean ready() { return gap == null; }

        // A bounded change can leave two fragments of the same supply event.
        // The right fragment starts a new obligation even if the lot and limit return.
        String key() {
            return ready() ? CorrectionRules.normalizeGoalKey(GOAL + version + "/" + since + "/" + lot + "/" + expected)
                    : null;
        }

        boolean matches(String key, String batch, String value, Instant start) {
            if (!ready() || !lot.equals(batch) || !expected.equals(value) || !since.equals(start)) return false;
            return key().equals(key) || LEGACY_GOAL.equals(key)
                    || CorrectionRules.normalizeGoalKey(GOAL + version + "/" + expected).equals(key);
        }

        Target suggestion() {
            return ready() ? new Target(POSITION, LOCALE, lot + "-v" + version, expected,
                    "现售 " + lot + " · 供货 v" + version + " · 已审厚度上限", Goal.CURRENT, null, null) : null;
        }
    }

    static String basis(CorrectionDesk.CorrectionView target) {
        var key = target.goalKey();
        var version = key.startsWith(GOAL) ? "供货 v" + key.substring(GOAL.length()).split("/", 2)[0] : "早期供货";
        return target.targetRev() + " · " + target.expectedValue() + " · " + version + " · " + target.changedAt() + " 起";
    }

    // Resolve the shop at server time. A supply window is never a substitute for the ticket's label.
    Supply supply(ObjectKey material) {
        return supply(material, null);
    }

    Supply supply(ObjectKey material, Instant closedAt) {
        if (!visible(material)) return null;
        var at = closedAt == null ? OffsetDateTime.now(clock) : OffsetDateTime.ofInstant(closedAt, clock.getZone());
        var basis = rules.basis(material, MAPPING, at);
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

    // Use the effective fragments, not today's lot or the uncut interval in the event log.
    // The end can be shortened after a case closes. The start pinned by its decision cannot move.
    static Instant endOf(FactSupply.State state, String key, String lot, String expected, Instant since) {
        for (var window : state.windows()) {
            if (!window.lots().equals(List.of(lot))) continue;
            var original = new Supply(lot, expected, window.from().toInstant(), window.version(), null);
            if (original.matches(key, lot, expected, since)) {
                return window.until() == null ? null : window.until().toInstant();
            }
        }
        // Pre-supply decisions predate the ledger. A replaced fragment has no remaining interval.
        return state.version() == 0 && LEGACY_GOAL.equals(key) ? null : since;
    }

    // Re-evaluate each original obligation against its own frozen window, even after another cutover.
    List<Long> invalidated(DisplayDesk.Recorded event, TargetSpec spec) {
        if (!supported(spec.goalKey())) return List.of();
        var target = new Target(POSITION, LOCALE, spec.targetRev(), spec.expectedValue(),
                "结案时核实的夹持上限", Goal.CURRENT, null, null);
        var until = endOf(windows.read(event.material(), MAPPING), spec.goalKey(), spec.targetRev(),
                spec.expectedValue(), spec.changedAt());
        return display.invalidated(event, target, spec.changedAt(), until);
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
        return Optional.of(material.map(m -> observation(m, target.goalKey(), target.targetRev(),
                target.expectedValue(), target.changedAt()).status()).orElseGet(UsDisplay::pending));
    }

    record Observation(CorrectionStatus status, long version, String reference, UUID actor,
                       boolean readable, UUID locationId, UUID observationRef) {
        static Observation missing(boolean readable) {
            return new Observation(pending(), 0, null, null, readable, null, null);
        }
    }

    Observation observation(ObjectKey material, String key, String lot, String expected, Instant since) {
        if (!visible(material)) return Observation.missing(false);
        var until = endOf(windows.read(material, MAPPING), key, lot, expected, since);
        return project(display.read(material, MAPPING), expected, since, until);
    }

    private static CorrectionStatus pending() {
        return result(DisplayState.UNVERIFIED, null, null);
    }

    private static CorrectionStatus result(DisplayState state, String value, Instant asOf) {
        return new CorrectionStatus(state, DisplayState.UNVERIFIED, SubmissionState.UNKNOWN, value, asOf,
                state == DisplayState.MATCH, false, false, List.of());
    }

    static Observation project(DisplayDesk.State page, String expected, Instant since) {
        return project(page, expected, since, null);
    }

    static Observation project(DisplayDesk.State page, String expected, Instant since, Instant until) {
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
            if (!at.isAfter(since) || until != null && !at.isBefore(until)
                    || latest != null && at.isBefore(latest)) continue;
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
