package io.github.aiops.workbench.cases;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.ObjectKey;

/** Read-only source port. Keys come from the authenticated scope, never from model output. */
public interface CaseFeed {
    record Mail(String delivery, String message, int revision, String excerpt, String line, OffsetDateTime received) {
        public Mail {
            if (line != null && line.isBlank()) line = null;
        }
    }
    record Evidence(String ticket, String reference, OffsetDateTime observed) {
        public Evidence {
            // Align proof identity and chronology with PostgreSQL timestamptz precision.
            if (observed != null) observed = observed.truncatedTo(ChronoUnit.MICROS);
        }
    }
    record Label(String order, String line, String edition, String mapping, String lot, Evidence proof) {}
    record Deadline(Evidence proof, OffsetDateTime due, String reason) {}
    record Ticket(String source, String ticket, String buyer, String order, String line, String market,
                  OffsetDateTime ordered, OffsetDateTime applied, ZoneId zone, Deadline initial,
                  UUID assignee, List<Mail> mail, Label initialLabel) {
        public Ticket {
            if (ticket == null || ticket.isBlank() || source == null || source.isBlank()) throw new IllegalArgumentException();
            if (order != null && order.isBlank()) order = null;
            if (line != null && line.isBlank()) line = null;
            if (ordered != null) ordered = ordered.truncatedTo(ChronoUnit.MICROS);
            if (applied != null) applied = applied.truncatedTo(ChronoUnit.MICROS);
            mail = List.copyOf(mail);
        }

        // Keep all copies of the current revision. A blank copy cannot cancel a supplement,
        // and two different explicit links on the same revision cannot hide each other.
        List<Mail> currentMail() {
            var latest = new HashMap<String, Integer>();
            mail.forEach(m -> latest.merge(m.message(), m.revision(), Math::max));
            return mail.stream().filter(m -> m.revision() == latest.get(m.message())).toList();
        }

        String completeLine() {
            if (order == null || line == null || mail.isEmpty()) return null;
            var current = currentMail();
            if (current.stream().anyMatch(m -> m.line() != null && !line.equals(m.line()))) return null;
            var linked = current.stream().filter(m -> line.equals(m.line())).map(Mail::message).distinct().count();
            return linked == current.stream().map(Mail::message).distinct().count() ? line : null;
        }
    }
    record Observation(String mapping, String position, String image, String body, OffsetDateTime observed) {}
    record Provision(String name, List<Policy.Rule> revisions) {}
    record Attachment(String ticket, String filename, String text) {}

    /** Sources with writable originals require edit authority for the entire handling workflow. */
    default boolean requiresOriginalEdit() { return false; }

    List<ObjectKey> inbox(UUID merchant);
    Ticket ticket(ObjectKey key);
    List<Provision> policies(String market);
    /** The case source's dated snapshot. This cannot establish the live page or the page at purchase. */
    Observation currentPage(String mapping);
    Label label(ObjectKey key);
    Deadline correction(ObjectKey key);
    Evidence receipt(ObjectKey key);
    Evidence outcome(ObjectKey key);
    Attachment attachment(ObjectKey key);
}
