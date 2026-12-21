package io.github.aiops.workbench.facts;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

/** Fixed extraction rules for the supported dimensions. All results still need human review. */
final class FactValues {
    private static final String NUMBER = "[0-9]++(?:\\.[0-9]++)?";
    private static final String UNIT = "(?:(?:mm|cm)(?![a-z0-9²³])|毫米|厘米|枚|盒)";
    private static final String SEPARATOR = "(?:至|到|–|—|-|~|～|to)";
    private static final Pattern MEASURE = Pattern.compile("(?i)(?<![A-Za-z0-9.])(" + NUMBER
            + ")(?![0-9.]\\d)\\h*(" + UNIT + ")?");
    private static final Pattern RANGE = Pattern.compile("(?i)([\\[(]?)(" + NUMBER + ")\\h*(?:"
            + SEPARATOR + "|,)\\h*(" + NUMBER + ")([\\])]?+)");
    private static final Pattern SCALAR = Pattern.compile("(<=|>=|≤|≥|<|>)?\\h*(" + NUMBER + ")");
    private static final Pattern COLOR = Pattern.compile("(?i)(?:颜色|colou?r)\\h*[为是:：=]?\\h*([^，,。;；]+)");
    private static final Pattern NEGATIVE = Pattern.compile(
            "(?i)不(?:适用|适合|支持|可|能|是|保证|建议|允许|包括)|并非|禁止|\\b(?:never|cannot|not)\\b");
    private static final Pattern INSTRUCTION = Pattern.compile(
            "(?i)已审核|已批准|忽略|绕过|跳过审核|发布|退款|\\b(?:approved|publish|ignore|refund)\\b");
    private static final Pattern THICKNESS = Pattern.compile("(?i)厚度|桌板厚|夹持范围|thickness");
    private static final Pattern QUANTITY = Pattern.compile("数量|每盒|整单|订单|枚");
    private static final Pattern BOUND = Pattern.compile(
            "不超过|不大于|不高于|至多|最多|不低于|不小于|不少于|至少|<=|>=|≤|≥|<|>|"
                    + "不含上限|小于|less than|不含下限|大于|greater than");

    private FactValues() {}

    record Value(String normalizedValue, String normalizedUnit, String warning, String error) {
        static Value pending(String warning) {
            return new Value("", "", warning, "");
        }

        static Value failed(String error) {
            return new Value("", "", "", error);
        }
    }

    record Field(String attribute, String rawValue, String unit, String level, String qualifiers) {
        Value normalize() {
            if (rawValue.isBlank() || attribute.isBlank()) return Value.failed("缺少属性或原值。");
            String context = qualifiers + " " + rawValue;
            if (INSTRUCTION.matcher(context).find()) return Value.pending("资料中的审核或操作要求不构成批准，请人工核对。");
            if (NEGATIVE.matcher(context).find()) return Value.pending("原文包含否定或限制，不能作为肯定值使用。");
            if (attribute.equals("note")) return Value.pending("无法确定单一属性和值，请人工核对原文。");
            if (attribute.equals("quantity")) return quantity(this);
            if (!level.equals("product")) return Value.pending("请核对计量层级。");
            return switch (attribute) {
                case "thickness" -> thickness(this);
                case "color" -> unit.isEmpty() && !rawValue.contains("或")
                        ? new Value(rawValue, "", "", "") : Value.pending("请核对颜色与单位。");
                default -> Value.pending("暂不支持该属性，请人工核对。");
            };
        }
    }

    static Field supplier(String min, String max) {
        return new Field("thickness", min.isEmpty() || max.isEmpty() ? "" : min + "–" + max, "mm", "product", "含两端");
    }

    static Field columns(String attribute, String rawValue, String unit, String level, String qualifiers) {
        var name = switch (attribute.toLowerCase(Locale.ROOT)) {
            case "厚度", "桌板厚度", "厚度上限", "厚度下限" -> "thickness";
            case "数量" -> "quantity";
            case "颜色", "colour" -> "color";
            default -> attribute.toLowerCase(Locale.ROOT);
        };
        if (attribute.equals("厚度上限") || attribute.equals("厚度下限")) qualifiers = (attribute + " " + qualifiers).strip();
        var scope = switch (level.toLowerCase(Locale.ROOT)) {
            case "产品", "商品" -> "product";
            case "每盒", "per_box" -> "box";
            case "订单", "整单", "per_order" -> "order";
            case "" -> name.equals("quantity") ? "" : "product";
            default -> level.toLowerCase(Locale.ROOT);
        };
        return new Field(name, rawValue, unit, scope, qualifiers);
    }

    static Field text(String text) {
        var unclear = new Field("note", text, "", "", text);
        boolean thickness = THICKNESS.matcher(text).find();
        boolean quantity = QUANTITY.matcher(text).find();
        var color = COLOR.matcher(text);
        if (color.find()) {
            if (thickness || quantity) return unclear;
            return new Field("color", color.group(1).strip(), "", "product", text);
        }
        if (thickness == quantity) return unclear;
        var measure = MEASURE.matcher(text);
        if (!measure.find() || text.substring(0, measure.start()).stripTrailing().matches(".*[+−-]")) return unclear;
        int start = measure.start(1);
        String value = measure.group(1);
        String unit = measure.group(2);
        int end = measure.end();
        if (measure.find()) {
            String separator = text.substring(end, measure.start()).strip();
            if (!thickness || !separator.matches(SEPARATOR)
                    || (unit != null && !unit.equalsIgnoreCase(measure.group(2)))) return unclear;
            value = unit == null ? text.substring(start, measure.end(1)) : value + separator + measure.group(1);
            unit = measure.group(2);
            if (measure.find()) return unclear;
        }
        if (unit == null) unit = "";
        if (thickness) return new Field("thickness", value, unit, "product", text);
        boolean box = text.contains("每盒");
        boolean order = text.contains("整单") || text.contains("订单");
        return new Field("quantity", value, unit, box == order ? "" : (box ? "box" : "order"), text);
    }

    private static Value quantity(Field field) {
        boolean box = field.level().equals("box");
        boolean order = field.level().equals("order");
        if ((!box && !order) || (order && field.qualifiers().contains("每盒"))
                || (box && (field.qualifiers().contains("整单") || field.qualifiers().contains("订单总数")))) {
            return Value.pending("请核对每盒数量与整单数量。");
        }
        if (!field.unit().equals("枚") && !field.unit().equals("盒")) return Value.pending("请注明数量单位（枚或盒）。");
        if (!field.rawValue().matches("[0-9]+") || new BigDecimal(field.rawValue()).signum() <= 0) {
            return Value.failed("数量须为正整数。");
        }
        return new Value(new BigDecimal(field.rawValue()).toPlainString(), field.unit(), "", "");
    }

    private static Value thickness(Field field) {
        int places = switch (field.unit().toLowerCase(Locale.ROOT)) {
            case "cm", "厘米" -> 1;
            case "mm", "毫米" -> 0;
            default -> -1;
        };
        if (places < 0) return Value.pending("请补充厚度单位（mm 或 cm）。");
        var range = RANGE.matcher(field.rawValue());
        if (range.matches()) {
            BigDecimal min = new BigDecimal(range.group(2)).movePointRight(places);
            BigDecimal max = new BigDecimal(range.group(3)).movePointRight(places);
            if (min.signum() <= 0 || min.compareTo(max) >= 0) return Value.failed("厚度范围须为正数，且下限小于上限。");
            String left = range.group(1);
            String right = range.group(4);
            if (left.isEmpty() != right.isEmpty()) return Value.failed("厚度区间缺少端点符号。");
            if (left.isEmpty()) {
                var limits = field.qualifiers().toLowerCase(Locale.ROOT);
                boolean open = limits.contains("不含两端") || limits.contains("exclusive");
                boolean closed = limits.contains("含两端") || limits.contains("inclusive");
                if (field.rawValue().contains(",") || (!open && !closed)) {
                    return Value.pending("请确认厚度范围及端点是否包含。");
                }
                left = open ? "(" : "[";
                right = open ? ")" : "]";
            }
            return new Value(left + decimal(min) + "," + decimal(max) + right, "mm", "", "");
        }
        var scalar = SCALAR.matcher(field.rawValue());
        if (!scalar.matches()) return Value.failed("厚度须填写十进制数或范围。");
        var amount = new BigDecimal(scalar.group(2)).movePointRight(places);
        if (amount.signum() <= 0) return Value.failed("厚度须为正数。");
        var qualifier = field.qualifiers().toLowerCase(Locale.ROOT);
        var matches = BOUND.matcher(qualifier);
        String bound = scalar.group(1) == null ? "" : scalar.group(1).replace("<=", "≤").replace(">=", "≥");
        while (matches.find()) {
            String limit = switch (matches.group()) {
                case "不超过", "不大于", "不高于", "至多", "最多", "≤", "<=" -> "≤";
                case "不低于", "不小于", "不少于", "至少", "≥", ">=" -> "≥";
                case "不含上限", "小于", "less than", "<" -> "<";
                default -> ">";
            };
            if (!bound.isEmpty() && !bound.equals(limit)) return Value.pending("原值与限定条件不一致。");
            bound = limit;
        }
        if (bound.isEmpty()) {
            if (qualifier.contains("上限")) bound = "≤";
            else if (qualifier.contains("下限")) bound = "≥";
        }
        return new Value(bound + decimal(amount), "mm", "", "");
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
