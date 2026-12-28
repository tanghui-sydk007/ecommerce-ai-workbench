package io.github.aiops.workbench.demo;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionDesk.CaseClosureView;
import io.github.aiops.workbench.cases.CorrectionRules.DisplayState;
import io.github.aiops.workbench.cases.CorrectionRules.ProofKind;
import io.github.aiops.workbench.cases.CorrectionRules.RequirementState;
import io.github.aiops.workbench.cases.CorrectionRules.RequirementStatus;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import static io.github.aiops.workbench.demo.UsDisplay.*;
import static io.github.aiops.workbench.demo.UsInbox.SHOP;

/** The browser chooses an action, never supplies the shipment, original result or page proof. */
@Profile("demo")
@RestController
@RequestMapping("/api/demo/cases/us")
@Transactional
class UsCasesController {
    enum Operation { CLAIM, LINK, REVIEW, END, SPLIT, VERIFY, CLOSE }
    record Change(UUID requestId, Operation action, long version, long assignment, int cycle, long pageVersion,
                  String supplyKey) {
        Change {
            if (requestId == null || action == null || version < 0 || assignment < 1 || cycle < 0 || pageVersion < 0) {
                throw new IllegalArgumentException();
            }
        }

        boolean bindsImage() {
            return action == Operation.LINK || action == Operation.REVIEW;
        }

        // Preserve successful pre-upgrade replays. Only first execution requires a confirmed period.
        String replayAction() {
            return supplyKey == null ? action.name() : action.name() + "/" + supplyKey;
        }
    }

    // An assignment can become claimable without a new revision. Use the effective
    // owner reported by the assignment, not just the recorded revision.
    record Handling(long assignment, boolean editable, boolean assignedToMe) {
        boolean mine() {
            return editable && assignedToMe;
        }

        boolean canEnd(boolean outcomeAvailable) {
            return mine() && outcomeAvailable;
        }

        void requireCurrent(long expected) {
            if (!mine() || assignment != expected) throw new CaseDesk.Conflict();
        }
    }

    record Picture(UUID id, String slot, String region, String expected, DisplayState state, String value,
                   Instant asOf, long version, String reference, boolean readable, int linked, String owner, Instant due,
                   String task, UUID locationId, UUID observationRef, String basis,
                   @JsonIgnore UUID requirementId) {}
    record Trace(String by, Instant at) {}
    record Row(CaseDesk.Item item, String line, String excerpt, String label, String result, long version,
               long assignment, Picture picture, String supplement, String excluded, boolean shipping, boolean verified,
               boolean editable, boolean canVerify, boolean canEnd, boolean canClose,
               List<CorrectionDesk.ClosureView> history, boolean closed, int reopened,
               Trace verification, List<Trace> claims,
               Supply supply, String labelLot, boolean canLink, boolean targetChanged,
               boolean canReview, List<String> reviews) {
        @JsonProperty("supplyKey")
        public String supplyKey() {
            return supply == null ? null : supply.key();
        }

        void requireCurrent(Change change) {
            if (change.action() == Operation.END && !editable) throw new AccessDeniedException("Unavailable");
            if (version != change.version() || assignment != change.assignment()
                    || change.cycle() != history.size()) throw new CaseDesk.Conflict();
            if (change.action() == Operation.END && !canEnd) throw new CaseDesk.Conflict();
            if (!change.bindsImage() && change.supplyKey() != null) throw new CaseDesk.Conflict();
            if (change.bindsImage() && (change.supplyKey() == null || !change.supplyKey().equals(supplyKey())
                    || (change.action() == Operation.LINK ? !canLink : !canReview)
                    || change.pageVersion() != (picture == null ? 0 : picture.version()))) {
                throw new CaseDesk.Conflict();
            }
        }
    }
    record Inbox(List<Row> rows, boolean canSync) {}
    record Saved(boolean saved) {}

    private final UsInbox feed = new UsInbox();
    private final DemoAccounts accounts;
    private final CaseDesk cases;
    private final CorrectionDesk corrections;
    private final UsDisplay pages;
    private final Assignments assignments;
    private final AccessControl access;
    private final Clock clock;

    UsCasesController(DemoAccounts accounts, CaseDesk cases, CorrectionDesk corrections, UsDisplay pages,
                      Assignments assignments, AccessControl access, Clock clock) {
        this.accounts = accounts;
        this.cases = cases;
        this.corrections = corrections;
        this.pages = pages;
        this.assignments = assignments;
        this.access = access;
        this.clock = clock;
    }

    @EventListener
    public void observed(DisplayDesk.Recorded event) {
        if (pages.supports(event.material(), event.mapping())) {
            corrections.recheckDisplay(SHOP, event.material(), MAPPING, POSITION.slot(),
                    event.version(), target -> pages.invalidated(event, target));
        }
    }

    private ObjectKey key(Identity user, UUID id) {
        return feed.inbox(user.merchantId()).stream().filter(k -> k.objectId().equals(id))
                .findFirst().orElseThrow(() -> new AccessDeniedException("Unavailable"));
    }

    private static RequirementState requirement(CaseClosureView state, ProofKind kind) {
        var matches = state.requirements().stream().filter(r -> r.required() && r.proofKind() == kind).toList();
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    // The desk returns requirements in creation order. A replacement retains every prior decision.
    record Images(List<RequirementState> steps) {
        static Images from(List<RequirementState> requirements) {
            var steps = requirements.stream().filter(r -> r.required() && r.proofKind() == ProofKind.DISPLAY_CURRENT)
                    .toList();
            var images = new Images(steps);
            if (images.previous().stream().anyMatch(r -> r.storedStatus() != RequirementStatus.EXCLUDED)) {
                throw new CaseDesk.Conflict();
            }
            return images;
        }

        RequirementState latest() {
            return steps.isEmpty() ? null : steps.getLast();
        }

        List<RequirementState> previous() {
            return steps.isEmpty() ? List.of() : steps.subList(0, steps.size() - 1);
        }
    }

    private String supplement(ObjectKey key, CaseDesk.Detail detail) {
        var proof = feed.shipment(key);
        if (proof == null || !proof.ticket().equals(detail.item().ticket()) || !proof.order().equals(detail.item().order())
                || !proof.line().equals(detail.line()) || proof.observed().toInstant().isAfter(clock.instant())
                || !"B".equals(proof.ordered()) || proof.shipped().isBlank() || proof.shipped().equals(proof.ordered())) {
            return null;
        }
        return proof.slip() + " · " + proof.line() + " 应发 " + proof.ordered() + "，实发 " + proof.shipped()
                + " · " + proof.observed();
    }

    private CaseDesk.Detail detail(Identity user, ObjectKey key) {
        return cases.detail(feed, key, accounts.merchant(user).materials(), DemoAccounts.colleague(user));
    }

    private Row row(Identity user, ObjectKey key, CaseDesk.Detail d, CorrectionDesk.Board board, Supply supply) {
        var material = accounts.merchant(user).materials();
        var state = board.cases().stream().filter(c -> c.caseId().equals(key.objectId()))
                .findFirst().orElseThrow(CaseDesk.Conflict::new);
        var images = Images.from(state.requirements());
        var image = images.latest();
        var misship = requirement(state, ProofKind.MISSHIP);
        var label = d.label();
        boolean confirmed = label != null && "B".equals(label.edition()) && MAPPING.equals(label.mapping());
        boolean available = supply != null && supply.ready();
        boolean sameLot = confirmed && available && label.lot().equals(supply.lot());
        var communication = requirement(state, ProofKind.COMMUNICATION);
        String excluded = image != null && image.storedStatus() == RequirementStatus.EXCLUDED
                ? image.excludedReason() : null;
        String slip = supplement(key, d);
        boolean editable = cases.canEdit(key);
        var handling = new Handling(d.assignment(), editable, d.item().mine());
        boolean shipping = (image == null || excluded != null) && misship != null && slip != null;
        boolean verified = shipping && misship.storedStatus() == RequirementStatus.VERIFIED;
        boolean canVerify = handling.mine() && !state.closed() && shipping
                && misship.storedStatus() == RequirementStatus.OPEN;
        boolean targetChanged = false;
        Picture picture = null;
        if (image != null && excluded == null) {
            var target = board.corrections().stream().filter(c -> c.id().equals(image.correctionId()))
                    .findFirst().orElseThrow(CaseDesk.Conflict::new);
            var status = target.status();
            var observation = pages.observation(material, target.goalKey(), target.targetRev(),
                    target.expectedValue(), target.changedAt());
            if (!MAPPING.equals(target.mapping()) || !POSITION.slot().equals(target.slotKey())
                    || !UsDisplay.supported(target.goalKey()) || !observation.status().equals(status)) {
                throw new CaseDesk.Conflict();
            }
            targetChanged = !available || !supply.matches(target.goalKey(), target.targetRev(),
                    target.expectedValue(), target.changedAt());
            picture = new Picture(target.id(), target.slotKey(), POSITION.region(),
                    observation.readable() ? target.expectedValue() : null,
                    status.currentDisplay(), status.latestValue(), status.asOf(), observation.version(),
                    observation.reference(), observation.readable(), target.linkedCaseCount(),
                    observation.actor() == null ? null : DemoAccounts.STAFF.get(observation.actor()), target.dueAt(),
                    observation.readable() ? accounts.merchant(user).product() : null,
                    observation.locationId(), observation.observationRef(),
                    observation.readable() ? basis(target) : null, image.requirementId());
        }
        boolean canClose = handling.mine() && !state.closed() && !d.conflict() && state.eligibility().canResolve()
                && state.communicationEnded() && communication != null && communication.satisfied()
                && communication.storedStatus() != RequirementStatus.EXCLUDED
                && (shipping ? verified : sameLot && !targetChanged && picture != null && image.satisfied()
                        && picture.state() == DisplayState.MATCH && picture.version() > 0);
        String result = d.history().stream().filter(a -> a.kind() == CaseDesk.Kind.END)
                .map(CaseDesk.Activity::ref).findFirst().orElse(null);
        // Each of these decisions is one-way. An excluded image remains on the ticket.
        // Count the durable steps under the assignment lock, including pre-upgrade decisions.
        long version = d.version() + images.steps().size() + (misship == null ? 0 : 1);
        boolean bindable = !shipping && !state.closed() && excluded == null && available && (label == null || sameLot);
        var proof = misship == null ? null : state.verifications().get(misship.requirementId());
        if (proof != null) version++;
        var claims = d.handoffs().stream().filter(e -> e.operation() == Assignments.Operation.CLAIM
                        || e.operation() == Assignments.Operation.TRANSFER)
                .map(e -> new Trace(DemoAccounts.STAFF.get(e.ownerId()), e.at())).toList();
        return new Row(d.item(), d.line(), d.mail().getFirst().excerpt(), confirmed ? label.proof().reference() : null,
                result, version, handling.assignment(), picture, slip, excluded, shipping, verified, editable, canVerify,
                handling.canEnd(d.outcomeAvailable()), canClose, state.closures().stream()
                        .map(c -> c.forReader(supply != null)).toList(), state.closed(), state.reopenCount(),
                proof == null ? null : new Trace(DemoAccounts.STAFF.get(proof.actorId()), proof.at()), claims,
                shipping ? null : supply, confirmed ? label.lot() : null,
                bindable && picture == null, targetChanged,
                bindable && handling.mine() && targetChanged && picture != null && picture.readable(),
                supply == null ? List.of() : images.previous().stream().map(RequirementState::excludedReason).toList());
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Inbox read(@AuthenticationPrincipal Identity user) {
        var queue = cases.queue(feed, user.merchantId(), SHOP);
        if (queue.counts() == null || feed.inbox(user.merchantId()).stream().noneMatch(k ->
                access.visible(k.workspace(), Field.ORIGINAL, Action.READ).contains(k)
                        && access.visible(k.workspace(), Field.SUMMARY, Action.READ).contains(k))) {
            throw new AccessDeniedException("Unavailable");
        }
        var board = corrections.board(SHOP, null);
        var supply = pages.supply(accounts.merchant(user).materials());
        return new Inbox(queue.items().stream().map(i -> key(user, i.id()))
                .map(k -> row(user, k, detail(user, k), board, supply)).toList(),
                queue.canSync());
    }

    @PostMapping("/sync")
    @Transactional(noRollbackFor = CaseDesk.SyncConflict.class)
    Saved sync(@AuthenticationPrincipal Identity user) {
        cases.sync(feed, user.merchantId(), SHOP);
        return new Saved(true);
    }

    @PostMapping("/{id}")
    Saved change(@AuthenticationPrincipal Identity user, @PathVariable UUID id, @RequestBody Change change) {
        var key = key(user, id);
        var material = accounts.merchant(user).materials();
        if (!cases.canEdit(key)) throw new AccessDeniedException("Unavailable");
        if (change.action() == Operation.CLAIM) assignments.requireClaimant(key);
        else assignments.requireOwner(key);
        var command = new CorrectionDesk.Resolution(change.requestId(), change.version(), change.assignment(),
                change.cycle(), change.pageVersion());
        corrections.handle(key, change.replayAction(), command, () -> apply(user, key, material, change, command));
        // A grant can disappear while waiting for the assignment, product or closure lock.
        // Roll back the whole command, including its replay key, before acknowledging it.
        boolean editable = cases.canEdit(key);
        boolean usesProduct = change.bindsImage()
                || change.action() == Operation.CLOSE && change.pageVersion() > 0;
        if (!editable || (usesProduct && !pages.visible(material))) {
            throw new AccessDeniedException("Unavailable");
        }
        if (change.action() == Operation.END) {
            // A successful END consumes the outcome. Recheck only the handler here,
            // including on a replay, before acknowledging the transaction.
            var current = assignments.get(key);
            new Handling(current.revision(), editable, current.mine()).requireCurrent(change.assignment());
        }
        return new Saved(true);
    }

    private void apply(Identity user, ObjectKey key, ObjectKey material, Change change, CorrectionDesk.Resolution command) {
        // Lock before taking the decision snapshot. A concurrent rollback either wins here or reopens afterwards.
        if (change.action() == Operation.CLOSE && change.pageVersion() > 0) {
            pages.display().lockForDecision(material, MAPPING);
        }
        var board = corrections.board(SHOP, null);
        if (change.action() == Operation.CLOSE) {
            if (change.pageVersion() > 0 && !pages.visible(material)) throw new AccessDeniedException("Unavailable");
            var detail = detail(user, key);
            corrections.resolveCase(SHOP, key.objectId(), command, closedAt -> {
                var supply = pages.supply(material, closedAt);
                if (change.pageVersion() > 0 && supply == null) throw new AccessDeniedException("Unavailable");
                var row = row(user, key, detail, board, supply);
                row.requireCurrent(change);
                return closureReason(row, change);
            });
            return;
        }
        var supply = pages.supply(material);
        if (change.bindsImage() && supply == null) throw new AccessDeniedException("Unavailable");
        var detail = detail(user, key);
        var row = row(user, key, detail, board, supply);
        row.requireCurrent(change);
        switch (change.action()) {
            case CLAIM -> cases.assign(feed, key, material, DemoAccounts.colleague(user), Assignments.Operation.CLAIM,
                    new Assignments.Change(change.requestId(), change.assignment(), Assignments.Reason.HANDOFF));
            case END -> cases.change(feed, key, material, DemoAccounts.colleague(user), new CaseDesk.Command(
                    change.requestId(), detail.version(), change.assignment(), CaseDesk.Kind.END, null, null));
            case LINK, REVIEW -> link(row, change.requestId(), board);
            case SPLIT -> split(row, change.requestId());
            case VERIFY -> verify(row, change.requestId(), board);
        }
    }

    private void link(Row row, UUID request, CorrectionDesk.Board board) {
        var supply = row.supply();
        var due = row.item().due();
        // Reuse an older key only for exactly the same effective period.
        var goal = board.corrections().stream().filter(t -> !t.closed() && MAPPING.equals(t.mapping())
                        && POSITION.slot().equals(t.slotKey())
                        && supply.matches(t.goalKey(), t.targetRev(), t.expectedValue(), t.changedAt()))
                .map(CorrectionDesk.CorrectionView::goalKey).findFirst().orElseGet(supply::key);
        var target = corrections.dispatch(SHOP, new CorrectionDesk.DispatchRequest(request, MAPPING, POSITION.slot(),
                goal, supply.expected(), supply.lot(), null, supply.since(), DemoAccounts.OP, DemoAccounts.OP, due));
        if (!supply.matches(target.goalKey(), target.targetRev(), target.expectedValue(), target.changedAt())) {
            throw new CaseDesk.Conflict();
        }
        String item = "图二上限";
        if (row.picture() != null) {
            var reason = clock.instant() + " · " + DemoAccounts.STAFF.get(row.item().owner()) + " 复核图二 · "
                    + row.picture().basis() + " → " + basis(target);
            corrections.excludeRequirement(SHOP, row.item().id(), row.picture().requirementId(),
                    new CorrectionDesk.ExcludeRequest(request, reason));
            item += " · 复核 " + (row.reviews().size() + 1);
        }
        corrections.addRequirement(SHOP, row.item().id(), new CorrectionDesk.RequirementRequest(request,
                item, ProofKind.DISPLAY_CURRENT, true, target.id(), DemoAccounts.OP, DemoAccounts.OP, due));
        if (row.picture() == null) requireCommunication(row);
    }

    private void requireCommunication(Row row) {
        corrections.addRequirement(SHOP, row.item().id(), new CorrectionDesk.RequirementRequest(UUID.randomUUID(),
                "原工单沟通", ProofKind.COMMUNICATION, true, null, null, null, row.item().due()));
    }

    private void split(Row row, UUID request) {
        if (row.supplement() == null) throw new CaseDesk.Conflict();
        if (row.shipping()) return;
        if (row.picture() == null) requireCommunication(row);
        UUID id = row.item().id();
        corrections.addRequirement(SHOP, id, new CorrectionDesk.RequirementRequest(request,
                "核实错发", ProofKind.MISSHIP, true, null, null, null, row.item().due()));
        if (row.picture() == null) return;
        corrections.excludeRequirement(SHOP, id, row.picture().requirementId(),
                new CorrectionDesk.ExcludeRequest(request, row.supplement() + "，该行另查错发"));
    }

    private void verify(Row row, UUID request, CorrectionDesk.Board board) {
        if (!row.shipping()) throw new CaseDesk.Conflict();
        if (row.verified()) return;
        if (!row.canVerify()) throw new CaseDesk.Conflict();
        var state = board.cases().stream().filter(c -> c.caseId().equals(row.item().id()))
                .findFirst().orElseThrow(CaseDesk.Conflict::new);
        var misship = requirement(state, ProofKind.MISSHIP);
        if (misship == null || misship.storedStatus() != RequirementStatus.OPEN) throw new CaseDesk.Conflict();
        corrections.verifyMisship(SHOP, row.item().id(), misship.requirementId(),
                new CorrectionDesk.VerifyMisshipRequest(request, row.supplement() + "，已核实错发，未承诺补发"));
    }

    private String closureReason(Row row, Change change) {
        if (!row.canClose()) throw new CaseDesk.Conflict();
        String basis = row.supplement();
        if (row.picture() != null) {
            var page = row.picture();
            if (change.pageVersion() == 0 || change.pageVersion() != page.version()) throw new CaseDesk.Conflict();
            basis = row.label() + " · " + row.labelLot() + " · 供货 v" + row.supply().version()
                    + " · " + row.supply().since() + " 起 · " + MAPPING + " / " + page.slot() + " v" + page.version()
                    + " · 实见 " + page.value() + " · " + page.asOf() + " · 实见登记人 " + page.owner();
        } else if (change.pageVersion() != 0) {
            throw new CaseDesk.Conflict();
        }
        return row.result() + " · " + basis;
    }

    @ExceptionHandler({CaseDesk.Conflict.class, CorrectionDesk.Conflict.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
