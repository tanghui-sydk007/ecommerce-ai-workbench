package io.github.aiops.workbench.cases;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Lazy
@Service
@Transactional
public class CaseDesk {
    public enum Kind { LABEL, DRAFT, ADOPT, DISCARD, RECEIPT, END, DEADLINE }
    public record Command(UUID requestId, long version, long assignment, Kind kind, String draft, String basis) {
        public Command {
            if (requestId == null || version < 0 || assignment < 1 || kind == null
                    || (kind == Kind.DRAFT || kind == Kind.ADOPT) != (draft != null)
                    || (draft == null) != (basis == null)) throw new IllegalArgumentException();
        }
    }
    public static class Conflict extends RuntimeException {}
    public record Item(UUID id, String ticket, String order, String edition, Instant due, int messages,
                       UUID owner, boolean mine, boolean canClaim, boolean ended) {}
    public record Queue(CaseRules.Counts counts, List<Item> items, boolean canSync) {}
    public record Match(String name, Policy.Event event, OffsetDateTime at, Policy.Rule rule) {}
    public record Activity(long revision, UUID actor, Kind kind, String ref, Instant observed, Instant due,
                           Instant at, String draft, boolean stale) {}
    public record Detail(Item item, String source, String line, String zone, String deadlineRef,
                         Instant originalDue, String originalDeadlineRef, String correctionReason,
                         long version, long assignment, boolean canTransfer, List<Assignments.Event> handoffs,
                         Map<Long, String> missingAtHandoff,
                         List<Mail> mail, Label label, List<Match> policies, CaseIntake.Result intake,
                         CaseAdvice.Finding advice, List<Activity> history, String attachment,
                         boolean canDownload, boolean canExport, boolean canModel, boolean conflict, boolean receiptAvailable) {}

    private final CaseStore store;
    private final Assignments assignments;
    private final AccessControl access;
    private final CaseAdvice advice;

    CaseDesk(CaseStore store, Assignments assignments, AccessControl access, CaseAdvice advice) {
        this.store = store;
        this.assignments = assignments;
        this.access = access;
        this.advice = advice;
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

    public Queue sync(CaseFeed feed, UUID merchant, UUID shop) {
        var keys = feed.inbox(merchant).stream().filter(k -> shop.equals(k.storeId()) && syncable(k)).toList();
        if (keys.isEmpty()) throw denied();
        for (var key : keys) store.ingest(key, feed.ticket(key));
        return queue(feed, merchant, shop);
    }

    private Item item(CaseStore.Row row, Assignments.Task task) {
        return new Item(row.objectId(), row.ticket(), row.orderRef(), row.edition(), row.dueAt(), row.messages(),
                task.ownerId(), task.mine(), task.canClaim(), row.ended());
    }

    public Queue queue(CaseFeed feed, UUID merchant, UUID shop) {
        var allowed = access.visible(Workspace.CASE, Field.ORIGINAL, Action.READ);
        if (allowed.stream().noneMatch(k -> shop.equals(k.storeId()) && merchant.equals(k.merchantId()) && authorized(k, Field.SUMMARY, Action.READ))) {
            return new Queue(null, List.of(), false);
        }
        var tasks = assignments.visible().stream().filter(t -> t.target().workspace() == Workspace.CASE
                && shop.equals(t.target().storeId())).collect(Collectors.toMap(t -> t.target().objectId(), Function.identity()));
        var items = store.rows(shop).stream().filter(r -> tasks.containsKey(r.objectId()))
                .map(r -> item(r, tasks.get(r.objectId()))).toList();
        return new Queue(CaseRules.count(store.scopes(shop)), items,
                feed.inbox(merchant).stream().anyMatch(k -> shop.equals(k.storeId()) && syncable(k)));
    }

    private static OffsetDateTime zoned(Instant value, String zone) {
        return value == null ? null : value.atZone(ZoneId.of(zone)).toOffsetDateTime();
    }

    private Match lookup(Provision provision, String market, CaseStore.Row row) {
        var order = zoned(row.orderedAt(), row.sourceZone());
        var applied = zoned(row.appliedAt(), row.sourceZone());
        var rule = Policy.select(market, provision.revisions(), order, applied);
        var event = rule == null ? Policy.Event.UNKNOWN : rule.event();
        var at = switch (event) {
            case ORDER -> order;
            case APPLICATION -> applied;
            case UNKNOWN -> null;
        };
        return new Match(provision.name(), event, at, rule);
    }

    private static Label confirmed(Ticket source, CaseStore.Row row, Label label) {
        if (!CaseStore.matches(source, label) || !Objects.equals(row.edition(), label.edition())
                || !Objects.equals(row.orderRef(), label.order()) || !Objects.equals(row.lineRef(), label.line())) {
            return null;
        }
        return label;
    }

    private static Ticket source(CaseFeed feed, ObjectKey key, CaseStore.Row row) {
        var source = feed.ticket(key);
        if (!source.ticket().equals(row.ticket()) || !source.source().equals(row.source())) throw denied();
        return source;
    }

    private boolean modelAllowed(ObjectKey key) {
        return authorized(key, Field.ORIGINAL, Action.MODEL_INPUT) && authorized(key, Field.SUMMARY, Action.MODEL_INPUT);
    }

    public Detail detail(CaseFeed feed, ObjectKey key, ObjectKey ledger, UUID peer) {
        if (key.workspace() != Workspace.CASE || !key.merchantId().equals(ledger.merchantId())) throw denied();
        var task = assignments.get(key);
        var row = store.read(key);
        var source = source(feed, key, row);
        var mail = store.mail(key);
        var history = store.history(key);
        var label = confirmed(source, row, source.initialLabel() == null && row.edition() != null
                ? feed.label(key) : source.initialLabel());
        boolean model = modelAllowed(key);
        var intake = model ? CaseIntake.extract(mail, row.lineRef() != null, label != null) : null;
        var finding = advice.check(ledger, feed, row, label, intake);
        var events = history.stream().map(e -> {
            boolean stale = e.draft() != null && !Objects.equals(e.basis(), finding.basis());
            return new Activity(e.revision(), e.actorId(), e.kind(), e.sourceRef(), e.observedAt(), e.dueAt(),
                    e.createdAt(), stale ? null : e.draft(), stale);
        }).toList();
        var policies = feed.policies(source.market()).stream().map(p -> lookup(p, source.market(), row)).toList();
        var attachment = authorized(key, Field.ATTACHMENT, Action.READ) ? checked(feed.attachment(key), row) : null;
        var correction = row.deadlineRef().equals(source.initial().proof().reference()) ? null : feed.correction(key);
        var receipt = feed.receipt(key);
        return new Detail(item(row, task), row.source(), row.lineRef(), row.sourceZone(), row.deadlineRef(),
                task.dueAt(), source.initial().proof().reference(), correction == null ? null : correction.reason(),
                row.revision(), task.revision(), assignments.canReceive(key, peer), assignments.history(key), store.missing(key),
                mail, label, policies, intake, finding, events, attachment == null ? null : attachment.filename(),
                attachment != null && authorized(key, Field.ATTACHMENT, Action.EXPORT),
                authorized(key, Field.ORIGINAL, Action.EXPORT), model, row.conflict(), valid(receipt, row.ticket()));
    }
    private static boolean valid(Evidence proof, String ticket) {
        return proof != null && ticket.equals(proof.ticket()) && proof.observed() != null
                && proof.reference() != null && !proof.reference().isBlank();
    }

    public Detail change(CaseFeed feed, ObjectKey key, ObjectKey ledger, UUID peer, Command change) {
        assignments.requireOwner(key);
        var actor = access.require(key, Field.ORIGINAL, Action.READ).subjectId();
        if (store.replay(key, actor, change)) return detail(feed, key, ledger, peer);
        var state = detail(feed, key, ledger, peer);
        if (state.version() != change.version() || state.assignment() != change.assignment()) throw new Conflict();
        var source = feed.ticket(key);
        String edition = null;
        Evidence proof = null;
        OffsetDateTime due = null;
        switch (change.kind()) {
            case DRAFT, ADOPT -> {
                if (state.item().ended() || !Objects.equals(change.basis(), state.advice().basis())) throw new Conflict();
                if (!CaseRules.publishable(change.draft(), state.advice().publicText())) throw new IllegalArgumentException();
            }
            case DISCARD -> {
                if (state.item().ended() || state.history().stream().noneMatch(e -> e.kind() == Kind.DRAFT)) {
                    throw new Conflict();
                }
            }
            case LABEL -> {
                var label = feed.label(key);
                if (state.item().edition() != null || !CaseStore.matches(source, label)
                        || !Objects.equals(state.line(), label.line()) || !Objects.equals(state.item().order(), label.order())) {
                    throw new Conflict();
                }
                proof = label.proof();
                edition = label.edition();
            }
            case RECEIPT -> proof = feed.receipt(key);
            case END -> proof = feed.outcome(key);
            case DEADLINE -> {
                var correction = feed.correction(key);
                if (correction == null || correction.due() == null || correction.reason().isBlank()) throw new Conflict();
                proof = correction.proof();
                due = correction.due();
            }
        }
        if (change.kind() != Kind.DRAFT && change.kind() != Kind.ADOPT && change.kind() != Kind.DISCARD
                && !valid(proof, state.item().ticket())) throw new Conflict();
        store.append(key, actor, change, change.basis(), proof, due, edition);
        return detail(feed, key, ledger, peer);
    }

    public void assign(ObjectKey key, UUID peer, Assignments.Operation operation, Assignments.Change change) {
        store.read(key);
        long revision = switch (operation) {
            case CLAIM -> assignments.claim(key, change);
            case RELEASE -> assignments.release(key, change);
            case TRANSFER -> assignments.transfer(key, peer, change);
            default -> throw new IllegalArgumentException();
        };
        // Keep this snapshot on the assignment revision, even after subsequent source updates.
        var row = store.readForHandoff(key);
        store.handoff(key, revision, handoffStatus(key, row));
    }

    private String handoffStatus(ObjectKey key, CaseStore.Row row) {
        if (row.conflict()) return "核对来源冲突";
        if (row.lineRef() == null) return "核对订单行";
        if (row.edition() == null) return "补实物款式与批次标签";
        if (row.ended()) return "沟通已结束";
        if (!modelAllowed(key)) return "转人工核对来信缺项";
        var intake = CaseIntake.extract(store.mail(key), true, true);
        return intake.missing().isEmpty() ? "核对原工单结果" : intake.missing();
    }

    private static Attachment checked(Attachment attachment, CaseStore.Row row) {
        if (attachment == null || !row.ticket().equals(attachment.ticket())) throw denied();
        return attachment;
    }

    public Attachment download(CaseFeed feed, ObjectKey key) {
        var row = store.read(key);
        access.require(key, Field.ATTACHMENT, Action.READ);
        access.require(key, Field.ATTACHMENT, Action.EXPORT);
        return checked(feed.attachment(key), row);
    }

    public String export(ObjectKey key) {
        var row = store.read(key);
        access.require(key, Field.ORIGINAL, Action.EXPORT);
        return row.source() + " · " + row.ticket() + "\n" + String.join("\n", store.mail(key).stream()
                .map(m -> m.message() + " v" + m.revision() + " · " + m.excerpt()).toList());
    }

    public CaseIntake.Result extract(ObjectKey key) {
        var row = store.read(key);
        if (!modelAllowed(key)) throw denied();
        return CaseIntake.extract(store.mail(key), row.lineRef() != null, row.edition() != null);
    }
}
