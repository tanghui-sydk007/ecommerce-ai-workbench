package io.github.aiops.workbench.cases;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import io.github.aiops.workbench.cases.CaseFeed.Mail;

/** Deterministic local extraction. Only the latest revision of an excerpt is an input. */
public final class CaseIntake {
    static final String VERSION = "local-intake-ja-v1";
    private static final Pattern THICKNESS = Pattern.compile("(?<![\\d.])([0-9]{1,3}(?:\\.[0-9]+)?)\\s*mm(?![a-z])",
            Pattern.CASE_INSENSITIVE);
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
        var matcher = THICKNESS.matcher(text);
        var measurements = matcher.results().map(m -> m.group(1) + " mm").distinct().toList();
        String value = measurements.size() == 1 ? measurements.getFirst() : null;
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value,
                !linked ? "核对订单行" : !confirmed ? "补实物款式与批次标签" :
                        value == null ? "核对桌板厚度及单位" : "");
    }

    private CaseIntake() {}
}
