package io.github.aiops.workbench.facts;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;

/** Bounded, local parsing only. A catalogue match supplies a proposal, never access or approval. */
public final class FactParser {
    public enum Format { CSV, TEXT, MANUAL }

    public record Parsed(int line, String raw, String recordKey, String sku, String variant, String lot,
                         String attribute, String rawValue, String unit, String level, String qualifiers,
                         String normalizedValue, String normalizedUnit, String warning, String error) {}

    private record Product(String sku, String variant) {}
    private final Map<String, Product> mappings = new HashMap<>();

    private static final Pattern EOL = Pattern.compile("\\r\\n|\\n|\\r");
    private static final Pattern DOCUMENT = Pattern.compile("(?i)^Document\\s+([^|]+)\\|([^|]+)\\|([^|]+).*");
    private static final Set<String> COLUMNS = Set.of("record", "mapping", "sku", "variant", "lot", "attribute",
            "value", "unit", "level", "qualifiers", "min_mm", "max_mm", "internal_note");

    private FactParser(List<Catalog.Listing> listings) {
        for (var entry : listings) mappings.put(entry.mapping(), new Product(entry.sku(), entry.variant()));
    }

    static List<Parsed> parse(Format format, String content, List<Catalog.Listing> listings) {
        if (format == null || content == null || content.isBlank() || content.length() > 64000
                || content.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("请选择格式，输入 1 至 64000 个字符的资料。");
        }
        var source = content.startsWith("\uFEFF") ? content.substring(1) : content;
        boolean csv = format == Format.CSV || (format == Format.MANUAL
                && (source.startsWith("record,") || source.startsWith("document,")));
        var parser = new FactParser(listings);
        var rows = csv ? parser.csv(source) : parser.text(source);
        if (rows.isEmpty() || (format == Format.MANUAL && rows.size() != 1)) {
            throw new IllegalArgumentException("请填写数据行。手工录入每次只保存一条。");
        }
        return List.copyOf(rows);
    }

    private static void append(List<Parsed> rows, Parsed row) {
        if (rows.size() == 200) throw new IllegalArgumentException("每批最多导入 200 条记录。");
        rows.add(row);
    }

    private record Line(int number, String raw, Map<String, Product> mappings) {
        Parsed failed(String reason) {
            return new Parsed(number, raw, "", "", "", "", "", "", "", "", "", "", "", "", reason);
        }

        Parsed candidate(String key, String mapping, String sku, String variant, String lot, FactValues.Field field) {
            if (raw.length() > 4000) return failed("原行超过 4000 个字符。");
            if (key.isBlank()) return failed("缺少来源记录编号。");
            if (key.length() > 100 || sku.length() > 100 || mapping.length() > 100
                    || variant.length() > 64 || lot.length() > 64) {
                return failed("记录编号或商品标识过长。");
            }
            String warning = "";
            var product = new Product(sku, variant);
            if (!mapping.isEmpty()) {
                var mapped = mappings.get(mapping);
                if (mapped == null || (!sku.isEmpty() && !sku.equals(mapped.sku()))
                        || (!variant.isEmpty() && !variant.equals(mapped.variant()))) {
                    warning = "渠道映射不存在或与商品不符。";
                } else {
                    product = mapped;
                }
            } else if (!mappings.containsValue(product)) {
                warning = "请核对商品编号与款式。";
            }
            var value = field.normalize();
            return new Parsed(number, raw, key, product.sku(), warning.isEmpty() ? product.variant() : "", lot,
                    field.attribute(), field.rawValue(), field.unit(), field.level(), field.qualifiers(),
                    value.normalizedValue(), value.normalizedUnit(), warning + value.warning(), value.error());
        }
    }

    // Keep physical offsets. A CSV record may span several lines, and a record number is not a source line.
    private List<Parsed> csv(String content) {
        int[] starts = IntStream.concat(IntStream.of(0), EOL.matcher(content).results().mapToInt(m -> m.end())).toArray();
        var rows = new ArrayList<Parsed>();
        List<String> header = null;
        int next = 0;
        while (next < starts.length && starts[next] < content.length()) {
            int base = next;
            try (var parser = CSVFormat.RFC4180.parse(new StringReader(content.substring(starts[base])))) {
                for (var record : parser) {
                    int first = next;
                    next = base + (int) parser.getCurrentLineNumber();
                    int offset = starts[base] + (int) record.getCharacterPosition();
                    var line = line(content, first, offset, next, starts);
                    if (header == null) header = columns(record);
                    else append(rows, csvRecord(line, header, record));
                }
            } catch (UncheckedIOException | IOException invalid) {
                if (header == null) throw new IllegalArgumentException("CSV 表头格式错误。");
                // An unterminated quoted field can consume the remainder. Reparse after the bad physical line.
                var line = line(content, next, starts[next], next + 1, starts);
                append(rows, line.failed("CSV 引号未闭合或字段分隔错误。"));
                next++;
            }
        }
        return rows;
    }

    private Line line(String content, int first, int offset, int next, int[] starts) {
        int end = next < starts.length ? starts[next] : content.length();
        if (end > offset && content.charAt(end - 1) == '\n') end--;
        if (end > offset && content.charAt(end - 1) == '\r') end--;
        return new Line(first + 1, content.substring(offset, end), mappings);
    }

    private static List<String> columns(CSVRecord header) {
        var names = header.stream().map(name -> switch (name.strip().toLowerCase(Locale.ROOT)) {
            case "document" -> "record";
            case "edition" -> "variant";
            default -> name.strip().toLowerCase(Locale.ROOT);
        }).toList();
        boolean range = names.contains("min_mm") || names.contains("max_mm");
        var required = range ? List.of("min_mm", "max_mm") : List.of("attribute", "value");
        if (!names.contains("record") || !names.containsAll(required) || !COLUMNS.containsAll(names)
                || names.stream().distinct().count() != names.size()
                || (range && (names.contains("attribute") || names.contains("value") || names.contains("unit")))) {
            throw new IllegalArgumentException("CSV 表头缺少必要列，存在重名或无法识别的列。");
        }
        return names;
    }

    private static Parsed csvRecord(Line line, List<String> header, CSVRecord record) {
        if (record.size() != header.size()) return line.failed("列数与表头不一致。");
        var cells = new HashMap<String, String>();
        for (int i = 0; i < header.size(); i++) cells.put(header.get(i), record.get(i).strip());
        var field = cells.containsKey("min_mm")
                ? FactValues.supplier(cells.get("min_mm"), cells.get("max_mm"))
                : FactValues.columns(cells.get("attribute"), cells.get("value"), cells.getOrDefault("unit", ""),
                        cells.getOrDefault("level", ""), cells.getOrDefault("qualifiers", ""));
        return line.candidate(cells.get("record"), cells.getOrDefault("mapping", ""), cells.getOrDefault("sku", ""),
                cells.getOrDefault("variant", ""), cells.getOrDefault("lot", ""), field);
    }

    private List<Parsed> text(String content) {
        var lines = content.lines().toList();
        var rows = new ArrayList<Parsed>();
        if (lines.isEmpty()) return rows;
        var title = DOCUMENT.matcher(lines.getFirst().strip());
        boolean guide = title.matches();
        for (int i = guide ? 1 : 0; i < lines.size(); i++) {
            var raw = lines.get(i);
            if (raw.isBlank()) continue;
            var line = new Line(i + 1, raw, mappings);
            if (guide) {
                String key = title.group(1).strip() + "#" + line.number();
                String variant = title.group(3).strip().replaceFirst("(?i)^version\\s+", "");
                append(rows, line.candidate(key, "", title.group(2).strip(), variant, "", FactValues.text(raw)));
            } else if (raw.contains("|")) {
                var parts = raw.split("\\|", 4);
                if (parts.length != 4) append(rows, line.failed("请按记录编号、渠道映射、批次、原文填写。"));
                else append(rows, line.candidate(parts[0].strip(), parts[1].strip(), "", "", parts[2].strip(),
                        FactValues.text(parts[3].strip())));
            } else {
                append(rows, line.candidate("line-" + line.number(), "", "", "", "", FactValues.text(raw)));
            }
        }
        return rows;
    }
}
