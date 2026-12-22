package io.github.aiops.workbench.cases;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import io.github.aiops.workbench.cases.CaseFeed.Mail;

/** Deterministic local extraction. Only the latest revision of an excerpt is an input. */
public final class CaseIntake {
    static final String VERSION = "local-intake-ja-v4";
    private static final String BOARD = "(?:(?:うち|自宅|私|机|デスク)の|この)?"
            + "(?:天板(?:の厚(?:み|さ))?|(?:机|デスク)の厚(?:み|さ))(?:は|が|:)?";
    private static final String LENGTH = "([0-9]{1,3}(?:\\.[0-9]+)?)(mm|cm)";
    private static final String ASSERTION = LENGTH + "(?:です|でした|だ|あります)?";
    // Match the entire assertion, including what follows the unit. A numerical prefix alone
    // cannot distinguish an actual measurement from a denial, estimate, alternative or question.
    private static final Pattern STATED = Pattern.compile(BOARD + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final String PREVIOUS = "(?:先ほど|先程|先の|前回|以前)";
    private static final String WRONG = "(?:間違|誤り|誤っ|取り消|撤回|正しく(?:ない|ありません)|違って)";
    private static final Pattern DENIED = Pattern.compile(
            "(?:" + BOARD + "|" + PREVIOUS + "の?)?" + LENGTH
                    + "(?:(?:では|じゃ)(?:ありません|ない(?:です)?|無い)|(?:では|じゃ|で)なく(?:て)?"
                    + "|(?:という数字)?(?:は|を|が)" + WRONG + "(?:い|です|でした|します|しました|た|います)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CORRECTION = Pattern.compile(
            "(?:(?:実測(?:値)?|実際(?:の厚さ)?)(?:は|が|:)?)?" + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern LENGTH_MENTION = Pattern.compile("[0-9](mm|cm)", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLACEMENT = Pattern.compile("^(?:訂正(?:します|です|いたします)?|修正します)[。!:、,]");
    private static final String MEASURE = "(?:厚さ|厚み|寸法|数値|数字|実測|実寸|測定)";
    private static final Pattern WITHDRAWAL = Pattern.compile(
            "訂正|修正|(?:" + MEASURE + "|天板|回答|" + PREVIOUS + ")[^。!]*" + WRONG);
    // Uncertainty about installation alone does not retract the board's measured thickness.
    private static final Pattern UNKNOWN = Pattern.compile(MEASURE
            + "[^。!]*(?:不明|未測定|未確認|(?:分|わ)か(?:らな|りません))"
            + "|(?:" + MEASURE + "|天板)[^。!]*測(?:っ|れ)て(?:いな|いません)");
    private static final Pattern UNITLESS = Pattern.compile(
            "(?:" + BOARD + "|(?:厚さ|厚み|実測値?|寸法)(?:は|が|:)?)"
                    + "(?:約|およそ)?[0-9]+(?:[.][0-9]+)?(?![0-9.]|mm|cm)", Pattern.CASE_INSENSITIVE);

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
        // A retraction only affects earlier reports. Equal source times cannot establish precedence.
        var reports = new TreeMap<Instant, Measurements>();
        for (var message : latest.values()) {
            reports.computeIfAbsent(message.received().toInstant(), ignored -> new Measurements())
                    .add(message.excerpt());
        }
        var active = new HashSet<String>();
        boolean uncertain = false;
        boolean hadWithdrawal = false;
        for (var report : reports.values()) {
            if (report.replaces || report.withdrawn || report.unknown) {
                hadWithdrawal |= report.unknown && !active.isEmpty();
                active.clear();
                uncertain = false;
            }
            active.removeAll(report.denied);
            active.addAll(report.stated);
            hadWithdrawal |= report.withdrawn || !report.denied.isEmpty();
            uncertain |= report.uncertain || !Collections.disjoint(report.stated, report.denied)
                    || (report.withdrawn || report.unknown) && !report.stated.isEmpty();
        }
        boolean review = linked && (uncertain || active.size() > 1 || hadWithdrawal && active.isEmpty());
        String value = linked && !review && active.size() == 1 ? active.iterator().next() : null;
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value,
                !linked ? "核对订单行" : !confirmed ? "补实物款式与批次标签" :
                        review ? "转人工核对桌板厚度及单位" : value == null ? "核对桌板厚度及单位" : "", review);
    }

    private static final class Measurements {
        private final Set<String> stated = new HashSet<>();
        private final Set<String> denied = new HashSet<>();
        private boolean replaces;
        private boolean withdrawn;
        private boolean unknown;
        private boolean uncertain;

        private void add(String source) {
            var excerpt = Normalizer.normalize(source, Normalizer.Form.NFKC).replaceAll("\\h+", "")
                    .replace("ミリメートル", "mm").replace("ミリ", "mm")
                    .replace("センチメートル", "cm").replace("センチ", "cm");
            var assertions = new HashSet<String>();
            boolean withdrawal = false, missing = false;
            boolean afterDenial = false;
            // A soft line wrap or comma can precede a negation. Split only at a sentence
            // boundary or an explicit negative/contrast followed by a comma.
            for (String part : excerpt.split("[。!]+|(?<=なく)[、,]|(?<=なくて)[、,]|(?<=ですが)[、,]")) {
                String clause = part.strip();
                var negative = DENIED.matcher(clause);
                if (negative.matches()) {
                    // Retract only this number, never unrelated measurements on the same line.
                    var value = millimeters(negative);
                    denied.add(value);
                    assertions.remove(value);
                    afterDenial = true;
                    continue;
                }
                // A postscript can retract an assertion earlier in this very message.
                if (WITHDRAWAL.matcher(clause).find()) {
                    assertions.clear();
                    withdrawal = true;
                }
                if (UNKNOWN.matcher(clause).find() || UNITLESS.matcher(clause).find()) {
                    assertions.clear();
                    missing = true;
                }
                var match = STATED.matcher(clause);
                var correction = CORRECTION.matcher(clause);
                if (match.matches()) {
                    assertions.add(millimeters(match));
                } else if (afterDenial && correction.matches()) {
                    assertions.add(millimeters(correction));
                } else if (LENGTH_MENTION.matcher(clause).find() && !referenceOnly(clause)) {
                    // Includes corrections in a follow-up which omits the word "board".
                    uncertain = true;
                }
                afterDenial = false;
            }
            stated.addAll(assertions);
            replaces |= REPLACEMENT.matcher(excerpt).find() && !assertions.isEmpty();
            withdrawn |= withdrawal && assertions.isEmpty();
            unknown |= missing && assertions.isEmpty();
        }
    }

    private static boolean referenceOnly(String clause) {
        return !clause.contains("天板") && !clause.contains("実測") && !clause.contains("厚")
                && (clause.contains("画像") || clause.contains("上限") || clause.contains("まで"));
    }

    private CaseIntake() {}
}
