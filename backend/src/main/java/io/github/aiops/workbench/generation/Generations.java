package io.github.aiops.workbench.generation;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Citation;
import io.github.aiops.workbench.generation.FixedCapability.Proposal;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Shared, fixed-response execution. Only an explicit human save can create a review revision. */
@Lazy
@Service
public class Generations {
    public enum Mode { NORMAL, DISABLED, TIMEOUT }
    public enum LocalTask {
        EXTRACT("fact-extract-v1"), COPY("copy-v1");

        private final String template;
        LocalTask(String template) { this.template = template; }
    }
    public enum Status { READY, DISABLED, PAUSED, NO_BUDGET, UNKNOWN, LATE, STALE }
    public record Run(UUID id, long evidenceRevision, long draftVersion, String template, Status status,
                      String candidate, String evidence, String unresolved, String nextStep,
                      int calls, Integer cost, Instant createdAt) {}
    public record State(long version, String draft, UUID adoptedRunId, List<Run> runs) {}
    public record Trial(UUID id, String template, String proposedVersion, long evidenceRevision, Status status,
                        String candidate, int simulatedUnits, Instant startedAt, Instant finishedAt) {}

    public static class Conflict extends RuntimeException {
        Conflict(String message) {
            super(message);
        }
    }

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = :workspace and object_id = :object
            """;

    private final AccessControl access;
    private final Revisions revisions;
    private final GenerationRateLimit rate;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    Generations(AccessControl access, Revisions revisions, GenerationRateLimit rate,
                JdbcClient jdbc, TransactionTemplate transaction) {
        this.access = access;
        this.revisions = revisions;
        this.rate = rate;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    private static Map<String, Object> key(ObjectKey target) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(),
                "workspace", target.workspace().name(), "object", target.objectId());
    }

    private UUID lock(ObjectKey target) {
        if (revisions.lockForEdit(target) == 0) throw new Conflict("Object unavailable");
        // Recheck the current grants after waiting for the evidence lock.
        access.require(target, Field.SUMMARY, Action.READ);
        access.require(target, Field.ORIGINAL, Action.READ);
        return access.require(target, Field.SUMMARY, Action.EDIT).subjectId();
    }

    private Citation checkedInput(ObjectKey target, long revision) {
        var capability = FixedCapability.forWorkspace(target.workspace());
        var input = revisions.forModel(target, revision);
        capability.check(target, capability.template, input, capability.excerpt());
        return input;
    }

    @Transactional
    public State read(ObjectKey target) {
        long current = revisions.lockForRead(target);
        // These two synthetic documents are both owned by the target itself.
        access.require(target, Field.ORIGINAL, Action.READ);
        var review = jdbc.sql("select version, draft, adopted_run_id from generation_review where "
                        + TARGET + " order by version desc limit 1")
                .params(key(target)).query((rs, n) -> new State(rs.getLong("version"), rs.getString("draft"),
                        rs.getObject("adopted_run_id", UUID.class), List.of()))
                .optional().orElse(new State(0, "", null, List.of()));
        var capability = FixedCapability.forWorkspace(target.workspace());
        var runs = jdbc.sql("""
                select j.*, a.status, a.cost, a.candidate, a.budget_day is not null as sent,
                       row_number() over (partition by a.status order by j.job_no desc) as priority
                from generation_job j join generation_attempt a on j.merchant_id = a.merchant_id and j.id = a.job_id
                where j.merchant_id = :merchant and j.store_id = :store and j.workspace = :workspace
                    and j.object_id = :object and j.trial_version is null
                    and a.status <> 'LOCAL' order by j.job_no desc
                """).params(key(target)).query((rs, n) -> {
                    var status = Status.valueOf(rs.getString("status"));
                    long source = rs.getLong("evidence_revision");
                    if ((status == Status.READY && rs.getInt("priority") > 1)
                            || (source != current && (status == Status.READY || status == Status.LATE))) {
                        status = Status.STALE;
                    }
                    String next = switch (status) {
                        case READY -> capability.nextStep;
                        case DISABLED -> "固定响应已停用，可手工编辑。";
                        case PAUSED -> "限流许可不可用，可手工编辑或稍后重试。";
                        case NO_BUDGET -> "模拟额度不足，请手工编辑。";
                        case UNKNOWN -> "结果和用量待核，先查原请求，不能重发。";
                        case LATE -> "仅对比迟到结果，保留当前稿件。";
                        case STALE -> "候选已过期，请核对最新依据。";
                    };
                    return new Run(rs.getObject("id", UUID.class), source, rs.getLong("draft_version"),
                            rs.getString("template"), status, status == Status.STALE ? null : rs.getString("candidate"),
                            capability.evidence, capability.unresolved, next, rs.getBoolean("sent") ? 1 : 0,
                            rs.getObject("cost", Integer.class), rs.getTimestamp("created_at").toInstant());
                }).list();
        return new State(review.version(), review.draft(), review.adoptedRunId(), runs);
    }

    /** Local structured results belong to the calling module. Pin its last input in the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordLocal(ObjectKey target, UUID resultId, UUID requestId, long revision, long version,
                            LocalTask task) {
        UUID actor = lock(target);
        revisions.forModel(target, revision);
        appendLocal(target, resultId, requestId, revision, version, task, actor, Mode.NORMAL);
    }

    /** Approved copy may cite several older fragments. Validate all of them, never substitute the latest upload. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordCopy(ObjectKey target, UUID runId, List<Long> citations, long version, boolean timeout) {
        UUID actor = lock(target);
        access.require(target, Field.SUMMARY, Action.MODEL_INPUT);
        access.require(target, Field.ORIGINAL, Action.MODEL_INPUT);
        var active = revisions.history(target).stream().filter(e -> !e.withdrawn()
                && e.operation() == Revisions.Operation.CITE && e.purpose() == Revisions.Purpose.SPEC_REVIEW
                && e.source().owner().equals(target) && e.source().dataClass() == Revisions.DataClass.DEMO)
                .map(Revisions.Entry::revision).collect(Collectors.toSet());
        if (citations.isEmpty() || !active.containsAll(citations)) throw new AccessDeniedException("Unavailable");
        // The caller owns the per-listing request key and all sentence references.
        appendLocal(target, runId, runId, citations.getFirst(), version, LocalTask.COPY, actor,
                timeout ? Mode.TIMEOUT : Mode.NORMAL);
    }

    private void appendLocal(ObjectKey target, UUID resultId, UUID requestId, long revision, long version,
                             LocalTask task, UUID actor, Mode mode) {
        jdbc.sql("""
                insert into generation_job (merchant_id, store_id, workspace, object_id, id, actor_id, request_id,
                    evidence_revision, draft_version, template, mode)
                values (:merchant, :store, :workspace, :object, :result, :actor, :request, :source, :version,
                    :template, :mode)
                """).params(key(target)).param("mode", mode.name()).param("result", resultId).param("actor", actor).param("request", requestId)
                .param("source", revision).param("version", version).param("template", task.template).update();
        jdbc.sql("insert into generation_attempt (merchant_id, job_id, status, cost) values (?, ?, 'LOCAL', 0)")
                .params(target.merchantId(), resultId).update();
    }

    @Transactional(propagation = Propagation.NEVER)
    public State start(ObjectKey target, long evidenceRevision, long expectedVersion, UUID requestId, Mode mode) {
        return start(target, evidenceRevision, expectedVersion, requestId, mode, () -> {});
    }

    /** Recheck caller-owned constraints in each transaction. No database lock is held while contacting Redis. */
    @Transactional(propagation = Propagation.NEVER)
    public State start(ObjectKey target, long evidenceRevision, long expectedVersion, UUID requestId,
                       Mode mode, Runnable checkOwner) {
        return execute(target, evidenceRevision, expectedVersion, requestId, mode, checkOwner, null, id -> read(target));
    }

    /** No free-form template body, provider credentials, publication or adoption path is accepted here. */
    @Transactional(propagation = Propagation.NEVER)
    public Trial trial(ObjectKey target, long evidenceRevision, long expectedVersion, UUID requestId, Proposal proposal) {
        FixedCapability.forWorkspace(target.workspace()).requireTrial(proposal);
        return execute(target, evidenceRevision, expectedVersion, requestId, Mode.NORMAL, () -> {}, proposal, id ->
                jdbc.sql("""
                        select j.template, j.trial_version, j.evidence_revision, a.status, a.candidate, a.cost,
                               j.created_at, a.updated_at
                        from generation_job j join generation_attempt a
                          on j.merchant_id = a.merchant_id and j.id = a.job_id
                        where j.merchant_id = ? and j.id = ? and j.trial_version is not null
                        """).params(target.merchantId(), id).query((rs, n) ->
                        new Trial(id, rs.getString("template"), rs.getString("trial_version"),
                                rs.getLong("evidence_revision"), Status.valueOf(rs.getString("status")),
                                rs.getString("candidate"), rs.getInt("cost"),
                                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()))
                        .single());
    }

    private <T> T execute(ObjectKey target, long evidenceRevision, long expectedVersion, UUID requestId,
                          Mode mode, Runnable checkOwner, Proposal proposal, Function<UUID, T> result) {
        if (mode == null || requestId == null) throw new IllegalArgumentException("Missing mode or request id");
        var capability = FixedCapability.forWorkspace(target.workspace());
        var previous = transaction.execute(tx -> {
            checkOwner.run();
            var actor = lock(target);
            checkedInput(target, evidenceRevision);
            var id = replay(target, actor, requestId, evidenceRevision, expectedVersion, mode, proposal);
            return id == null ? null : result.apply(id);
        });
        if (previous != null) return previous;

        boolean permitted = mode != Mode.DISABLED && rate.allow(target.merchantId(), capability);
        return transaction.execute(tx -> {
            checkOwner.run();
            var actor = lock(target);
            var input = checkedInput(target, evidenceRevision);
            var replay = replay(target, actor, requestId, evidenceRevision, expectedVersion, mode, proposal);
            if (replay != null) return result.apply(replay);

            UUID id = jdbc.sql("""
                    insert into generation_job (merchant_id, store_id, workspace, object_id, actor_id, request_id,
                        evidence_revision, draft_version, template, mode, trial_version, trial_budget)
                    values (:merchant, :store, :workspace, :object, :actor, :request, :source, :draft, :template,
                            :mode, :trial, :budget)
                    returning id
                    """).params(key(target)).param("actor", actor).param("request", requestId)
                    .param("source", evidenceRevision).param("draft", expectedVersion)
                    .param("template", capability.template.version()).param("mode", mode.name())
                    .param("trial", proposal == null ? null : proposal.version())
                    .param("budget", proposal == null ? null : proposal.maxUnits()).query(UUID.class).single();

            var day = permitted ? reserve(target) : null;
            Status status;
            String candidate = null;
            if (mode == Mode.DISABLED) status = Status.DISABLED;
            else if (!permitted) status = Status.PAUSED;
            else if (day == null) status = Status.NO_BUDGET;
            else {
                // A shared budget may have blocked. Revalidate before executing the in-process fixture.
                access.require(target, Field.SUMMARY, Action.EDIT);
                checkedInput(target, evidenceRevision);
                if (mode == Mode.TIMEOUT) status = Status.UNKNOWN;
                else {
                    status = Status.READY;
                    candidate = capability.validate(input, capability.simulate(input));
                    settle(target, day);
                }
            }
            Integer cost = status == Status.UNKNOWN ? null : (day == null ? 0 : 1);
            jdbc.sql("""
                    insert into generation_attempt (merchant_id, job_id, status, budget_day, cost, candidate)
                    values (?, ?, ?, ?, ?, ?)
                    """).params(target.merchantId(), id, status.name(), day, cost, candidate).update();
            return result.apply(id);
        });
    }

    private UUID replay(ObjectKey target, UUID actor, UUID requestId, long source, long draft, Mode mode, Proposal proposal) {
        var existing = jdbc.sql("""
                select id, evidence_revision = :source and draft_version = :draft and mode = :mode
                    and trial_version is not distinct from :trial and trial_budget is not distinct from :budget as matches
                from generation_job where actor_id = :actor and request_id = :request and
                """ + TARGET).params(key(target)).param("actor", actor).param("request", requestId)
                .param("source", source).param("draft", draft).param("mode", mode.name())
                .param("trial", proposal == null ? null : proposal.version())
                .param("budget", proposal == null ? null : proposal.maxUnits())
                .query((rs, n) -> {
                    if (!rs.getBoolean("matches")) throw new Conflict("Request parameters changed");
                    return rs.getObject("id", UUID.class);
                }).optional();
        if (existing.isPresent()) return existing.get();
        long latest = jdbc.sql("select coalesce(max(version), 0) from generation_review where " + TARGET)
                .params(key(target)).query(Long.class).single();
        if (latest != draft) throw new Conflict("Draft changed");
        boolean pending = jdbc.sql("""
                select exists (select 1 from generation_job j join generation_attempt a
                    on a.merchant_id = j.merchant_id and a.job_id = j.id
                    where j.merchant_id = :merchant and j.store_id = :store and j.workspace = :workspace
                        and j.object_id = :object and a.status = 'UNKNOWN')
                """).params(key(target)).query(Boolean.class).single();
        if (pending) throw new Conflict("Reconcile the outstanding attempt first");
        return null;
    }

    private LocalDate reserve(ObjectKey target) {
        var day = jdbc.sql("select (clock_timestamp() at time zone 'UTC')::date").query(LocalDate.class).single();
        jdbc.sql("""
                insert into generation_budget (merchant_id, budget_day) values (?, ?) on conflict do nothing
                """).params(target.merchantId(), day).update();
        int updated = jdbc.sql("""
                update generation_budget set reserved = reserved + 1
                where merchant_id = ? and budget_day = ? and spent + reserved < daily_limit
                """).params(target.merchantId(), day).update();
        return updated == 1 ? day : null;
    }

    private void settle(ObjectKey target, LocalDate day) {
        int updated = jdbc.sql("""
                update generation_budget set reserved = reserved - 1, spent = spent + 1
                where merchant_id = ? and budget_day = ? and reserved > 0
                """).params(target.merchantId(), day).update();
        if (updated != 1) throw new Conflict("Missing reservation");
    }

    @Transactional
    public State save(ObjectKey target, long expectedVersion, UUID requestId, String draft, UUID adoptedRunId) {
        if (requestId == null || draft == null || draft.isBlank() || draft.length() > 4000 || draft.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid draft or request id");
        }
        var actor = lock(target);
        var state = read(target);
        var existing = jdbc.sql("""
                select version = :version and draft = :draft and adopted_run_id is not distinct from :adopted
                from generation_review where actor_id = :actor and request_id = :request and
                """ + TARGET).params(key(target)).param("actor", actor).param("request", requestId)
                .param("version", expectedVersion + 1).param("draft", draft).param("adopted", adoptedRunId)
                .query(Boolean.class).optional();
        if (existing.isPresent()) {
            if (!existing.get()) throw new Conflict("Request parameters changed");
            return state;
        }
        if (expectedVersion != state.version()) throw new Conflict("Draft changed");
        if (adoptedRunId != null) {
            var run = find(state, adoptedRunId);
            if (run.status() != Status.READY || run.draftVersion() != expectedVersion) {
                throw new Conflict("Candidate unavailable");
            }
            checkedInput(target, run.evidenceRevision());
        }
        jdbc.sql("""
                insert into generation_review (merchant_id, store_id, workspace, object_id, version, actor_id,
                    request_id, draft, adopted_run_id)
                values (:merchant, :store, :workspace, :object, :version, :actor, :request, :draft, :adopted)
                """).params(key(target)).param("actor", actor).param("request", requestId)
                .param("version", expectedVersion + 1).param("draft", draft).param("adopted", adoptedRunId).update();
        return new State(expectedVersion + 1, draft, adoptedRunId, state.runs());
    }

    /** Simulate receiving the missing receipt. Always settle the original day and never amend the draft. */
    @Transactional
    public State late(ObjectKey target, UUID runId) {
        lock(target);
        var state = read(target);
        var run = find(state, runId);
        if (run.status() == Status.LATE || run.status() == Status.STALE) return state;
        if (run.status() != Status.UNKNOWN) throw new Conflict("No missing receipt");
        String candidate = null;
        if (run.evidenceRevision() == revisions.lockForRead(target)) {
            var capability = FixedCapability.forWorkspace(target.workspace());
            var input = checkedInput(target, run.evidenceRevision());
            candidate = capability.validate(input, capability.simulate(input));
        }
        var status = candidate == null ? Status.STALE : Status.LATE;
        var day = jdbc.sql("""
                update generation_attempt set status = ?, cost = 1, candidate = ?, updated_at = clock_timestamp()
                where merchant_id = ? and job_id = ? and status = 'UNKNOWN' returning budget_day
                """).params(status.name(), candidate, target.merchantId(), runId).query(LocalDate.class).single();
        settle(target, day);
        return read(target);
    }

    private static Run find(State state, UUID id) {
        return state.runs().stream().filter(run -> run.id().equals(id)).findFirst()
                .orElseThrow(() -> new Conflict("Attempt unavailable"));
    }
}
