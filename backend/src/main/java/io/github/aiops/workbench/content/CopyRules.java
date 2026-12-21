package io.github.aiops.workbench.content;

import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Four stable positions. Each check binds only the approvals actually used by that sentence. */
@Lazy
@Service
@Transactional
public class CopyRules {
    public record Basis(Catalog.Listing listing, FactQuery.Result thickness, FactQuery.Result color) {}
    public record Draft(String title, String feature, String spec, String condition) {
        public Draft {
            title = sentence(title);
            feature = sentence(feature);
            spec = sentence(spec);
            condition = sentence(condition);
        }

        private static String sentence(String input) {
            String text = input == null ? "" : input.strip();
            if (text.length() > 300 || text.codePoints().anyMatch(c -> Character.isISOControl(c)
                    || c == 0x2028 || c == 0x2029 || Character.getType(c) == Character.FORMAT)) {
                throw new IllegalArgumentException("每个位置限一行，最多 300 个字符，不含控制字符。");
            }
            return text;
        }
    }
    public record Reference(String mapping, String lot, String attribute, UUID decisionId, UUID rowId,
                            long sourceVersion, long evidenceRevision, String value, String unit) {}
    public record Line(String field, String status, String reason, List<Reference> refs) {}
    public record Report(boolean blocked, List<Line> lines, String ruleVersion) {}

    private final Catalog catalog;
    private final FactQuery facts;

    CopyRules(Catalog catalog, FactQuery facts) {
        this.catalog = catalog;
        this.facts = facts;
    }

    public Basis basis(ObjectKey target, String mapping, OffsetDateTime at) {
        var listing = catalog.require(target, mapping, Action.READ);
        CopyTemplate.forListing(listing);
        return new Basis(listing, current(target, mapping, "thickness", at), current(target, mapping, "color", at));
    }

    private FactQuery.Result current(ObjectKey target, String mapping, String field, OffsetDateTime at) {
        return facts.resolve(target, new FactQuery.Query(mapping, field, Purpose.CONTENT, at, FactQuery.Use.CURRENT, null));
    }

    public Draft generate(Basis basis) {
        var template = CopyTemplate.forListing(basis.listing());
        var range = CopyTemplate.Range.common(references(basis.listing(), "thickness", basis.thickness()));
        if (range == null) throw new IllegalArgumentException("请先核实全部现售批次的厚度范围及两个端点。");
        var color = CopyTemplate.Color.common(references(basis.listing(), "color", basis.color()));
        return template.draft(range, color);
    }

    public Report assess(Basis basis, Draft draft) {
        var template = CopyTemplate.forListing(basis.listing());
        var lines = List.of(template.title(draft.title()), feature(template, basis, draft),
                spec(template, basis, draft), template.condition(draft));
        return new Report(lines.stream().anyMatch(line -> line.status().equals("BLOCK")), lines, "copy-rules-v1");
    }

    private static Line feature(CopyTemplate template, Basis basis, Draft draft) {
        if (draft.feature().isEmpty()) return new Line("feature", "PASS", "未使用颜色信息。", List.of());
        var refs = references(basis.listing(), "color", basis.color());
        var color = CopyTemplate.Color.common(refs);
        if (color == null) {
            return new Line("feature", "BLOCK", "缺少覆盖全部现售批次的一致颜色依据。", refs);
        }
        return template.matchesColor(draft.feature(), color)
                ? new Line("feature", "PASS", "颜色与现售批次一致。", refs)
                : new Line("feature", "BLOCK", "请只写已核准的颜色，核对色名和语言。", refs);
    }

    private static Line spec(CopyTemplate template, Basis basis, Draft draft) {
        if (draft.spec().isEmpty()) {
            return draft.feature().isEmpty()
                    ? new Line("spec", "BLOCK", "请填写已核准的厚度或颜色。", List.of())
                    : new Line("spec", "PASS", "仅说明颜色，未承诺适用厚度。", List.of());
        }
        var refs = references(basis.listing(), "thickness", basis.thickness());
        var range = CopyTemplate.Range.common(refs);
        if (range == null) {
            return new Line("spec", "BLOCK", "缺少全部现售批次一致且包含两端的完整厚度范围。", refs);
        }
        return template.matchesRange(draft.spec(), range)
                ? new Line("spec", "PASS", "厚度范围和单位与现售批次一致。", refs)
                : new Line("spec", "BLOCK", "请核对上下限、单位和写法，不可保证安装效果。", refs);
    }

    // The server resolves references afresh. Never accept a client-supplied citation or publish a partial lot set.
    private static List<Reference> references(Catalog.Listing listing, String attribute, FactQuery.Result result) {
        if (!listing.mapping().equals(result.mapping()) || !attribute.equals(result.attribute())
                || result.purpose() != Purpose.CONTENT || result.use() != FactQuery.Use.CURRENT
                || !result.pending().isEmpty() || result.lots().isEmpty()) return List.of();
        var remaining = new HashSet<>(result.lots());
        for (var decision : result.decisions()) {
            if (!listing.mapping().equals(decision.mapping()) || !attribute.equals(decision.attribute())
                    || !remaining.remove(decision.lot()) || !decision.purposes().contains(Purpose.CONTENT)
                    || decision.action() != ActionType.APPROVE && decision.action() != ActionType.CORRECT
                    || decision.part() != Part.FULL || !decision.level().equals("product")
                    || result.at().isBefore(decision.from())
                    || decision.until() != null && !result.at().isBefore(decision.until())) return List.of();
        }
        if (!remaining.isEmpty()) return List.of();
        return result.decisions().stream().map(d -> new Reference(d.mapping(), d.lot(), d.attribute(),
                        d.id(), d.rowId(), d.sourceVersion(), d.evidenceRevision(), d.value(), d.unit()))
                .sorted(Comparator.comparing(Reference::lot).thenComparing(Reference::decisionId)).toList();
    }
}
