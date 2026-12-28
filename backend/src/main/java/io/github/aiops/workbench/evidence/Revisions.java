package io.github.aiops.workbench.evidence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Shared provenance only. Business modules own their decisions and call these operations in their transaction. */
@Lazy
@Service
@Transactional
public class Revisions {
    public enum DataClass { DEMO, TEST, LIVE, SANDBOX }
    public enum Anchor { PAGE, ROW, MESSAGE }
    public enum Purpose { SPEC_REVIEW, CUSTOMER_REPLY }
    public enum Reason { RECEIVED, REVIEW, CORRECTION, MISSING_PROOF, RETRACTED }
    public enum Operation { REGISTER, CITE, WITHDRAW }

    /** The upstream document stays with its owner. No customer text or credentials enter the journal. */
    public record Source(ObjectKey owner, UUID documentId, long version, DataClass dataClass) {
        public Source {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(documentId);
            Objects.requireNonNull(dataClass);
            if (version < 1) throw new IllegalArgumentException("Expected a positive document version");
        }
    }

    public record Location(Anchor anchor, int position) {
        public Location {
            Objects.requireNonNull(anchor);
            if (position < 1) throw new IllegalArgumentException("Expected a positive position");
        }
    }

    public record Change(UUID requestKey, long expectedRevision, Reason reason) {
        public Change {
            Objects.requireNonNull(requestKey);
            Objects.requireNonNull(reason);
            if (expectedRevision < 0) throw new IllegalArgumentException("Expected a nonnegative revision");
        }
    }

    public record Entry(ObjectKey target, long revision, UUID actorId, UUID requestKey, Instant at,
                        Operation operation, Reason reason, Source source, Purpose purpose,
                        Location location, boolean withdrawn) {}

    public record Citation(Source source, Purpose purpose, Location location) {}
    public record Registration(Source source, Location location) {}

    public static class Conflict extends RuntimeException {
        Conflict(String message) {
            super(message);
        }
    }

    private final AccessControl access;
    private final JdbcClient jdbc;

    Revisions(AccessControl access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    public long register(Source source, Change change) {
        return record(source.owner(), Operation.REGISTER, source, null, change);
    }

    public long withdraw(Source source, Change change) {
        return record(source.owner(), Operation.WITHDRAW, source, null, change);
    }

    public long cite(ObjectKey target, Source source, Location location, Change change) {
        return record(target, Operation.CITE, source, Objects.requireNonNull(location), change);
    }

    private static Map<String, Object> key(ObjectKey key) {
        return Map.of("merchant", key.merchantId(), "store", key.storeId(),
                "workspace", key.workspace().name(), "object", key.objectId());
    }

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = :workspace and object_id = :object
            """;

    /** Pin an existing revision for the caller's transaction. A missing object has revision zero. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long lockForRead(ObjectKey target) {
        access.require(target, Field.SUMMARY, Action.READ);
        // A read-only repeatable snapshot already pins every material read. FOR SHARE
        // would follow a concurrent import to a newer row that this snapshot cannot see.
        boolean snapshot = TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                && Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),
                        TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return jdbc.sql("select revision from object_revision where " + TARGET + (snapshot ? "" : " for share"))
                .params(key(target)).query(Long.class).optional().orElse(0L);
    }

    /** Serialize dependent writes without creating an object or advancing its revision. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long lockForEdit(ObjectKey target) {
        access.require(target, Field.SUMMARY, Action.EDIT);
        return lockExisting(target);
    }

    /** Reviewing approved uses serializes with imports but never grants the right to edit a source. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long lockForReview(ObjectKey target) {
        access.require(target, Field.SUMMARY, Action.REVIEW);
        return lockExisting(target);
    }

    private long lockExisting(ObjectKey target) {
        return jdbc.sql("select revision from object_revision where " + TARGET + " for update")
                .params(key(target)).query(Long.class).optional().orElse(0L);
    }

    private long lockOrCreate(ObjectKey target) {
        jdbc.sql("""
                insert into object_revision (merchant_id, store_id, workspace, object_id)
                values (:merchant, :store, :workspace, :object) on conflict do nothing
                """).params(key(target)).update();
        return lockExisting(target);
    }

    private UUID authorize(ObjectKey target, Operation operation, Source source) {
        Field field = operation == Operation.CITE ? Field.SUMMARY : Field.ORIGINAL;
        var actor = access.require(target, field, Action.EDIT);
        if (operation == Operation.CITE) access.require(source.owner(), Field.ORIGINAL, Action.READ);
        return actor.subjectId();
    }

    private static String signature(Source source, Location location, Change change) {
        var owner = source.owner();
        return String.join("/", Long.toString(change.expectedRevision()), change.reason().name(),
                owner.merchantId().toString(), owner.storeId().toString(), owner.workspace().name(),
                owner.objectId().toString(), source.documentId().toString(), Long.toString(source.version()),
                source.dataClass().name(), location == null ? "" : location.anchor().name() + "/" + location.position());
    }

    /** Same-owner pairs only. The caller holds its batch replay key in this transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<Source, Long> registerAndCite(ObjectKey target, long expected, List<Registration> entries) {
        if (entries.isEmpty() || entries.size() > 200) throw new IllegalArgumentException("Invalid batch size");
        for (var entry : entries) {
            if (!target.equals(entry.source().owner())) throw new AccessDeniedException("Source unavailable");
            Objects.requireNonNull(entry.location());
        }
        var first = entries.getFirst().source();
        authorize(target, Operation.REGISTER, first);
        authorize(target, Operation.CITE, first);
        long revision = lockOrCreate(target);
        authorize(target, Operation.REGISTER, first);
        var actor = authorize(target, Operation.CITE, first);
        if (revision != expected) throw new Conflict("Revision changed");
        var sources = new ArrayList<Object[]>();
        var events = new ArrayList<Object[]>();
        var citations = new HashMap<Source, Long>();
        for (var entry : entries) {
            var source = entry.source();
            var location = entry.location();
            var id = UUID.randomUUID();
            sources.add(new Object[]{target.merchantId(), id, target.storeId(), target.workspace().name(),
                    target.objectId(), source.documentId(), source.version(), source.dataClass().name()});
            var register = new Change(UUID.randomUUID(), revision, source.version() == 1 ? Reason.RECEIVED : Reason.CORRECTION);
            events.add(new Object[]{++revision, Operation.REGISTER.name(), register.requestKey(),
                    signature(source, null, register), register.reason().name(), id, null, null, null});
            var cite = new Change(UUID.randomUUID(), revision, Reason.REVIEW);
            events.add(new Object[]{++revision, Operation.CITE.name(), cite.requestKey(), signature(source, location, cite),
                    cite.reason().name(), id, purpose(target).name(), location.anchor().name(), location.position()});
            citations.put(source, revision);
        }
        int inserted = jdbc.sql("""
                insert into source_rev (merchant_id, id, store_id, workspace, object_id, document_id, version, data_class)
                values :sources on conflict do nothing
                """).param("sources", sources).update();
        if (inserted != sources.size()) throw new Conflict("Source revision unavailable");
        jdbc.sql("update object_revision set revision = :next where " + TARGET)
                .params(key(target)).param("next", revision).update();
        jdbc.sql("""
                insert into audit_entry (merchant_id, store_id, workspace, object_id, revision, actor_id,
                        operation, request_key, parameter_digest, reason, source_rev_id, purpose, anchor, position_no)
                select :merchant, :store, :workspace, :object, revision, :actor, operation, request_key,
                       sha256(convert_to(signature, 'UTF8')), reason, source_id, purpose, anchor, position_no
                from (values :events) as e(revision, operation, request_key, signature, reason, source_id,
                                          purpose, anchor, position_no)
                """).params(key(target)).param("actor", actor).param("events", events).update();
        return Map.copyOf(citations);
    }

    private long record(ObjectKey target, Operation operation, Source source, Location location, Change change) {
        authorize(target, operation, source);
        long current = lockOrCreate(target);
        // A second writer may have waited for the object lock. Recheck both grants before any replay.
        var actor = authorize(target, operation, source);
        var signature = signature(source, location, change);
        var request = Map.of("actor", actor, "op", operation.name(),
                "request", change.requestKey(), "signature", signature);
        var previous = jdbc.sql("""
                select revision, parameter_digest = sha256(convert_to(:signature, 'UTF8')) as identical
                from audit_entry where actor_id = :actor and operation = :op and request_key = :request and
                """ + TARGET).params(key(target)).params(request).query((rs, row) -> {
                    if (!rs.getBoolean("identical")) throw new Conflict("Request parameters changed");
                    return rs.getLong("revision");
                }).optional();
        if (previous.isPresent()) return previous.get();
        if (current != change.expectedRevision()) throw new Conflict("Revision changed");

        UUID sourceId = resolve(operation, source);
        var next = current + 1;
        jdbc.sql("update object_revision set revision = :next where " + TARGET)
                .params(key(target)).param("next", next).update();
        jdbc.sql("""
                insert into audit_entry (merchant_id, store_id, workspace, object_id, revision, actor_id,
                        operation, request_key, parameter_digest, reason, source_rev_id, purpose, anchor, position_no)
                values (:merchant, :store, :workspace, :object, :next, :actor, :op, :request,
                        sha256(convert_to(:signature, 'UTF8')), :reason, :source, :purpose, :anchor, :position)
                """).params(key(target)).params(request).param("next", next)
                .param("reason", change.reason().name()).param("source", sourceId)
                .param("purpose", location == null ? null : purpose(target).name())
                .param("anchor", location == null ? null : location.anchor().name())
                .param("position", location == null ? null : location.position()).update();
        return next;
    }

    private static Purpose purpose(ObjectKey target) {
        return switch (target.workspace()) {
            case PRODUCT -> Purpose.SPEC_REVIEW;
            case CASE -> Purpose.CUSTOMER_REPLY;
        };
    }

    private UUID resolve(Operation operation, Source source) {
        String active = TARGET + """
                and document_id = :document and version = :version and data_class = :kind and withdrawn_at is null
                """;
        String sql = switch (operation) {
            case REGISTER -> """
                    insert into source_rev (merchant_id, store_id, workspace, object_id, document_id, version, data_class)
                    values (:merchant, :store, :workspace, :object, :document, :version, :kind)
                    on conflict do nothing returning id
                    """;
            case WITHDRAW -> "update source_rev set withdrawn_at = clock_timestamp() where " + active + " returning id";
            case CITE -> "select id from source_rev where " + active + " for share";
        };
        return jdbc.sql(sql).params(key(source.owner())).param("document", source.documentId())
                .param("version", source.version()).param("kind", source.dataClass().name())
                .query(UUID.class).optional().orElseThrow(() -> new Conflict("Source revision unavailable"));
    }

    // Filter the source independently of the target, including after handoff.
    private static final String ENTRIES = """
            select a.*, s.store_id as origin_store, s.workspace as origin_workspace, s.object_id as origin_object,
                   s.document_id, s.version, s.data_class, s.withdrawn_at is not null as withdrawn
            from audit_entry a
            join object_revision h using (merchant_id, store_id, workspace, object_id)
            join source_rev s on s.merchant_id = a.merchant_id and s.id = a.source_rev_id
            join object_access g on g.merchant_id = s.merchant_id and g.store_id = s.store_id
                and g.workspace = s.workspace and g.object_id = s.object_id
                and g.subject_id = :subject and g.field_name = 'ORIGINAL' and g.operation = :action
            where a.merchant_id = :merchant and a.store_id = :store
                and a.workspace = :workspace and a.object_id = :object
            """;

    public List<Entry> history(ObjectKey target) {
        var actor = access.require(target, Field.SUMMARY, Action.READ);
        return jdbc.sql(ENTRIES + " order by a.revision").params(key(target))
                .param("subject", actor.subjectId()).param("action", Action.READ.name())
                .query((rs, row) -> entry(target, rs)).list();
    }

    /** Revalidate at dispatch. A historical entry alone never authorizes a new generation. */
    public Citation forModel(ObjectKey target, long expectedRevision) {
        var actor = access.require(target, Field.SUMMARY, Action.MODEL_INPUT);
        var entry = jdbc.sql(ENTRIES + """
                and a.operation = 'CITE' and a.revision = :expected and h.revision = a.revision
                and s.withdrawn_at is null for share of h, s
                """).params(key(target)).param("subject", actor.subjectId())
                .param("action", Action.MODEL_INPUT.name()).param("expected", expectedRevision)
                .query((rs, row) -> entry(target, rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Reference unavailable"));
        return new Citation(entry.source(), entry.purpose(), entry.location());
    }

    private static Entry entry(ObjectKey target, ResultSet rs) throws SQLException {
        var owner = new ObjectKey(target.merchantId(), rs.getObject("origin_store", UUID.class),
                Workspace.valueOf(rs.getString("origin_workspace")), rs.getObject("origin_object", UUID.class));
        var source = new Source(owner, rs.getObject("document_id", UUID.class), rs.getLong("version"),
                DataClass.valueOf(rs.getString("data_class")));
        var operation = Operation.valueOf(rs.getString("operation"));
        boolean citation = operation == Operation.CITE;
        return new Entry(target, rs.getLong("revision"), rs.getObject("actor_id", UUID.class),
                rs.getObject("request_key", UUID.class), rs.getTimestamp("created_at").toInstant(),
                operation, Reason.valueOf(rs.getString("reason")), source,
                citation ? Purpose.valueOf(rs.getString("purpose")) : null,
                citation ? new Location(Anchor.valueOf(rs.getString("anchor")), rs.getInt("position_no")) : null,
                rs.getBoolean("withdrawn"));
    }
}
