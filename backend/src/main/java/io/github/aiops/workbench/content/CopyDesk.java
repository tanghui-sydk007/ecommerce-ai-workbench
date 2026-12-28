package io.github.aiops.workbench.content;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.aiops.workbench.content.CopyRules.Basis;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CopyRules.Report;
import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.Catalog.Listing;
import io.github.aiops.workbench.facts.CopyEvidence;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** A listing owns its copy, confirmation and local files. No response edits a saved draft. */
@Lazy
@Service
@Transactional
public class CopyDesk {
    public enum Operation { GENERATE, SAVE, CONFIRM, EXPORT, TIMEOUT, LATE }

    public record Change(UUID requestId, String mapping, long version, Operation operation, Draft draft, UUID runId,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<UUID> specDecisionIds,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Long assignmentRevision) {
        public Change(UUID requestId, String mapping, long version, Operation operation, Draft draft, UUID runId) {
            this(requestId, mapping, version, operation, draft, runId, null, null);
        }

        public Change(UUID requestId, String mapping, long version, Operation operation, Draft draft, UUID runId,
                      List<UUID> specDecisionIds) {
            this(requestId, mapping, version, operation, draft, runId, specDecisionIds, null);
        }

        public Change {
            if (requestId == null || mapping == null || operation == null || version < 0
                    || assignmentRevision != null && (operation != Operation.SAVE || assignmentRevision < 1)
                    || (operation == Operation.SAVE) != (draft != null)
                    || operation != Operation.SAVE && (operation == Operation.LATE) != (runId != null)) {
                throw new IllegalArgumentException("请核对稿件、请求编号和目标站点。");
            }
            if (specDecisionIds != null) {
                if (draft == null || draft.spec().isEmpty() || specDecisionIds.isEmpty() || specDecisionIds.size() > 20
                        || specDecisionIds.stream().anyMatch(id -> id == null)) {
                    throw new IllegalArgumentException("请核对厚度引用。");
                }
                specDecisionIds = specDecisionIds.stream().distinct().sorted().toList();
            }
        }
    }

    public record State(String mapping, long version, long draftVersion, Draft draft, Report report, boolean confirmed,
                        boolean exportReady, List<Run> runs, List<Delivery> deliveries, List<Listing> listings,
                        Report savedReport, boolean requiresReview, boolean canConfirm, String generationBlock) {}
    public record Run(UUID id, String status, Draft draft, Instant at) {}
    public record Delivery(UUID id, long draftVersion, String name, Instant at, boolean available, UUID actorId,
                           List<String> affectedFields, List<UUID> readers, Report report) {}
    public record File(String name, String body) {}
    public static class Conflict extends RuntimeException {}

    private record Event(UUID id, long version, long draftVersion, Operation operation, UUID runId,
                         Draft draft, Report report, String name, Instant at, UUID actorId, List<UUID> stated) {}
    private record View(State state, UUID releaseBasis) {}

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = 'PRODUCT'
                and object_id = :object and mapping = :mapping
            """;

    private final AccessControl access;
    private final Catalog catalog;
    private final CopyEvidence evidence;
    private final Revisions revisions;
    private final Generations generations;
    private final CopyRules rules;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    CopyDesk(AccessControl access, Catalog catalog, CopyEvidence evidence, Revisions revisions, Generations generations,
             CopyRules rules, JdbcClient jdbc, ObjectMapper json, Clock clock) {
        this.access = access;
        this.catalog = catalog;
        this.evidence = evidence;
        this.revisions = revisions;
        this.generations = generations;
        this.rules = rules;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    private static Map<String, Object> key(ObjectKey target, String mapping) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(),
                "object", target.objectId(), "mapping", mapping);
    }

    private static boolean supported(Listing l) {
        return l.sku().equals("CABLE-01") && l.variant().equals("B")
                && (l.mapping().equals("L-US") && l.market().equals("US")
                || l.mapping().equals("L-JP") && l.market().equals("JP"));
    }

    /** A read-only projection of the SAVE requirements. The caller checks current assignment ownership. */
    public List<String> editableShops(ObjectKey target) {
        var editable = access.visible(target.workspace(), Field.SUMMARY, Action.EDIT);
        if (!editable.contains(target)
                || !access.visible(target.workspace(), Field.SUMMARY, Action.READ).contains(target)
                || !access.visible(target.workspace(), Field.ORIGINAL, Action.READ).contains(target)) return List.of();
        return catalog.visible(target).stream().filter(CopyDesk::supported).map(Listing::mapping)
                .filter(mapping -> editable.contains(catalog.scope(target, mapping, Action.READ))).toList();
    }

    private List<Listing> listings(ObjectKey target, boolean limited) {
        var visible = (limited ? evidence.listings(target) : catalog.visible(target)).stream()
                .filter(CopyDesk::supported).toList();
        if (visible.isEmpty()) throw new AccessDeniedException("Unavailable");
        return visible;
    }

    private static void requireListing(List<Listing> visible, String mapping) {
        if (visible.stream().noneMatch(l -> l.mapping().equals(mapping))) throw new AccessDeniedException("Unavailable");
    }

    public CutoverChecklist cutover(ObjectKey target) {
        revisions.lockForRead(target);
        var visible = listings(target, false);
        var now = OffsetDateTime.now(clock);
        return new CutoverChecklist(now, visible.stream().map(listing -> {
            var mapping = listing.mapping();
            var basis = rules.basis(target, mapping, now);
            var events = history(target, mapping);
            var latest = events.stream().filter(e -> e.operation() == Operation.SAVE)
                    .findFirst().orElse(null);
            if (latest == null) return CutoverChecklist.project(basis, 0, null, null, null, false);
            var report = rules.assess(basis, latest.draft(), latest.stated());
            var confirmed = confirmation(events, latest.draftVersion(), report) != null;
            return CutoverChecklist.project(basis, latest.draftVersion(), latest.draft(), latest.report(), report, confirmed);
        }).toList());
    }

    public State read(ObjectKey target, String mapping) {
        revisions.lockForRead(target);
        boolean limited = !access.visible(target.workspace(), Field.ORIGINAL, Action.READ).contains(target);
        var visible = listings(target, limited);
        var selected = mapping == null ? visible.getFirst().mapping() : mapping;
        requireListing(visible, selected);
        if (limited) return review(target, selected, visible);
        var basis = rules.basis(target, selected, OffsetDateTime.now(clock));
        return view(target, selected, visible, basis).state();
    }

    // No privileged lookup under an editor's identity. The database exposes only the latest saved
    // text, its checks and the current approved values for this reviewer's exact listing.
    private State review(ObjectKey target, String mapping, List<Listing> visible) {
        record Check(long version, long saved, Draft draft, Report report, List<UUID> stated) {}
        var checks = jdbc.sql("""
                select version, draft_version, draft, report, stated_decisions from copy_for_review where
                """ + TARGET + " order by version desc").params(key(target, mapping))
                .query((rs, n) -> new Check(rs.getLong("version"), rs.getLong("draft_version"),
                        parse(rs.getString("draft"), Draft.class), parse(rs.getString("report"), Report.class),
                        decisions(rs.getString("stated_decisions")))).list();
        var head = checks.isEmpty() ? new Check(0, 0, null, null, null) : checks.getFirst();
        var saved = checks.stream().filter(c -> c.draft() != null).findFirst().orElse(head);
        var listing = visible.stream().filter(l -> l.mapping().equals(mapping)).findFirst().orElseThrow();
        var current = saved.draft() == null ? null : rules.assessReview(listing, saved.draft(), saved.stated(),
                evidence.terms(target, mapping));
        boolean confirmed = current != null && !current.blocked() && checks.stream()
                .anyMatch(c -> c.draft() == null && current.equals(c.report()));
        return new State(mapping, head.version(), head.saved(), saved.draft(), current, confirmed, false, List.of(),
                List.of(), visible, saved.report(), requiresReview(target, current), true, "当前身份仅可复核本站稿件。");
    }

    private List<UUID> decisions(String stated) {
        return stated == null ? null : List.of(parse(stated, UUID[].class));
    }

    private List<Event> history(ObjectKey target, String mapping) {
        return jdbc.sql("""
                select id, version, draft_version, operation, run_id, draft, report, file_name, created_at, actor_id,
                       stated_decisions
                from copy_action where
                """ + TARGET + " order by version desc").params(key(target, mapping))
                .query((rs, n) -> new Event(rs.getObject("id", UUID.class), rs.getLong("version"),
                        rs.getLong("draft_version"), Operation.valueOf(rs.getString("operation")),
                        rs.getObject("run_id", UUID.class), parse(rs.getString("draft"), Draft.class),
                        parse(rs.getString("report"), Report.class), rs.getString("file_name"),
                        rs.getTimestamp("created_at").toInstant(), rs.getObject("actor_id", UUID.class),
                        decisions(rs.getString("stated_decisions")))).list();
    }

    private <T> T parse(String value, Class<T> type) {
        return value == null ? null : json.readValue(value, type);
    }

    // A report contains the rule version and the precise decisions actually used by each sentence.
    // It excludes lookup time and unrelated future changes to supply or approvals.
    private static UUID confirmation(List<Event> events, long saved, Report current) {
        if (current == null || current.blocked()) return null;
        return events.stream()
                .filter(e -> e.operation() == Operation.CONFIRM && e.draftVersion() == saved && current.equals(e.report()))
                .map(Event::id).findFirst().orElse(null);
    }

    private View view(ObjectKey target, String mapping, List<Listing> visible, Basis basis) {
        var events = history(target, mapping);
        long version = events.isEmpty() ? 0 : events.getFirst().version();
        long saved = events.isEmpty() ? 0 : events.getFirst().draftVersion();
        var drafts = events.stream().filter(e -> e.operation() == Operation.SAVE)
                .collect(Collectors.toMap(Event::draftVersion, e -> e));
        var draft = saved == 0 ? null : drafts.get(saved).draft();
        var savedReport = saved == 0 ? null : drafts.get(saved).report();
        var current = draft == null ? null : rules.assess(basis, draft, drafts.get(saved).stated());

        var confirmation = confirmation(events, saved, current);
        boolean hasFiles = events.stream().anyMatch(e -> e.operation() == Operation.EXPORT);
        var readers = hasFiles ? readers(target, mapping) : Map.<UUID, List<UUID>>of();
        boolean requiresReview = requiresReview(target, current);
        UUID release = confirmation;
        if (release == null && current != null && !current.blocked() && !requiresReview) {
            release = drafts.get(saved).id();
        }
        boolean exportReady = release != null && canExport(target, mapping);
        var delivered = new ArrayList<Delivery>();
        var runs = new ArrayList<Run>();
        var arrived = events.stream().filter(e -> e.operation() == Operation.LATE)
                .map(Event::runId).collect(Collectors.toSet());
        for (var event : events) {
            if (event.operation() == Operation.EXPORT) {
                boolean available = exportReady && event.draftVersion() == saved && event.report().equals(current);
                // Check the exported revision itself, even after a later correction to the working draft.
                var source = drafts.get(event.draftVersion());
                var checked = event.draftVersion() == saved ? current : rules.assess(basis, source.draft(), source.stated());
                var affected = checked.lines().stream().filter(line -> line.status().equals("BLOCK"))
                        .map(CopyRules.Line::field).toList();
                delivered.add(new Delivery(event.id(), event.draftVersion(), event.name(), event.at(), available,
                        event.actorId(), affected, readers.getOrDefault(event.id(), List.of()), event.report()));
            }
            if (event.operation() != Operation.GENERATE && event.operation() != Operation.TIMEOUT) continue;
            if (event.operation() == Operation.TIMEOUT && !arrived.contains(event.id())) {
                runs.add(new Run(event.id(), "TIMEOUT", null, event.at()));
                continue;
            }
            boolean active = event.report().equals(rules.assess(basis, event.draft()));
            String status;
            if (!active) status = "STALE";
            else if (event.operation() == Operation.TIMEOUT) status = "LATE";
            else status = runs.isEmpty() && event.draftVersion() == saved ? "READY" : "STALE";
            runs.add(new Run(event.id(), status, active ? event.draft() : null, event.at()));
        }
        var state = new State(mapping, version, saved, draft, current, confirmation != null, exportReady,
                List.copyOf(runs), List.copyOf(delivered), visible, savedReport, requiresReview,
                canConfirm(target, mapping), rules.generationBlock(basis));
        return new View(state, release);
    }

    private Map<UUID, List<UUID>> readers(ObjectKey target, String mapping) {
        record Reader(UUID file, UUID actor) {}
        return jdbc.sql("select distinct file_id, actor_id from copy_file_access where " + TARGET
                        + " order by file_id, actor_id").params(key(target, mapping))
                .query((rs, n) -> new Reader(rs.getObject("file_id", UUID.class), rs.getObject("actor_id", UUID.class)))
                .list().stream().collect(Collectors.groupingBy(Reader::file,
                        Collectors.mapping(Reader::actor, Collectors.toUnmodifiableList())));
    }

    private boolean canExport(ObjectKey target, String mapping) {
        var allowed = access.visible(target.workspace(), Field.SUMMARY, Action.EXPORT);
        return allowed.contains(target) && allowed.contains(catalog.scope(target, mapping, Action.READ));
    }

    private boolean requiresReview(ObjectKey target, Report current) {
        if (current != null && current.lines().stream().anyMatch(line -> line.status().equals("REVIEW"))) return true;
        return jdbc.sql("select require_human from copy_policy where merchant_id = ?")
                .param(target.merchantId()).query(Boolean.class).optional().orElse(true);
    }

    private boolean canConfirm(ObjectKey target, String mapping) {
        return jdbc.sql("select exists(select 1 from copy_review_scope where " + TARGET + ")")
                .params(key(target, mapping)).query(Boolean.class).single();
    }

    private UUID authorize(ObjectKey target, Change input) {
        if (input.operation() == Operation.CONFIRM) {
            var actor = access.require(target, Field.SUMMARY, Action.READ);
            if (!canConfirm(target, input.mapping())) throw new AccessDeniedException("Unavailable");
            return actor.subjectId();
        }
        var action = input.operation() == Operation.EXPORT ? Action.EXPORT : Action.EDIT;
        catalog.require(target, input.mapping(), action);
        if (input.operation() == Operation.GENERATE || input.operation() == Operation.TIMEOUT) {
            catalog.require(target, input.mapping(), Action.MODEL_INPUT);
            access.require(target, Field.ORIGINAL, Action.MODEL_INPUT);
        }
        return access.require(target, Field.SUMMARY, action).subjectId();
    }

    public State apply(ObjectKey target, Change input) {
        authorize(target, input);
        if (input.operation() == Operation.CONFIRM || input.operation() == Operation.EXPORT) {
            // Exclude edits to the evidence while reviewing. Serialize two reviewers of this listing
            // without granting either one permission to edit the material or the draft.
            revisions.lockForRead(target);
            jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                    .param(target + "/" + input.mapping()).query((rs, n) -> true).single();
        } else {
            revisions.lockForEdit(target);
        }
        var actor = authorize(target, input);
        boolean limited = input.operation() == Operation.CONFIRM
                && !access.visible(target.workspace(), Field.ORIGINAL, Action.READ).contains(target);
        var visible = listings(target, limited);
        requireListing(visible, input.mapping());
        var params = key(target, input.mapping());
        var signature = json.writeValueAsString(input);
        var prior = jdbc.sql("""
                select parameter_digest = sha256(convert_to(:signature, 'UTF8'))
                from copy_action where actor_id = :actor and request_id = :request and
                """ + TARGET).params(params).param("actor", actor).param("request", input.requestId())
                .param("signature", signature).query(Boolean.class).optional();
        if (prior.isPresent()) {
            if (!prior.get()) throw new Conflict();
            return read(target, input.mapping());
        }

        // A cutover can fall between two clock reads. Use the recorded instant for the whole delivery.
        var now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
        var basis = limited ? null : rules.basis(target, input.mapping(), now);
        var view = limited ? new View(review(target, input.mapping(), visible), null)
                : view(target, input.mapping(), visible, basis);
        var state = view.state();
        if (input.version() != state.version()) throw new Conflict();
        long saved = state.draftVersion();
        UUID id = UUID.randomUUID();
        Draft draft = null;
        Report report = null;
        File file = null;
        switch (input.operation()) {
            case GENERATE, TIMEOUT -> {
                draft = rules.generate(basis);
                report = rules.assess(basis, draft);
                if (report.blocked()) throw new Conflict();
                var evidence = report.lines().stream().flatMap(line -> line.refs().stream())
                        .map(CopyRules.Reference::evidenceRevision).distinct().sorted().toList();
                generations.recordCopy(target, id, evidence, saved, input.operation() == Operation.TIMEOUT);
            }
            case SAVE -> {
                draft = input.draft();
                if (input.runId() != null) {
                    var candidate = run(state, input.runId(), "READY").draft();
                    if (!usesCandidate(draft, candidate)) throw new Conflict();
                }
                report = rules.assess(basis, draft, input.specDecisionIds());
                saved++;
            }
            case LATE -> run(state, input.runId(), "TIMEOUT");
            case CONFIRM -> {
                if (state.report() == null || state.report().blocked()) throw new Conflict();
                report = state.report();
            }
            case EXPORT -> {
                if (view.releaseBasis() == null) throw new Conflict();
                if (!state.exportReady()) throw new AccessDeniedException("Unavailable");
                report = state.report();
                file = render(state, now);
            }
        }

        jdbc.sql("""
                insert into copy_action (merchant_id, store_id, workspace, object_id, mapping, version, id,
                    actor_id, request_id, parameter_digest, operation, draft_version, run_id, draft, report,
                    release_basis_id, file_name, file_body, created_at, stated_decisions)
                values (:merchant, :store, 'PRODUCT', :object, :mapping, :version, :id,
                    :actor, :request, sha256(convert_to(:signature, 'UTF8')), :op, :saved, :run,
                    cast(:draft as jsonb), cast(:report as jsonb), :release, :name, :body, :at, cast(:stated as jsonb))
                """).params(params).param("version", state.version() + 1).param("id", id)
                .param("actor", actor).param("request", input.requestId()).param("signature", signature)
                .param("op", input.operation().name()).param("saved", saved).param("run", input.runId())
                .param("draft", draft == null ? null : json.writeValueAsString(draft))
                .param("report", report == null ? null : json.writeValueAsString(report))
                .param("release", file == null ? null : view.releaseBasis())
                .param("stated", input.specDecisionIds() == null ? null : json.writeValueAsString(input.specDecisionIds()))
                .param("name", file == null ? null : file.name()).param("body", file == null ? null : file.body())
                .param("at", now).update();
        if (report != null) references(params, id, report);
        return limited ? review(target, input.mapping(), visible) : view(target, input.mapping(), visible, basis).state();
    }

    private static Run run(State state, UUID id, String expected) {
        return state.runs().stream().filter(r -> r.id().equals(id) && r.status().equals(expected))
                .findFirst().orElseThrow(Conflict::new);
    }

    private static boolean usesCandidate(Draft draft, Draft candidate) {
        return draft.title().equals(candidate.title())
                || !draft.feature().isBlank() && draft.feature().equals(candidate.feature())
                || !draft.spec().isBlank() && draft.spec().equals(candidate.spec())
                || !draft.condition().isBlank() && draft.condition().equals(candidate.condition());
    }

    private void references(Map<String, Object> params, UUID id, Report report) {
        for (var line : report.lines()) {
            for (var ref : line.refs()) {
                jdbc.sql("""
                        insert into copy_reference (merchant_id, store_id, workspace, object_id, mapping,
                            action_id, slot, decision_id)
                        values (:merchant, :store, 'PRODUCT', :object, :mapping, :id, :field, :decision)
                        """).params(params).param("id", id).param("field", line.field())
                        .param("decision", ref.decisionId()).update();
            }
        }
    }

    private static File render(State state, OffsetDateTime at) {
        String locale = state.mapping().equals("L-JP") ? "ja-JP" : "en-US";
        var draft = state.draft();
        var body = Stream.of(draft.title(), draft.feature(), draft.spec(), draft.condition())
                .filter(s -> !s.isBlank()).collect(Collectors.joining("\n"));
        var name = state.mapping() + "-" + locale + "-v" + state.draftVersion() + "-" + (state.version() + 1) + ".txt";
        return new File(name, "仅供人工转录\n目标 " + state.mapping() + " · " + locale
                + "\n稿件版本 v" + state.draftVersion() + "\n生成时间 " + at + "\n\n" + body + "\n");
    }

    public File download(ObjectKey target, String mapping, UUID id) {
        catalog.require(target, mapping, Action.EXPORT);
        var state = read(target, mapping);
        catalog.require(target, mapping, Action.EXPORT);
        if (state.deliveries().stream().noneMatch(item -> item.id().equals(id) && item.available())) {
            throw new Conflict();
        }
        var file = jdbc.sql("select file_name, file_body from copy_action where id = :id and operation = 'EXPORT' and "
                        + TARGET).params(key(target, mapping)).param("id", id)
                .query((rs, n) -> new File(rs.getString(1), rs.getString(2))).optional().orElseThrow(Conflict::new);
        var reader = access.require(target, Field.SUMMARY, Action.EXPORT);
        jdbc.sql("""
                insert into copy_file_access (merchant_id, store_id, workspace, object_id, mapping, file_id, actor_id)
                values (:merchant, :store, 'PRODUCT', :object, :mapping, :id, :actor)
                """).params(key(target, mapping)).param("id", id).param("actor", reader.subjectId()).update();
        return file;
    }
}
