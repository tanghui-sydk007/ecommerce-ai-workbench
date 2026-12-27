package io.github.aiops.workbench.demo;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionRules.CorrectionStatus;
import io.github.aiops.workbench.cases.CorrectionRules.DisplayState;
import io.github.aiops.workbench.cases.CorrectionRules.SubmissionState;
import io.github.aiops.workbench.cases.CorrectionRules.TargetSpec;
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
                 Assignments assignments)
        implements CorrectionDesk.LinkedDisplay {
    static final String MAPPING = "L-US";
    static final Position POSITION = new Position(Media.IMAGE, "image-2", "40,80,310,90");
    static final String GOAL = "en-us-b-lot-2-max";
    static final String EXPECTED = "32 mm";
    static final String LOCALE = "en-US";
    private static final Catalog.Listing LISTING = new Catalog.Listing(MAPPING, "CABLE-01", "B", "US");
    private static final Target CURRENT = new Target(POSITION, LOCALE, "LOT-2", EXPECTED,
            "换批后的实物上限", Goal.CURRENT, null, null);

    List<Long> invalidated(DisplayDesk.Recorded event) {
        return display.invalidated(event, CURRENT, UsInbox.SWITCH.toInstant());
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
                || !GOAL.equals(target.goalKey())) return Optional.empty();
        var material = accounts.merchants.stream().filter(m -> merchant.equals(m.id()))
                .map(DemoAccounts.Merchant::materials).findFirst();
        if (material.isEmpty() || !EXPECTED.equals(target.expectedValue()) || !"LOT-2".equals(target.targetRev())) {
            return Optional.of(pending());
        }
        return Optional.of(observation(material.get()).status());
    }

    record Observation(CorrectionStatus status, long version, String reference, UUID actor, boolean readable) {
        Observation(CorrectionStatus status, long version, String reference) {
            this(status, version, reference, null, true);
        }
    }

    Observation observation(ObjectKey material) {
        return visible(material) ? project(display.read(material, MAPPING)) : new Observation(pending(), 0, null, null, false);
    }

    private static CorrectionStatus pending() {
        return result(DisplayState.UNVERIFIED, null, null);
    }

    private static CorrectionStatus result(DisplayState state, String value, Instant asOf) {
        return new CorrectionStatus(state, DisplayState.UNVERIFIED, SubmissionState.UNKNOWN, value, asOf,
                state == DisplayState.MATCH, false, false, List.of());
    }

    static Observation project(DisplayDesk.State page) {
        var result = new Observation(pending(), 0, null);
        if (!MAPPING.equals(page.mapping())) return result;
        for (var item : page.items()) {
            if (item.until() != null || !POSITION.equals(item.target().location())
                    || !LOCALE.equals(item.target().locale())) continue;
            var finding = item.finding();
            if (finding.asOf() == null) continue;
            var at = OffsetDateTime.parse(finding.asOf()).toInstant();
            var latest = result.status().asOf();
            if (!at.isAfter(UsInbox.SWITCH.toInstant()) || latest != null && at.isBefore(latest)) continue;
            // Multiple goals at the same place share observations. Compare the actual value against
            // the case's frozen batch limit, independent of the product editor's target or receipt.
            var state = switch (finding.current()) {
                case CONFLICT -> DisplayState.CONFLICT;
                case MATCH, MISMATCH -> EXPECTED.equals(finding.value()) ? DisplayState.MATCH : DisplayState.MISMATCH;
                default -> DisplayState.UNVERIFIED;
            };
            if (at.equals(latest) && state != result.status().currentDisplay()) state = DisplayState.CONFLICT;
            if (state == DisplayState.CONFLICT) {
                result = new Observation(result(state, null, at), 0, null);
                continue;
            }
            // A later receipt, unrelated slot or close increments the ledger. Pin the observation itself.
            var step = item.observation(LISTING);
            if (step == null) return new Observation(pending(), 0, null);
            result = new Observation(result(state, finding.value(), at), step.version(), step.evidence().reference(),
                    step.actor(), true);
        }
        return result;
    }
}
