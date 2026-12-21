package io.github.aiops.workbench.facts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Immutable field decisions and their currently known, purpose-specific intervals. */
@Lazy
@Service
@Transactional
public class FactReviews {
    public enum ActionType { APPROVE, REJECT, RETURN, CORRECT, REVOKE, SUSPEND }
    public enum Part { FULL, MAX }
    public enum Purpose { CONTENT, ANSWER, INTERNAL }

    /** Resolve two competing sources together, using the same expected revision for each named shop. */
    public record Resolution(UUID requestId, long version, long importVersion, UUID acceptedId, UUID rejectedId,
                             List<String> mappings, String lot, Part part, List<Purpose> purposes, OffsetDateTime from,
                             OffsetDateTime until, String reason, String condition) {
        public Resolution {
            if (acceptedId == null || rejectedId == null || acceptedId.equals(rejectedId)
                    || mappings == null || mappings.isEmpty() || mappings.stream().distinct().count() != mappings.size()
                    || mappings.stream().anyMatch(m -> m == null || m.isBlank() || m.length() > 100)
                    || condition == null || condition.isBlank() || condition.strip().length() > 500
                    || condition.indexOf('\0') >= 0) throw new IllegalArgumentException("请核对冲突来源、店铺和适用条件。");
            mappings = List.copyOf(mappings);
            condition = condition.strip();
        }

        Change approval(String mapping) {
            return new Change(requestId, version, importVersion, acceptedId, mapping, lot, ActionType.APPROVE, part,
                    purposes, from, until, reason, null);
        }

        String signature() {
            return "resolve/" + rejectedId + "/" + mappings.stream().sorted().map(m -> m.length() + ":" + m)
                    .collect(Collectors.joining()) + "/" + condition.length() + ":" + condition;
        }
    }

    public record Change(UUID requestId, long version, long importVersion, UUID rowId, String mapping, String lot,
                         ActionType action, Part part, List<Purpose> purposes, OffsetDateTime from,
                         OffsetDateTime until, String reason, UUID predecessorId) {
        public Change {
            if (requestId == null || rowId == null || version < 0 || importVersion < 1 || mapping == null
                    || lot == null || lot.length() > 64 || lot.codePoints().anyMatch(Character::isISOControl)
                    || action == null || part == null || purposes == null || purposes.isEmpty()
                    || purposes.stream().anyMatch(p -> p == null) || from == null || from.getNano() % 1000 != 0
                    || until != null && (!until.isAfter(from) || until.getNano() % 1000 != 0)
                    || reason == null || reason.isBlank() || reason.strip().length() > 500 || reason.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("请确认依据、用途、起止时间与审核理由。");
            }
            boolean requiresPrior = action == ActionType.CORRECT || action == ActionType.REVOKE || action == ActionType.SUSPEND;
            if (requiresPrior != (predecessorId != null)) throw new IllegalArgumentException("请核对原决定。");
            purposes = purposes.stream().distinct().sorted().toList();
            lot = lot.strip();
            reason = reason.strip();
        }

        boolean closing() {
            return action == ActionType.REVOKE || action == ActionType.SUSPEND;
        }

        boolean approving() {
            return action == ActionType.APPROVE || action == ActionType.CORRECT;
        }

        String uses() {
            return purposes.stream().map(Enum::name).collect(Collectors.joining(","));
        }

        String signature() {
            return String.join("\n", Long.toString(version), Long.toString(importVersion), rowId.toString(), lot,
                    action.name(), part.name(), uses(), from.toString(), String.valueOf(until),
                    String.valueOf(predecessorId), reason);
        }
    }

    public record Grant(Purpose purpose, OffsetDateTime from, OffsetDateTime until) {
        boolean contains(OffsetDateTime at) {
            return !at.isBefore(from) && (until == null || at.isBefore(until));
        }

        boolean covers(Change change) {
            return !change.from().isBefore(from) &&
                    (until == null || change.until() != null && !change.until().isAfter(until));
        }

        boolean overlaps(Change change) {
            return (until == null || change.from().isBefore(until)) &&
                    (change.until() == null || from.isBefore(change.until()));
        }
    }

    public record Decision(UUID id, long version, UUID actorId, Instant at, UUID rowId, long sourceVersion,
                           long evidenceRevision, String mapping, String lot, String attribute, Part part, String value,
                           String unit, String level, ActionType action, List<Purpose> purposes, OffsetDateTime from,
                           OffsetDateTime until, String reason, UUID predecessorId, List<Grant> grants,
                           UUID authorityId, boolean selfReview, UUID rejectedId, String condition) {
        public Decision(UUID id, long version, UUID actorId, Instant at, UUID rowId, long sourceVersion,
                        long evidenceRevision, String mapping, String lot, String attribute, Part part, String value,
                        String unit, String level, ActionType action, List<Purpose> purposes, OffsetDateTime from,
                        OffsetDateTime until, String reason, UUID predecessorId, List<Grant> grants,
                        UUID authorityId, boolean selfReview) {
            this(id, version, actorId, at, rowId, sourceVersion, evidenceRevision, mapping, lot, attribute, part,
                    value, unit, level, action, purposes, from, until, reason, predecessorId, grants,
                    authorityId, selfReview, null, "");
        }

        Decision scoped(Grant grant) {
            return new Decision(id, version, actorId, at, rowId, sourceVersion, evidenceRevision, mapping, lot,
                    attribute, part, value, unit, level, action, List.of(grant.purpose()), grant.from(), grant.until(),
                    reason, predecessorId, List.of(grant), authorityId, selfReview, rejectedId, condition);
        }
    }

    public record State(long version, List<Decision> decisions) {}

    public static class Conflict extends RuntimeException {
        Conflict() {
            this("STALE_REVISION");
        }

        private Conflict(String code) {
            super(code);
        }

        public String code() {
            return getMessage();
        }
    }

    private final Catalog catalog;
    private final FactImports imports;
    private final Revisions revisions;
    private final AccessControl access;
    private final JdbcClient jdbc;

    FactReviews(Catalog catalog, FactImports imports, Revisions revisions, AccessControl access, JdbcClient jdbc) {
        this.catalog = catalog;
        this.imports = imports;
        this.revisions = revisions;
        this.access = access;
        this.jdbc = jdbc;
    }

    private static final String TARGET = """
            merchant_id = :merchant and store_id = :store and workspace = 'PRODUCT'
            and object_id = :object and mapping = :mapping
            """;

    private static Map<String, Object> key(ObjectKey target, String mapping) {
        return Map.of("merchant", target.merchantId(), "store", target.storeId(),
                "object", target.objectId(), "mapping", mapping);
    }

    public State read(ObjectKey target, String mapping) {
        catalog.require(target, mapping, Action.READ);
        if (revisions.lockForRead(target) == 0) return new State(0, List.of());
        catalog.require(target, mapping, Action.READ);
        return history(target, mapping);
    }

    /** Apply the recorded approval itself, never fill a missing component from a newer proposal. */
    public List<Decision> effective(ObjectKey target, String mapping, String lot, String attribute,
                                    Purpose purpose, OffsetDateTime at) {
        var state = read(target, mapping);
        return state.decisions().stream().filter(d -> d.lot().equals(lot) && d.attribute().equals(attribute))
                .flatMap(d -> d.grants().stream().filter(g -> g.purpose() == purpose && g.contains(at))
                        .map(d::scoped)).toList();
    }

    private static OffsetDateTime instant(ResultSet rs, String name) throws SQLException {
        var value = rs.getObject(name + "_at", OffsetDateTime.class);
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.ofTotalSeconds(rs.getInt(name + "_offset")));
    }

    private record Slice(UUID decision, Grant grant) {}

    private State history(ObjectKey target, String mapping) {
        var key = key(target, mapping);
        var visible = revisions.history(target).stream()
                .filter(e -> !e.withdrawn() && e.operation() == Revisions.Operation.CITE)
                .map(Revisions.Entry::revision).collect(Collectors.toSet());
        var slices = jdbc.sql("""
                select *, lower(valid_during) as start_at, upper(valid_during) as end_at
                from fact_grant where superseded_at is null and
                """ + TARGET + " order by purpose, start_at").params(key).query((rs, n) ->
                new Slice(rs.getObject("decision_id", UUID.class), new Grant(Purpose.valueOf(rs.getString("purpose")),
                        instant(rs, "start"), instant(rs, "end")))).list().stream()
                .collect(Collectors.groupingBy(Slice::decision, Collectors.mapping(Slice::grant, Collectors.toList())));
        // A superseding upload alone does not cancel an approval. Retraction and loss of trust do.
        var history = jdbc.sql("""
                select d.*, lower(d.valid_during) as start_at, upper(d.valid_during) as end_at,
                    d.authority_id is null or exists (
                        select 1 from staff_trust t
                        where (t.merchant_id,t.store_id,t.workspace,t.object_id,t.mapping,t.id) =
                              (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.id)
                    ) as trusted
                from fact_decision d where
                """ + TARGET + " order by version desc").params(key).query((rs, n) -> {
                    var id = rs.getObject("id", UUID.class);
                    var purposes = Arrays.stream(rs.getString("purposes").split(",")).map(Purpose::valueOf).toList();
                    return new Decision(id, rs.getLong("version"), rs.getObject("actor_id", UUID.class),
                            rs.getTimestamp("created_at").toInstant(), rs.getObject("row_id", UUID.class),
                            rs.getLong("source_version"), rs.getLong("evidence_revision"), mapping, rs.getString("lot"),
                            rs.getString("attribute"), Part.valueOf(rs.getString("part")), rs.getString("approved_value"),
                            rs.getString("unit"), rs.getString("level"), ActionType.valueOf(rs.getString("action")),
                            purposes, instant(rs, "start"), instant(rs, "end"), rs.getString("reason"),
                            rs.getObject("predecessor_id", UUID.class),
                            rs.getBoolean("trusted") ? slices.getOrDefault(id, List.of()) : List.of(),
                            rs.getObject("authority_id", UUID.class), rs.getBoolean("self_review"),
                            rs.getObject("rejected_id", UUID.class), rs.getString("condition_text"));
                }).list();
        return new State(history.isEmpty() ? 0 : history.getFirst().version(),
                history.stream().filter(d -> visible.contains(d.evidenceRevision())).toList());
    }

    public State decide(ObjectKey target, Change change) {
        catalog.require(target, change.mapping(), Action.REVIEW);
        if (revisions.lockForReview(target) == 0) throw new Conflict();
        return decide(target, change, null);
    }

    public List<Decision> resolve(ObjectKey target, Resolution resolution) {
        for (var mapping : resolution.mappings()) catalog.require(target, mapping, Action.REVIEW);
        if (revisions.lockForReview(target) == 0) throw new Conflict();
        return resolution.mappings().stream().map(mapping -> {
            var state = decide(target, resolution.approval(mapping), resolution);
            return state.decisions().stream().filter(d -> d.version() == resolution.version() + 1)
                    .findFirst().orElseThrow(Conflict::new);
        }).toList();
    }

    private State decide(ObjectKey target, Change change, Resolution resolution) {
        var listing = catalog.require(target, change.mapping(), Action.REVIEW);
        var actor = access.require(target, Field.SUMMARY, Action.REVIEW).subjectId();
        var params = new HashMap<>(key(target, change.mapping()));
        params.put("actor", actor);
        params.put("request", change.requestId());
        params.put("signature", resolution == null ? change.signature() : resolution.signature() + change.signature());
        var replay = jdbc.sql("""
                select parameter_digest = sha256(convert_to(:signature, 'UTF8'))
                from fact_decision where actor_id = :actor and request_id = :request and
                """ + TARGET).params(params).query(Boolean.class).optional();
        if (replay.isPresent()) {
            if (!replay.get()) throw new Conflict("KEY_CONFLICT");
            return history(target, change.mapping());
        }
        var current = history(target, change.mapping());
        var materials = imports.read(target);
        if (current.version() != change.version() || materials.version() != change.importVersion()) throw new Conflict();
        var rows = change.closing() ? materials.batches().stream().flatMap(b -> b.rows().stream())
                : materials.candidates().stream();
        var row = rows.filter(r -> r.id().equals(change.rowId())).findFirst().orElseThrow(Conflict::new);
        checkScope(change, listing, row, current);
        String value = change.approving() ? approvedValue(change.part(), row) : "";
        boolean self = !change.closing() && row.conflict() && actor.equals(row.actorId());
        if (resolution != null) {
            var rejected = materials.candidates().stream().filter(r -> r.id().equals(resolution.rejectedId()))
                    .findFirst().orElseThrow(Conflict::new);
            checkScope(change, listing, rejected, current);
            if (!row.lot().equals(rejected.lot()) || !row.attribute().equals(rejected.attribute())
                    || !row.level().equals(rejected.level()) || !row.normalizedUnit().equals(rejected.normalizedUnit())
                    || value.equals(approvedValue(change.part(), rejected))) {
                throw new IllegalArgumentException("请核对同一批次、属性和口径上有冲突的两项依据。");
            }
            self |= actor.equals(rejected.actorId());
        }

        var time = jdbc.sql("""
                select greatest(clock_timestamp(), max(created_at) + interval '1 microsecond')
                from fact_decision where
                """ + TARGET).params(params).query(OffsetDateTime.class).single();
        params.put("time", time);
        params.put("id", UUID.randomUUID());
        params.put("version", current.version() + 1);
        params.put("importVersion", materials.version());
        params.put("row", row.id());
        params.put("source", row.sourceVersion());
        params.put("revision", row.evidenceRevision());
        params.put("lot", change.lot());
        params.put("attribute", row.attribute());
        params.put("part", change.part().name());
        params.put("purposes", change.uses());
        params.put("start", change.from());
        params.put("end", change.until());
        params.put("startOffset", change.from().getOffset().getTotalSeconds());
        params.put("endOffset", change.until() == null ? 0 : change.until().getOffset().getTotalSeconds());
        var authority = authority(params, self, change.action());
        if (self && authority == null) throw new AccessDeniedException("Independent review required");
        jdbc.sql("""
                insert into fact_decision (merchant_id,store_id,workspace,object_id,mapping,id,version,actor_id,
                    request_id,parameter_digest,created_at,import_version,row_id,source_version,evidence_revision,
                    lot,attribute,part,approved_value,unit,level,action,purposes,valid_during,start_offset,end_offset,
                    reason,predecessor_id,authority_id,self_review,rejected_id,condition_text)
                values (:merchant,:store,'PRODUCT',:object,:mapping,:id,:version,:actor,:request,
                    sha256(convert_to(:signature, 'UTF8')),:time,:importVersion,:row,:source,:revision,
                    :lot,:attribute,:part,:value,:unit,:level,:action,:purposes,tstzrange(:start,:end,'[)'),
                    :startOffset,:endOffset,:reason,:previous,:authority,:self,:rejected,:condition)
                """).params(params).param("value", value).param("unit", row.normalizedUnit()).param("level", row.level())
                .param("action", change.action().name()).param("reason", change.reason())
                .param("rejected", resolution == null ? null : resolution.rejectedId())
                .param("condition", resolution == null ? "" : resolution.condition())
                .param("previous", change.predecessorId()).param("authority", authority).param("self", self).update();
        if (change.approving() || change.closing()) replace(params, change.approving());
        return read(target, change.mapping());
    }

    private UUID authority(Map<String, Object> params, boolean self, ActionType action) {
        if (!self && action != ActionType.APPROVE) return null;
        return jdbc.sql("""
                select id from review_authority where kind = :kind and (subject_id is null or subject_id = :actor)
                    and row_id = :row and source_version = :source and lot = :lot and part = :part
                    and purposes = :purposes and valid_during @> tstzrange(:start,:end,'[)')
                    and revoked_at is null and trusted_during @> :time and
                """ + TARGET + " order by id limit 1").params(params).param("kind", self ? "SELF" : "UPSTREAM")
                .query(UUID.class).optional().orElse(null);
    }

    private static void checkScope(Change change, Catalog.Listing listing, Row row, State current) {
        if (!listing.sku().equals(row.sku()) || !listing.variant().equals(row.variant())) {
            throw new AccessDeniedException("Product unavailable");
        }
        boolean historical = listing.market().equals("HISTORY");
        if (historical && !change.purposes().equals(List.of(Purpose.INTERNAL))) {
            throw new AccessDeniedException("Internal reference only");
        }
        if (historical != change.lot().isEmpty()
                || change.predecessorId() == null && !row.lot().isBlank() && !row.lot().equals(change.lot())) {
            throw new IllegalArgumentException("请核对目标批次。");
        }
        if (change.predecessorId() != null) {
            var prior = current.decisions().stream().filter(d -> d.id().equals(change.predecessorId()))
                    .findFirst().orElseThrow(Conflict::new);
            if (!prior.lot().equals(change.lot()) || !prior.attribute().equals(row.attribute())
                    || change.closing() && (!prior.rowId().equals(row.id()) || prior.part() != change.part())
                    || !change.purposes().stream().allMatch(p -> prior.grants().stream()
                            .anyMatch(g -> g.purpose() == p && g.covers(change)))) throw new Conflict();
        } else if (change.approving() && current.decisions().stream()
                .filter(d -> d.lot().equals(change.lot()) && d.attribute().equals(row.attribute()))
                .flatMap(d -> d.grants().stream())
                .anyMatch(g -> change.purposes().contains(g.purpose()) && g.overlaps(change))) {
            throw new Conflict();
        }
    }

    private static final Set<String> COLORS = Set.of("黑色", "白色", "红色", "蓝色", "灰色", "绿色", "黄色", "银色",
            "black", "white", "red", "blue", "grey", "gray", "green", "yellow", "silver");

    private static String approvedValue(Part part, Row row) {
        var value = row.normalizedValue();
        if (row.warning().isEmpty() && !value.isBlank()) {
            if (row.attribute().equals("thickness") && row.normalizedUnit().equals("mm")) {
                boolean range = value.startsWith("[") || value.startsWith("(");
                if (range || value.startsWith("≤") || value.startsWith("<")) {
                    if (part == Part.FULL) return value;
                    return range ? value.substring(value.indexOf(',') + 1, value.length() - 1) : value.substring(1);
                }
            } else if (part == Part.FULL) {
                if (row.attribute().equals("color") && COLORS.contains(value)) return value;
                if (row.attribute().equals("quantity") && row.level().equals("box")
                        && row.normalizedUnit().equals("枚")) return value;
            }
        }
        throw new IllegalArgumentException("此项缺少可批准的分量或口径，请核实原文。");
    }

    // The mapping lock and checkScope protect live grants. Retired trust cannot block fresh approval.
    // Preserve both disjoint remainders, including their original and newly introduced offsets.
    private void replace(Map<String, Object> params, boolean approve) {
        jdbc.sql("""
                with closed as (
                    update fact_grant set superseded_at = :time
                    where superseded_at is null and attribute = :attribute and lot = :lot
                      and purpose = any(string_to_array(:purposes, ','))
                      and valid_during && tstzrange(:start,:end,'[)') and
                """ + TARGET + """
                    returning *
                )
                insert into fact_grant (merchant_id,store_id,workspace,object_id,mapping,decision_id,lot,attribute,
                    purpose,valid_during,start_offset,end_offset,recorded_at)
                select merchant_id,store_id,workspace,object_id,mapping,decision_id,lot,attribute,purpose,span,
                    case when lower(span) = lower(valid_during) then start_offset else :endOffset end,
                    case when upper(span) is not distinct from upper(valid_during) then end_offset else :startOffset end,
                    :time
                from closed cross join lateral unnest(
                    tstzmultirange(valid_during) - tstzmultirange(tstzrange(:start,:end,'[)'))) parts(span)
                """).params(params).update();
        if (approve) {
            jdbc.sql("""
                    insert into fact_grant (merchant_id,store_id,workspace,object_id,mapping,decision_id,lot,attribute,
                        purpose,valid_during,start_offset,end_offset,recorded_at)
                    select :merchant,:store,'PRODUCT',:object,:mapping,:id,:lot,:attribute,
                        unnest(string_to_array(:purposes, ',')),tstzrange(:start,:end,'[)'),:startOffset,:endOffset,:time
                    """).params(params).update();
        }
    }
}
