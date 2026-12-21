package io.github.aiops.workbench.cases;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import io.github.aiops.workbench.cases.CaseFeed.Mail;

/** Deterministic local extraction. Only the latest revision of an excerpt is an input. */
public final class CaseIntake {
    static final String VERSION = "local-intake-ja-v1";
    // An image limit, order number or recommendation is never a measurement of the customer's board.
    private static final Pattern THICKNESS = Pattern.compile(
            "天板(?:の厚(?:み|さ))?(?:は|が|：|:)?\\s*([0-9]{1,3}(?:\\.[0-9]+)?)\\s*(mm|cm)(?![a-z])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_VALUE = Pattern.compile("[0-9]\\s*(?:mm|cm)", Pattern.CASE_INSENSITIVE);
    public record Result(String model, String language, String intent, String product, String measurement,
                         String missing) {}

    static Result extract(List<Mail> mail, boolean linked, boolean confirmed) {
        var latest = new LinkedHashMap<String, Mail>();
        mail.forEach(m -> latest.merge(m.message(), m, (a, b) -> a.revision() > b.revision() ? a : b));
        var text = String.join(" ", latest.values().stream().map(Mail::excerpt).toList());
        var ja = text.codePoints().mapToObj(Character.UnicodeScript::of)
                .anyMatch(s -> s == Character.UnicodeScript.HIRAGANA || s == Character.UnicodeScript.KATAKANA);
        String intent = text.contains("取付") || text.contains("取り付") ? "安装适配" : "意图待核";
        String product = text.contains("トレー") ? "桌下理线架" : "商品待核";
        var measurements = latest.values().stream().flatMap(m -> java.util.Arrays.stream(m.excerpt().split("[。！？!?、]")))
                .filter(s -> !s.contains("画像") && !s.contains("上限") && !s.contains("まで"))
                .filter(s -> !OTHER_VALUE.matcher(THICKNESS.matcher(s).replaceAll("")).find())
                .flatMap(s -> THICKNESS.matcher(s).results())
                .map(m -> new BigDecimal(m.group(1)).movePointRight(m.group(2).equalsIgnoreCase("cm") ? 1 : 0))
                .map(n -> n.stripTrailingZeros().toPlainString() + " mm").distinct().toList();
        String value = linked && measurements.size() == 1 ? measurements.getFirst() : null;
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value,
                !linked ? "核对订单行" : !confirmed ? "补实物款式与批次标签" :
                        value == null ? "核对桌板厚度及单位" : "");
    }

    private CaseIntake() {}
}
