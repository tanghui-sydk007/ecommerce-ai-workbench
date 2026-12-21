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
import io.github.aiops.workbench.facts.FactQuery.Value;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Local simulation. Public prose can only receive approved numeric fields and measured values. */
@Lazy
@Service
public class AnswerPreview {
    public enum Conclusion { FIT, OUTSIDE, QUANTITY, ASK }

    public record Question(String mapping, Use use, UUID proofId, OffsetDateTime at, String locale, String text) {
        public Question {
            if (locale == null) locale = "zh-CN";
            if (text == null) text = "";
            if (!Set.of("zh-CN", "ja-JP", "en-US").contains(locale) || text.length() > 500
                    || use == null) {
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
        if (question.mapping() == null || question.mapping().isBlank()) {
            if (catalog.visible(target).isEmpty()) throw new AccessDeniedException("Unavailable");
            var reply = askFor(Locale.forLanguageTag(question.locale()), "version");
            return new Result(reply, null, null, "advice-v1", List.of());
        }
        var listing = catalog.require(target, question.mapping(), Action.READ);
        boolean boxes = boxes(listing.sku());
        var at = question.at() == null ? OffsetDateTime.now(ZoneOffset.UTC) : question.at();
        boolean history = question.use() == Use.HISTORY;
        var basis = query.resolve(target, new FactQuery.Query(listing.mapping(), boxes ? "quantity" : "thickness",
                history ? Purpose.INTERNAL : Purpose.ANSWER, at, question.use(), question.proofId()));
        var values = basis.decisions().stream().map(Value::from).toList();
        var input = Measurements.read(question.text(), boxes);
        var batches = basis.lots().stream().map(lot -> {
            var decisions = basis.decisions().stream().filter(d -> d.lot().equals(lot)).toList();
            return new Batch(lot, decisions.size() == 1 && input.value() != null
                    ? evaluate(input.value(), Value.from(decisions.getFirst()), boxes) : Conclusion.ASK);
        }).toList();
        var reply = render(question, input, boxes, !basis.lots().isEmpty(),
                basis.pending().isEmpty() ? values : List.of());
        return new Result(history ? null : reply, history ? reply : null, basis, "advice-v1", batches);
    }

    /** Restricted readers have no access to the staff result, proofs, replay clock or original documents. */
    @Transactional(readOnly = true)
    public Reply askPublic(ObjectKey target, Question question) {
        if (question.use() != Use.CURRENT || question.at() != null || question.proofId() != null) {
            throw new AccessDeniedException("Access denied");
        }
        var facts = query.currentPublic(target, question.mapping());
        boolean boxes = boxes(facts.sku());
        return render(question, Measurements.read(question.text(), boxes), boxes, facts.supplied(), facts.values());
    }

    private static boolean boxes(String sku) {
        return switch (sku) {
            case "CABLE-01" -> false;
            case "REFILL-01" -> true;
            default -> throw new IllegalArgumentException("商品暂无试问规则。");
        };
    }

    private static Conclusion evaluate(BigDecimal amount, Value decision, boolean boxes) {
        if (boxes) {
            return decision.level().equals("box") && decision.unit().equals("枚") && decision.part() == Part.FULL
                    ? Conclusion.QUANTITY : Conclusion.ASK;
        }
        if (!decision.level().equals("product") || !decision.unit().equals("mm")) return Conclusion.ASK;
        return Measurements.compare(amount, decision.part(), decision.value());
    }

    private Reply render(Question question, Measurements.Input input, boolean boxes, boolean supplied,
                         List<Value> values) {
        var locale = Locale.forLanguageTag(question.locale());
        // Proof and scope precede the user's numbers. An order date or a current listing cannot replace a label.
        if (question.use() == Use.OWNED && question.proofId() == null) return askFor(locale, boxes ? "package" : "lot");
        if (!supplied) return askFor(locale, boxes ? "package" : "supply");
        if (values.isEmpty()) return askFor(locale, "approval");
        if (input.value() == null) {
            if (!boxes) {
                var options = Measurements.alternatives(question.text());
                if (!options.isEmpty()) return alternatives(locale, options, values);
            }
            return askFor(locale, input.missing());
        }
        if (boxes && values.stream().map(Value::value).distinct().count() != 1) {
            return askFor(locale, "package");
        }
        var outcomes = values.stream().map(d -> evaluate(input.value(), d, boxes)).distinct().toList();
        if (outcomes.size() != 1) return askFor(locale, "lot");
        var conclusion = outcomes.getFirst();
        if (conclusion == Conclusion.ASK) return askFor(locale, boxes ? "approval" : "range");
        var excerpts = values.stream().map(d -> excerpt(locale, d, boxes)).distinct().toList();
        if (boxes) {
            String each = values.getFirst().value();
            String total = new BigDecimal(each).multiply(input.value()).toPlainString();
            return new Reply(conclusion, message(locale, "total", each, input.display(), total),
                    List.of(), "", excerpts);
        }
        boolean fits = conclusion == Conclusion.FIT;
        return new Reply(conclusion, message(locale, fits ? "fits" : "outside", input.convertedFrom() + input.display()),
                fits ? List.of(message(locale, "conditions")) : List.of(), "", excerpts);
    }

    private Reply alternatives(Locale locale, List<Measurements.Input> options, List<Value> values) {
        var labels = options.stream().map(option -> {
            var outcomes = values.stream().map(d -> evaluate(option.value(), d, false)).distinct().toList();
            if (outcomes.size() != 1 || outcomes.getFirst() == Conclusion.ASK) return option.display() + " mm";
            return message(locale, outcomes.getFirst() == Conclusion.FIT ? "option.in" : "option.out", option.display());
        }).toList();
        return new Reply(Conclusion.ASK, String.join(" / ", labels), List.of(),
                message(locale, "ask.exact"), List.of());
    }

    private Reply askFor(Locale locale, String missing) {
        return new Reply(Conclusion.ASK, message(locale, "pending"), List.of(),
                message(locale, "ask." + missing), List.of());
    }

    private String excerpt(Locale locale, Value d, boolean boxes) {
        String key = boxes ? "perBox" : d.part() == Part.MAX ? "max" : "range";
        return message(locale, key, d.value());
    }

    private String message(Locale locale, String key, String... values) {
        return messages.getMessage(key, values, locale);
    }
}
