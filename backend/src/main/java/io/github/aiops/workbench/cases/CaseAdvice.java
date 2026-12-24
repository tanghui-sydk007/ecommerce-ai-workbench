package io.github.aiops.workbench.cases;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.cases.CaseFeed.Label;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Lazy
@Component
public class CaseAdvice {
    public record Citation(UUID decision, long version, long evidenceRevision, String value, String unit) {}
    public record Finding(String next, String publicText, List<Citation> citations, String basis,
                          CaseFeed.Observation page, boolean maximumOnly, boolean resolved) {}

    private final Catalog catalog;
    private final AnswerPreview answers;
    private final AccessControl access;
    private final Clock clock;

    CaseAdvice(Catalog catalog, AnswerPreview answers, AccessControl access, Clock clock) {
        this.catalog = catalog;
        this.answers = answers;
        this.access = access;
        this.clock = clock;
    }

    static Finding pending(String reason) {
        return new Finding(reason, null, List.of(), null, null, false, false);
    }

    Finding check(ObjectKey key, ObjectKey ledger, CaseFeed feed, CaseStore.Row row, String line, Label label,
                  CaseIntake.Result intake) {
        if (row.conflict()) return pending("同一来源修订出现异文，先回原工单核对");
        if (row.orderRef() == null || line == null) return pending("先关联订单行，不推断款式");
        if (intake != null && intake.needsReview() && !"安装适配".equals(intake.intent())) {
            return pending(intake.missing());
        }
        if (intake == null || !"ja-JP".equals(intake.language()) || !"安装适配".equals(intake.intent())) {
            return pending(CaseIntake.MANUAL);
        }
        if (label == null) {
            if (row.edition() != null) return pending("原标签依据不可用，请复核");
            return new Finding("仅追问实物标签上的款式和批次", "型番とロット番号が分かるラベルの写真をいただけますか。",
                    List.of(), CaseStore.digest("label-request-v1", row.objectId(), row.lineRef()), null, false, false);
        }
        if (intake.needsReview()) return pending(intake.missing());
        if (!access.visible(Workspace.PRODUCT, Field.SUMMARY, Action.READ).contains(ledger)
                || !access.visible(Workspace.PRODUCT, Field.ORIGINAL, Action.READ).contains(ledger)
                || catalog.visible(ledger).stream().noneMatch(l -> l.mapping().equals(label.mapping())
                    && l.variant().equals(label.edition()) && l.market().equals(row.market()))
                || !key.storeId().equals(catalog.scope(ledger, label.mapping(), Action.READ).storeId())) {
            return pending("请获权同事核实店铺、商品、款式和市场映射");
        }
        var proof = catalog.proofs(ledger).stream().filter(p -> p.mapping().equals(label.mapping())
                && p.lot().equals(label.lot())).findFirst().orElse(null);
        if (proof == null) return pending("先核标签批次与商品映射");
        var now = OffsetDateTime.now(clock);
        var result = answers.ask(ledger, new AnswerPreview.Question(label.mapping(), FactQuery.Use.OWNED, proof.id(),
                now, intake.language(), intake.measurement()));
        var page = feed.currentPage(label.mapping());
        if (page != null && (!label.mapping().equals(page.mapping()) || page.observed() == null
                || page.observed().isAfter(now) || page.position() == null || page.position().isBlank())) page = null;
        if (!result.basis().pending().isEmpty() || result.basis().decisions().isEmpty()) {
            return new Finding("等候可对外答复的审核依据，无需再次索取标签", null, List.of(), null, page, false, false);
        }
        var citations = result.basis().decisions().stream().map(d -> new Citation(d.id(), d.version(),
                d.evidenceRevision(), d.value(), d.unit())).toList();
        var reply = result.reply();
        var text = String.join(" ", Stream.of(List.of(reply.text()), reply.excerpts(), reply.conditions(),
                List.of(reply.followUp())).flatMap(List::stream).filter(s -> !s.isBlank()).toList());
        boolean maximumOnly = result.basis().decisions().stream().allMatch(d -> d.part() == Part.MAX);
        boolean resolved = reply.followUp().isBlank();
        String next = intake.missing();
        if (resolved) next = "只说明已核厚度条件，当前展示待核，购买时页面与责任待查";
        else if (next.isEmpty()) next = maximumOnly ? "仅核实厚度上限，完整范围和边界待补" : "核实完整范围和适用边界";
        return new Finding(next, text, citations,
                CaseStore.digest(result.ruleVersion(), row.market(), label, proof.id(), citations, text), page, maximumOnly, resolved);
    }
}
