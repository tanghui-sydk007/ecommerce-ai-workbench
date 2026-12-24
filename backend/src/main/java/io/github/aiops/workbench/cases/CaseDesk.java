package io.github.aiops.workbench.cases;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseFeed.*;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Lazy
@Service
@Transactional
public class CaseDesk {
    private static final Logger AUDIT = LoggerFactory.getLogger(CaseDesk.class);
    public enum Kind { LABEL, DRAFT, ADOPT, DISCARD, RECEIPT, END, DEADLINE }
    public record Command(UUID requestId, long version, long assignment, Kind kind, String draft, String basis) {
        public Command {
            if (requestId == null || version < 0 || assignment < 1 || kind == null
                    || (kind == Kind.DRAFT || kind == Kind.ADOPT) != (draft != null)
                    || (draft == null) != (basis == null)) throw new IllegalArgumentException();
        }
    }
    enum Problem { SOURCE, MESSAGE_TIME, MESSAGE_CONTENT }
    public static class Conflict extends RuntimeException {
        private final Problem problem;
        public Conflict() { this(Problem.SOURCE); }
        Conflict(Problem problem) { this.problem = problem; }
    }
    public static final class SyncConflict extends Conflict {}
    public record Item(UUID id, String ticket, String order, String edition, Instant due, int messages,
                       UUID owner, boolean mine, boolean canClaim, boolean ended) {}
    public record Queue(CaseRules.Counts counts, List<Item> items, boolean canSync) {}
    public record Match(String name, Policy.Event event, OffsetDateTime at, Policy.Rule rule,
                        boolean timeDisputed, boolean noCoverage) {}
    public record Activity(long revision, UUID actor, Kind kind, String ref, Instant observed, Instant due,
                           Instant at, String draft, boolean stale) {}
    public record Detail(Item item, String source, String line, int lineCount, String zone, String deadlineRef,
                         Instant originalDue, String originalDeadlineRef, String correctionReason,
                         boolean correctionAvailable, long version, long assignment, boolean canTransfer,
                         List<Assignments.Event> handoffs,
                         Map<Long, String> missingAtHandoff,
                         List<Mail> mail, Label label, boolean labelChanged, List<Match> policies, CaseIntake.Result intake,
                         CaseAdvice.Finding advice, List<Activity> history, String attachment,
                         boolean canDownload, boolean canExport, boolean canModel, boolean conflict, boolean receiptAvailable,
                         boolean outcomeAvailable) {}

    private final CaseStore store;
    private final Assignments assignments;
    private final AccessControl access;
    private final CaseAdvice advice;
    private final Clock clock;

    CaseDesk(CaseStore store, Assignments assignments, AccessControl access, CaseAdvice advice, Clock clock) {
        this.store = store;
        this.assignments = assignments;
        this.access = access;
        this.advice = advice;
        this.clock = clock;
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Unavailable");
    }

    private boolean authorized(ObjectKey key, Field field, Action action) {
        return access.visible(Workspace.CASE, field, action).contains(key);
    }

    private boolean syncable(ObjectKey key) {
        return authorized(key, Field.SUMMARY, Action.READ) && authorized(key, Field.SUMMARY, Action.EDIT)
                && authorized(key, Field.ORIGINAL, Action.READ) && authorized(key, Field.ORIGINAL, Action.EDIT);
    }

    @Transactional(noRollbackFor = SyncConflict.class)
    public Queue sync(CaseFeed feed, UUID merchant, UUID shop) {
        // Ticket savepoints release failed writes only. Successful locks live until the batch commits.
        var keys = feed.inbox(merchant).stream().filter(k -> merchant.equals(k.merchantId())
                        && shop.equals(k.storeId()) && k.workspace() == Workspace.CASE && syncable(k))
                .distinct().sorted(Comparator.comparing(ObjectKey::objectId)).toList();
        if (keys.isEmpty()) throw denied();
        boolean disputed = false;
        for (var key : keys) {
            try {
                store.ingest(key, feed);
            } catch (Conflict conflict) {
                // The ticket savepoint has already rolled back. Finish the other authorized tickets.
                AUDIT.warn("case_sync_rejected merchant={} store={} object={} reason={}",
                        merchant, shop, key.objectId(), conflict.problem);
                disputed = true;
            }
        }
        if (disputed) throw new SyncConflict();
        return queue(feed, merchant, shop);
    }

    private Item item(CaseStore.Row row, Assignments.Task task, Label label) {
        return new Item(row.objectId(), row.ticket(), row.orderRef(), label == null ? null : label.edition(),
                row.dueAt(), row.messages(),
                task.ownerId(), task.mine(), task.canClaim(), row.ended());
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Queue queue(CaseFeed feed, UUID merchant, UUID shop) {
        var allowed = access.visible(Workspace.CASE, Field.ORIGINAL, Action.READ);
        if (allowed.stream().noneMatch(k -> shop.equals(k.storeId()) && merchant.equals(k.merchantId()) && authorized(k, Field.SUMMARY, Action.READ))) {
            return new Queue(null, List.of(), false);
        }
        var tasks = assignments.visible().stream().filter(t -> t.target().workspace() == Workspace.CASE
                && shop.equals(t.target().storeId())).collect(Collectors.toMap(t -> t.target().objectId(), Function.identity()));
        var items = store.rows(shop).stream().filter(r -> tasks.containsKey(r.objectId())).map(row -> {
            var task = tasks.get(row.objectId());
            var key = task.target();
            var label = row.edition() == null ? null : store.confirmedLabel(feed, key, source(feed, key, row),
                    row, store.confirmedLine(key, row));
            return item(row, task, label);
        }).toList();
        // Only authorized detail rows may override the synchronized summary, including a now-missing proof.
        var editions = new HashMap<UUID, String>();
        items.forEach(item -> editions.put(item.id(), item.edition()));
        return new Queue(CaseRules.count(store.scopes(shop, editions)), items,
                feed.inbox(merchant).stream().anyMatch(k -> shop.equals(k.storeId()) && syncable(k)));
    }

    private static OffsetDateTime zoned(Instant value, String zone) {
        return value == null ? null : value.atZone(ZoneId.of(zone)).toOffsetDateTime();
    }

    private Match lookup(Provision provision, String market, CaseStore.Row row) {
        var order = row.orderDisputed() || row.orderRef() == null ? null : zoned(row.orderedAt(), row.sourceZone());
        var applied = row.applicationDisputed() ? null : zoned(row.appliedAt(), row.sourceZone());
        var match = Policy.resolve(market, provision.revisions(), order, applied, clock.instant());
        boolean disputed = provision.revisions().stream().filter(r -> market.equals(r.market())).anyMatch(r ->
                r.event() == Policy.Event.ORDER && row.orderDisputed()
                        || r.event() == Policy.Event.APPLICATION && row.applicationDisputed());
        return new Match(provision.name(), match.event(), match.at(), match.rule(), disputed, match.noCoverage());
    }

    private static Ticket source(CaseFeed feed, ObjectKey key, CaseStore.Row row) {
        var source = feed.ticket(key);
        if (!source.ticket().equals(row.ticket()) || !source.source().equals(row.source())) throw denied();
        return source;
    }

    private boolean modelAllowed(ObjectKey key) {
        return authorized(key, Field.ORIGINAL, Action.MODEL_INPUT) && authorized(key, Field.SUMMARY, Action.MODEL_INPUT);
    }

    private static void requireLedger(ObjectKey key, ObjectKey ledger) {
        if (key.workspace() != Workspace.CASE || ledger.workspace() != Workspace.PRODUCT
                || !key.merchantId().equals(ledger.merchantId())) throw denied();
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Detail detail(CaseFeed feed, ObjectKey key, ObjectKey ledger, UUID peer) {
        requireLedger(key, ledger);
        var task = assignments.get(key);
        var row = store.read(key);
        var source = source(feed, key, row);
        boolean disputed = store.disputed(key, source, row);
        var mail = store.mail(key);
        var history = store.history(key);
        var lines = store.lineScope(key, row);
        var line = lines.confirmed();
        var label = store.confirmedLabel(feed, key, source, row, line);
        boolean model = modelAllowed(key);
        var intake = model && !disputed ? extract(mail, lines, label) : null;
        var finding = disputed ? CaseAdvice.pending("工单归属有冲突，请核实客户、订单、市场与订单行")
                : lines.multiple() && !row.conflict() ? CaseAdvice.pending(CaseIntake.MULTIPLE_LINES)
                : advice.check(key, ledger, feed, row, line, label, intake);
        var events = history.stream().map(e -> {
            boolean stale = e.draft() != null && !Objects.equals(e.basis(), finding.basis());
            return new Activity(e.revision(), e.actorId(), e.kind(), e.sourceRef(), e.observedAt(), e.dueAt(),
                    e.createdAt(), stale ? null : e.draft(), stale);
        }).toList();
        List<Match> policies = disputed ? List.of() : feed.policies(row.market()).stream()
                .map(p -> lookup(p, row.market(), row)).toList();
        boolean bound = store.bindsEvidence(key, source, row);
        var attachment = bound && authorized(key, Field.ATTACHMENT, Action.READ) ? feed.attachment(key) : null;
        if (attachment != null) checked(attachment, row);
        boolean conflict = disputed || row.conflict();
        var receipt = conflict || !bound ? null : feed.receipt(key);
        boolean available = valid(receipt, row.ticket()) && events.stream()
                .noneMatch(e -> e.kind() == Kind.RECEIPT && receipt.reference().equals(e.ref()));
        var outcome = conflict || !bound || row.ended() ? null : feed.outcome(key);
        boolean canEnd = valid(outcome, row.ticket()) && events.stream()
                .noneMatch(e -> e.kind() == Kind.END && outcome.reference().equals(e.ref()))
                && mail.stream().noneMatch(m -> m.received().isAfter(outcome.observed()));
        return new Detail(item(row, task, label), row.source(), line, lines.count(), row.sourceZone(), row.deadlineRef(),
                row.originalDue(), row.originalDeadlineRef(), row.correctionReason(),
                bound && !conflict && task.mine() && newerDeadline(feed.correction(key), row), row.revision(), task.revision(),
                assignments.canReceive(key, peer), assignments.history(key), store.missing(key),
                mail, label, !conflict && !lines.multiple() && row.edition() != null && label == null, policies, intake, finding, events,
                attachment == null ? null : attachment.filename(),
                attachment != null && authorized(key, Field.ATTACHMENT, Action.EXPORT),
                authorized(key, Field.ORIGINAL, Action.EXPORT), model, conflict, available, canEnd);
    }
    private boolean valid(Evidence proof, String ticket) {
        return CaseRules.observed(proof, ticket, clock.instant());
    }

    private boolean newerDeadline(Deadline correction, CaseStore.Row row) {
        return correction != null && correction.due() != null && correction.reason() != null
                && !correction.reason().isBlank() && valid(correction.proof(), row.ticket())
                && !correction.proof().reference().equals(row.originalDeadlineRef())
                && !correction.proof().reference().equals(row.deadlineRef())
                && correction.proof().observed().toInstant().isAfter(row.deadlineObservedAt());
    }

    public Detail change(CaseFeed feed, ObjectKey key, ObjectKey ledger, UUID peer, Command change) {
        requireLedger(key, ledger);
        assignments.requireOwner(key);
        var actor = access.require(key, Field.ORIGINAL, Action.READ).subjectId();
        var current = store.lock(key);
        if (store.replay(key, actor, change)) return detail(feed, key, ledger, peer);
        var state = detail(feed, key, ledger, peer);
        if (state.conflict() || state.version() != change.version() || state.assignment() != change.assignment()) {
            throw new Conflict();
        }
        Label label = null;
        Evidence proof = null;
        Deadline correction = null;
        switch (change.kind()) {
            case DRAFT, ADOPT -> {
                if (state.item().ended() || !Objects.equals(change.basis(), state.advice().basis())) throw new Conflict();
                if (!CaseRules.publishable(change.draft(), state.advice().publicText())) throw new IllegalArgumentException();
            }
            case DISCARD -> {
                var latest = state.history().reversed().stream().filter(e -> e.kind() == Kind.DRAFT
                        || e.kind() == Kind.DISCARD || e.kind() == Kind.ADOPT).findFirst().orElseThrow(Conflict::new);
                if (state.item().ended() || latest.kind() != Kind.DRAFT || latest.stale()) throw new Conflict();
            }
            case LABEL -> {
                var source = source(feed, key, current);
                label = feed.label(key);
                if (current.edition() != null || !store.matches(source, label)
                        || !Objects.equals(state.line(), label.line()) || !Objects.equals(state.item().order(), label.order())) {
                    throw new Conflict();
                }
                proof = label.proof();
            }
            case RECEIPT -> proof = feed.receipt(key);
            case END -> proof = feed.outcome(key);
            case DEADLINE -> {
                correction = feed.correction(key);
                if (!newerDeadline(correction, current)) throw new Conflict();
                proof = correction.proof();
            }
        }
        if (change.kind() != Kind.DRAFT && change.kind() != Kind.ADOPT && change.kind() != Kind.DISCARD
                && (!valid(proof, state.item().ticket()) || !store.bindsEvidence(key, source(feed, key, current), current))) {
            throw new Conflict();
        }
        store.append(key, actor, change, change.basis(), proof, correction, label);
        return detail(feed, key, ledger, peer);
    }

    public void assign(CaseFeed feed, ObjectKey key, ObjectKey ledger, UUID peer,
                       Assignments.Operation operation, Assignments.Change change) {
        requireLedger(key, ledger);
        store.read(key);
        long revision = switch (operation) {
            case CLAIM -> assignments.claim(key, change);
            case RELEASE -> assignments.release(key, change);
            case TRANSFER -> assignments.transfer(key, peer, change);
            default -> throw new IllegalArgumentException();
        };
        // Keep this snapshot on the assignment revision, even after subsequent source updates.
        var row = store.lock(key);
        var missing = handoffStatus(feed, key, ledger, row);
        if (row.ended()) missing = missing.isEmpty() ? "沟通已结束" : "沟通已结束，仍需" + missing;
        store.handoff(key, revision, missing.isEmpty() ? "核对原工单结果" : missing);
    }

    private String handoffStatus(CaseFeed feed, ObjectKey key, ObjectKey ledger, CaseStore.Row row) {
        var source = source(feed, key, row);
        if (row.conflict() || store.disputed(key, source, row)) return "核对来源冲突";
        var lines = store.lineScope(key, row);
        if (lines.multiple()) return CaseIntake.MULTIPLE_LINES;
        var line = lines.confirmed();
        if (line == null) return "核对订单行";
        if (!modelAllowed(key)) return "转人工核对来信缺项";
        var label = store.confirmedLabel(feed, key, source, row, line);
        var intake = CaseIntake.extract(store.mail(key), true, label != null);
        if (!intake.missing().isEmpty()) return intake.missing();
        // An approved fit answer does not establish what the buyer saw at purchase.
        return advice.check(key, ledger, feed, row, line, label, intake).next();
    }

    private static Attachment checked(Attachment attachment, CaseStore.Row row) {
        if (attachment == null || !row.ticket().equals(attachment.ticket())) throw denied();
        return attachment;
    }

    public Attachment download(CaseFeed feed, ObjectKey key) {
        var row = store.read(key);
        access.require(key, Field.ATTACHMENT, Action.READ);
        access.require(key, Field.ATTACHMENT, Action.EXPORT);
        if (!store.bindsEvidence(key, source(feed, key, row), row)) throw new Conflict();
        return checked(feed.attachment(key), row);
    }

    public String export(ObjectKey key) {
        var row = store.read(key);
        access.require(key, Field.ORIGINAL, Action.EXPORT);
        return row.source() + " · " + row.ticket() + "\n" + String.join("\n", store.mail(key).stream()
                .map(m -> m.message() + " v" + m.revision() + " · " + m.excerpt()).toList());
    }

    private static CaseIntake.Result extract(List<Mail> mail, CaseStore.LineScope lines, Label label) {
        return lines.multiple() ? CaseIntake.PER_LINE_REVIEW
                : CaseIntake.extract(mail, lines.confirmed() != null, label != null);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public CaseIntake.Result extract(CaseFeed feed, ObjectKey key) {
        var row = store.read(key);
        if (!modelAllowed(key)) throw denied();
        var source = source(feed, key, row);
        if (row.conflict() || store.disputed(key, source, row)) throw new Conflict();
        var lines = store.lineScope(key, row);
        var label = store.confirmedLabel(feed, key, source, row, lines.confirmed());
        return extract(store.mail(key), lines, label);
    }
}
