package io.github.aiops.workbench.facts;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactParser.Parsed;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One scoped intake journal. A valid extraction is a candidate, never an approval. */
@Lazy
@Service
@Transactional
public class FactImports {
    public enum Outcome { VALID, DUPLICATE, UNMATCHED, FAILED }
    public record Upload(UUID requestId, long version, String fileName, Format format, String content, UUID retryOf) {
        public Upload {
            if (requestId == null || version < 0 || format == null || fileName == null || fileName.isBlank()
                    || content == null || content.length() > 64000 || content.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("请检查文件、版本及请求编号。");
            }
            fileName = fileName.strip();
            if (fileName.length() > 120 || fileName.contains("/") || fileName.contains("\\")
                    || fileName.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("文件名过长或包含路径、控制字符。");
            }
        }
    }
    public record Row(UUID id, UUID batchId, UUID actorId, int line, String raw, String recordKey,
                      String sku, String variant, String lot, String attribute, String rawValue, String unit,
                      String level, String qualifiers, String normalizedValue, String normalizedUnit,
                      String warning, String error, Outcome outcome, UUID documentId, long sourceVersion,
                      long evidenceRevision, UUID previousId, UUID duplicateOf,
                      boolean conflict, boolean current, boolean active) {}
    public record Batch(UUID id, long version, String fileName, Format format, UUID actorId, Instant at,
                        List<Row> rows) {}
    public record State(long version, List<Batch> batches, List<Row> candidates) {}

    public static class Conflict extends RuntimeException {
        Conflict() {
            super("Import or source changed");
        }
    }

    private final AccessControl access;
    private final Revisions revisions;
    private final Generations generations;
    private final Catalog catalog;
    private final JdbcClient jdbc;

    FactImports(AccessControl access, Revisions revisions, Generations generations, Catalog catalog, JdbcClient jdbc) {
        this.access = access;
        this.revisions = revisions;
        this.generations = generations;
        this.catalog = catalog;
        this.jdbc = jdbc;
    }

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = 'PRODUCT' and object_id = :object
            """;

    private static Map<String, Object> key(ObjectKey target) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(), "object", target.objectId());
    }

    private void readable(ObjectKey target) {
        if (target.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Product required");
        access.require(target, Field.SUMMARY, Action.READ);
        access.require(target, Field.ORIGINAL, Action.READ);
    }

    private UUID editor(ObjectKey target, Format format) {
        readable(target);
        if (format != Format.MANUAL) {
            access.require(target, Field.SUMMARY, Action.MODEL_INPUT);
            access.require(target, Field.ORIGINAL, Action.MODEL_INPUT);
        }
        access.require(target, Field.SUMMARY, Action.EDIT);
        return access.require(target, Field.ORIGINAL, Action.EDIT).subjectId();
    }

    private Set<Long> citations(ObjectKey target) {
        var visible = new HashSet<Long>();
        for (var entry : revisions.history(target)) {
            if (!entry.withdrawn() && entry.operation() == Revisions.Operation.CITE) visible.add(entry.revision());
        }
        return visible;
    }

    // Rank before filtering withdrawn sources. Withdrawing a correction must not revive the old value.
    private static final String ROWS = """
            with history as (
                select r.*, b.actor_id, b.version,
                       duplicate_of is null and source_version = max(source_version)
                           over (partition by document_id) as "current"
                from import_row r join import_batch b using (merchant_id, store_id, workspace, object_id, batch_id)
                where
            """ + TARGET + """
            ), available as (
                select *, "current" and outcome = 'VALID' as active
                from history where evidence_revision in (:visible)
            ), candidates as (
                select *, case when active and normalized_value <> '' then normalized_value end as comparable
                from available
            )
            select *, comparable is not null and min(comparable) over peers <> max(comparable) over peers as conflict
            from candidates
            window peers as (partition by sku, variant, lot, attribute, level, normalized_unit)
            order by version desc, line
            """;

    public State read(ObjectKey target) {
        readable(target);
        if (revisions.lockForRead(target) == 0) return new State(0, List.of(), List.of());
        var visible = citations(target);
        var rows = visible.isEmpty() ? List.<Row>of() : jdbc.sql(ROWS).params(key(target)).param("visible", visible)
                .query(Row.class).list();
        var byBatch = rows.stream().collect(Collectors.groupingBy(Row::batchId));
        var batches = jdbc.sql("select * from import_batch where " + TARGET + " order by version desc")
                .params(key(target)).query((rs, n) -> {
                    var id = rs.getObject("batch_id", UUID.class);
                    return new Batch(id, rs.getLong("version"), rs.getString("file_name"),
                            Format.valueOf(rs.getString("format")), rs.getObject("actor_id", UUID.class),
                            rs.getTimestamp("created_at").toInstant(), byBatch.getOrDefault(id, List.of()));
                }).list();
        return new State(batches.isEmpty() ? 0 : batches.getFirst().version(), batches,
                rows.stream().filter(Row::active).toList());
    }

    public State submit(ObjectKey target, Upload upload) {
        editor(target, upload.format());
        jdbc.sql("""
                insert into import_head (merchant_id, store_id, workspace, object_id)
                values (:merchant, :store, 'PRODUCT', :object) on conflict do nothing
                """).params(key(target)).update();
        long version = jdbc.sql("select version from import_head where " + TARGET + " for update")
                .params(key(target)).query(Long.class).optional().orElseThrow(() -> new AccessDeniedException("Denied"));
        long start = revisions.lockForEdit(target);
        var actor = editor(target, upload.format());
        String signature = String.join("\n", Long.toString(upload.version()), upload.format().name(),
                upload.fileName(), String.valueOf(upload.retryOf()), upload.content());
        var request = Map.of("actor", actor, "request", upload.requestId(), "signature", signature);
        boolean replay = jdbc.sql("""
                select parameter_digest = sha256(convert_to(:signature, 'UTF8'))
                from import_batch where actor_id = :actor and request_id = :request and
                """ + TARGET).params(key(target)).params(request).query(Boolean.class).optional().map(same -> {
                    if (!same) throw new Conflict();
                    return true;
                }).orElse(false);
        if (replay) return read(target);
        if (version != upload.version()) throw new Conflict();

        var rows = FactParser.parse(upload.format(), upload.content(), catalog.visible(target));
        if (upload.retryOf() != null && rows.size() != 1) throw new IllegalArgumentException("每次只能补交一条记录。");
        var batchId = UUID.randomUUID();
        jdbc.sql("update import_head set version = version + 1 where " + TARGET).params(key(target)).update();
        jdbc.sql("""
                insert into import_batch (merchant_id, store_id, workspace, object_id, batch_id, version,
                    file_name, format, actor_id, request_id, parameter_digest)
                values (:merchant, :store, 'PRODUCT', :object, :batch, :version, :file, :format,
                    :actor, :request, sha256(convert_to(:signature, 'UTF8')))
                """).params(key(target)).params(request).param("batch", batchId).param("version", version + 1)
                .param("file", upload.fileName()).param("format", upload.format().name()).update();

        var visible = citations(target);
        var index = originals(target);
        var registrations = new ArrayList<Revisions.Registration>();
        var pending = new ArrayList<Attempt>();
        for (var row : rows) {
            var content = new Content(new FieldKey(row.recordKey(), row.sku(), row.variant(), row.lot(),
                    row.attribute(), row.level()), row.raw(), row.rawValue(), row.unit(), row.qualifiers());
            var previous = index.previous(content, upload.retryOf());
            if (previous != null && previous.revision() != 0 && !visible.contains(previous.revision())) {
                throw new Conflict();
            }
            UUID id = UUID.randomUUID();
            if (previous != null && previous.content().equals(content)) {
                pending.add(new Attempt(id, row, previous, null, previous.id()));
                continue;
            }
            var source = new Revisions.Source(target, previous == null ? UUID.randomUUID() : previous.source().documentId(),
                    previous == null ? 1 : previous.source().version() + 1, Revisions.DataClass.DEMO);
            registrations.add(new Revisions.Registration(source, new Revisions.Location(Revisions.Anchor.ROW, row.line())));
            var original = new Original(id, content, source, 0);
            index.add(original);
            pending.add(new Attempt(id, row, original, previous == null ? null : previous.id(), null));
        }
        var citations = registrations.isEmpty() ? Map.<Revisions.Source, Long>of()
                : revisions.registerAndCite(target, start, registrations);
        var values = pending.stream().map(attempt -> attempt.values(target, batchId, citations)).toList();
        jdbc.sql("""
                insert into import_row (merchant_id, store_id, workspace, object_id, batch_id, id, line, raw,
                    record_key, sku, variant, lot, attribute, raw_value, unit, level, qualifiers, normalized_value,
                    normalized_unit, warning, error, outcome, document_id, source_version, evidence_revision,
                    previous_id, duplicate_of)
                values :rows
                """).param("rows", values).update();
        if (upload.format() != Format.MANUAL && !registrations.isEmpty()) {
            long revision = citations.get(registrations.getLast().source());
            generations.recordLocal(target, batchId, upload.requestId(), revision, version, Generations.LocalTask.EXTRACT);
        }
        return read(target);
    }

    private record FieldKey(String recordKey, String sku, String variant, String lot, String attribute, String level) {}
    private record Content(FieldKey field, String raw, String rawValue, String unit, String qualifiers) {}
    private record Original(UUID id, Content content, Revisions.Source source, long revision) {}

    private Originals originals(ObjectKey target) {
        var index = new Originals();
        jdbc.sql("select * from import_row where duplicate_of is null and " + TARGET + " order by evidence_revision")
                .params(key(target)).query((rs, n) -> {
                    var field = new FieldKey(rs.getString("record_key"), rs.getString("sku"), rs.getString("variant"),
                            rs.getString("lot"), rs.getString("attribute"), rs.getString("level"));
                    var content = new Content(field, rs.getString("raw"), rs.getString("raw_value"),
                            rs.getString("unit"), rs.getString("qualifiers"));
                    var source = new Revisions.Source(target, rs.getObject("document_id", UUID.class),
                            rs.getLong("source_version"), Revisions.DataClass.DEMO);
                    return new Original(rs.getObject("id", UUID.class), content, source, rs.getLong("evidence_revision"));
                }).list().forEach(index::add);
        return index;
    }

    // Process in revision order so earlier lines in this file obey the same rules as older files.
    private static final class Originals {
        private final Map<UUID, Original> latest = new HashMap<>();
        private final Map<FieldKey, Original> byField = new HashMap<>();
        private final Map<Content, Original> byContent = new HashMap<>();

        void add(Original original) {
            var old = latest.put(original.source().documentId(), original);
            if (old != null) byField.remove(old.content().field());
            var field = original.content().field();
            if (!field.recordKey().isBlank()) byField.put(field, original);
            byContent.put(original.content(), original);
        }

        Original previous(Content content, UUID retry) {
            var current = byField.get(content.field());
            // Re-uploading an old file cannot undo a later correction.
            if (retry == null) return byContent.getOrDefault(content, current);
            // An explicit retry can repair the identity itself, but cannot merge two current records.
            if (current != null && !current.id().equals(retry)) throw new Conflict();
            return latest.values().stream().filter(o -> o.id().equals(retry)).findFirst().orElseThrow(Conflict::new);
        }
    }

    private record Attempt(UUID id, Parsed row, Original original, UUID previous, UUID duplicate) {
        private Outcome outcome() {
            if (duplicate != null) return Outcome.DUPLICATE;
            if (!row.error().isEmpty()) return Outcome.FAILED;
            return row.sku().isEmpty() || row.variant().isEmpty() ? Outcome.UNMATCHED : Outcome.VALID;
        }

        Object[] values(ObjectKey target, UUID batchId, Map<Revisions.Source, Long> citations) {
            var source = original.source();
            return new Object[]{target.merchantId(), target.storeId(), target.workspace().name(), target.objectId(),
                    batchId, id, row.line(), row.raw(), row.recordKey(), row.sku(), row.variant(), row.lot(),
                    row.attribute(), row.rawValue(), row.unit(), row.level(), row.qualifiers(), row.normalizedValue(),
                    row.normalizedUnit(), row.warning(), row.error(), outcome().name(), source.documentId(),
                    source.version(), citations.getOrDefault(source, original.revision()), previous, duplicate};
        }
    }
}
