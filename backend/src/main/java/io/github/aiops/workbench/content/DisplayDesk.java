package io.github.aiops.workbench.content;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.content.DisplayReview.Finding;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.Catalog.Listing;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static io.github.aiops.workbench.content.DisplaySource.*;

/** One ordered stream per authorized listing. A receipt never changes a draft or a customer case. */
@Lazy
@Service
@Transactional
public class DisplayDesk {
    public enum Command { CREATE, RECORD, CLOSE }
    public static class Conflict extends RuntimeException {}
    public record Change(UUID requestId, long version, String mapping, Command action,
                         UUID targetId, Target target, Evidence evidence) {
        public Change {
            if (requestId == null || version < 0 || !supplied(mapping) || action == null
                    || (action == Command.CREATE) != (target != null)
                    || (action == Command.CREATE) != (targetId == null)
                    || (action == Command.RECORD) != (evidence != null)) throw new IllegalArgumentException();
        }

        UUID subject() {
            return targetId == null ? requestId : targetId;
        }
    }

    public record Step(long version, UUID actor, Instant recordedAt, Command action, Evidence evidence,
                       String note, Finding after, boolean disputed) {}
    public record Item(UUID id, Target target, Finding finding, Instant until, List<Step> history) {}
    public record CoverageRow(Listing listing, int missing, int match, int mismatch, int pending) {}
    public record State(String mapping, long version, List<CoverageRow> coverage, List<Item> items, boolean duplicate) {}

    private static final String SCOPE = """
            merchant_id = :tenant and store_id = :store and workspace = 'PRODUCT'
            and object_id = :object and mapping = :mapping
            """;
    private final AccessControl access;
    private final Catalog catalog;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    DisplayDesk(AccessControl access, Catalog catalog, JdbcClient jdbc, ObjectMapper json) {
        this.access = access;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.json = json;
    }

    private Map<String, Object> scope(ObjectKey material, String mapping) {
        return Map.of("tenant", material.merchantId(), "store", material.storeId(),
                "object", material.objectId(), "mapping", mapping);
    }

    public State read(ObjectKey material, String mapping) {
        catalog.require(material, mapping, Action.READ);
        return state(load(material), mapping, false);
    }

    // Freeze the authorized directory first. Missing inputs must not disappear in an inner join.
    private Map<String, Board> load(ObjectKey material) {
        var boards = new LinkedHashMap<String, Board>();
        for (var listing : catalog.visible(material)) boards.put(listing.mapping(), new Board(listing));
        jdbc.sql("""
                select mapping,actor_id,recorded_at,body from display_record
                where merchant_id = ? and store_id = ? and workspace = 'PRODUCT' and object_id = ?
                order by mapping, version
                """).params(material.merchantId(), material.storeId(), material.objectId())
                .query(rs -> {
                    var board = boards.get(rs.getString("mapping"));
                    if (board != null) board.append(json.readValue(rs.getString("body"), Change.class),
                            rs.getObject("actor_id", UUID.class), rs.getObject("recorded_at", OffsetDateTime.class).toInstant());
                });
        return boards;
    }

    private State state(Map<String, Board> boards, String mapping, boolean duplicate) {
        var board = boards.get(mapping);
        return new State(mapping, board.version, boards.values().stream().map(Board::coverage).toList(),
                board.records.values().stream().map(GoalRecord::item).toList(), duplicate);
    }

    private UUID authorize(ObjectKey material, Change command) {
        catalog.require(material, command.mapping(), Action.EDIT);
        catalog.require(material, command.mapping(), Action.REVIEW);
        return access.require(material, Field.ORIGINAL, Action.EDIT).subjectId();
    }

    public State apply(ObjectKey material, Change input) {
        authorize(material, input);
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("display/" + material + "/" + input.mapping()).query((rs, n) -> true).single();
        var actor = authorize(material, input);
        var params = scope(material, input.mapping());
        var body = json.writeValueAsString(input);
        var replay = jdbc.sql("""
                select actor_id = :actor and parameter_digest = sha256(convert_to(:body, 'UTF8'))
                from display_record where request_id = :request and
                """ + SCOPE).params(params).param("request", input.requestId()).param("actor", actor)
                .param("body", body).query(Boolean.class).optional();
        if (replay.isPresent() && !replay.get()) throw new Conflict();
        var boards = load(material);
        var board = boards.get(input.mapping());
        if (replay.isPresent() || board.duplicate(input)) return state(boards, input.mapping(), true);
        if (board.version != input.version()) throw new Conflict();
        var recorded = jdbc.sql("""
                insert into display_record (merchant_id,store_id,workspace,object_id,mapping,version,request_id,
                    actor_id,target_id,command,parameter_digest,body)
                values (:tenant,:store,'PRODUCT',:object,:mapping,:version,:request,:actor,:target,:command,
                    sha256(convert_to(:body, 'UTF8')),cast(:body as jsonb)) returning recorded_at
                """).params(params).param("version", board.version + 1).param("request", input.requestId())
                .param("actor", actor).param("target", input.subject()).param("command", input.action().name())
                .param("body", body).query(OffsetDateTime.class).single();
        board.append(input, actor, recorded.toInstant());
        return state(boards, input.mapping(), false);
    }

    private record Place(Position position, String locale) {}
    private static class GoalRecord {
        final UUID id;
        final Target target;
        final List<Step> history = new ArrayList<>();
        DisplayReview review;
        Instant until;

        GoalRecord(Listing listing, Change input) {
            id = input.requestId();
            target = input.target();
            review = new DisplayReview(listing, target, null);
        }

        Item item() {
            return new Item(id, target, review.finding(), until, history);
        }

        // A subsequently registered replacement can predate an already received observation.
        // Preserve prior decisions in the timeline and recompute only this bounded interval.
        void bound(Listing listing, Instant end) {
            until = end;
            review = new DisplayReview(listing, target, end);
            for (Step step : history) {
                if (step.evidence() != null) review.record(step.evidence(), step.disputed());
                if (step.action() == Command.CLOSE && review.finding().eligible()) review.close();
            }
        }
    }

    private static class Board {
        final Listing listing;
        final Map<UUID, GoalRecord> records = new LinkedHashMap<>();
        final Map<Place, List<GoalRecord>> positions = new HashMap<>();
        final Map<EventKey, List<Evidence>> originals = new HashMap<>();
        long version;

        Board(Listing listing) {
            this.listing = listing;
        }

        CoverageRow coverage() {
            int missing = 0, match = 0, mismatch = 0, pending = 0;
            for (var goal : records.values()) {
                if (goal.until != null) continue;
                Finding found = goal.review.finding();
                if (found.missing()) missing++;
                else switch (found.display()) {
                    case MATCH -> match++;
                    case MISMATCH -> mismatch++;
                    default -> pending++;
                }
            }
            return new CoverageRow(listing, missing, match, mismatch, pending);
        }

        boolean duplicate(Change input) {
            Evidence item = input.evidence();
            if (item == null) return false;
            if (!records.containsKey(input.targetId())) throw new IllegalArgumentException();
            return originals.getOrDefault(item.key(), List.of()).stream().anyMatch(item::sameOriginal);
        }

        void append(Change command, UUID actor, Instant at) {
            version++;
            var selected = records.get(command.subject());
            if (command.action() == Command.CREATE) selected = new GoalRecord(listing, command);
            if (selected == null) throw new IllegalArgumentException();
            var target = selected.target;
            var place = new Place(target.location(), target.locale());
            var goals = positions.computeIfAbsent(place, k -> new ArrayList<>());
            var evidence = command.evidence();
            if (evidence == null) {
                if (command.action() == Command.CREATE) {
                    register(goals, selected);
                    records.put(selected.id, selected);
                    goals.add(selected);
                } else {
                    if (selected.until != null) throw new Conflict();
                    selected.review.close();
                }
                selected.history.add(new Step(version, actor, at, command.action(), null,
                        command.action() == Command.CREATE ? "登记核验范围" : "完成本位置核验", selected.review.finding(), false));
                return;
            }
            var known = originals.computeIfAbsent(evidence.key(), k -> new ArrayList<>());
            boolean disputed = !known.isEmpty();
            known.add(evidence);
            for (var goal : goals) {
                // Observations can answer more than one question at this exact location.
                // A receipt belongs exclusively to its declared operation.
                if (goal != selected && (evidence.kind() != Kind.OBSERVATION
                        || evidence.excluded(listing, target) != null)) continue;
                String note = goal.review.record(evidence, disputed);
                if (disputed) note = "同一来源标识异文，待复核 · " + note;
                goal.history.add(new Step(version, actor, at, command.action(), evidence, note,
                        goal.review.finding(), disputed));
            }
        }

        private void register(List<GoalRecord> goals, GoalRecord selected) {
            Target next = selected.target;
            for (var previous : goals) {
                if (previous.target.revision().equals(next.revision()) && previous.target.goal() == next.goal()) {
                    throw new Conflict();
                }
                if (previous.target.goal() == Goal.CURRENT || next.goal() == Goal.CURRENT) continue;
                if (previous.target.operation().equals(next.operation())
                        || !instant(next.changedAt()).isAfter(instant(previous.target.changedAt()))) throw new Conflict();
                if (previous.until == null) previous.bound(listing, instant(next.changedAt()));
            }
        }
    }
}
