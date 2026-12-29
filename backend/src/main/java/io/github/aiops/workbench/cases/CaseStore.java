package io.github.aiops.workbench.cases;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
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
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Lazy
@Component
class CaseStore {
    record Row(UUID objectId, String source, String ticket, String buyerKey, String orderRef, String lineRef, String edition,
               String sourceZone, Instant orderedAt, Instant appliedAt, Instant dueAt, String deadlineRef,
               long revision, int messages, boolean ended, boolean conflict, String market,
               Instant originalDue, String originalDeadlineRef, Instant deadlineObservedAt, String correctionReason,
               boolean orderDisputed, boolean applicationDisputed,
               String labelMapping, String labelLot, String labelRef, Instant labelObservedAt, boolean supplementedLabel) {}
    record Entry(long revision, UUID actorId, CaseDesk.Kind kind, String draft, String basis, String sourceRef,
                 Instant observedAt, Instant dueAt, Instant createdAt) {}
    private static final String KEY = " merchant_id=:m and store_id=:s and object_id=:id ";
    private final JdbcClient jdbc;
    private final AccessControl access;
    private final Assignments assignments;
    private final TransactionTemplate nested;
    private final Clock clock;

    CaseStore(JdbcClient jdbc, AccessControl access, Assignments assignments, PlatformTransactionManager transactions,
              Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.assignments = assignments;
        this.clock = clock;
        this.nested = new TransactionTemplate(transactions);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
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

    boolean matches(Ticket ticket, Label label) {
        return label != null && CaseRules.observed(label.proof(), ticket.ticket(), clock.instant())
                && ticket.line() != null && ticket.order() != null && ticket.order().equals(label.order())
                && ticket.line().equals(label.line()) && label.edition() != null && !label.edition().isBlank()
                && label.lot() != null && !label.lot().isBlank() && label.mapping() != null && !label.mapping().isBlank();
    }

    private String scoped(ObjectKey key, String source, String value) {
        return value == null || value.isBlank() ? null : digest(key.merchantId(), key.storeId(), source, value);
    }

    private static boolean changed(String saved, String reported) {
        return saved != null && reported != null && !saved.equals(reported);
    }

    // A source replay can omit a link or fill a gap. Never substitute a different established identity.
    private boolean identityChanged(ObjectKey key, Ticket ticket, Row row) {
        return !row.ticket().equals(ticket.ticket()) || !row.source().equals(ticket.source())
                || !row.market().equals(ticket.market())
                || changed(row.buyerKey(), scoped(key, ticket.source(), ticket.buyer()))
                || changed(row.orderRef(), ticket.order()) || changed(row.lineRef(), ticket.line());
    }

    boolean disputed(ObjectKey key, Ticket ticket, Row row) {
        return identityChanged(key, ticket, row) || !contradictoryLinks(key, ticket, row).isEmpty();
    }

    private List<Mail> contradictoryLinks(ObjectKey key, Ticket ticket, Row row) {
        // A missing ticket-wide declaration permits distinct lines for distinct messages
        // only on the same identified buyer/order. It never moves a known message.
        boolean perMessage = ticket.line() == null && row.orderRef() != null && row.orderRef().equals(ticket.order())
                && row.buyerKey() != null && row.buyerKey().equals(scoped(key, ticket.source(), ticket.buyer()));
        var known = messageLines(key, true);
        return ticket.currentMail().stream().filter(m -> m.line() != null
                && ((!perMessage && changed(row.lineRef(), m.line()))
                    || changed(known.get(m.message()), m.line()))).toList();
    }

    // Omitted links are safe for replay but do not establish who a fresh proof belongs to.
    boolean bindsEvidence(ObjectKey key, Ticket ticket, Row row) {
        return !disputed(key, ticket, row)
                && (row.buyerKey() == null || scoped(key, ticket.source(), ticket.buyer()) != null)
                && (row.orderRef() == null || ticket.order() != null);
    }

    void ingest(ObjectKey key, CaseFeed feed) {
        // A ticket savepoint includes its assignment, identity, deliveries, links and summary.
        nested.executeWithoutResult(status -> {
            var ticket = feed.ticket(key);
            ingestTicket(key, ticket, feed.requiresOriginalEdit());
            var row = read(key);
            if (row.edition() != null) {
                var proof = confirmedLabel(feed, key, ticket, row, confirmedLine(key, row));
                sql(key, "update case_contact set edition=:edition,revision=revision+1 where "
                        + KEY + " and edition is distinct from :edition")
                        .param("edition", proof == null ? null : proof.edition()).update();
            }
        });
    }

    // Keep the original label immutable. The summary reflects the last authorized synchronization.
    Label confirmedLabel(CaseFeed feed, ObjectKey key, Ticket ticket, Row row, String line) {
        if (row.conflict() || row.edition() == null || line == null || !bindsEvidence(key, ticket, row)) return null;
        // A LABEL activity can originate from a later sync or a manual check. The original
        // ticket may still contain the rejected label. Only the exact recorded proof qualifies.
        var initial = ticket.initialLabel();
        if (sameProof(ticket, initial, row, line)) return initial;
        if (!row.supplementedLabel()) return null;
        var supplement = feed.label(key);
        return sameProof(ticket, supplement, row, line) ? supplement : null;
    }

    private boolean sameProof(Ticket ticket, Label label, Row row, String line) {
        return matches(ticket, label) && row.edition().equals(label.edition())
                && label.mapping().equals(row.labelMapping()) && label.lot().equals(row.labelLot())
                && label.proof().reference().equals(row.labelRef())
                && label.proof().observed().toInstant().equals(row.labelObservedAt())
                && label.order().equals(row.orderRef()) && line.equals(label.line());
    }

    private void ingestTicket(ObjectKey key, Ticket ticket, boolean requiresOriginalEdit) {
        if (key.workspace() != Workspace.CASE) throw new AccessDeniedException("Unavailable");
        var actor = access.require(key, Field.ORIGINAL, Action.EDIT).subjectId();
        if (invalidKey(ticket.market()) || ticket.zone() == null) throw new CaseDesk.Conflict();
        var now = clock.instant();
        for (var mail : ticket.mail()) {
            if (mail.received() == null || mail.received().toInstant().isAfter(now)) {
                throw new CaseDesk.Conflict(CaseDesk.Problem.MESSAGE_TIME);
            }
            var text = mail.excerpt();
            // PostgreSQL length(text) counts Unicode characters, not UTF-16 code units.
            if (text == null || text.isEmpty() || text.codePointCount(0, text.length()) > 500
                    || text.indexOf(0) >= 0 || mail.revision() < 1 || invalidKey(mail.delivery()) || invalidKey(mail.message())) {
                throw new CaseDesk.Conflict(CaseDesk.Problem.MESSAGE_CONTENT);
            }
        }
        var ordered = ticket.order() == null ? null : Policy.observed(ticket.ordered(), now);
        var applied = Policy.observed(ticket.applied(), now);
        // The deadline may be in the future. Its source evidence must already exist on this ticket.
        var initial = ticket.initial();
        if (initial == null || initial.due() == null
                || !CaseRules.observed(initial.proof(), ticket.ticket(), clock.instant())) throw new CaseDesk.Conflict();
        assignments.initialize(key, ticket.assignee(), initial.due().toInstant(), true, requiresOriginalEdit);
        var source = ticket.source();
        var ticketKey = scoped(key, source, ticket.ticket());
        var label = ticket.completeLine() != null && matches(ticket, ticket.initialLabel()) ? ticket.initialLabel() : null;
        boolean created = sql(key, """
                insert into case_contact(merchant_id,store_id,object_id,source,ticket_key,order_key,buyer_key,edition)
                values (:m,:s,:id,:source,:ticket,:order,:buyer,:edition) on conflict do nothing
                """).param("source", source).param("ticket", ticketKey).param("order", scoped(key, source, ticket.order()))
                .param("buyer", scoped(key, source, ticket.buyer()))
                .param("edition", label == null ? null : label.edition())
                .update() == 1;
        if (created) {
            sql(key, """
                    insert into case_order_ref(merchant_id,store_id,object_id,ticket,order_ref,line_ref,
                        ordered_at,applied_at,market,source_zone,due_at,deadline_ref,deadline_observed_at,
                        label_edition,label_mapping,label_lot,label_ref,label_observed_at)
                    values (:m,:s,:id,:ticket,:order,:line,:ordered,:applied,:market,:zone,:due,:ref,:observed,
                        :edition,:mapping,:lot,:label,:labelAt)
                    """).param("ticket", ticket.ticket()).param("order", ticket.order()).param("line", ticket.completeLine())
                    .param("ordered", ordered).param("applied", applied)
                    .param("market", ticket.market()).param("observed", initial.proof().observed())
                    .param("edition", label == null ? null : label.edition())
                    .param("mapping", label == null ? null : label.mapping()).param("lot", label == null ? null : label.lot())
                    .param("label", label == null ? null : label.proof().reference())
                    .param("labelAt", label == null ? null : label.proof().observed())
                    .param("zone", ticket.zone().getId()).param("due", initial.due())
                    .param("ref", initial.proof().reference()).update();
        }
        var active = sql(key, "select ticket_key from case_contact where " + KEY + " for update")
                .query(String.class).optional().orElseThrow(CaseDesk.Conflict::new);
        access.require(key, Field.SUMMARY, Action.EDIT);
        access.require(key, Field.ORIGINAL, Action.EDIT);
        if (!ticketKey.equals(active)) throw new CaseDesk.Conflict();
        if (!created) {
            var saved = read(key);
            if (identityChanged(key, ticket, saved)) throw new CaseDesk.Conflict();
            var conflicting = contradictoryLinks(key, ticket, saved);
            if (!conflicting.isEmpty()) {
                // Preserve the conflict on an unchanged ticket, without accepting any mail from the mixed delivery.
                for (var mail : conflicting) {
                    if (delivery(key, source, mail,
                            digest("LINE", key.objectId(), mail.message(), mail.revision(), mail.line()), "CONFLICT") == 1) {
                        bumpRevision(key);
                    }
                }
                return;
            }
            var buyerKey = scoped(key, source, ticket.buyer());
            if (saved.buyerKey() == null && buyerKey != null) {
                sql(key, "update case_contact set buyer_key=:buyer,revision=revision+1 where " + KEY)
                        .param("buyer", buyerKey).update();
            }
        }
        boolean supplemented = false;
        for (var mail : ticket.mail()) supplemented |= ingestMail(key, ticket, mail);
        if (!created) {
            completeOrderMetadata(key, ticket, supplemented, ordered, applied);
            if (label != null) {
                var row = read(key);
                if (!row.conflict() && row.edition() == null && bindsEvidence(key, ticket, row)
                        && label.order().equals(row.orderRef()) && label.line().equals(confirmedLine(key, row))) {
                    var command = new CaseDesk.Command(UUID.randomUUID(), row.revision(), assignments.get(key).revision(),
                            CaseDesk.Kind.LABEL, null, null);
                    append(key, actor, command, null, label.proof(), null, label);
                }
            }
        }
    }

    private static boolean invalidKey(String value) {
        return value == null || value.indexOf(0) >= 0
                || value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    private void bumpRevision(ObjectKey key) {
        sql(key, "update case_contact set revision=revision+1 where " + KEY).update();
    }

    // Replay checks and current detail must resolve the same effective link for a source revision.
    private static final String MESSAGE_LINKS = """
                from case_message m left join case_delivery l on l.disposition='LINKED' and
                    (l.merchant_id,l.store_id,l.object_id,l.source,l.event_key,l.source_rev)=
                    (m.merchant_id,m.store_id,m.object_id,m.source,m.external_message,m.source_rev)
                where m.merchant_id=:m and m.store_id=:s and m.object_id=:id
                """;

    // For identity, an intervening revision with no line cannot erase a proven association.
    // For answers, require explicit support on each current revision.
    private Map<String, String> messageLines(ObjectKey key, boolean lastKnown) {
        var lines = new HashMap<String, String>();
        sql(key, "select distinct on (m.external_message) m.external_message,coalesce(l.line_ref,m.line_ref) "
                + MESSAGE_LINKS + " and m.received_at<=statement_timestamp() "
                + (lastKnown ? "and coalesce(l.line_ref,m.line_ref) is not null " : "")
                + "order by m.external_message,m.source_rev desc")
                .query((org.springframework.jdbc.core.RowCallbackHandler) rs -> lines.put(rs.getString(1), rs.getString(2)));
        return lines;
    }

    record LineScope(String confirmed, int count) {
        boolean multiple() { return count > 1; }
    }

    LineScope lineScope(ObjectKey key, Row row) {
        var lines = messageLines(key, false).values();
        boolean single = row.lineRef() != null && !lines.isEmpty() && lines.stream().allMatch(row.lineRef()::equals);
        int count = (int) lines.stream().filter(java.util.Objects::nonNull).distinct().count();
        return new LineScope(single ? row.lineRef() : null, count);
    }

    String confirmedLine(ObjectKey key, Row row) {
        return lineScope(key, row).confirmed();
    }

    // Record a line only after matching the accepted message and its unchanged content.
    private boolean supplementLine(ObjectKey key, Ticket ticket, Mail mail, String originalLine) {
        if (originalLine != null || ticket.order() == null || ticket.line() == null || !ticket.line().equals(mail.line())) {
            return false;
        }
        return sql(key, """
                insert into case_delivery(merchant_id,store_id,object_id,source,delivery,event_key,digest,
                        disposition,received_at,source_rev,line_ref)
                values (:m,:s,:id,:source,:delivery,:msg,:digest,'LINKED',:at,:rev,:line)
                on conflict do nothing
                """).param("source", ticket.source()).param("delivery", mail.delivery()).param("msg", mail.message())
                .param("rev", mail.revision()).param("at", mail.received()).param("line", mail.line())
                .param("digest", digest("LINKED", key.objectId(), mail.message(), mail.revision(), mail.line()))
                .update() == 1;
    }

    // The contact lock serializes source updates. A refresh may fill gaps, never move a known link.
    private void completeOrderMetadata(ObjectKey key, Ticket ticket, boolean supplemented,
                                       OffsetDateTime ordered, OffsetDateTime applied) {
        var row = read(key);
        boolean disputed = row.orderRef() != null && ticket.order() != null
                && disputeTime(key, ticket, Policy.Event.ORDER, row.orderedAt(), ticket.ordered());
        disputed |= disputeTime(key, ticket, Policy.Event.APPLICATION, row.appliedAt(), ticket.applied());
        // A content dispute cannot erase an independent dispute about a policy clock.
        if (row.conflict()) {
            if (disputed) bumpRevision(key);
            return;
        }
        boolean addOrder = row.orderRef() == null && ticket.order() != null;
        boolean addLine = row.lineRef() == null && ticket.order() != null && ticket.line() != null;
        boolean addEvent = row.orderedAt() == null && ordered != null || row.appliedAt() == null && applied != null;
        if (addLine) {
            var lines = messageLines(key, false).values();
            if (lines.stream().anyMatch(line -> changed(line, ticket.line()))) {
                throw new CaseDesk.Conflict();
            }
            addLine = !lines.isEmpty() && !lines.contains(null);
        }
        if (!addOrder && !addLine && !addEvent && !supplemented && !disputed) return;
        int linked = sql(key, """
                update case_order_ref set order_ref=coalesce(order_ref,:order),line_ref=coalesce(line_ref,:line),
                    ordered_at=coalesce(case when order_ref is not null then ordered_at end,:ordered),
                    applied_at=coalesce(applied_at,:applied) where
                """ + KEY).param("order", ticket.order()).param("line", addLine ? ticket.line() : null)
                .param("ordered", ordered).param("applied", applied).update();
        int updated = sql(key, """
                update case_contact set order_key=coalesce(order_key,:order),revision=revision+1 where
                """ + KEY).param("order", scoped(key, ticket.source(), ticket.order()))
                .update();
        if (linked != 1 || updated != 1) throw new CaseDesk.Conflict();
    }

    // A different source time is a disputed observation, never a silent replacement.
    private boolean disputeTime(ObjectKey key, Ticket ticket, Policy.Event event, Instant saved, OffsetDateTime reported) {
        if (saved == null || reported == null || saved.equals(reported.toInstant())) return false;
        return sql(key, """
                insert into case_delivery(merchant_id,store_id,object_id,source,delivery,event_key,digest,
                        disposition,received_at)
                values (:m,:s,:id,:source,:ticket,:event,:digest,'TIME_DISPUTED',:at) on conflict do nothing
                """).param("source", ticket.source()).param("ticket", ticket.ticket()).param("event", event.name())
                .param("digest", digest("TIME_DISPUTED", key.objectId(), event, reported.toInstant()))
                .param("at", reported).update() == 1;
    }

    private boolean ingestMail(ObjectKey key, Ticket ticket, Mail mail) {
        String source = ticket.source();
        record Original(String digest, String lineRef, String effectiveLine) {}
        var same = sql(key, "select m.digest,m.line_ref,coalesce(l.line_ref,m.line_ref) as effective_line "
                + MESSAGE_LINKS + " and m.source=:src and m.external_message=:msg and m.source_rev=:rev")
                .param("src", source).param("msg", mail.message()).param("rev", mail.revision())
                .query(Original.class).optional();
        // The line can arrive as metadata on an unchanged source revision. Keep the original digest
        // and text immutable. A changed excerpt or a different established line still conflicts.
        String line = mail.line();
        // A line hint can precede its order. Only completeOrderMetadata can bind a validated pair.
        if (same.isPresent()) {
            var original = same.get();
            if (line == null || original.effectiveLine() == null || line.equals(original.effectiveLine())) {
                line = original.lineRef();
            }
        }
        String digest = digest(key.objectId(), mail.message(), mail.revision(), mail.excerpt(), line);
        var known = sql(key, "select digest from case_delivery where " + KEY +
                " and source=:src and delivery=:delivery and disposition in ('ACCEPTED','DUPLICATE')")
                .param("src", source).param("delivery", mail.delivery()).query(String.class).optional();
        if (known.filter(digest::equals).isPresent()) {
            return same.isPresent() && supplementLine(key, ticket, mail, same.get().lineRef());
        }
        boolean eligible = known.isEmpty() && (same.isEmpty() || same.get().digest().equals(digest));
        boolean accepted = eligible && reserve(key, source, mail, digest, same.isPresent());
        if (!accepted) {
            if (delivery(key, source, mail, digest, "CONFLICT") == 0) return false;
        } else if (same.isPresent()) {
            return supplementLine(key, ticket, mail, same.get().lineRef());
        } else {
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
        return false;
    }

    // Both uniqueness checks must win. A hidden ticket can own either key, even under RLS.
    private boolean reserve(ObjectKey key, String source, Mail mail, String digest, boolean duplicate) {
        return Boolean.TRUE.equals(nested.execute(status -> {
            if (delivery(key, source, mail, digest, duplicate ? "DUPLICATE" : "ACCEPTED") == 0) return false;
            int created = sql(key, """
                    insert into case_message_owner(merchant_id,store_id,object_id,source,external_message)
                    values (:m,:s,:id,:src,:msg) on conflict do nothing
                    """).param("src", source).param("msg", mail.message()).update();
            if (created == 1 || sql(key, "select exists(select from case_message_owner where "
                    + KEY + " and source=:src and external_message=:msg)")
                    .param("src", source).param("msg", mail.message()).query(Boolean.class).single()) return true;
            status.setRollbackOnly();
            return false;
        }));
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

    List<CaseRules.Scope> scopes(UUID store, Map<UUID, String> currentEditions) {
        // Shared summary-only rows remain countable. A former handler who lost original READ
        // must also lose the corresponding counts, even while handling a different ticket.
        return jdbc.sql("""
                select source,order_key,buyer_key,edition,messages,object_id from case_contact c where store_id=?
                and not exists (select from object_access g where g.workspace='CASE'
                    and (g.merchant_id,g.store_id,g.object_id)=(c.merchant_id,c.store_id,c.object_id)
                    and g.field_name='SUMMARY' and g.operation='EDIT'
                    and not exists (select from case_order_ref r where
                        (r.merchant_id,r.store_id,r.object_id)=(c.merchant_id,c.store_id,c.object_id)))
                """)
                .param(store).query((rs, n) -> new CaseRules.Scope(rs.getString(1), rs.getString(2),
                        rs.getString(3), currentEditions.getOrDefault(rs.getObject(6, UUID.class), rs.getString(4)),
                        rs.getInt(5))).list();
    }

    // A backfilled END covers mail by source time, through the current statement only.
    private static final String COMMUNICATION_ENDED = """
            exists (select from case_activity a
                where (a.merchant_id, a.store_id, a.object_id) = (%s)
                  and a.kind = 'END' and a.observed_at <= a.created_at
                  and a.observed_at <= statement_timestamp()
                  and not exists (select from case_message m
                      where (m.merchant_id, m.store_id, m.object_id) = (a.merchant_id, a.store_id, a.object_id)
                        and m.received_at > a.observed_at and m.received_at <= statement_timestamp()))""";

    static final String SELECT_COMMUNICATION_ENDED = "select " + COMMUNICATION_ENDED.formatted("?, ?, ?");

    private static final String ROWS = """
            select object_id,source,ticket,buyer_key,order_ref,line_ref,coalesce(l.label_edition,r.label_edition) as edition,
                   source_zone,ordered_at,applied_at,r.due_at as original_due,
                   coalesce(d.due_at,r.due_at) as due_at,coalesce(d.source_ref,r.deadline_ref) as deadline_ref,
                   c.revision,messages,r.market,r.deadline_ref as original_deadline_ref,
                   coalesce(d.observed_at,r.deadline_observed_at) as deadline_observed_at,
                   d.deadline_reason as correction_reason,
                   coalesce(l.label_mapping,r.label_mapping) as label_mapping,
                   coalesce(l.label_lot,r.label_lot) as label_lot,
                   coalesce(l.source_ref,r.label_ref) as label_ref,
                   coalesce(l.observed_at,r.label_observed_at) as label_observed_at,
                   l.source_ref is not null as supplemented_label,
                   %s as ended,
                   exists(select from case_delivery i where (i.merchant_id,i.store_id,i.object_id)=
                       (c.merchant_id,c.store_id,c.object_id) and i.disposition='TIME_DISPUTED'
                       and i.event_key='ORDER') as order_disputed,
                   exists(select from case_delivery i where (i.merchant_id,i.store_id,i.object_id)=
                       (c.merchant_id,c.store_id,c.object_id) and i.disposition='TIME_DISPUTED'
                       and i.event_key='APPLICATION') as application_disputed,
                   exists(select from case_delivery i where (i.merchant_id,i.store_id,i.object_id)=
                       (c.merchant_id,c.store_id,c.object_id) and i.disposition='CONFLICT') as conflict
              from case_contact c join case_order_ref r using(merchant_id,store_id,object_id)
              left join lateral (select due_at,source_ref,observed_at,deadline_reason from case_activity ca
                  where (ca.merchant_id,ca.store_id,ca.object_id)=(c.merchant_id,c.store_id,c.object_id)
                    and kind='DEADLINE' and observed_at<=created_at order by observed_at desc,revision desc limit 1) d on true
              left join lateral (select label_edition,label_mapping,label_lot,source_ref,observed_at from case_activity ca
                  where (ca.merchant_id,ca.store_id,ca.object_id)=(c.merchant_id,c.store_id,c.object_id)
                    and kind='LABEL' order by revision limit 1) l on true
            """.formatted(COMMUNICATION_ENDED.formatted("c.merchant_id, c.store_id, c.object_id"));

    List<Row> rows(UUID store) {
        return jdbc.sql(ROWS + " where store_id=? order by due_at,object_id").param(store).query(Row.class).list();
    }

    Row read(ObjectKey key) {
        return read(key, false);
    }

    Row lock(ObjectKey key) {
        return read(key, true);
    }

    private Row read(ObjectKey key, boolean lock) {
        if (key.workspace() != Workspace.CASE) throw new AccessDeniedException("Unavailable");
        access.require(key, Field.ORIGINAL, Action.READ);
        return sql(key, ROWS + " where " + KEY + (lock ? " for update of c" : "")).query(Row.class).optional()
                .orElseThrow(() -> new AccessDeniedException("Unavailable"));
    }

    List<Mail> mail(ObjectKey key) {
        return sql(key, "select * from case_message where " + KEY
                + " and received_at<=statement_timestamp() order by received_at,external_message,source_rev")
                .query((rs, n) -> new Mail(null, rs.getString("external_message"), rs.getInt("source_rev"),
                        rs.getString("excerpt"), rs.getString("line_ref"), rs.getObject("received_at", OffsetDateTime.class)))
                .list();
    }

    List<Entry> history(ObjectKey key) {
        return sql(key, """
                select revision,actor_id,kind,draft,basis,source_ref,observed_at,due_at,created_at
                from case_activity where
                """ + KEY + """
                and (kind not in ('RECEIPT','END') or observed_at<=created_at and observed_at<=statement_timestamp())
                order by revision
                """).query(Entry.class).list();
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
                Deadline correction, Label label) {
        int updated = sql(key, "update case_contact set revision=revision+1, edition=coalesce(:edition,edition) where "
                + KEY + " and revision=:version").param("edition", label == null ? null : label.edition())
                .param("version", change.version()).update();
        if (updated != 1) throw new CaseDesk.Conflict();
        int inserted = sql(key, """
                insert into case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,draft,
                    basis,source_ref,observed_at,due_at,deadline_reason,label_edition,label_mapping,label_lot)
                values (:m,:s,:id,:rev,:actor,:request,:digest,:kind,:draft,:basis,:source,:at,:due,:reason,:edition,:mapping,:lot)
                on conflict do nothing
                """).param("rev", change.version() + 1).param("actor", actor).param("request", change.requestId())
                .param("digest", digest(change)).param("kind", change.kind().name()).param("draft", change.draft())
                .param("basis", basis).param("source", proof == null ? null : proof.reference())
                .param("at", proof == null ? null : proof.observed())
                .param("due", correction == null ? null : correction.due())
                .param("reason", correction == null ? null : correction.reason())
                .param("edition", label == null ? null : label.edition())
                .param("mapping", label == null ? null : label.mapping())
                .param("lot", label == null ? null : label.lot()).update();
        if (inserted == 0) throw new CaseDesk.Conflict();
    }
}
