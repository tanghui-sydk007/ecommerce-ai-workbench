package io.github.aiops.workbench.cases;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class CaseRules {
    private CaseRules() {}

    static boolean observed(CaseFeed.Evidence proof, String ticket, Instant now) {
        return proof != null && ticket.equals(proof.ticket()) && proof.observed() != null
                && !proof.observed().toInstant().isAfter(now)
                && proof.reference() != null && !proof.reference().isBlank();
    }

    record Scope(String source, String order, String buyer, String edition, int messages) {}
    public record Counts(int messages, int orders, int verifiedB, int pending, int unlinked,
                         int buyers, int unknownBuyer) {}
    private record Key(String source, String id) {}

    static Counts count(List<Scope> rows) {
        Set<Key> orders = new HashSet<>(), verified = new HashSet<>(), pending = new HashSet<>(),
                buyers = new HashSet<>(), b = new HashSet<>();
        int messages = 0, unlinked = 0, unknown = 0;
        for (var row : rows) {
            if (row.messages() == 0) continue; // Conflict-only tickets have no accepted customer evidence.
            messages += row.messages();
            if (row.buyer() == null || row.buyer().isBlank()) unknown++;
            else buyers.add(new Key(row.source(), row.buyer()));
            if (row.order() == null || row.order().isBlank()) {
                unlinked++;
                continue;
            }
            var key = new Key(row.source(), row.order());
            orders.add(key);
            if (row.edition() == null || row.edition().isBlank()) pending.add(key);
            else verified.add(key);
            if ("B".equals(row.edition())) b.add(key);
        }
        pending.removeAll(verified);
        return new Counts(messages, orders.size(), b.size(), pending.size(), unlinked, buyers.size(), unknown);
    }

    // Allow changes of tone, never interpolate evidence, arbitrary instructions or money/date claims.
    private static final Pattern GREETING = Pattern.compile("^(お問い合わせありがとうございます。|ご連絡ありがとうございます。)?");
    private static final Pattern CLOSING = Pattern.compile("(よろしくお願いいたします。|ご確認をお願いいたします。)?$");

    static boolean publishable(String draft, String core) {
        if (draft == null || core == null || core.isBlank() || draft.length() > 800) return false;
        return CLOSING.matcher(GREETING.matcher(draft).replaceFirst("")).replaceFirst("").equals(core);
    }
}
