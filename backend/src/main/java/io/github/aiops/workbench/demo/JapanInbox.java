package io.github.aiops.workbench.demo;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.cases.CaseFeed;
import io.github.aiops.workbench.cases.Policy;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/** Local, read-only transcripts, policy documents and receipts. No outbound connector. */
@Profile("demo")
@Component
class JapanInbox implements CaseFeed {
    static final UUID SHOP = new UUID(0, 9);
    private static final UUID FIRST = new UUID(0, 0x101);
    private static final UUID SECOND = new UUID(0, 0x102);
    private static final OffsetDateTime ORDER = OffsetDateTime.parse("2026-12-01T09:00:00+09:00");
    private static final OffsetDateTime APPLICATION = ORDER.plusDays(11);
    // The archived case attachment has its own observation clock, independent of subsequent display reviews.
    private static final Observation SNAPSHOT = new Observation("L-JP", "image-2", "45 mm", "35 mm",
            APPLICATION.plusHours(3));
    private static final OffsetDateTime SWITCH = OffsetDateTime.parse("2026-12-10T00:00:00+09:00");

    private final JdbcClient jdbc;

    JapanInbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    boolean needsStaff() {
        return jdbc.sql("select demo_case_staff_gap()").query(Boolean.class).single();
    }

    public List<ObjectKey> inbox(UUID merchant) {
        return List.of(new ObjectKey(merchant, SHOP, Workspace.CASE, FIRST),
                new ObjectKey(merchant, SHOP, Workspace.CASE, SECOND));
    }

    public Ticket ticket(ObjectKey key) {
        if (!inbox(key.merchantId()).contains(key)) throw new AccessDeniedException("Unavailable");
        boolean first = key.objectId().equals(FIRST);
        String order = first ? "J1" : "J2";
        String line = order + "-1";
        String ticket = "JP-" + order;
        var deadline = new Deadline(new Evidence(ticket, ticket + "/期限/1", APPLICATION),
                APPLICATION.plusDays(2), "工单约定");
        var messages = first ? List.of(
                new Mail("jp-1", "C1", 1, "トレーが取り付けられません。天板は40 mmです。", line, APPLICATION),
                new Mail("jp-2", "C2", 1, "画像は45 mmまでと書いてあります。説明と違いませんか。", line, APPLICATION.plusMinutes(20)),
                new Mail("jp-3", "C3", 1, "もう一度ご確認ください。", line, APPLICATION.plusHours(1)))
                : List.of(new Mail("jp-4", "C4", 1, "トレー取付の相談です。天板は40 mmです。", line, APPLICATION.plusHours(2)));
        return new Ticket("日店客服台", ticket, first ? "buyer-1" : "buyer-2", order, line, "JP",
                ORDER, APPLICATION, ZoneId.of("Asia/Tokyo"), deadline, first ? DemoAccounts.CS : DemoAccounts.OP,
                messages, first ? proof(order, line, ticket, APPLICATION) : null);
    }

    private Label proof(String order, String line, String ticket, OffsetDateTime time) {
        return new Label(order, line, "B", "L-JP", "LOT-1", new Evidence(ticket, "实物标签/" + line, time));
    }

    public Label label(ObjectKey key) {
        var t = ticket(key);
        return proof(t.order(), t.line(), t.ticket(), APPLICATION.plusHours(3));
    }

    public Observation currentPage(String mapping) {
        return SNAPSHOT.mapping().equals(mapping) ? SNAPSHOT : null;
    }

    public List<Provision> policies(String market) {
        if (!"JP".equals(market)) return List.of();
        return List.of(provision("适配说明", Policy.Event.ORDER), provision("退件申请", Policy.Event.APPLICATION),
                provision("额外补偿", Policy.Event.UNKNOWN));
    }

    private Provision provision(String name, Policy.Event event) {
        return new Provision(name, List.of(
                new Policy.Rule("JP", "v1", event, ORDER.minusMonths(1), SWITCH, "日店手册初版 · " + name),
                new Policy.Rule("JP", "v2", event, SWITCH, null, "日店手册修订 · " + name)));
    }

    public Deadline correction(ObjectKey key) {
        var ticket = ticket(key).ticket();
        return new Deadline(new Evidence(ticket, ticket + "/期限/2", APPLICATION.plusHours(4)),
                APPLICATION.plusDays(4), "原工单补证窗口延期两日");
    }

    public Evidence receipt(ObjectKey key) {
        var ticket = ticket(key).ticket();
        // Only one original ticket has a delivery receipt. Never derive it from a draft or closure.
        return FIRST.equals(key.objectId()) ? new Evidence(ticket, ticket + "/发送记录/1", APPLICATION.plusHours(5)) : null;
    }

    public Evidence outcome(ObjectKey key) {
        var ticket = ticket(key).ticket();
        return new Evidence(ticket, ticket + "/处理结果/答疑结束", APPLICATION.plusHours(6));
    }

    public Attachment attachment(ObjectKey key) {
        var t = ticket(key);
        return new Attachment(t.ticket(), FIRST.equals(key.objectId()) ? "att1.txt" : "att2.txt",
                "合成附件 · " + t.ticket() + " · " + t.line() + " · 桌板测量 40 mm");
    }
}
