package io.github.aiops.workbench.cases;

import java.time.OffsetDateTime;
import java.util.List;

/** The policy source supplies revisions of one provision. Never infer its clock from receipt time. */
public final class Policy {
    private Policy() {}

    public enum Event { ORDER, APPLICATION, UNKNOWN }
    public record Rule(String market, String version, Event event, OffsetDateTime from, OffsetDateTime until,
                       String basis) {}

    public static Rule select(String market, List<Rule> versions, OffsetDateTime ordered, OffsetDateTime applied) {
        var candidates = versions.stream().filter(rule -> market.equals(rule.market())).toList();
        // A missing lower bound could overlap any other revision of this provision.
        if (candidates.isEmpty() || candidates.stream().anyMatch(rule -> rule.event() == null || rule.from() == null)
                || candidates.stream().map(Rule::event).distinct().count() != 1) return null;
        var at = switch (candidates.getFirst().event()) {
            case ORDER -> ordered;
            case APPLICATION -> applied;
            case UNKNOWN -> null;
        };
        if (at == null) return null;
        var matches = candidates.stream().filter(rule -> !at.isBefore(rule.from())
                && (rule.until() == null || at.isBefore(rule.until()))).toList();
        if (matches.size() != 1) return null;
        var match = matches.getFirst();
        return blank(match.version()) || blank(match.basis()) ? null : match;
    }

    private static boolean blank(String value) {
        return value == null || value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }
}
