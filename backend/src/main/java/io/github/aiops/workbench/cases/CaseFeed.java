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

        // The source declaration is independent of how many original messages are in this delivery.
        // Keep explicit disagreement distinct from a message whose line has not arrived yet.
        enum Links { COMPLETE, PARTIAL, CONTRADICTORY }

        Links linksTo(String expected) {
            if (expected == null) return Links.PARTIAL;
            var latest = new HashMap<String, Integer>();
            var linked = new HashMap<String, Integer>();
            for (var m : mail) {
                latest.merge(m.message(), m.revision(), Math::max);
                if (expected.equals(m.line())) linked.merge(m.message(), m.revision(), Math::max);
            }
            if (mail.stream().anyMatch(m -> m.revision() == latest.get(m.message())
                    && m.line() != null && !expected.equals(m.line()))) return Links.CONTRADICTORY;
            // A missing copy cannot invalidate an explicit link on the same revision.
            return latest.equals(linked) && !latest.isEmpty() ? Links.COMPLETE : Links.PARTIAL;
        }

        String completeLine() {
            return order != null && linksTo(line) == Links.COMPLETE ? line : null;
        }
    }
    record Observation(String mapping, String position, String image, String body, OffsetDateTime observed) {}
    record Provision(String name, List<Policy.Rule> revisions) {}
    record Attachment(String ticket, String filename, String text) {}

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
