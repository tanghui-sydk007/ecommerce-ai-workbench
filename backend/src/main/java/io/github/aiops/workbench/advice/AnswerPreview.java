package io.github.aiops.workbench.advice;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactQuery.Use;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Staff-only local simulation. Public prose can only receive approved numeric fields and measured values. */
@Lazy
@Service
public class AnswerPreview {
    public enum Conclusion { FIT, OUTSIDE, QUANTITY, ASK }

    public record Question(String mapping, Use use, UUID proofId, OffsetDateTime at, String locale, String text) {
        public Question {
            if (locale == null) locale = "zh-CN";
            if (text == null) text = "";
            if (!Set.of("zh-CN", "ja-JP", "en-US").contains(locale) || text.length() > 500
                    || use == null || mapping == null || mapping.isBlank()) {
                throw new IllegalArgumentException("请选择商品、用途和语言，问题最多 500 个字符。");
            }
        }
    }

    public record Reply(Conclusion conclusion, String text, List<String> conditions, String followUp,
                        List<String> excerpts) {}
    public record Batch(String lot, Conclusion conclusion) {}
    public record Result(Reply reply, Reply internalReply, FactQuery.Result basis, String ruleVersion,
                         List<Batch> batches) {}

    private final Catalog catalog;
    private final FactQuery query;
    private final ResourceBundleMessageSource messages = new ResourceBundleMessageSource();

    AnswerPreview(Catalog catalog, FactQuery query) {
        this.catalog = catalog;
        this.query = query;
        messages.setBasename("advice.answers");
        messages.setDefaultEncoding(StandardCharsets.UTF_8.name());
        messages.setFallbackToSystemLocale(false);
    }

    @Transactional
    public Result ask(ObjectKey target, Question question) {
        var listing = catalog.require(target, question.mapping(), Action.READ);
        boolean boxes = switch (listing.sku()) {
            case "CABLE-01" -> false;
            case "REFILL-01" -> true;
            default -> throw new IllegalArgumentException("商品暂无试问规则。");
        };
        var at = question.at() == null ? OffsetDateTime.now(ZoneOffset.UTC) : question.at();
        boolean history = question.use() == Use.HISTORY;
        var basis = query.resolve(target, new FactQuery.Query(listing.mapping(), boxes ? "quantity" : "thickness",
                history ? Purpose.INTERNAL : Purpose.ANSWER, at, question.use(), question.proofId()));
        var input = Measurements.read(question.text(), boxes);
        var batches = basis.lots().stream().map(lot -> {
            var decisions = basis.decisions().stream().filter(d -> d.lot().equals(lot)).toList();
            return new Batch(lot, decisions.size() == 1 && input.value() != null
                    ? evaluate(input.value(), decisions.getFirst(), boxes) : Conclusion.ASK);
        }).toList();
        var reply = render(Locale.forLanguageTag(question.locale()), basis, input, boxes, batches);
        return new Result(history ? null : reply, history ? reply : null, basis, "advice-v1", batches);
    }

    private static Conclusion evaluate(BigDecimal amount, Decision decision, boolean boxes) {
        if (boxes) {
            return decision.level().equals("box") && decision.unit().equals("枚") && decision.part() == Part.FULL
                    ? Conclusion.QUANTITY : Conclusion.ASK;
        }
        if (!decision.level().equals("product") || !decision.unit().equals("mm")) return Conclusion.ASK;
        return Measurements.compare(amount, decision.part(), decision.value());
    }

    private Reply render(Locale locale, FactQuery.Result basis, Measurements.Input input, boolean boxes,
                         List<Batch> batches) {
        // Proof and scope precede the user's numbers. An order date or a current listing cannot replace a label.
        if (basis.use() == Use.OWNED && basis.proofId() == null) return askFor(locale, boxes ? "package" : "lot");
        if (basis.lots().isEmpty()) return askFor(locale, boxes ? "package" : "supply");
        if (!basis.pending().isEmpty()) return askFor(locale, "approval");
        if (input.value() == null) return askFor(locale, input.missing());
        if (boxes && basis.decisions().stream().map(Decision::value).distinct().count() != 1) {
            return askFor(locale, "package");
        }
        var outcomes = batches.stream().map(Batch::conclusion).distinct().toList();
        if (outcomes.size() != 1) return askFor(locale, "lot");
        var conclusion = outcomes.getFirst();
        if (conclusion == Conclusion.ASK) return askFor(locale, boxes ? "approval" : "range");
        var excerpts = basis.decisions().stream().map(d -> excerpt(locale, d, boxes)).distinct().toList();
        if (boxes) {
            String each = basis.decisions().getFirst().value();
            String total = new BigDecimal(each).multiply(input.value()).toPlainString();
            return new Reply(conclusion, message(locale, "total", each, input.display(), total),
                    List.of(), "", excerpts);
        }
        boolean fits = conclusion == Conclusion.FIT;
        return new Reply(conclusion, message(locale, fits ? "fits" : "outside", input.display()),
                fits ? List.of(message(locale, "conditions")) : List.of(), "", excerpts);
    }

    private Reply askFor(Locale locale, String missing) {
        return new Reply(Conclusion.ASK, message(locale, "pending"), List.of(),
                message(locale, "ask." + missing), List.of());
    }

    private String excerpt(Locale locale, Decision d, boolean boxes) {
        String key = boxes ? "perBox" : d.part() == Part.MAX ? "max" : "range";
        return message(locale, key, d.value());
    }

    private String message(Locale locale, String key, String... values) {
        return messages.getMessage(key, values, locale);
    }
}
