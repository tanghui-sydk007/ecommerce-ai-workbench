package io.github.aiops.workbench.content;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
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
                       String note, Finding after, boolean disputed, boolean historyOnly) {}
    public record Item(UUID id, Target target, Finding finding, Instant until, List<Step> history,
                       UUID observationRef) {
        /** Select the same original as the review, including ties, without attributing it to the goal owner. */
        public Step observation(Listing listing) {
            if (until != null || finding.value() == null) return null;
            var review = new DisplayReview(listing, target, null);
            for (var step : history) {
                if (!step.historyOnly() && step.evidence() != null) review.record(step.evidence(), step.disputed());
            }
            var actual = review.currentObservation();
            if (actual == null || !finding.asOf().equals(actual.observedAt())
                    || !finding.value().equals(actual.value())) return null;
            return history.stream().filter(step -> step.evidence() == actual).findFirst().orElseThrow();
        }
    }
    /** A citation of a specific observation, not a receipt or a copy of the source file. */
    public record Observation(UUID reference, long version, Listing listing, Position location, String locale,
                              Goal goal, String targetRevision, String expected, String observedRevision,
                              Method method, String sourceRevision,
                              String observedAt, String receivedAt, String value, Coverage coverage,
                              DisplayReview.Status current, DisplayReview.Status display) {}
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
    private final ApplicationEventPublisher events;

    /** Published inside the listing transaction. Consumers re-read by scope, never copy the original. */
    public record Recorded(ObjectKey material, String mapping, long version) {}

    DisplayDesk(AccessControl access, Catalog catalog, JdbcClient jdbc, ObjectMapper json, ApplicationEventPublisher events) {
        this.access = access;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    private Map<String, Object> scope(ObjectKey material, String mapping) {
        return Map.of("tenant", material.merchantId(), "store", material.storeId(),
                "object", material.objectId(), "mapping", mapping);
    }

    public State read(ObjectKey material, String mapping) {
        catalog.require(material, mapping, Action.READ);
        return state(load(material, mapping, Long.MAX_VALUE), mapping, false);
    }

    /** Recheck live grants and the exact original. A citation must never redirect to a different step. */
    public Observation observation(ObjectKey material, String mapping, UUID reference) {
        if (reference == null) throw new AccessDeniedException("Unavailable");
        catalog.require(material, mapping, Action.READ);
        var board = load(material, mapping, Long.MAX_VALUE).get(mapping);
        if (board == null) throw new AccessDeniedException("Unavailable");
        for (var goal : board.records.values()) {
            var observed = goal.observation(material, board.listing, reference);
            if (observed != null) return observed;
        }
        throw new AccessDeniedException("Unavailable");
    }

    /**
     * Compare the new proof with each original that could have justified a decision at this place.
     * The original's interval may now be archived. A new goal alone cannot disprove the reading.
     * Return ledger versions only, never dependent cases or copies of the evidence.
     */
    public List<Long> invalidated(Recorded event, Target target, Instant since) {
        return invalidated(event, target, since, null);
    }

    public List<Long> invalidated(Recorded event, Target target, Instant since, Instant until) {
        catalog.require(event.material(), event.mapping(), Action.READ);
        var board = load(event.material(), event.mapping(), event.version()).get(event.mapping());
        if (board == null || board.version != event.version()) throw new Conflict();
        var timeline = board.positions.get(new Place(target.location(), target.locale()));
        if (timeline == null || timeline.proofs.isEmpty()) return List.of();
        var newest = timeline.proofs.getLast();
        if (newest.version() != event.version()) return List.of();
        return invalidated(board.listing, target, since, until, timeline.proofs);
    }

    static List<Long> invalidated(Listing listing, Target target, Instant since, Instant until, List<Proof> proofs) {
        var newest = proofs.getLast();
        var observedAt = instant(newest.evidence().observedAt());
        var correctedKey = newest.disputed() ? newest.evidence().key() : null;
        // A matching reading can have several witnesses. A correction to any one of
        // them disputes the entire finding at that instant, whichever version was pinned.
        var witnesses = new LinkedHashMap<Long, Instant>();
        var invalid = new HashSet<Instant>();
        for (var prior : proofs) {
            if (prior.version() >= newest.version() || prior.disputed()) continue;
            var at = instant(prior.evidence().observedAt());
            // A later supply split must not hide the original or its corroborating witnesses.
            // The cutoff still separates independent observations at different times.
            boolean sameInstant = at != null && at.equals(observedAt);
            var review = new DisplayReview(listing, target, since, correctedKey != null || sameInstant ? null : until);
            review.record(prior.evidence(), false);
            if (review.finding().current() != DisplayReview.Status.MATCH) continue;
            witnesses.put(prior.version(), at);
            // A correction challenges its source event. Use that event's original time for the group.
            if (correctedKey != null && !correctedKey.equals(prior.evidence().key())) continue;
            review.record(newest.evidence(), newest.disputed());
            var status = review.finding().current();
            if (status == DisplayReview.Status.CONFLICT || status == DisplayReview.Status.MISMATCH) {
                invalid.add(at);
            }
        }
        return witnesses.entrySet().stream().filter(e -> invalid.contains(e.getValue()))
                .map(Map.Entry::getKey).toList();
    }

    // Freeze the authorized directory first. Missing inputs must not disappear in an inner join.
    private Map<String, Board> load(ObjectKey material, String mapping, long through) {
        var boards = new LinkedHashMap<String, Board>();
        for (var listing : catalog.visible(material)) boards.put(listing.mapping(), new Board(material, listing));
        jdbc.sql("""
                select mapping,actor_id,recorded_at,body from display_record
                where merchant_id = ? and store_id = ? and workspace = 'PRODUCT' and object_id = ?
                    and (mapping <> ? or version <= ?)
                order by mapping, version
                """).params(material.merchantId(), material.storeId(), material.objectId(), mapping, through)
                .query(rs -> {
                    var board = boards.get(rs.getString("mapping"));
                    if (board != null) board.append(json.readValue(rs.getString("body"), Change.class),
                            rs.getObject("actor_id", UUID.class),
                            rs.getObject("recorded_at", OffsetDateTime.class).toInstant(), true);
                });
        return boards;
    }

    private State state(Map<String, Board> boards, String mapping, boolean duplicate) {
        var board = boards.get(mapping);
        return new State(mapping, board.version, boards.values().stream().map(Board::coverage).toList(),
                board.records.values().stream().map(g -> g.item(board.material, board.listing)).toList(), duplicate);
    }

    private UUID authorize(ObjectKey material, Change command) {
        catalog.require(material, command.mapping(), Action.EDIT);
        catalog.require(material, command.mapping(), Action.REVIEW);
        return access.require(material, Field.ORIGINAL, Action.EDIT).subjectId();
    }

    private void lock(ObjectKey material, String mapping) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("display/" + material + "/" + mapping).query((rs, n) -> true).single();
    }

    /** A dependent decision must hold the same lock as observations until commit. */
    public void lockForDecision(ObjectKey material, String mapping) {
        catalog.require(material, mapping, Action.READ);
        lock(material, mapping);
    }

    public State apply(ObjectKey material, Change input) {
        authorize(material, input);
        lock(material, input.mapping());
        var actor = authorize(material, input);
        var params = scope(material, input.mapping());
        var body = json.writeValueAsString(input);
        var replay = jdbc.sql("""
                select case when actor_id = :actor and parameter_digest = sha256(convert_to(:body, 'UTF8'))
                       then result_version else 0 end
                from display_request where request_id = :request and
                """ + SCOPE).params(params).param("request", input.requestId()).param("actor", actor)
                .param("body", body).query(Long.class).optional();
        if (replay.isPresent() && replay.get() == 0L) throw new Conflict();
        var boards = load(material, input.mapping(), replay.orElse(Long.MAX_VALUE));
        var board = boards.get(input.mapping());
        if (replay.isPresent()) return state(boards, input.mapping(), true);
        if (board.version != input.version()) throw new Conflict();
        boolean duplicate = board.duplicate(input);
        if (!duplicate) append(board, params, actor, input, body);
        jdbc.sql("""
                insert into display_request (merchant_id,store_id,workspace,object_id,mapping,request_id,
                    actor_id,parameter_digest,result_version)
                values (:tenant,:store,'PRODUCT',:object,:mapping,:request,:actor,sha256(convert_to(:body, 'UTF8')),:version)
                """).params(params).param("version", board.version).param("request", input.requestId())
                .param("actor", actor).param("body", body).update();
        if (!duplicate && input.action() == Command.RECORD) {
            events.publishEvent(new Recorded(material, input.mapping(), board.version));
        }
        authorize(material, input);
        return state(boards, input.mapping(), duplicate);
    }

    private void append(Board board, Map<String, Object> params, UUID actor, Change input, String body) {
        var recorded = jdbc.sql("""
                insert into display_record (merchant_id,store_id,workspace,object_id,mapping,version,request_id,
                    actor_id,target_id,command,body)
                values (:tenant,:store,'PRODUCT',:object,:mapping,:version,:request,:actor,:target,:command,
                    cast(:body as jsonb)) returning recorded_at
                """).params(params).param("version", board.version + 1).param("request", input.requestId())
                .param("actor", actor).param("target", input.subject()).param("command", input.action().name())
                .param("body", body).query(OffsetDateTime.class).single();
        board.append(input, actor, recorded.toInstant(), false);
    }

    private record Place(Position position, String locale) {}
    record Proof(long version, UUID actor, Instant at, Evidence evidence, boolean disputed) {}
    private static class Timeline {
        final List<GoalRecord> goals = new ArrayList<>();
        final List<Proof> proofs = new ArrayList<>();
        Instant lastChange;
    }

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

        Item item(ObjectKey material, Listing listing) {
            var observed = observation(material, listing, null);
            return new Item(id, target, review.finding(), until, history,
                    observed == null ? null : observed.reference());
        }

        private UUID reference(ObjectKey material, Listing listing, Step step) {
            // Stable locator only, never an access token. Scope even identical client IDs to their ledger.
            String scope = material.merchantId() + "/" + material.storeId() + "/" + material.objectId()
                    + "/" + listing.mapping() + "/" + id + "/" + step.version();
            return UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8));
        }

        Observation observation(ObjectKey material, Listing listing, UUID requested) {
            var current = review.currentObservation();
            if (until != null || current == null) return null;
            // The board shows the current selection. A shared link reads its own original and receipt time.
            var step = history.stream().filter(s -> requested == null ? s.evidence() == current
                    : review.supports(s.evidence()) && reference(material, listing, s).equals(requested))
                    .findFirst().orElse(null);
            if (step == null) return null;
            var evidence = step.evidence();
            var reference = reference(material, listing, step);
            var found = review.finding();
            return new Observation(reference, step.version(), listing, target.location(), target.locale(),
                    target.goal(), target.revision(), target.expected(), evidence.observedRevision(), evidence.method(),
                    evidence.sourceRevision(), evidence.observedAt(), evidence.receivedAt(), evidence.value(),
                    evidence.coverage(), found.current(), found.display());
        }

        void log(long version, UUID actor, Instant at, Change command, String note, boolean historyOnly) {
            history.add(new Step(version, actor, at, command.action(), command.evidence(),
                    note, review.finding(), false, historyOnly));
        }

        // A subsequently registered replacement can predate an already received observation.
        // Preserve prior decisions in the timeline and recompute only this bounded interval.
        void bound(Listing listing, Instant start, Instant end) {
            until = end;
            review = new DisplayReview(listing, target, start, end);
            for (Step step : history) {
                if (step.historyOnly()) continue;
                if (step.evidence() != null) review.record(step.evidence(), step.disputed());
                if (step.action() == Command.CLOSE && review.finding().eligible() && !review.finding().closed()) {
                    review.close();
                }
            }
        }

        void observe(Proof proof, boolean reused) {
            String note = review.record(proof.evidence(), proof.disputed());
            if (proof.disputed()) note = "同一来源标识异文，待复核 · " + note;
            if (reused) note = "沿用原件复核 · " + note;
            history.add(new Step(proof.version(), proof.actor(), proof.at(), Command.RECORD, proof.evidence(),
                    note, review.finding(), proof.disputed(), false));
        }
    }

    private static class Board {
        final ObjectKey material;
        final Listing listing;
        final Map<UUID, GoalRecord> records = new LinkedHashMap<>();
        final Map<Place, Timeline> positions = new HashMap<>();
        final Map<EventKey, List<Evidence>> originals = new HashMap<>();
        final Map<EventKey, List<Evidence>> invalidTimes = new HashMap<>();
        long version;

        Board(ObjectKey material, Listing listing) {
            this.material = material;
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
            // Never store an original under another listing's grants, even as a rejected clue.
            var goal = records.get(input.targetId());
            if (goal == null || item.scopeError(listing, goal.target) != null) throw new IllegalArgumentException();
            return seen(item);
        }

        private boolean seen(Evidence item) {
            if (originals.getOrDefault(item.key(), List.of()).stream().anyMatch(item::sameOriginal)) return true;
            // An impossible receipt must not reserve the event against a corrected arrival.
            var clues = invalidTimes.get(item.key());
            return clues != null && clues.stream().anyMatch(old -> item.sameOriginal(old)
                    && instant(item.receivedAt()).equals(instant(old.receivedAt())));
        }

        void append(Change command, UUID actor, Instant at, boolean replay) {
            version++;
            var selected = records.get(command.subject());
            if (command.action() == Command.CREATE) selected = new GoalRecord(listing, command);
            if (selected == null) throw new IllegalArgumentException();
            var target = selected.target;
            var place = new Place(target.location(), target.locale());
            var timeline = positions.computeIfAbsent(place, k -> new Timeline());
            if (command.action() == Command.CREATE) {
                register(timeline, selected);
                records.put(selected.id, selected);
                timeline.goals.add(selected);
                selected.log(version, actor, at, command, "登记核验范围", false);
                return;
            }
            if (command.action() == Command.CLOSE) {
                if (selected.until != null) throw new Conflict();
                var finding = selected.review.finding();
                // A historical close may have depended on a now excluded proof.
                if (replay && (!finding.eligible() || finding.closed())) {
                    selected.log(version, actor, at, command, "历史完成操作未生效，请复核依据", true);
                    return;
                }
                selected.review.close();
                selected.log(version, actor, at, command, "完成本位置核验", false);
                return;
            }
            // Use the original database timestamp even on replay. Exclude before indexing
            // disputes or sharing proofs with other locations and revision windows.
            var evidence = command.evidence();
            String timeError = evidence.futureAt(at) ? "观察或收件时间晚于入库" : evidence.arrivalError();
            if (timeError != null) {
                invalidTimes.computeIfAbsent(evidence.key(), k -> new ArrayList<>()).add(evidence);
                selected.log(version, actor, at, command, timeError + "，仅留线索", true);
                return;
            }
            if (replay && seen(evidence)) {
                selected.log(version, actor, at, command, "相同证据已登记，保留首次收件时间", true);
                return;
            }
            var known = originals.computeIfAbsent(evidence.key(), k -> new ArrayList<>());
            var proof = new Proof(version, actor, at, evidence, !known.isEmpty());
            // Revoke reliance on a disputed original at every place that previously used it.
            known.stream().map(old -> new Place(old.location(), old.locale())).distinct()
                    .filter(old -> !old.equals(place)).map(positions::get).forEach(previous -> {
                        previous.proofs.add(proof);
                        previous.goals.forEach(goal -> goal.observe(proof, false));
                    });
            known.add(evidence);
            timeline.proofs.add(proof);
            for (var goal : timeline.goals) {
                if (goal == selected || proof.disputed() || relevant(goal.target, evidence)) goal.observe(proof, false);
            }
        }

        private boolean relevant(Target target, Evidence item) {
            return item.kind() == Kind.OBSERVATION || target.operation() != null && target.operation().equals(item.operation());
        }

        private void register(Timeline timeline, GoalRecord selected) {
            Target next = selected.target;
            var start = instant(next.changedAt());
            for (var previous : timeline.goals) {
                if (previous.target.revision().equals(next.revision()) && previous.target.goal() == next.goal()) {
                    throw new Conflict();
                }
                if (next.goal() == Goal.CURRENT) continue;
                if (previous.target.goal() == Goal.CURRENT) {
                    previous.bound(listing, start, null);
                    continue;
                }
                var from = instant(previous.target.changedAt());
                if (previous.target.operation().equals(next.operation()) || !start.isAfter(from)) throw new Conflict();
                if (previous.until == null) previous.bound(listing, from, start);
            }
            if (next.goal() == Goal.CURRENT) selected.bound(listing, timeline.lastChange, null);
            else timeline.lastChange = start;
            for (var proof : timeline.proofs) {
                if (proof.disputed() || relevant(next, proof.evidence())) selected.observe(proof, true);
            }
        }
    }
}
