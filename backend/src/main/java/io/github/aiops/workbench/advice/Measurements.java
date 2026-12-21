package io.github.aiops.workbench.advice;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import io.github.aiops.workbench.advice.AnswerPreview.Conclusion;
import io.github.aiops.workbench.facts.FactReviews.Part;
import org.springframework.data.domain.Range;
import org.springframework.data.domain.Range.Bound;

/** Only accept a single unambiguous value. Never round at an approved boundary. */
final class Measurements {
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern LENGTH = Pattern.compile(
            "(mm|millimet(?:er|re)s?|毫米|ミリ(?:メートル)?|㎜|cm|centimet(?:er|re)s?|厘米|センチ(?:メートル)?|㎝)"
                    + "(?![a-z0-9²³/])");
    // Whole quantity phrases only. A suffix such as 二盒 inside 十二盒 is not a separate count.
    private static final Pattern BOXES = Pattern.compile(
            "(?:请问)?(?:我(?:想|要)?)?(?:购买|买|订|要|購入|注文|i bought |i ordered |for )?了?\\h*"
            + "([0-9]+|[一两二三四五六七八九]|one|two|three)\\h*(?:盒|箱|boxes|box)\\h*"
            + "(?:(?:一共|总共|合计)?(?:有)?(?:多少|几)枚|(?:で)?(?:合計)?何枚(?:ですか)?|"
            + "[,.]?\\h*how many (?:pieces|items)(?: in total)?)?[?？。.!]*");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "[<>≈≤≥±~〜～−－]|不到|不超过|不是|至少|最多|小于|大于|左右|约|负|以上|以下|未満|約|くらい|ではな|じゃな|マイナス"
                    + "|\\b(?:not|under|over|about|approximately|between|above|below|thinner|thicker|"
                    + "more than|less than|at least|at most|minus|negative)\\b");
    private static final Pattern OTHER_DIMENSION = Pattern.compile(
            "[宽幅深高长長枚盒箱寸吋]|インチ|英尺|[²³″\"]|平方|\\b(?:wide|width|deep|depth|length|long|height|tall|"
                    + "inches|inch|feet|foot|mm2|cm2|diameter|clearance|space)\\b");
    private static final Pattern THICKNESS = Pattern.compile("厚|\\bthick(?:ness)?\\b");
    private static final Pattern RANGE = Pattern.compile("([\\[(])([0-9.]+),([0-9.]+)([\\])])");

    private static final String MEASURE = NUMBER + "\\h*" + LENGTH;
    private static final Pattern ALTERNATIVES = Pattern.compile(
            "(?<first>" + MEASURE + ")\\h*(?:or|或(?:者)?|か)\\h*(?<second>" + MEASURE + ")");

    record Input(BigDecimal value, String missing, String convertedFrom) {
        Input(BigDecimal value, String missing) {
            this(value, missing, "");
        }

        String display() {
            return value.stripTrailingZeros().toPlainString();
        }
    }

    private Measurements() {}

    static List<Input> alternatives(String text) {
        var s = normalize(text);
        if (UNCERTAIN.matcher(s).find() || OTHER_DIMENSION.matcher(s).find()) return List.of();
        var pair = ALTERNATIVES.matcher(s);
        if (!pair.find()) return List.of();
        var prefix = s.substring(0, pair.start()).stripTrailing();
        var rest = prefix + " " + s.substring(pair.end());
        if (NUMBER.matcher(rest).find() || LENGTH.matcher(rest).find() || prefix.matches("(?s).*[+./,\\-]")) {
            return List.of();
        }
        var a = read(pair.group("first"), false);
        var b = read(pair.group("second"), false);
        if (a.value() == null || b.value() == null || a.value().compareTo(b.value()) == 0) return List.of();
        return List.of(a, b);
    }

    private static String normalize(String text) {
        String s = text.toLowerCase(Locale.ROOT).replace('．', '.').replace('ｍ', 'm').replace('ｃ', 'c')
                .replace('，', ',').replace('−', '-');
        for (char c = '０'; c <= '９'; c++) s = s.replace(c, (char) ('0' + c - '０'));
        return s.strip();
    }

    static Input read(String text, boolean boxes) {
        var s = normalize(text);
        if (UNCERTAIN.matcher(s).find()) return new Input(null, boxes ? "boxes" : "exact");
        if (boxes) {
            var count = BOXES.matcher(s);
            if (!count.matches()) return new Input(null, "boxes");
            var value = new BigDecimal(switch (count.group(1)) {
                case "one", "一" -> "1";
                case "two", "二", "两" -> "2";
                case "three", "三" -> "3";
                case "四", "五", "六", "七", "八", "九" -> String.valueOf("零一二三四五六七八九".indexOf(count.group(1)));
                default -> count.group(1);
            });
            return value.signum() > 0 ? new Input(value, "") : new Input(null, "boxes");
        }
        var numbers = NUMBER.matcher(s);
        if (!numbers.find()) return new Input(null, "value");
        int start = numbers.start();
        int end = numbers.end();
        String prefix = s.substring(0, start).stripTrailing();
        if (numbers.find() || prefix.matches("(?s).*[+./,\\-]") || OTHER_DIMENSION.matcher(s).find()) {
            return new Input(null, "exact");
        }
        var value = new BigDecimal(s.substring(start, end));
        if (value.signum() <= 0) return new Input(null, "value");
        var unit = LENGTH.matcher(s);
        if (!unit.find() || unit.start() < end || !s.substring(end, unit.start()).isBlank()) {
            return new Input(null, "unit");
        }
        var name = unit.group();
        boolean simple = prefix.isEmpty() && s.substring(unit.end()).strip().matches("[?？。.!]*");
        if (unit.find() || !simple && !THICKNESS.matcher(s).find()) return new Input(null, "exact");
        boolean cm = name.startsWith("c") || name.equals("厘米") || name.startsWith("センチ") || name.equals("㎝");
        return cm ? new Input(value.movePointRight(1), "", value.toPlainString() + " cm = ") : new Input(value, "");
    }

    static Conclusion compare(BigDecimal mm, Part part, String approved) {
        var range = RANGE.matcher(approved);
        if (part == Part.FULL && range.matches()) {
            var low = new BigDecimal(range.group(2));
            var high = new BigDecimal(range.group(3));
            Range<BigDecimal> interval = Range.of(
                    range.group(1).equals("[") ? Bound.inclusive(low) : Bound.exclusive(low),
                    range.group(4).equals("]") ? Bound.inclusive(high) : Bound.exclusive(high));
            return interval.contains(mm) ? Conclusion.FIT : Conclusion.OUTSIDE;
        }
        // A max-only approval can disprove fit, but grants neither a lower bound nor equality.
        if (part == Part.MAX || approved.startsWith("<") || approved.startsWith("≤")) {
            var limit = new BigDecimal(part == Part.MAX ? approved : approved.substring(1));
            int comparison = mm.compareTo(limit);
            if (comparison > 0 || comparison == 0 && approved.startsWith("<")) return Conclusion.OUTSIDE;
        }
        return Conclusion.ASK;
    }
}
