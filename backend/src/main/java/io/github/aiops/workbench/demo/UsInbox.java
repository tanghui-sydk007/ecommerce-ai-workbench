package io.github.aiops.workbench.demo;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.security.access.AccessDeniedException;

/** Synthetic inbound originals only. A buyer quoting the old picture is not a page observation. */
final class UsInbox implements CaseFeed {
    static final UUID SHOP = new UUID(0, 3);
    static final OffsetDateTime SWITCH = OffsetDateTime.parse("2026-12-20T09:06:00+08:00");
    private static final OffsetDateTime PURCHASE = OffsetDateTime.parse("2026-12-21T10:00:00-08:00");
    private static final OffsetDateTime CONTACT = PURCHASE.plusDays(2);

    record Shipment(String ticket, String order, String line, String ordered, String shipped, String slip,
                    OffsetDateTime observed) {}
    private static final Map<UUID, Ticket> TICKETS = Map.of(
            new UUID(0, 0x201), original("U1", "The picture says 35 mm. My 34 mm desk does not fit.", "B"),
            new UUID(0, 0x202), original("U2", "I ordered B. The clamp looks different from image 2 and does not fit.", null));
    private final Shipment supplement = new Shipment("US-U2", "U2", "U2-1", "B", "A", "拣货复核单 US-P2",
            CONTACT.plusHours(2));

    private static Ticket original(String order, String text, String observedEdition) {
        var line = order + "-1";
        var ticket = "US-" + order;
        var due = new Deadline(new Evidence(ticket, ticket + "/期限", CONTACT), CONTACT.plusDays(2), "原工单约定");
        var mail = new Mail("delivery-" + order, "mail-" + order, 1, text, line, CONTACT);
        var label = observedEdition == null ? null : new Label(order, line, observedEdition, "L-US", "LOT-2",
                new Evidence(ticket, "实物标签/" + line, CONTACT.plusMinutes(5)));
        return new Ticket("美店客服台", ticket, "buyer-" + order, order, line, "US", PURCHASE, CONTACT,
                ZoneId.of("America/Los_Angeles"), due, DemoAccounts.CS, List.of(mail), label);
    }

    @Override
    public boolean requiresOriginalEdit() { return true; }

    public List<ObjectKey> inbox(UUID merchant) {
        return TICKETS.keySet().stream().map(id -> new ObjectKey(merchant, SHOP, Workspace.CASE, id)).toList();
    }

    public Ticket ticket(ObjectKey key) {
        if (!inbox(key.merchantId()).contains(key)) throw new AccessDeniedException("Unavailable");
        return TICKETS.get(key.objectId());
    }

    Shipment shipment(ObjectKey key) {
        return ticket(key).ticket().equals(supplement.ticket()) ? supplement : null;
    }

    public Label label(ObjectKey key) { return ticket(key).initialLabel(); }
    public List<Provision> policies(String market) { return List.of(); }
    public Observation currentPage(String mapping) { return null; }
    public Deadline correction(ObjectKey key) { return null; }
    public Attachment attachment(ObjectKey key) { return null; }
    public Evidence receipt(ObjectKey key) { return null; }

    public Evidence outcome(ObjectKey key) {
        String id = ticket(key).ticket();
        return new Evidence(id, id + "/沟通处理结果", CONTACT.plusHours(3));
    }
}
