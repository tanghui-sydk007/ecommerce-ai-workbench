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
    private static final String BOARD = "(?:(?:うち|自宅|私|机|デスク)の|この)?天板(?:の厚(?:み|さ))?(?:は|が|:)?";
    private static final String LENGTH = "([0-9]{1,3}(?:\\.[0-9]+)?)(mm|cm)";
    private static final String ASSERTION = LENGTH + "(?:です|でした|だ|あります)?";
    // Match the entire assertion, including what follows the unit. A numerical prefix alone
    // cannot distinguish an actual measurement from a denial, estimate, alternative or question.
    private static final Pattern STATED = Pattern.compile(BOARD + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern DENIED = Pattern.compile(
            BOARD + LENGTH + "(?:(?:では|じゃ)(?:ありません|ない(?:です)?|無い)|(?:では|じゃ|で)なく(?:て)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CORRECTION = Pattern.compile(
            "(?:(?:実測(?:値)?|実際(?:の厚さ)?)(?:は|が|:)?)?" + ASSERTION, Pattern.CASE_INSENSITIVE);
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
        boolean uncertain = false;
        for (var message : latest.values()) {
            var excerpt = Normalizer.normalize(message.excerpt(), Normalizer.Form.NFKC).replaceAll("\\h+", "");
            // A comma may precede the negation. Only split there after an explicit negative.
            // A bare "actual measurement" can refer to another part or a different message.
            boolean afterDenial = false;
            for (String clause : excerpt.split("[。!\\r\\n]+|(?<=なく)[、,]|(?<=なくて)[、,]")) {
                var negative = DENIED.matcher(clause);
                if (negative.matches()) {
                    denied.add(millimeters(negative));
                    afterDenial = true;
                    continue;
                }
                var match = STATED.matcher(clause);
                var correction = CORRECTION.matcher(clause);
                if (match.matches()) {
                    stated.add(millimeters(match));
                } else if (afterDenial && correction.matches()) {
                    stated.add(millimeters(correction));
                } else if (LENGTH_MENTION.matcher(clause).find() && !referenceOnly(clause)) {
                    // Includes corrections in a follow-up which omits the word "board".
                    uncertain = true;
                }
                afterDenial = false;
            }
        }
        // A follow-up can explicitly retract the value in a different, still-current message.
        stated.removeAll(denied);
        String value = linked && !uncertain && stated.size() == 1 ? stated.iterator().next() : null;
        boolean review = linked && value == null && (uncertain || !stated.isEmpty() || !denied.isEmpty());
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value,
                !linked ? "核对订单行" : !confirmed ? "补实物款式与批次标签" :
                        review ? "转人工核对桌板厚度及单位" : value == null ? "核对桌板厚度及单位" : "", review);
    }

    private static boolean referenceOnly(String clause) {
        return !clause.contains("天板") && !clause.contains("実測")
                && (clause.contains("画像") || clause.contains("上限") || clause.contains("まで"));
    }

    private CaseIntake() {}
}
