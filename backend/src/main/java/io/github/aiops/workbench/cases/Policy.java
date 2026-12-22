package io.github.aiops.workbench.cases;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/** The policy source supplies revisions of one provision. Never infer its clock from receipt time. */
public final class Policy {
    private Policy() {}

    public enum Event { ORDER, APPLICATION, UNKNOWN }
    public record Rule(String market, String version, Event event, OffsetDateTime from, OffsetDateTime until,
                       String basis) {}
    record Resolution(Event event, OffsetDateTime at, Rule rule, boolean noCoverage) {}

    public static Rule select(String market, List<Rule> versions, OffsetDateTime ordered, OffsetDateTime applied) {
        return resolve(market, versions, ordered, applied, Instant.now()).rule();
    }

    static OffsetDateTime observed(OffsetDateTime event, Instant now) {
        return event == null || event.toInstant().isAfter(now) ? null : event;
    }

    static Resolution resolve(String market, List<Rule> versions, OffsetDateTime ordered, OffsetDateTime applied,
                              Instant now) {
        var candidates = versions.stream().filter(rule -> market.equals(rule.market())).toList();
        var clocks = candidates.stream().map(Rule::event).distinct().toList();
        var event = clocks.size() == 1 && clocks.getFirst() != null ? clocks.getFirst() : Event.UNKNOWN;
        var at = switch (event) {
            case ORDER -> observed(ordered, now);
            case APPLICATION -> observed(applied, now);
            case UNKNOWN -> null;
        };
        // The event can be known even if the source cannot establish a single usable interval.
        if (at == null || candidates.stream().anyMatch(rule -> rule.from() == null
                || rule.until() != null && !rule.from().isBefore(rule.until()))) {
            return new Resolution(event, at, null, false);
        }
        var matches = candidates.stream().filter(rule -> !at.isBefore(rule.from())
                && (rule.until() == null || at.isBefore(rule.until()))).toList();
        var rule = matches.size() == 1 ? matches.getFirst() : null;
        if (rule != null && (blank(rule.version()) || blank(rule.basis()))) rule = null;
        return new Resolution(event, at, rule, matches.isEmpty());
    }

    private static boolean blank(String value) {
        return value == null || value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }
}
