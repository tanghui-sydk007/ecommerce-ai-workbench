package io.github.aiops.workbench.demo;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.cases.CorrectionDesk.CaseClosureView;
import io.github.aiops.workbench.cases.CorrectionRules.ClosureResult;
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
    enum Operation { LINK, END, SPLIT, VERIFY, CLOSE }
    record Change(UUID requestId, Operation action, long version, long assignment, int cycle, long pageVersion) {
        Change {
            if (requestId == null || action == null || version < 0 || assignment < 1 || cycle < 0 || pageVersion < 0) {
                throw new IllegalArgumentException();
            }
        }
    }

    record Picture(UUID id, String slot, String region, String expected, DisplayState state, String value,
                   Instant asOf, long version, String reference, int linked, String owner, Instant due) {}
    record Row(CaseDesk.Item item, String line, String excerpt, String label, String result, long version,
               long assignment, Picture picture, String supplement, String excluded, boolean verified,
               boolean canEnd, boolean canClose, List<CorrectionDesk.ClosureView> history, boolean closed, int reopened) {}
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
            corrections.recheckDisplay(SHOP, MAPPING, POSITION.slot(), GOAL, event.version());
        }
    }

    private ObjectKey key(Identity user, UUID id) {
        return feed.inbox(user.merchantId()).stream().filter(k -> k.objectId().equals(id))
                .findFirst().orElseThrow(() -> new AccessDeniedException("Unavailable"));
    }

    private static RequirementState requirement(CaseClosureView state, ProofKind kind) {
        return state.requirements().stream().filter(r -> r.proofKind() == kind).findFirst().orElse(null);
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

    private Row row(Identity user, ObjectKey key, CorrectionDesk.Board board, UsDisplay.Observation observation) {
        var material = accounts.merchant(user).materials();
        var d = cases.detail(feed, key, material, DemoAccounts.colleague(user));
        var state = board.cases().stream().filter(c -> c.caseId().equals(key.objectId()))
                .findFirst().orElseThrow(CaseDesk.Conflict::new);
        var image = requirement(state, ProofKind.DISPLAY_CURRENT);
        var misship = requirement(state, ProofKind.MISSHIP);
        var label = d.label();
        boolean confirmed = label != null && "B".equals(label.edition()) && "LOT-2".equals(label.lot())
                && MAPPING.equals(label.mapping());
        String excluded = image == null ? null : image.excludedReason();
        String slip = supplement(key, d);
        boolean verified = misship != null && misship.satisfied() && slip != null;
        Picture picture = null;
        if (image != null && excluded == null) {
            var target = board.corrections().stream().filter(c -> c.id().equals(image.correctionId()))
                    .findFirst().orElseThrow(CaseDesk.Conflict::new);
            var status = target.status();
            if (!observation.status().equals(status)) throw new CaseDesk.Conflict();
            picture = new Picture(target.id(), target.slotKey(), POSITION.region(), target.expectedValue(),
                    status.currentDisplay(), status.latestValue(), status.asOf(), observation.version(),
                    observation.reference(), target.linkedCaseCount(),
                    DemoAccounts.STAFF.get(target.ownerId()), target.dueAt());
        }
        boolean canClose = !state.closed() && !d.conflict() && d.item().mine() && state.eligibility().canResolve()
                && state.communicationEnded() && (excluded == null ? confirmed && picture != null : verified);
        String result = d.history().stream().filter(a -> a.kind() == CaseDesk.Kind.END)
                .map(CaseDesk.Activity::ref).findFirst().orElse(null);
        return new Row(d.item(), d.line(), d.mail().getFirst().excerpt(), confirmed ? label.proof().reference() : null,
                result, d.version(), d.assignment(), picture, slip, excluded, verified, d.outcomeAvailable(), canClose,
                state.closures(), state.closed(), state.reopenCount());
    }

    @GetMapping
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    Inbox read(@AuthenticationPrincipal Identity user) {
        var queue = cases.queue(feed, user.merchantId(), SHOP);
        if (queue.counts() == null || feed.inbox(user.merchantId()).stream().noneMatch(k ->
                access.visible(k.workspace(), Field.ORIGINAL, Action.READ).contains(k)
                        && access.visible(k.workspace(), Field.SUMMARY, Action.READ).contains(k))) {
            throw new AccessDeniedException("Unavailable");
        }
        var board = corrections.board(SHOP, null);
        var observation = pages.observation(accounts.merchant(user).materials());
        return new Inbox(queue.items().stream().map(i -> row(user, key(user, i.id()), board, observation)).toList(),
                queue.canSync());
    }

    @PostMapping("/sync")
    Saved sync(@AuthenticationPrincipal Identity user) {
        cases.sync(feed, user.merchantId(), SHOP);
        return new Saved(true);
    }

    @PostMapping("/{id}")
    Saved change(@AuthenticationPrincipal Identity user, @PathVariable UUID id, @RequestBody Change change) {
        var key = key(user, id);
        access.require(key, Field.ORIGINAL, Action.READ);
        access.require(key, Field.ORIGINAL, Action.EDIT);
        access.require(key, Field.SUMMARY, Action.EDIT);
        assignments.requireOwner(key);
        var material = accounts.merchant(user).materials();
        if (change.action() == Operation.END) {
            cases.change(feed, key, material, DemoAccounts.colleague(user), new CaseDesk.Command(change.requestId(),
                    change.version(), change.assignment(), CaseDesk.Kind.END, null, null));
            return new Saved(true);
        }
        // Lock before taking the decision snapshot. A concurrent rollback either wins here or reopens afterwards.
        if (change.action() == Operation.CLOSE && change.pageVersion() > 0) {
            pages.display().lockForDecision(material, MAPPING);
        }
        var board = corrections.board(SHOP, null);
        var row = row(user, key, board, pages.observation(material));
        if (row.version() != change.version() || row.assignment() != change.assignment()) throw new CaseDesk.Conflict();
        switch (change.action()) {
            case LINK -> link(row, change.requestId());
            case SPLIT -> split(row, change.requestId());
            case VERIFY -> verify(row, change.requestId(), board);
            case CLOSE -> close(row, change);
            default -> throw new IllegalArgumentException();
        }
        return new Saved(true);
    }

    private void link(Row row, UUID request) {
        if (row.picture() != null || row.excluded() != null) return;
        var due = row.item().due();
        var target = corrections.dispatch(SHOP, new CorrectionDesk.DispatchRequest(request, MAPPING, POSITION.slot(),
                GOAL, EXPECTED, "LOT-2", null, UsInbox.SWITCH.toInstant(), DemoAccounts.OP, DemoAccounts.OP, due));
        corrections.addRequirement(SHOP, row.item().id(), new CorrectionDesk.RequirementRequest(request,
                "图二上限", ProofKind.DISPLAY_CURRENT, true, target.id(), DemoAccounts.OP, DemoAccounts.OP, due));
        corrections.addRequirement(SHOP, row.item().id(), new CorrectionDesk.RequirementRequest(UUID.randomUUID(),
                "原工单沟通", ProofKind.COMMUNICATION, true, null, null, null, due));
    }

    private void split(Row row, UUID request) {
        if (row.supplement() == null) throw new CaseDesk.Conflict();
        if (row.excluded() != null) return;
        if (row.picture() == null) throw new CaseDesk.Conflict();
        UUID id = row.item().id();
        var updated = corrections.addRequirement(SHOP, id, new CorrectionDesk.RequirementRequest(request,
                "核实错发", ProofKind.MISSHIP, true, null, null, null, row.item().due()));
        var image = Objects.requireNonNull(requirement(updated, ProofKind.DISPLAY_CURRENT));
        corrections.excludeRequirement(SHOP, id, image.requirementId(),
                new CorrectionDesk.ExcludeRequest(request, row.supplement() + "，该行另查错发"));
    }

    private void verify(Row row, UUID request, CorrectionDesk.Board board) {
        if (row.supplement() == null || row.excluded() == null) throw new CaseDesk.Conflict();
        if (row.verified()) return;
        var state = board.cases().stream().filter(c -> c.caseId().equals(row.item().id()))
                .findFirst().orElseThrow(CaseDesk.Conflict::new);
        var misship = requirement(state, ProofKind.MISSHIP);
        if (misship == null || misship.storedStatus() != RequirementStatus.OPEN) throw new CaseDesk.Conflict();
        corrections.verifyMisship(SHOP, row.item().id(), misship.requirementId(),
                new CorrectionDesk.VerifyMisshipRequest(request, row.supplement() + "，已核实错发，未承诺补发"));
    }

    private void close(Row row, Change change) {
        // Only the original request can replay a closed cycle. CorrectionDesk verifies its digest.
        int cycle = row.history().size() - (row.closed() ? 1 : 0);
        if ((!row.closed() && !row.canClose()) || change.cycle() != cycle) throw new CaseDesk.Conflict();
        String basis = row.supplement();
        if (row.picture() != null) {
            var page = row.picture();
            if (change.pageVersion() == 0 || change.pageVersion() != page.version()) throw new CaseDesk.Conflict();
            basis = row.label() + " · " + MAPPING + " / " + page.slot() + " v" + page.version()
                    + " · 实见 " + page.value() + " · " + page.asOf();
        }
        corrections.closeCase(SHOP, row.item().id(), new CorrectionDesk.CloseRequest(change.requestId(),
                ClosureResult.RESOLVED, row.result() + " · " + basis, null, null));
    }

    @ExceptionHandler({CaseDesk.Conflict.class, CorrectionDesk.Conflict.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
