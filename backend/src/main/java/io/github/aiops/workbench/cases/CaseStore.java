package io.github.aiops.workbench.cases;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseFeed.*;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Lazy
@Component
class CaseStore {
    record Row(UUID objectId, String source, String ticket, String orderRef, String lineRef, String edition,
               String sourceZone, Instant orderedAt, Instant appliedAt, Instant dueAt, String deadlineRef,
               long revision, int messages, boolean ended, boolean conflict) {}
    record Entry(long revision, UUID actorId, CaseDesk.Kind kind, String draft, String basis, String sourceRef,
                 Instant observedAt, Instant dueAt, Instant createdAt) {}
    private static final String KEY = " merchant_id=:m and store_id=:s and object_id=:id ";
    private final JdbcClient jdbc;
    private final AccessControl access;
    private final Assignments assignments;

    CaseStore(JdbcClient jdbc, AccessControl access, Assignments assignments) {
        this.jdbc = jdbc;
        this.access = access;
        this.assignments = assignments;
    }

    private JdbcClient.StatementSpec sql(ObjectKey key, String sql) {
        return jdbc.sql(sql).params(Map.of("m", key.merchantId(), "s", key.storeId(), "id", key.objectId()));
    }

    static String digest(Object... values) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            for (var value : values) {
                String part = value == null ? "-" : value.toString().length() + ":" + value;
                hash.update(part.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean matches(Ticket ticket, Label label) {
        return label != null && label.proof() != null && ticket.line() != null && ticket.order() != null
                && ticket.ticket().equals(label.proof().ticket()) && ticket.order().equals(label.order())
                && ticket.line().equals(label.line()) && label.edition() != null && !label.edition().isBlank()
                && label.lot() != null && !label.lot().isBlank() && label.mapping() != null && !label.mapping().isBlank()
                && label.proof().reference() != null && !label.proof().reference().isBlank() && label.proof().observed() != null;
    }

    private String scoped(ObjectKey key, String source, String value) {
        return value == null || value.isBlank() ? null : digest(key.merchantId(), key.storeId(), source, value);
    }

    void ingest(ObjectKey key, Ticket ticket) {
        access.require(key, Field.ORIGINAL, Action.EDIT);
        assignments.initialize(key, ticket.assignee(), ticket.initial().due().toInstant(), true);
        var source = ticket.source();
        var ticketKey = scoped(key, source, ticket.ticket());
        boolean created = sql(key, """
                insert into case_contact(merchant_id,store_id,object_id,source,ticket_key,order_key,buyer_key,edition)
                values (:m,:s,:id,:source,:ticket,:order,:buyer,:edition) on conflict do nothing
                """).param("source", source).param("ticket", ticketKey).param("order", scoped(key, source, ticket.order()))
                .param("buyer", scoped(key, source, ticket.buyer()))
                .param("edition", matches(ticket, ticket.initialLabel()) ? ticket.initialLabel().edition() : null)
                .update() == 1;
        if (created) {
            sql(key, """
                    insert into case_order_ref(merchant_id,store_id,object_id,ticket,order_ref,line_ref,
                        ordered_at,applied_at,source_zone,due_at,deadline_ref)
                    values (:m,:s,:id,:ticket,:order,:line,:ordered,:applied,:zone,:due,:ref)
                    """).param("ticket", ticket.ticket()).param("order", ticket.order()).param("line", ticket.line())
                    .param("ordered", ticket.ordered()).param("applied", ticket.applied())
                    .param("zone", ticket.zone().getId()).param("due", ticket.initial().due())
                    .param("ref", ticket.initial().proof().reference()).update();
        }
        record Identity(String ticketKey, String buyerKey) {}
        var active = sql(key, "select ticket_key,buyer_key from case_contact where " + KEY + " for update")
                .query(Identity.class).optional().orElseThrow(CaseDesk.Conflict::new);
        access.require(key, Field.SUMMARY, Action.EDIT);
        access.require(key, Field.ORIGINAL, Action.EDIT);
        var buyerKey = scoped(key, source, ticket.buyer());
        if (!ticketKey.equals(active.ticketKey()) || active.buyerKey() != null && buyerKey != null
                && !active.buyerKey().equals(buyerKey)) throw new CaseDesk.Conflict();
        if (active.buyerKey() == null && buyerKey != null) {
            sql(key, "update case_contact set buyer_key=:buyer,revision=revision+1 where " + KEY)
                    .param("buyer", buyerKey).update();
        }
        for (var mail : ticket.mail()) ingestMail(key, ticket, mail);
        if (!created) completeOrderMetadata(key, ticket);
    }

    // The contact lock serializes source updates. A refresh may fill gaps, never move a known link.
    private void completeOrderMetadata(ObjectKey key, Ticket ticket) {
        var row = read(key);
        if (row.orderRef() != null && !row.orderRef().equals(ticket.order())
                || row.lineRef() != null && !row.lineRef().equals(ticket.line())) {
            throw new CaseDesk.Conflict();
        }
        boolean addOrder = row.orderRef() == null && ticket.order() != null;
        boolean addLine = row.lineRef() == null && ticket.line() != null;
        boolean addEvent = row.orderedAt() == null && ticket.ordered() != null
                || row.appliedAt() == null && ticket.applied() != null;
        if (row.conflict() || (!addOrder && !addLine && !addEvent)) return;
        // A delta delivery may omit earlier messages. Do not reuse a measurement from a different line.
        if (addLine && sql(key, """
                select line_ref from (select distinct on (external_message) line_ref
                    from case_message where
                """ + KEY + " order by external_message,source_rev desc) latest where line_ref is not null")
                .query(String.class).list().stream().anyMatch(line -> !line.isBlank() && !line.equals(ticket.line()))) {
            throw new CaseDesk.Conflict();
        }
        int linked = sql(key, """
                update case_order_ref set order_ref=coalesce(order_ref,:order),line_ref=coalesce(line_ref,:line),
                    ordered_at=coalesce(ordered_at,:ordered),applied_at=coalesce(applied_at,:applied) where
                """ + KEY).param("order", ticket.order()).param("line", ticket.line())
                .param("ordered", ticket.ordered()).param("applied", ticket.applied()).update();
        int updated = sql(key, """
                update case_contact set order_key=coalesce(order_key,:order),edition=coalesce(edition,:edition),
                    revision=revision+1 where
                """ + KEY).param("order", scoped(key, ticket.source(), ticket.order()))
                .param("edition", (addOrder || addLine) && matches(ticket, ticket.initialLabel())
                        ? ticket.initialLabel().edition() : null)
                .update();
        if (linked != 1 || updated != 1) throw new CaseDesk.Conflict();
    }

    private void ingestMail(ObjectKey key, Ticket ticket, Mail mail) {
        String source = ticket.source();
        record Original(String digest, String lineRef) {}
        var same = sql(key, "select digest,line_ref from case_message where " + KEY +
                " and source=:src and external_message=:msg and source_rev=:rev")
                .param("src", source).param("msg", mail.message()).param("rev", mail.revision())
                .query(Original.class).optional();
        // The line can arrive as metadata on an unchanged source revision. Keep the original digest
        // and text immutable. A changed excerpt or a different established line still conflicts.
        String line = mail.line();
        // A line hint can precede its order. Only completeOrderMetadata can bind a validated pair.
        if (same.isPresent()) {
            String previous = same.get().lineRef();
            if (previous == null || previous.isBlank()) line = previous;
        }
        String digest = digest(key.objectId(), mail.message(), mail.revision(), mail.excerpt(), line);
        var known = sql(key, "select digest from case_delivery where " + KEY +
                " and source=:src and delivery=:delivery and disposition <> 'CONFLICT'")
                .param("src", source).param("delivery", mail.delivery()).query(String.class).optional();
        if (known.filter(digest::equals).isPresent()) return;
        boolean acceptedOwner = false;
        if (known.isEmpty()) {
            int created = sql(key, """
                    insert into case_message_owner(merchant_id,store_id,object_id,source,external_message)
                    values (:m,:s,:id,:src,:msg) on conflict do nothing
                    """).param("src", source).param("msg", mail.message()).update();
            acceptedOwner = created == 1 || sql(key, "select exists(select from case_message_owner where "
                    + KEY + " and source=:src and external_message=:msg)")
                    .param("src", source).param("msg", mail.message()).query(Boolean.class).single();
        }
        var disposition = !acceptedOwner ? "CONFLICT" : same.isEmpty() ? "ACCEPTED"
                : same.get().digest().equals(digest) ? "DUPLICATE" : "CONFLICT";
        int inserted = delivery(key, source, mail, digest, disposition);
        if (inserted == 0 && !"CONFLICT".equals(disposition)) {
            disposition = "CONFLICT";
            inserted = delivery(key, source, mail, digest, disposition);
        }
        if (inserted == 0 || "DUPLICATE".equals(disposition)) return;
        if ("ACCEPTED".equals(disposition)) {
            sql(key, """
                    insert into case_message(merchant_id,store_id,object_id,source,external_message,source_rev,excerpt,
                        line_ref,digest,received_at) values (:m,:s,:id,:src,:message,:rev,:text,:line,:digest,:at)
                    """).param("src", source).param("message", mail.message()).param("rev", mail.revision())
                    .param("text", mail.excerpt()).param("line", mail.line()).param("digest", digest)
                    .param("at", mail.received()).update();
        }
        sql(key, """
                update case_contact set revision=revision+1,
                messages=(select count(distinct external_message) from case_message where
                """ + KEY + ") where " + KEY).update();
    }

    private int delivery(ObjectKey key, String source, Mail mail, String digest, String disposition) {
        return sql(key, """
                insert into case_delivery(merchant_id,store_id,object_id,source,delivery,event_key,digest,
                    disposition,received_at) values (:m,:s,:id,:src,:delivery,:event,:digest,:status,:at)
                on conflict do nothing
                """).param("src", source).param("delivery", mail.delivery()).param("event", mail.message())
                .param("digest", digest).param("status", disposition).param("at", mail.received()).update();
    }

    void handoff(ObjectKey key, long revision, String missing) {
        sql(key, """
                insert into case_handoff(merchant_id,store_id,object_id,revision,missing)
                values (:m,:s,:id,:rev,:missing) on conflict do nothing
                """).param("rev", revision).param("missing", missing).update();
    }

    Map<Long, String> missing(ObjectKey key) {
        var items = new HashMap<Long, String>();
        sql(key, "select revision,missing from case_handoff where " + KEY)
                .query((org.springframework.jdbc.core.RowCallbackHandler) rs -> items.put(rs.getLong(1), rs.getString(2)));
        return items;
    }

    List<CaseRules.Scope> scopes(UUID store) {
        // Shared summary-only rows remain countable. A former handler who lost original READ
        // must also lose the corresponding counts, even while handling a different ticket.
        return jdbc.sql("""
                select source,order_key,buyer_key,edition,messages from case_contact c where store_id=?
                and not exists (select from object_access g where g.workspace='CASE'
                    and (g.merchant_id,g.store_id,g.object_id)=(c.merchant_id,c.store_id,c.object_id)
                    and g.field_name='SUMMARY' and g.operation='EDIT'
                    and not exists (select from case_order_ref r where
                        (r.merchant_id,r.store_id,r.object_id)=(c.merchant_id,c.store_id,c.object_id)))
                """)
                .param(store).query((rs, n) -> new CaseRules.Scope(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getInt(5))).list();
    }

    // A backfilled outcome stays in history. Only the source clock tells us which mail it covers.
    private static final String ROWS = """
            select object_id,source,ticket,order_ref,line_ref,edition,source_zone,ordered_at,applied_at,
                   coalesce(d.due_at,r.due_at) as due_at,coalesce(d.source_ref,r.deadline_ref) as deadline_ref,
                   c.revision,messages,
                   exists(select from case_activity a where (a.merchant_id,a.store_id,a.object_id)=
                       (c.merchant_id,c.store_id,c.object_id) and a.kind='END' and a.observed_at is not null
                       and not exists(select from case_message m where (m.merchant_id,m.store_id,m.object_id)=
                           (c.merchant_id,c.store_id,c.object_id) and m.received_at>a.observed_at)) as ended,
                   exists(select from case_delivery i where (i.merchant_id,i.store_id,i.object_id)=
                       (c.merchant_id,c.store_id,c.object_id) and i.disposition='CONFLICT') as conflict
              from case_contact c join case_order_ref r using(merchant_id,store_id,object_id)
              left join lateral (select due_at,source_ref from case_activity ca
                  where (ca.merchant_id,ca.store_id,ca.object_id)=(c.merchant_id,c.store_id,c.object_id)
                    and kind='DEADLINE' order by revision desc limit 1) d on true
            """;

    List<Row> rows(UUID store) {
        return jdbc.sql(ROWS + " where store_id=? order by due_at,object_id").param(store).query(Row.class).list();
    }

    Row read(ObjectKey key) {
        return read(key, false);
    }

    Row readForHandoff(ObjectKey key) {
        return read(key, true);
    }

    private Row read(ObjectKey key, boolean lock) {
        access.require(key, Field.ORIGINAL, Action.READ);
        return sql(key, ROWS + " where " + KEY + (lock ? " for update of c" : "")).query(Row.class).optional()
                .orElseThrow(() -> new AccessDeniedException("Unavailable"));
    }

    List<Mail> mail(ObjectKey key) {
        return sql(key, "select * from case_message where " + KEY + " order by received_at,external_message,source_rev")
                .query((rs, n) -> new Mail(null, rs.getString("external_message"), rs.getInt("source_rev"),
                        rs.getString("excerpt"), rs.getString("line_ref"), rs.getObject("received_at", OffsetDateTime.class)))
                .list();
    }

    List<Entry> history(ObjectKey key) {
        return sql(key, """
                select revision,actor_id,kind,draft,basis,source_ref,observed_at,due_at,created_at
                from case_activity where
                """ + KEY + " order by revision").query(Entry.class).list();
    }

    boolean replay(ObjectKey key, UUID actor, CaseDesk.Command change) {
        var previous = sql(key, "select digest from case_activity where " + KEY +
                " and actor_id=:actor and request_id=:request").param("actor", actor)
                .param("request", change.requestId()).query(String.class).optional();
        if (previous.isEmpty()) return false;
        if (!previous.get().equals(digest(change))) throw new CaseDesk.Conflict();
        return true;
    }

    void append(ObjectKey key, UUID actor, CaseDesk.Command change, String basis, Evidence proof,
                OffsetDateTime due, String edition) {
        int updated = sql(key, "update case_contact set revision=revision+1, edition=coalesce(:edition,edition) where "
                + KEY + " and revision=:version").param("edition", edition).param("version", change.version()).update();
        if (updated != 1) throw new CaseDesk.Conflict();
        int inserted = sql(key, """
                insert into case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,draft,
                    basis,source_ref,observed_at,due_at)
                values (:m,:s,:id,:rev,:actor,:request,:digest,:kind,:draft,:basis,:source,:at,:due)
                on conflict do nothing
                """).param("rev", change.version() + 1).param("actor", actor).param("request", change.requestId())
                .param("digest", digest(change)).param("kind", change.kind().name()).param("draft", change.draft())
                .param("basis", basis).param("source", proof == null ? null : proof.reference())
                .param("at", proof == null ? null : proof.observed()).param("due", due).update();
        if (inserted == 0) throw new CaseDesk.Conflict();
    }
}
