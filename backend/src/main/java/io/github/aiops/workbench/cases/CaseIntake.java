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
    static final String VERSION = "local-intake-ja-v11";
    static final String MANUAL = "未识别语言或意图，转人工核对";
    static final String MULTIPLE_LINES = "逐行核对实物标签、厚度及单位，暂停整单安装答复";
    private static final String BOARD = "(?:(?:うち|自宅|私|机|デスク)の|この)?"
            + "(?:天板(?:の厚(?:み|さ))?|(?:机|デスク)の厚(?:み|さ))(?:は|が|:)?";
    private static final String LENGTH = "([0-9]{1,3}(?:\\.[0-9]+)?)(mm|cm)";
    private static final String ASSERTION = LENGTH + "(?:です|でした|だ|あります)?";
    // Match the entire assertion, including what follows the unit. A numerical prefix alone
    // cannot distinguish an actual measurement from a denial, estimate, alternative or question.
    private static final Pattern STATED = Pattern.compile(BOARD + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final String PREVIOUS = "(?:先ほど|先程|先の|前回|以前)";
    private static final String WRONG = "(?:間違|誤り|誤っ|誤記|記載ミス|書き間違|取り消|撤回|正しく(?:ない|ありません)|違って)";
    private static final Pattern DENIED = Pattern.compile(
            "(?:" + BOARD + "|" + PREVIOUS + "の?)?" + LENGTH
                    + "(?:(?:では|じゃ)(?:ありません|ない(?:です)?|無い)|(?:では|じゃ|で)なく(?:て)?"
                    + "|(?:という数字)?(?:は|を|が)" + WRONG + "(?:い|です|でした|します|しました|た|います)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CORRECTION = Pattern.compile(
            "(?:(?:実測(?:値)?|実際(?:の厚さ)?)(?:は|が|:)?)?" + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern CORRECTED_BOARD = Pattern.compile(
            "(?:天板|机|デスク)の正しい厚(?:み|さ)(?:は|が|:)?" + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern LENGTH_MENTION = Pattern.compile("[0-9](mm|cm)", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLACEMENT = Pattern.compile("正しくは" + ASSERTION, Pattern.CASE_INSENSITIVE);
    private static final Pattern CORRECTION_NOTICE = Pattern.compile("(?:訂正|修正)(?:です|します|いたします)?");
    private static final String MEASURE = "(?:厚さ|厚み|寸法|数値|数字|実測|実寸|測定|計測)";
    private static final String DESK = "(?:机|デスク|天板|実物(?=[はをがも、,])|(?:手元|自分|自宅|対象|手持ち)の板|この板)";
    // A quoted reading and the state of the actual board can be separate assertions
    // in one sentence. Keep soft wraps and commas before a negation with their subject.
    private static final Pattern CLAUSE = Pattern.compile("[。!]+|(?<=なく)[、,]|(?<=なくて)[、,]|(?<=ですが)[、,]?"
            + "|(?<=でしたが)[、,]?|(?<=ませんが)[、,]?|(?<=ますが)[、,]?|(?<=ましたが)[、,]?"
            + "|(?<=けど)[、,]?|(?<=けれど)[、,]?|(?<=けれども)[、,]?|(?<=であり)[、,]?"
            + "|(?<=で)[、,]|(?<=で)(?=" + DESK + "|" + BOARD + "|" + MEASURE + "|実際|訂正|修正|別|他|先ほど|先程)");
    private static final String REFERENCE = "(?:(?:商品|説明|掲載)?(?:画像|写真|図面|図)"
            + "|カタログ|仕様書|説明書|商品ページ|商品説明|マニュアル)";
    private static final Pattern REFERENCE_MENTION = Pattern.compile(REFERENCE);
    // Attribute the reported reading itself. A separate comparison with a catalog does not retract it.
    private static final String REPORTED = "(?:お?伝えした|書いた|記載した|回答した|お?知らせした)の";
    private static final String REPORT = "(?:その|この|" + PREVIOUS + "の?)?" + MEASURE
            + "|" + PREVIOUS + REPORTED;
    // The predicate refers to the prior number. A new remark about width alone says nothing about thickness.
    private static final String NON_THICKNESS = "(?:横幅|横の長さ|幅|奥行き?|高さ|長さ|縦幅|横寸法)";
    private static final String ESTIMATE = "(?:推測|推定|目測|概算|見込み|予想|目安|想像|憶測)";
    private static final String NON_MEASUREMENT = "(?:(?:天板の|机の)?" + NON_THICKNESS + "|" + ESTIMATE + ")"
            + "(?:の(?:こと|事|値|数値|寸法|長さ))?"
            + "(?:です|でした|だ|した|しました|を(?:指して|意味して)(?:います|いました|いる)"
            + "|にすぎません|に過ぎません|になります|で?(?=[、,]|$))";
    private static final String NOT_MEASURED = "実測(?:値|したもの)?(?:では|じゃ)(?:ありません|ない|なく)";
    private static final String NOT_THICKNESS = "(?:天板の)?厚(?:さ|み)(?:では|じゃ)(?:ありません|ない|なく)";
    private static final Pattern NO_ACTUAL_VALUE = Pattern.compile("(?:^|[、,])" + NOT_MEASURED);
    private static final Pattern INDIRECT_READING = Pattern.compile(
            "(?:(?<![0-9.])" + LENGTH + "(?:と" + REPORTED + ")?|" + REPORT + ")"
            + "(?:というの)?(?:は|が|って)[、,]?(?:実は|あくまで|単なる)?"
            + "(?:" + REFERENCE + "(?:の|に|から|より|で(?!は)|を|値)|" + NON_MEASUREMENT
            + "|" + NOT_THICKNESS + "|" + NOT_MEASURED + ")", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_YET_MEASURED = Pattern.compile(
            "(?:^|(?:" + DESK + "|" + MEASURE + ")[^。!?]*)(?:これから|今から|後で|あとで|後ほど|後日|明日)"
            + "(?:改めて)?(?:測り|測る|測定|実測|計測)"
            + "|(?:" + DESK + "|" + MEASURE + ")[^。!?]*(?:測る|(?:測定|計測|実測)する)(?:予定|つもり)");
    private static final Pattern OTHER_DESK = Pattern.compile(
            "(?:" + MEASURE + "|" + PREVIOUS + ")[^。!]*(?:別|隣|他|違う|別な)の?" + DESK + "(?:の|です|でした)");
    // A request about another surface cannot inherit the first surface's measurement.
    private static final Pattern NEW_TARGET = Pattern.compile(
            "(?:(?:別|他|ほか|隣|もう(?:一|1)(?:台|つ))の|別な|違う|異なる|新しい)(?:机|デスク|テーブル|天板)"
            + "(?!(?:では|じゃ)(?:なく|ない|ありません))(?:に|で|へ|も|は|の厚|の場合|について)");
    private static final Pattern WITHDRAWAL = Pattern.compile(
            "訂正|修正|(?:" + MEASURE + "|天板|回答|" + PREVIOUS + ")[^。!]*" + WRONG);
    // Uncertainty about installation alone does not retract the board's measured thickness.
    private static final Pattern UNKNOWN = Pattern.compile(MEASURE
            + "[^。!]*(?:不明|未確認|(?:分|わ)か(?:らな|りません))"
            + "|(?:" + MEASURE + "|" + DESK + ")[^。!]*(?:未(?:計測|測定|実測)"
            + "|(?:測った|(?:測定|計測|実測)した)こと(?:が|は|も)?(?:ありません|ない|無い|なく)"
            + "|(?:測[っれ]|(?:測定|計測|実測)し)て(?:は)?(?:いな|いません|ません|おりません|おらず|ない))"
            + "|^(?:(?:すみません|すいません|申し訳(?:あり|ござい)ません|実は)[、,]?)*まだ"
            + "(?:測[っれ]|(?:測定|計測|実測)し)て(?:は)?(?:いな|いません|ません|おりません|おらず|ない)");
    private static final Pattern UNITLESS = Pattern.compile(
            "(?:" + BOARD + "|(?:厚さ|厚み|実測値?|寸法)(?:は|が|:)?)"
                    + "(?:約|およそ)?[0-9]+(?:[.][0-9]+)?(?![0-9.]|mm|cm)", Pattern.CASE_INSENSITIVE);

    public record Result(String model, String language, String intent, String product, String measurement,
                         String missing, boolean needsReview) {}

    static final Result PER_LINE_REVIEW = new Result(VERSION, "待核", "多行待核", "商品待核", null, MULTIPLE_LINES, true);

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
        boolean install = false, changedTopic = false;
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
            // A resolved or superseded request stops carrying the old question and its evidence forward.
            if (report.changedTopic) {
                install = false;
                changedTopic = true;
                active.clear();
                uncertain = false;
                hadWithdrawal = false;
                continue;
            }
            // Measurements sent as background to a different request cannot seed a later installation answer.
            if (changedTopic && !report.installQuestion) continue;
            if (report.install) {
                install = true;
                changedTopic = false;
            }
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
        if (changedTopic) return new Result(VERSION, ja ? "ja-JP" : "待核", "意图待核", product, null,
                "转人工核对当前诉求，暂停原安装答复", true);
        String intent = install ? "安装适配" : "意图待核";
        boolean review = linked && (uncertain || active.size() > 1 || hadWithdrawal && active.isEmpty());
        String value = linked && !review && active.size() == 1 ? active.iterator().next() : null;
        String missing;
        if (!linked) missing = "核对订单行";
        else if (!ja || !install) missing = MANUAL;
        else if (!confirmed) missing = "补实物款式与批次标签";
        else if (review) missing = "转人工核对桌板厚度及单位";
        else missing = value == null ? "核对桌板厚度及单位" : "";
        return new Result(VERSION, ja ? "ja-JP" : "待核", intent, product, value, missing, review);
    }

    private static final class Measurements {
        private final Set<String> stated = new HashSet<>();
        private final Set<String> denied = new HashSet<>();
        private boolean install;
        private boolean installQuestion;
        private boolean changedTopic;
        private boolean replaces;
        private boolean withdrawn;
        private boolean unknown;
        private boolean uncertain;

        private void add(String source) {
            var excerpt = Normalizer.normalize(source, Normalizer.Form.NFKC).replaceAll("[\\h\\v]+", "")
                    .replace("ミリメートル", "mm").replace("ミリ", "mm")
                    .replace("センチメートル", "cm").replace("センチ", "cm");
            var topic = CaseTopic.of(excerpt);
            install |= topic == CaseTopic.MENTION || topic == CaseTopic.INSTALLATION;
            installQuestion |= topic == CaseTopic.INSTALLATION;
            changedTopic |= topic == CaseTopic.REVIEW;
            var assertions = new HashSet<String>();
            boolean withdrawal = false, correctionNotice = false, missing = false;
            boolean afterDenial = false, afterAttribution = false;
            for (String part : CLAUSE.split(excerpt)) {
                String clause = part.strip();
                var negative = DENIED.matcher(clause);
                var indirect = INDIRECT_READING.matcher(clause);
                var retracted = negative.matches() ? negative : indirect.find() ? indirect : null;
                // Attributing a particular number to an image does not settle whether
                // the buyer measured the board. Check both surrounding fragments independently.
                var fragments = retracted == indirect
                        ? List.of(clause.substring(0, indirect.start()).strip(), clause.substring(indirect.end()).strip())
                        : List.of(clause);
                boolean unmeasured = fragments.stream().anyMatch(
                        s -> !s.isEmpty() && (UNKNOWN.matcher(s).find() || NOT_YET_MEASURED.matcher(s).find()));
                if (unmeasured || fragments.stream().anyMatch(s -> !s.isEmpty() && UNITLESS.matcher(s).find())) {
                    assertions.clear();
                    missing = true;
                }
                if (retracted != null) {
                    // Withdraw a specific reading when given. Only a general retraction clears all reports.
                    correctionNotice = false;
                    if (retracted.group(1) == null) {
                        assertions.clear();
                        withdrawal = true;
                    } else {
                        var value = millimeters(retracted);
                        denied.add(value);
                        assertions.remove(value);
                    }
                    if (retracted == indirect) {
                        for (String fragment : fragments) {
                            if (fragment.isEmpty()) continue;
                            if (WITHDRAWAL.matcher(fragment).find() || OTHER_DESK.matcher(fragment).find()
                                    || NEW_TARGET.matcher(fragment).find() || NO_ACTUAL_VALUE.matcher(fragment).find()) {
                                assertions.clear();
                                withdrawal = true;
                            } else if (LENGTH_MENTION.matcher(fragment).find() && !referenceOnly(fragment)) {
                                uncertain = true;
                            }
                        }
                    }
                    // A bare number can complete "not X, but Y". A quotation needs an actual measurement.
                    afterDenial = retracted == negative;
                    afterAttribution = retracted == indirect;
                    continue;
                }
                // A postscript can retract an assertion earlier in this very message.
                if (CORRECTION_NOTICE.matcher(clause).matches()) {
                    correctionNotice = true;
                } else if (WITHDRAWAL.matcher(clause).find() || OTHER_DESK.matcher(clause).find()
                        || NEW_TARGET.matcher(clause).find()
                        || NO_ACTUAL_VALUE.matcher(clause).find()) {
                    assertions.clear();
                    withdrawal = true;
                }
                var match = STATED.matcher(clause);
                var correction = CORRECTION.matcher(clause);
                var correctedBoard = CORRECTED_BOARD.matcher(clause);
                var replacement = REPLACEMENT.matcher(clause);
                if (correctedBoard.matches()) {
                    assertions.clear();
                    withdrawal = true;
                    assertions.add(millimeters(correctedBoard));
                } else if (match.matches()) {
                    assertions.add(millimeters(match));
                } else if ((withdrawal || correctionNotice) && replacement.matches()) {
                    assertions.add(millimeters(replacement));
                } else if (correction.matches() && (afterDenial || (afterAttribution || correctionNotice)
                        && (clause.startsWith("実測") || clause.startsWith("実際")))) {
                    assertions.add(millimeters(correction));
                } else if (LENGTH_MENTION.matcher(clause).find() && !referenceOnly(clause)) {
                    // Includes corrections in a follow-up which omits the word "board".
                    uncertain = true;
                }
                afterDenial = false;
                // A bare actual measurement needs an adjacent referent. A later sentence
                // about a different component must not supply the board's thickness.
                afterAttribution = unmeasured || NO_ACTUAL_VALUE.matcher(clause).find();
            }
            stated.addAll(assertions);
            replaces |= (withdrawal || correctionNotice || missing) && !assertions.isEmpty();
            withdrawn |= (withdrawal || correctionNotice) && assertions.isEmpty();
            unknown |= missing && assertions.isEmpty();
        }
    }

    private static boolean referenceOnly(String clause) {
        return !clause.contains("天板") && !clause.contains("実測") && !clause.contains("厚")
                && !clause.contains("机") && !clause.contains("デスク")
                && (REFERENCE_MENTION.matcher(clause).find() || clause.contains("上限") || clause.contains("まで"));
    }

    private CaseIntake() {}
}
