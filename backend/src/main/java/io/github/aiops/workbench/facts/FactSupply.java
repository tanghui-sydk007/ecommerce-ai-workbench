package io.github.aiops.workbench.facts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Only the evidenced supply set for a listing. Approval alone cannot change this set. */
@Lazy
@Service
@Transactional
public class FactSupply {
    public record Change(UUID requestId, long version, String mapping, List<String> lots, OffsetDateTime from,
                         OffsetDateTime until, UUID evidenceId, String reason) {
        public Change {
            if (requestId == null || version < 0 || mapping == null || mapping.isBlank()
                    || lots == null || lots.size() > 20 || lots.stream().anyMatch(lot -> lot == null
                    || lot.isBlank() || lot.length() > 64 || !lot.equals(lot.strip())
                    || lot.codePoints().anyMatch(Character::isISOControl))
                    || lots.stream().distinct().count() != lots.size() || from == null || from.getNano() % 1000 != 0
                    || until != null && (!until.isAfter(from) || until.getNano() % 1000 != 0)
                    || evidenceId == null || reason == null || reason.isBlank()
                    || reason.length() > 500 || reason.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("请核对批次、供货时段、凭据及理由。");
            }
            lots = List.copyOf(lots);
        }
    }
    public record Window(UUID id, long version, String mapping, List<String> lots, OffsetDateTime from,
                         OffsetDateTime until, UUID evidenceId, String reason, Instant at, UUID actorId,
                         boolean active) {}
    public record State(long version, List<Window> windows, List<Window> history) {}

    public static class Conflict extends RuntimeException {}

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = 'PRODUCT'
                and object_id = :object and mapping = :mapping
            """;

    private final AccessControl access;
    private final Catalog catalog;
    private final Revisions revisions;
    private final FactImports imports;
    private final JdbcClient jdbc;

    FactSupply(AccessControl access, Catalog catalog, Revisions revisions, FactImports imports, JdbcClient jdbc) {
        this.access = access;
        this.catalog = catalog;
        this.revisions = revisions;
        this.imports = imports;
        this.jdbc = jdbc;
    }

    private static Map<String, Object> key(ObjectKey target, String mapping) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(),
                "object", target.objectId(), "mapping", mapping);
    }

    public State read(ObjectKey target, String mapping) {
        catalog.require(target, mapping, Action.READ);
        if (revisions.lockForRead(target) == 0) return new State(0, List.of(), List.of());
        catalog.require(target, mapping, Action.READ);
        var params = key(target, mapping);
        // A newer proposal does not invalidate recorded evidence. A withdrawal does.
        var visible = revisions.history(target).stream()
                .filter(e -> !e.withdrawn() && e.operation() == Revisions.Operation.CITE)
                .map(Revisions.Entry::revision).collect(Collectors.toSet());
        var history = jdbc.sql("""
                select *, lower(valid_during) as start_at, upper(valid_during) as end_at from supply_event where
                """ + TARGET + " order by version desc").params(params).query((rs, n) -> window(rs, visible)).list();
        var windows = jdbc.sql("""
                select e.id, e.mapping, e.version, e.actor_id, e.reason, e.lots, e.evidence_id, e.evidence_revision, e.created_at,
                       lower(w.valid_during) as start_at, upper(w.valid_during) as end_at, w.start_offset, w.end_offset
                from supply_event e join supply_window w using (merchant_id, store_id, workspace, object_id, mapping, version)
                where w.superseded_at is null and
                """ + TARGET + " order by start_at").params(params).query((rs, n) -> window(rs, visible)).list();
        return new State(history.isEmpty() ? 0 : history.getFirst().version(), windows, history);
    }

    private static Window window(ResultSet rs, Set<Long> visible) throws SQLException {
        var end = rs.getObject("end_at", OffsetDateTime.class);
        var source = rs.getObject("evidence_id", UUID.class);
        return new Window(rs.getObject("id", UUID.class), rs.getLong("version"), rs.getString("mapping"),
                List.of((String[]) rs.getArray("lots").getArray()),
                rs.getObject("start_at", OffsetDateTime.class)
                        .withOffsetSameInstant(ZoneOffset.ofTotalSeconds(rs.getInt("start_offset"))),
                end == null ? null : end.withOffsetSameInstant(ZoneOffset.ofTotalSeconds(rs.getInt("end_offset"))),
                source, rs.getString("reason"), rs.getTimestamp("created_at").toInstant(),
                rs.getObject("actor_id", UUID.class), visible.contains(rs.getLong("evidence_revision")));
    }

    public State update(ObjectKey target, Change change) {
        catalog.require(target, change.mapping(), Action.REVIEW);
        if (revisions.lockForReview(target) == 0) throw new Conflict();
        var listing = catalog.require(target, change.mapping(), Action.REVIEW);
        if (listing.market().equals("HISTORY")) throw new IllegalArgumentException("历史参考不能设置现售供货。");
        var actor = access.require(target, Field.SUMMARY, Action.REVIEW).subjectId();
        var params = key(target, change.mapping());
        var lots = String.join("\n", change.lots());
        var signature = String.join("\n", String.valueOf(change.version()), change.from().toString(),
                String.valueOf(change.until()), change.evidenceId().toString(), String.valueOf(change.lots().size()),
                lots, change.reason());
        var request = Map.of("actor", actor, "request", change.requestId(), "signature", signature);
        var replay = jdbc.sql("""
                select parameter_digest = sha256(convert_to(:signature, 'UTF8')) from supply_event
                where actor_id = :actor and request_id = :request and
                """ + TARGET).params(params).params(request).query(Boolean.class).optional();
        if (replay.isPresent()) {
            if (!replay.get()) throw new Conflict();
            return read(target, change.mapping());
        }
        long version = jdbc.sql("select coalesce(max(version), 0) from supply_event where " + TARGET)
                .params(params).query(Long.class).single();
        if (change.version() != version) throw new Conflict();
        var evidence = imports.read(target).candidates().stream().filter(row -> row.id().equals(change.evidenceId()))
                .findFirst().orElseThrow(Conflict::new);
        if (!listing.sku().equals(evidence.sku()) || !listing.variant().equals(evidence.variant())
                || (!change.lots().isEmpty() && !change.lots().contains(evidence.lot()))) {
            throw new IllegalArgumentException("请给出同款、同批的供货凭据。");
        }

        var offsets = Map.of("start", change.from().getOffset().getTotalSeconds(),
                "end", change.until() == null ? 0 : change.until().getOffset().getTotalSeconds());
        var now = jdbc.sql("""
                insert into supply_event (merchant_id, store_id, workspace, object_id, mapping, version, actor_id,
                    request_id, parameter_digest, evidence_id, evidence_revision, reason, lots, valid_during,
                    start_offset, end_offset, created_at)
                select :merchant, :store, 'PRODUCT', :object, :mapping, :version, :actor, :request,
                    sha256(convert_to(:signature, 'UTF8')), :source, :revision, :reason, string_to_array(:lots, chr(10)),
                    tstzrange(:since, :until, '[)'), :start, :end,
                    greatest(clock_timestamp(), max(created_at) + interval '1 microsecond')
                from supply_event where
                """ + TARGET + """
                returning created_at
                """).params(params).params(request).params(offsets).param("version", version + 1)
                .param("source", evidence.id()).param("revision", evidence.evidenceRevision())
                .param("reason", change.reason()).param("lots", lots)
                .param("since", change.from()).param("until", change.until())
                .query((rs, n) -> rs.getObject(1, OffsetDateTime.class)).single();

        // A correction in the middle of an interval leaves two adjacent fragments of the previous event.
        jdbc.sql("""
                with closed as (
                    update supply_window set superseded_at = :now
                    where superseded_at is null and valid_during && tstzrange(:since, :until, '[)') and
                """ + TARGET + """
                    returning *
                )
                insert into supply_window (merchant_id, store_id, workspace, object_id, mapping, version,
                    valid_during, start_offset, end_offset, recorded_at)
                select merchant_id, store_id, workspace, object_id, mapping, version, rest,
                       case when lower(rest) = lower(valid_during) then start_offset else :end end,
                       case when upper(rest) is not distinct from upper(valid_during) then end_offset else :start end,
                       :now
                from closed cross join lateral unnest(tstzmultirange(valid_during)
                    - tstzmultirange(tstzrange(:since, :until, '[)'))) as remaining(rest)
                """).params(params).params(offsets).param("now", now)
                .param("since", change.from()).param("until", change.until()).update();
        if (!change.lots().isEmpty()) {
            jdbc.sql("""
                    insert into supply_window (merchant_id, store_id, workspace, object_id, mapping, version,
                        valid_during, start_offset, end_offset, recorded_at)
                    select merchant_id, store_id, workspace, object_id, mapping, version,
                           valid_during, start_offset, end_offset, created_at
                    from supply_event where version = :version and
                    """ + TARGET).params(params).param("version", version + 1).update();
        }
        return read(target, change.mapping());
    }
}
