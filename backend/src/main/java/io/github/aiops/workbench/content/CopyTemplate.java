package io.github.aiops.workbench.content;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.aiops.workbench.content.CopyRules.Draft;
import io.github.aiops.workbench.content.CopyRules.Line;
import io.github.aiops.workbench.content.CopyRules.Reference;
import io.github.aiops.workbench.facts.Catalog;
import org.springframework.security.access.AccessDeniedException;

/** A position is one complete phrase. Matching a number inside arbitrary prose never approves the prose. */
enum CopyTemplate {
    EN("Desk cable organizer · Model B", "Model B cable organizer", "Model B cable tidy",
            "Check the desk edge, underside and installation clearance.",
            "Check the edge profile, underside and clearance.",
            "Check the edge profile, underside, and clearance."),
    JA("ケーブルホルダー B型", "デスク用ケーブルホルダー B型", "コードホルダー B型",
            "天板の縁と裏面の構造、取り付けスペースをご確認ください。",
            "天板の縁、裏面の構造、取り付けスペースもご確認ください。",
            "天板の縁、裏面の構造、取り付けスペースをご確認ください。");

    private final String title;
    private final Set<String> titles;
    private final String localTerm;
    private final List<String> conditions;

    CopyTemplate(String title, String alternate, String localTerm, String... conditions) {
        this.title = title;
        this.titles = Set.of(normalize(title), normalize(alternate));
        this.localTerm = normalize(localTerm);
        this.conditions = List.of(conditions);
    }

    static CopyTemplate forListing(Catalog.Listing listing) {
        if (listing.sku().equals("CABLE-01") && listing.variant().equals("B")) {
            if (listing.mapping().equals("L-US") && listing.market().equals("US")) return EN;
            if (listing.mapping().equals("L-JP") && listing.market().equals("JP")) return JA;
        }
        throw new AccessDeniedException("Copy target unavailable");
    }

    Draft draft(Range range, Color color) {
        String feature = "";
        if (color != null) feature = this == EN ? color.english + " finish." : "本体色は" + color.japanese + "です。";
        var low = range.min().toPlainString();
        var high = range.max().toPlainString();
        var spec = this == EN ? "For desks " + low + "–" + high + " mm thick."
                : "対応する天板の厚さは" + low + "〜" + high + " mmです。";
        return new Draft(title, feature, spec, conditions.getFirst());
    }

    Line title(String text) {
        var phrase = normalize(text);
        if (titles.contains(phrase)) return new Line("title", "PASS", "标题对应当前站点的 B 款。", List.of());
        if (localTerm.equals(phrase)) {
            return new Line("title", "REVIEW", "请确认本站点是否采用此品名。", List.of());
        }
        return new Line("title", "BLOCK", "请使用本站点的 B 款品名，不附加未核实的承诺。", List.of());
    }

    Line condition(Draft draft) {
        if (draft.condition().isEmpty() && draft.spec().isEmpty()) {
            return new Line("condition", "PASS", "没有安装或厚度声明。", List.of());
        }
        var phrase = normalize(draft.condition());
        if (phrase.contains("必ず") || phrase.contains("絶対") || phrase.contains("guarantee")) {
            return new Line("condition", "BLOCK", "没有依据保证一定能够安装，请删除绝对承诺并保留三项核对提醒。", List.of());
        }
        if (conditions.stream().map(CopyTemplate::normalize).anyMatch(phrase::equals)) {
            return new Line("condition", "PASS", "已提醒核对桌沿、底部结构和安装空间。", List.of());
        }
        return new Line("condition", "BLOCK", "请完整提醒核对桌沿、底部结构和安装空间，不可保证安装。", List.of());
    }

    enum Color {
        BLACK("黑色", "Black", "ブラック", "黒"), WHITE("白色", "White", "ホワイト", "白"),
        RED("红色", "Red", "レッド", "赤"), BLUE("蓝色", "Blue", "ブルー", "青"),
        GRAY("灰色", "Gray", "グレー", "灰色"), GREEN("绿色", "Green", "グリーン", "緑"),
        YELLOW("黄色", "Yellow", "イエロー", "黄色"), SILVER("银色", "Silver", "シルバー", "銀色");

        private final String chinese;
        private final String english;
        private final String japanese;
        private final String kanji;

        Color(String chinese, String english, String japanese, String kanji) {
            this.chinese = chinese;
            this.english = english;
            this.japanese = japanese;
            this.kanji = kanji;
        }

        static Color common(List<Reference> refs) {
            if (refs.isEmpty()) return null;
            for (var color : values()) {
                if (refs.stream().allMatch(ref -> ref.unit().isEmpty() && (color.chinese.equals(ref.value())
                        || color.english.equalsIgnoreCase(ref.value())
                        || color == GRAY && ref.value().equals("grey")))) return color;
            }
            return null;
        }
    }

    boolean matchesColor(String text, Color color) {
        var phrase = normalize(text);
        if (this == EN) {
            String name = color.english.toLowerCase(Locale.ROOT);
            return phrase.equals(name + " finish") || phrase.equals("available in " + name)
                    || phrase.equals("color: " + name) || phrase.equals(name);
        }
        return phrase.equals("本体色は" + color.japanese + "です") || phrase.equals("カラーは" + color.japanese + "です")
                || phrase.equals("カラー:" + color.japanese) || phrase.equals("色は" + color.kanji + "です")
                || phrase.equals("色:" + color.kanji);
    }

    private static final String NUMBER = "([0-9]++(?:\\.[0-9]++)?)";
    private static final Pattern APPROVED = Pattern.compile("\\[" + NUMBER + "," + NUMBER + "\\]");
    private static final Pattern MEASUREMENT = Pattern.compile(NUMBER + " *(mm|cm)? *(?:–|—|-|〜|~|to) *"
            + NUMBER + " *(mm|cm)");

    record Range(BigDecimal min, BigDecimal max) {
        static Range common(List<Reference> refs) {
            Range result = null;
            for (var ref : refs) {
                var match = APPROVED.matcher(ref.value());
                if (!ref.unit().equals("mm") || !match.matches()) return null;
                var next = new Range(mm(match.group(1), "mm"), mm(match.group(2), "mm"));
                if (next.min.signum() <= 0 || next.min.compareTo(next.max) >= 0
                        || result != null && !result.equals(next)) return null;
                result = next;
            }
            return result;
        }

        private static BigDecimal mm(String value, String unit) {
            return new BigDecimal(value).movePointRight("cm".equals(unit) ? 1 : 0).stripTrailingZeros();
        }
    }

    Line spec(String text, Range expected, List<Reference> refs) {
        var match = MEASUREMENT.matcher(normalize(text));
        if (!match.find()) return new Line("spec", "BLOCK", "请核对厚度范围和单位。", refs);
        var firstUnit = match.group(2) == null ? match.group(4) : match.group(2);
        var stated = new Range(Range.mm(match.group(1), firstUnit), Range.mm(match.group(3), match.group(4)));
        if (!expected.equals(stated)) {
            String difference = mismatch("下限", stated.min(), expected.min()) + mismatch("上限", stated.max(), expected.max());
            return new Line("spec", "BLOCK", difference, refs);
        }
        // Check the entire sentence after substituting exactly one checked measurement.
        var frame = match.replaceFirst("#");
        boolean accepted = this == EN
                ? Set.of("for desks # thick", "fits desk thicknesses of #", "compatible desk thickness: #",
                        "suitable for desks # thick", "desk thickness: #").contains(frame)
                : Set.of("対応する天板の厚さは#です", "天板厚#に対応", "天板厚#対応", "天板の厚さ#に対応",
                        "対応天板厚:#", "対応天板厚: #").contains(frame);
        return accepted ? new Line("spec", "PASS", "厚度范围和单位与现售批次一致。", refs)
                : new Line("spec", "BLOCK", "请核对上下限、单位和写法，不可保证安装效果。", refs);
    }

    private static String mismatch(String label, BigDecimal actual, BigDecimal approved) {
        return actual.equals(approved) ? "" : label + "换算为 " + actual.toPlainString()
                + " mm，批准值为 " + approved.toPlainString() + " mm。";
    }

    private static String normalize(String text) {
        // Accept full-width typography without interpreting a superscript as a decimal digit.
        var normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        if (text.codePoints().filter(Character::isDigit).count()
                != normalized.codePoints().filter(Character::isDigit).count()) return "";
        return normalized.toLowerCase(Locale.ROOT).replaceAll(" +", " ").replaceFirst("[.。]$", "");
    }
}
