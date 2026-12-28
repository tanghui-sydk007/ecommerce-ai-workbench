package io.github.aiops.workbench.demo;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.demo.DemoAccounts.Merchant;
import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.generation.FixedCapability;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static io.github.aiops.workbench.demo.DemoAccounts.actor;
import static io.github.aiops.workbench.demo.DemoAccounts.colleague;

/** A small authorized view over the two synthetic originals. The queue owns no copies of business state. */
@Service
@Profile("demo")
class DemoDesk {
    record Source(String title, String excerpt, String text) {}
    record Event(long revision, String actor, String owner, Assignments.Operation operation,
                 Assignments.Reason reason, Instant at, Long evidenceRevision) {}
    record Ticket(String id, String workspace, String shop, String owner, String kind, String title,
                  String summary, String due, String state, String next, List<Source> sources,
                  long revision, long evidenceRevision, boolean canClaim, boolean canReadMaterials, String recipient,
                  List<Event> history, Generations.State generation, List<String> editableShops) {}
    record Desk(String merchant, String actor, List<Ticket> tasks, boolean hasCaseInbox, boolean hasUsCases) {}

    private static final DateTimeFormatter DUE = DateTimeFormatter.ofPattern("MM月dd日 HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final Source B1 = new Source("B1 说明书 · 第 2 页", "15–35 mm",
            "B1 批次适用于厚度 15–35 mm 的平直桌板。仅适用于已证实的 B1 实物或切换前明确供应的旧批。");
    private static final Source B2 = new Source("新批说明书 B2 · 第 2 页", "15–32 mm",
            FixedCapability.forWorkspace(Workspace.PRODUCT).excerpt());
    private static final Source MAIL = new Source("客户来信 · 第 1 封", "批次未知",
            FixedCapability.forWorkspace(Workspace.CASE).excerpt());

    private final DemoAccounts accounts;
    private final Assignments assignments;
    private final Revisions revisions;
    private final Generations generations;
    private final AccessControl access;
    private final CopyDesk copies;

    DemoDesk(DemoAccounts accounts, Assignments assignments, Revisions revisions, Generations generations,
             AccessControl access, CopyDesk copies) {
        this.accounts = accounts;
        this.assignments = assignments;
        this.revisions = revisions;
        this.generations = generations;
        this.access = access;
        this.copies = copies;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Desk read(Identity user) {
        var merchant = accounts.merchant(user);
        var authorized = new LinkedHashMap<Assignments.Task, Long>();
        for (var task : assignments.visible()) {
            if (!task.target().equals(merchant.target(task.target().workspace()))) continue;
            var history = revisions.history(task.target());
            if (!history.isEmpty() && matches(task, history.getLast())) {
                authorized.put(task, history.getLast().revision());
            }
        }
        // The comparison manuals belong to PRODUCT, even when opened from a customer inquiry.
        boolean manuals = authorized.keySet().stream().anyMatch(t -> t.target().workspace() == Workspace.PRODUCT);
        var tasks = authorized.entrySet().stream()
                .map(e -> ticket(user, merchant, e.getKey(), e.getValue(), manuals)).toList();
        // The standalone case queue is not represented by the shared sample tasks.
        var originals = access.visible(Workspace.CASE, Field.ORIGINAL, Action.READ);
        var summaries = access.visible(Workspace.CASE, Field.SUMMARY, Action.READ);
        boolean hasCaseInbox = summaries.stream()
                .anyMatch(key -> JapanInbox.SHOP.equals(key.storeId()) && originals.contains(key));
        boolean hasUsCases = new UsInbox().inbox(user.merchantId()).stream()
                .anyMatch(key -> originals.contains(key) && summaries.contains(key));
        return new Desk(merchant.name(), actor(user.subjectId()), tasks, hasCaseInbox, hasUsCases);
    }

    private static boolean matches(Assignments.Task task, Revisions.Entry entry) {
        var capability = FixedCapability.forWorkspace(task.target().workspace());
        return entry.operation() == Revisions.Operation.CITE && !entry.withdrawn()
                && capability.source(task.target()).equals(entry.source()) && capability.location().equals(entry.location());
    }

    private Ticket ticket(Identity user, Merchant merchant, Assignments.Task task, long evidenceRevision, boolean manuals) {
        var target = task.target();
        var history = assignments.history(target).stream()
                .map(e -> new Event(e.revision(), actor(e.actorId()), actor(e.ownerId()), e.operation(),
                        e.reason(), e.at(), e.evidenceRevision())).toList();
        var recipient = task.mine() && assignments.canReceive(target, colleague(user)) ? actor(colleague(user)) : null;
        boolean product = target.workspace() == Workspace.PRODUCT;
        // The task, its imported materials and the right to review copy are separate grants.
        boolean canReadMaterials = product
                && access.visible(Workspace.PRODUCT, Field.SUMMARY, Action.READ).contains(merchant.materials())
                && access.visible(Workspace.PRODUCT, Field.ORIGINAL, Action.READ).contains(merchant.materials());
        return new Ticket(merchant.label(target.workspace()), product ? "goods" : "cases", "us", actor(task.ownerId()),
                product ? "规格差异" : "客户来信",
                product ? "美国站 B 款夹持上限变更" : "35 mm 的桌板能安装吗？",
                product ? "新批次从 35 mm 调整为 32 mm" : "客户未提供实物批次，需要补证",
                DUE.format(task.dueAt()), product ? "待核对" : "待补证",
                product ? "补齐美国站的供货切换依据，再交给审核员确认适用范围。切换前仍按旧批判断。"
                        : "请客户收货后提供包装上的批次标签。批次未知时不能承诺安装。",
                product ? List.of(B2, B1) : manuals ? List.of(MAIL, B1, B2) : List.of(MAIL),
                task.revision(), evidenceRevision, task.canClaim(), canReadMaterials, recipient, history,
                generations.read(target), canReadMaterials && task.mine() ? copies.editableShops(merchant.materials()) : List.of());
    }
}
