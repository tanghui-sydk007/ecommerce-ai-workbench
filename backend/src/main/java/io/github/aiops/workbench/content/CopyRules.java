package io.github.aiops.workbench.content;

import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.CopyEvidence.Term;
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

    /** Same complete, approved interval used for the product specification. */
    public static String approvedMaximum(Basis basis) {
        if (!basis.thickness().pending().isEmpty()) return null;
        var range = CopyTemplate.Range.common(references(basis.listing(), "thickness", basis.thickness()));
        return range == null ? null : range.max().toPlainString() + " mm";
    }

    public Draft generate(Basis basis) {
        var template = CopyTemplate.forListing(basis.listing());
        var range = CopyTemplate.Range.common(references(basis.listing(), "thickness", basis.thickness()));
        if (range == null) throw new IllegalArgumentException(generationBlock(basis));
        var color = CopyTemplate.Color.common(references(basis.listing(), "color", basis.color()));
        return template.draft(range, color);
    }

    public String generationBlock(Basis basis) {
        var thickness = basis.thickness();
        if (thickness.lots().isEmpty()) return "请先核实本站供货范围及供货凭据。";
        if (!thickness.pending().isEmpty()) {
            return "本站现售批次的桌板厚度尚未获准用于文案，请到资料核对中检查上下限冲突、批次及批准用途。";
        }
        var refs = references(basis.listing(), "thickness", thickness);
        if (CopyTemplate.Range.common(refs) != null) return "";
        if (refs.stream().map(Reference::value).distinct().count() > 1) {
            return "本站各批次的桌板厚度范围不同，不能作统一承诺。可单独撰写已核准的颜色。";
        }
        return "请先核实全部现售批次的厚度范围及两个端点。";
    }

    public Report assess(Basis basis, Draft draft) {
        return assess(basis, draft, null);
    }

    public Report assess(Basis basis, Draft draft, List<UUID> stated) {
        return check(basis.listing(), draft, stated, references(basis.listing(), "color", basis.color()),
                references(basis.listing(), "thickness", basis.thickness()));
    }

    Report assessReview(Catalog.Listing listing, Draft draft, List<UUID> stated, List<Term> terms) {
        return check(listing, draft, stated, projected(listing, terms, "color"), projected(listing, terms, "thickness"));
    }

    private static List<Reference> projected(Catalog.Listing listing, List<Term> terms, String attribute) {
        var rows = terms.stream().filter(t -> t.attribute().equals(attribute)).toList();
        if (rows.stream().anyMatch(t -> t.decisionId() == null)) return List.of();
        return rows.stream().map(t -> new Reference(listing.mapping(), t.lot(), attribute, t.decisionId(),
                        t.rowId(), t.sourceVersion(), t.evidenceRevision(), t.approvedValue(), t.unit()))
                .sorted(Comparator.comparing(Reference::lot).thenComparing(Reference::decisionId)).toList();
    }

    private static Report check(Catalog.Listing listing, Draft draft, List<UUID> stated,
                                List<Reference> colors, List<Reference> ranges) {
        var template = CopyTemplate.forListing(listing);
        var lines = List.of(template.title(draft.title()), feature(template, colors, draft),
                spec(template, ranges, draft, stated), template.condition(draft));
        return new Report(lines.stream().anyMatch(line -> line.status().equals("BLOCK")), lines, "copy-rules-v1");
    }

    private static Line feature(CopyTemplate template, List<Reference> refs, Draft draft) {
        if (draft.feature().isEmpty()) return new Line("feature", "PASS", "未使用颜色信息。", List.of());
        var color = CopyTemplate.Color.common(refs);
        if (color == null) {
            return new Line("feature", "BLOCK", "缺少覆盖全部现售批次的一致颜色依据。", refs);
        }
        return template.matchesColor(draft.feature(), color)
                ? new Line("feature", "PASS", "颜色与现售批次一致。", refs)
                : new Line("feature", "BLOCK", "请只写已核准的颜色，核对色名和语言。", refs);
    }

    private static Line spec(CopyTemplate template, List<Reference> refs, Draft draft, List<UUID> stated) {
        if (draft.spec().isEmpty()) {
            return draft.feature().isEmpty()
                    ? new Line("spec", "BLOCK", "请填写已核准的厚度或颜色。", List.of())
                    : new Line("spec", "PASS", "仅说明颜色，未承诺适用厚度。", List.of());
        }
        var range = CopyTemplate.Range.common(refs);
        if (range == null) {
            return new Line("spec", "BLOCK", "缺少全部现售批次一致且包含两端的完整厚度范围。", refs);
        }
        if (stated != null && !stated.equals(refs.stream().map(Reference::decisionId).sorted().toList())) {
            return new Line("spec", "BLOCK", "引用与本站 B 款的当前批准不一致，请按下列依据更正并重审。", refs);
        }
        return template.spec(draft.spec(), range, refs);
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
