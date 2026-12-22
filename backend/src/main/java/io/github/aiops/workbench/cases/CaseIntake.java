package io.github.aiops.workbench.cases;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import io.github.aiops.workbench.cases.CaseFeed.Mail;

/** Deterministic local extraction. Only the latest revision of an excerpt is an input. */
public final class CaseIntake {
    static final String VERSION = "local-intake-ja-v2";
    private static final String LENGTH = "([0-9]{1,3}(?:\\.[0-9]+)?)(mm|cm)";
    // Match the entire assertion, including what follows the unit. A numerical prefix alone
    // cannot distinguish an actual measurement from a denial, estimate, alternative or question.
    private static final Pattern STATED = Pattern.compile(
            "(?:天板(?:の厚(?:み|さ))?|実測(?:値)?|実際(?:の厚さ)?)(?:は|が|:)?" + LENGTH + "(?:です|でした|だ|あります)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DENIED = Pattern.compile(
            LENGTH + "[、,]?(?:ではな|では無|ではありません|じゃな|じゃありません|でなく|は誤|は間違)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LENGTH_MENTION = Pattern.compile("[0-9](mm|cm)", Pattern.CASE_INSENSITIVE);

    public record Result(String model, String language, String intent, String product, String measurement,
                         String missing, boolean needsReview) {}

    private static String millimeters(MatchResult match) {
        var n = new BigDecimal(match.group(1)).movePointRight(match.group(2).equalsIgnoreCase("cm") ? 1 : 0);
        return n.stripTrailingZeros().toPlainString() + " mm";
    }

    static Result extract(List<Mail> mail, boolean linked, boolean confirmed) {
        var latest = new LinkedHashMap<String, Mail>();
        mail.forEach(m -> latest.merge(m.message(), m, (a, b) -> a.revision() > b.revision() ? a : b));
        var text = String.join(" ", latest.values().stream().map(Mail::excerpt).toList());
        var ja = text.codePoints().mapToObj(Character.UnicodeScript::of)
                .anyMatch(s -> s == Character.UnicodeScript.HIRAGANA || s == Character.UnicodeScript.KATAKANA);
        String intent = text.contains("取付") || text.contains("取り付") ? "安装适配" : "意图待核";
        String product = text.contains("トレー") ? "桌下理线架" : "商品待核";
        var stated = new HashSet<String>();
        var denied = new HashSet<String>();
        boolean mentioned = false;
        for (var message : latest.values()) {
            var excerpt = Normalizer.normalize(message.excerpt(), Normalizer.Form.NFKC).replaceAll("\\h+", "");
            DENIED.matcher(excerpt).results().map(CaseIntake::millimeters).forEach(denied::add);
            if (!excerpt.contains("天板")) continue;
            for (String clause : excerpt.split("[。!、,;\\r\\n]")) {
                if (clause.contains("画像") || clause.contains("上限") || clause.contains("まで")) continue;
                mentioned |= LENGTH_MENTION.matcher(clause).find();
                var match = STATED.matcher(clause);
                if (match.matches()) stated.add(millimeters(match));
            }
        }
        String value = linked && stated.size() == 1 && denied.stream().noneMatch(stated::contains)
                ? stated.iterator().next() : null;
        boolean review = linked && value == null && (mentioned || !denied.isEmpty());
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value,
                !linked ? "核对订单行" : !confirmed ? "补实物款式与批次标签" :
                        review ? "转人工核对桌板厚度及单位" : value == null ? "核对桌板厚度及单位" : "", review);
    }

    private CaseIntake() {}
}
