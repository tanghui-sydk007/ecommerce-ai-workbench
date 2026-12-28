package io.github.aiops.workbench.content;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.content.CopyRules.Basis;
import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CopyRules.Line;
import io.github.aiops.workbench.content.CopyRules.Reference;
import io.github.aiops.workbench.content.CopyRules.Report;
import io.github.aiops.workbench.facts.Catalog.Listing;

/** A read projection of saved sentences, evaluated together at the server's supply instant. */
public record CutoverChecklist(OffsetDateTime checkedAt, List<Shop> shops) {
    public enum Action { CHANGE, KEEP, NEEDS_EVIDENCE }
    public record Supply(long version, List<String> lots, OffsetDateTime from, OffsetDateTime until,
                         UUID evidenceId, String reason, boolean active) {}
    public record Shop(Listing listing, Supply supply, long draftVersion, List<Row> rows) {}
    public record Row(String field, String text, Action action, String reason,
                      List<Reference> saved, List<Reference> current) {}

    static Shop project(Basis basis, long version, Draft draft, Report saved, Report current, boolean confirmed) {
        var result = basis.thickness();
        var window = result.window();
        var supply = window == null ? null : new Supply(window.version(), window.lots(), window.from(), window.until(),
                window.evidenceId(), window.reason(), window.active());
        if (draft == null) {
            var rows = List.of("title", "feature", "spec", "condition").stream()
                    .map(field -> new Row(field, "", Action.NEEDS_EVIDENCE,
                            "未取得已保存稿，先核对本站稿件。", List.of(), List.of())).toList();
            return new Shop(basis.listing(), supply, version, rows);
        }
        return new Shop(basis.listing(), supply, version, current.lines().stream().map(line -> {
            // A blank claim has no saved references. The checklist can still show the approved
            // replacement, without attributing it to that draft or changing its review report.
            if (line.field().equals("spec") && draft.spec().isEmpty() && draft.feature().isEmpty()) {
                var approved = CopyRules.references(basis.listing(), "thickness", result);
                if (CopyTemplate.Range.common(approved) != null) {
                    return new Row("spec", "", Action.CHANGE, "参数和卖点均为空，请补上已核准的厚度范围。",
                            List.of(), approved);
                }
            }
            String text = switch (line.field()) {
                case "title" -> draft.title();
                case "feature" -> draft.feature();
                case "spec" -> draft.spec();
                case "condition" -> draft.condition();
                default -> throw new IllegalStateException("Unknown copy position");
            };
            var prior = saved.lines().stream().filter(s -> s.field().equals(line.field()))
                    .findFirst().map(Line::refs).orElse(List.of());
            boolean reviewed = confirmed && line.status().equals("REVIEW");
            var action = reviewed ? Action.KEEP : classify(line);
            String reason = reviewed ? "复核人已确认此版，核验依据未变。" : line.reason();
            if (action == Action.NEEDS_EVIDENCE && !text.isEmpty() && line.field().equals("spec")) {
                if (!result.pending().isEmpty()) reason = result.pending();
                else if (result.lots().size() > 1) reason = "混供批次缺少一致的完整范围，不能统一承诺。";
            }
            return new Row(line.field(), text, action, reason, prior, line.refs());
        }).toList());
    }

    // A block alone is not a correction. Without one applicable value there is nothing to replace it with.
    private static Action classify(Line line) {
        if (line.status().equals("PASS")) return Action.KEEP;
        if (!line.status().equals("BLOCK")) return Action.NEEDS_EVIDENCE;
        // A required installation reminder can be missing even when every fact is known.
        // For a color-only draft the template already marks the empty reminder as PASS.
        if (line.field().equals("spec") && CopyTemplate.Range.common(line.refs()) == null
                || line.field().equals("feature") && CopyTemplate.Color.common(line.refs()) == null) {
            return Action.NEEDS_EVIDENCE;
        }
        return Action.CHANGE;
    }
}
