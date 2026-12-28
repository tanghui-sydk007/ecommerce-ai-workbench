package io.github.aiops.workbench.assignment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** One assignment per original object. Business decisions and source material stay with their owners. */
@Lazy
@Service
@Transactional
public class Assignments {
    public enum Operation { INITIALIZE, CLAIM, RELEASE, TRANSFER }
    public enum Reason { SPEC_REVIEW, MISSING_PROOF, HANDOFF, CORRECTION, ABSENCE, REASSIGNED }

    public record Task(ObjectKey target, UUID ownerId, Instant dueAt, long revision, Reason reason,
                       boolean canClaim, boolean mine) {}
    public record Event(long revision, UUID actorId, UUID previousOwnerId, UUID ownerId, Operation operation,
                        Reason reason, Instant at, Long evidenceRevision) {}
    public record Change(UUID requestKey, long expectedRevision, Reason reason) {
        public Change {
            Objects.requireNonNull(requestKey);
            Objects.requireNonNull(reason);
            if (expectedRevision < 1) throw new IllegalArgumentException("Expected a positive revision");
        }
    }

    public static class Conflict extends RuntimeException {
        Conflict() {
            super("Assignment changed");
        }
    }

    private final AccessControl access;
    private final Revisions evidence;
    private final JdbcClient jdbc;

    Assignments(AccessControl access, Revisions evidence, JdbcClient jdbc) {
        this.access = access;
        this.evidence = evidence;
        this.jdbc = jdbc;
    }

    private static Map<String, Object> key(ObjectKey target) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(),
                "workspace", target.workspace().name(), "object", target.objectId());
    }

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = :workspace and object_id = :object
            """;

    private static final String TASKS = """
            select a.*, e.reason, e.owner_id,
                   coalesce((select ca.due_at from case_activity ca
                       where a.workspace='CASE' and a.requires_original and ca.kind='DEADLINE'
                         and (ca.merchant_id,ca.store_id,ca.object_id)=(a.merchant_id,a.store_id,a.object_id)
                         and ca.observed_at<=ca.created_at
                       order by ca.observed_at desc,ca.revision desc limit 1),a.due_at) as current_due,
                   e.owner_grants = assignment_grants(a.store_id, a.workspace, a.object_id, e.owner_id) as eligible,
                   current_setting('workbench.subject')::uuid as actor_id,
                   assignment_grants(a.store_id, a.workspace, a.object_id,
                       current_setting('workbench.subject')::uuid) is not null as editable
            from assignment a join assignment_event e using (merchant_id, store_id, workspace, object_id, revision)
            """;

    private record State(Task task, UUID recordedOwner) {}

    private static State state(ResultSet rs) throws SQLException {
        var target = new ObjectKey(rs.getObject("merchant_id", UUID.class), rs.getObject("store_id", UUID.class),
                Workspace.valueOf(rs.getString("workspace")), rs.getObject("object_id", UUID.class));
        var recorded = rs.getObject("owner_id", UUID.class);
        var owner = rs.getBoolean("eligible") ? recorded : null;
        var task = new Task(target, owner, rs.getTimestamp("current_due").toInstant(), rs.getLong("revision"),
                Reason.valueOf(rs.getString("reason")), owner == null && rs.getBoolean("editable"),
                rs.getObject("actor_id", UUID.class).equals(owner));
        return new State(task, recorded);
    }

    public List<Task> visible() {
        var keys = Stream.of(Workspace.values())
                .flatMap(workspace -> access.visible(workspace, Field.SUMMARY, Action.READ).stream())
                .map(k -> new Object[]{k.merchantId(), k.storeId(), k.workspace().name(), k.objectId()}).toList();
        if (keys.isEmpty()) return List.of();
        return jdbc.sql(TASKS + """
                where (a.merchant_id, a.store_id, a.workspace, a.object_id) in (:keys)
                order by current_due, a.store_id, a.workspace, a.object_id
                """).param("keys", keys).query((rs, row) -> state(rs).task()).list();
    }

    private State current(ObjectKey target) {
        return jdbc.sql(TASKS + " where " + TARGET).params(key(target))
                .query((rs, row) -> state(rs)).optional().orElseThrow(Assignments::denied);
    }

    public Task get(ObjectKey target) {
        access.require(target, Field.SUMMARY, Action.READ);
        return current(target).task();
    }

    public List<Event> history(ObjectKey target) {
        get(target); // Also checks the object's optional original-read requirement.
        var visible = evidence.history(target).stream().map(Revisions.Entry::revision).collect(Collectors.toSet());
        return jdbc.sql("select * from assignment_event where " + TARGET + " order by revision")
                .params(key(target)).query((rs, row) -> {
                    var revision = rs.getObject("evidence_revision", Long.class);
                    return new Event(rs.getLong("revision"), rs.getObject("actor_id", UUID.class),
                            rs.getObject("previous_owner_id", UUID.class), rs.getObject("owner_id", UUID.class),
                            Operation.valueOf(rs.getString("operation")), Reason.valueOf(rs.getString("reason")),
                            rs.getTimestamp("created_at").toInstant(), visible.contains(revision) ? revision : null);
                }).list();
    }

    public boolean canReceive(ObjectKey target, UUID recipientId) {
        var task = get(target);
        return task.mine() && recipientId != null && !recipientId.equals(task.ownerId())
                && grants(target, recipientId) != null;
    }

    private byte[] grants(ObjectKey target, UUID recipientId) {
        if (recipientId == null) return null;
        return jdbc.sql("select assignment_grants(?, ?, ?, ?)")
                .params(target.storeId(), target.workspace().name(), target.objectId(), recipientId)
                .query((rs, row) -> rs.getBytes(1)).optional().orElse(null);
    }

    private UUID editor(ObjectKey target) {
        access.require(target, Field.SUMMARY, Action.READ);
        return access.require(target, Field.SUMMARY, Action.EDIT).subjectId();
    }

    public void initialize(ObjectKey target, UUID ownerId, Instant dueAt) {
        initialize(target, ownerId, dueAt, false);
    }

    public void initialize(ObjectKey target, UUID ownerId, Instant dueAt, boolean requiresOriginal) {
        initialize(target, ownerId, dueAt, requiresOriginal, false);
    }

    public void initialize(ObjectKey target, UUID ownerId, Instant dueAt, boolean requiresOriginal,
                           boolean requiresOriginalEdit) {
        var actor = editor(target);
        if (requiresOriginalEdit) access.require(target, Field.ORIGINAL, Action.EDIT);
        if (requiresOriginal) access.require(target, Field.ORIGINAL, Action.READ);
        int inserted = jdbc.sql("""
                insert into assignment (merchant_id, store_id, workspace, object_id, due_at, requires_original, requires_original_edit)
                values (:merchant, :store, :workspace, :object, :due, :original, :edit) on conflict do nothing
                """).params(key(target)).param("due", dueAt.atOffset(ZoneOffset.UTC))
                .param("original", requiresOriginal).param("edit", requiresOriginalEdit).update();
        if (inserted == 0) return;
        var reason = target.workspace() == Workspace.PRODUCT ? Reason.SPEC_REVIEW : Reason.MISSING_PROOF;
        var qualification = grants(target, ownerId);
        append(target, 1, actor, null, qualification == null ? null : ownerId, qualification,
                Operation.INITIALIZE, reason, UUID.randomUUID());
    }

    private UUID lock(ObjectKey target) {
        editor(target);
        jdbc.sql("select revision from assignment where " + TARGET + " for update")
                .params(key(target)).query(Long.class).optional().orElseThrow(Assignments::denied);
        return editor(target);
    }

    /** Hold the same row lock through a draft write or job submission in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireOwner(ObjectKey target) {
        lock(target);
        if (!current(target).task().mine()) throw denied();
    }

    /** Serialize a composite claim with owner operations before checking its replay key. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireClaimant(ObjectKey target) {
        if (grants(target, lock(target)) == null) throw denied();
    }

    public long claim(ObjectKey target, Change change) {
        return change(target, Operation.CLAIM, null, change);
    }

    public long release(ObjectKey target, Change change) {
        return change(target, Operation.RELEASE, null, change);
    }

    public long transfer(ObjectKey target, UUID recipientId, Change change) {
        return change(target, Operation.TRANSFER, Objects.requireNonNull(recipientId), change);
    }

    private long change(ObjectKey target, Operation operation, UUID recipientId, Change change) {
        var actor = lock(target);
        var owner = operation == Operation.CLAIM ? actor : recipientId;
        // The event stores every normalized parameter. A replay returns only its revision.
        var replay = jdbc.sql("""
                select revision, owner_id, reason from assignment_event
                where actor_id = :actor and operation = :op and request_key = :request and
                """ + TARGET).params(key(target)).param("actor", actor).param("op", operation.name())
                .param("request", change.requestKey()).query((rs, row) -> {
                    long revision = rs.getLong("revision");
                    if (revision - 1 != change.expectedRevision()
                            || !Objects.equals(owner, rs.getObject("owner_id", UUID.class))
                            || !change.reason().name().equals(rs.getString("reason"))) throw new Conflict();
                    return revision;
                }).optional();
        if (replay.isPresent()) return replay.get();

        var state = current(target);
        var task = state.task();
        if (task.revision() != change.expectedRevision()) throw new Conflict();
        if (operation == Operation.CLAIM) {
            if (!task.canClaim()) throw new Conflict();
        } else if (!task.mine() || actor.equals(owner)) {
            throw denied();
        }
        var qualification = grants(target, owner);
        if (owner != null && qualification == null) throw denied();
        long next = task.revision() + 1;
        jdbc.sql("update assignment set revision = :next where " + TARGET)
                .params(key(target)).param("next", next).update();
        append(target, next, actor, state.recordedOwner(), owner, qualification,
                operation, change.reason(), change.requestKey());
        return next;
    }

    private void append(ObjectKey target, long revision, UUID actor, UUID previous, UUID owner, byte[] qualification,
                        Operation operation, Reason reason, UUID requestKey) {
        var source = evidence.history(target).stream().filter(e -> e.operation() == Revisions.Operation.CITE)
                .map(Revisions.Entry::revision).max(Long::compare).orElse(null);
        jdbc.sql("""
                insert into assignment_event (merchant_id, store_id, workspace, object_id, revision, actor_id,
                    previous_owner_id, owner_id, owner_grants, operation, reason, request_key, evidence_revision)
                values (:merchant, :store, :workspace, :object, :revision, :actor, :previous, :owner,
                    :grants, :operation, :reason, :request, :evidence)
                """).params(key(target)).param("revision", revision).param("actor", actor).param("previous", previous)
                .param("owner", owner).param("grants", qualification).param("operation", operation.name())
                .param("reason", reason.name()).param("request", requestKey).param("evidence", source).update();
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Assignment unavailable");
    }
}
