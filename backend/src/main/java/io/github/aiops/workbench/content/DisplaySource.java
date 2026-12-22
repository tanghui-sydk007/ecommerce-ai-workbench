package io.github.aiops.workbench.content;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

import io.github.aiops.workbench.facts.Catalog.Listing;

/** Structured excerpts only. A reference names the original, never a URL to fetch or a model call. */
public final class DisplaySource {
    private DisplaySource() {}

    public enum Media { FIELD, IMAGE, SUBTITLE, QA }
    public enum Method { FILE, MANUAL, TRANSCRIPT, ORAL }
    public enum Coverage { CLEAR, PARTIAL, UNREADABLE, FAILED }
    public enum Goal { CURRENT, CHANGE, BOTH }
    public enum Kind { OBSERVATION, UNDELIVERED, EXPORTED, SUBMITTED, ACCEPTED, REJECTED, UNKNOWN }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("请核对位置、来源、版本及带时区的时间。");
    }

    static boolean supplied(String value) {
        return value != null && !value.isBlank();
    }

    private static void limit(String value, int length) {
        if (value != null) require(value.length() <= length && value.equals(value.strip())
                && value.codePoints().noneMatch(Character::isISOControl));
    }

    private static void required(String... values) {
        for (String value : values) {
            require(supplied(value));
            limit(value, 120);
        }
    }

    // Keep the source offset verbatim in the ledger. Compare only instants, including ties.
    static Instant instant(String value) {
        if (!supplied(value)) return null;
        try {
            limit(value, 40);
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("时间须包含时区。");
        }
    }

    /** Image x,y,width,height in source pixels. Subtitle start,end in milliseconds, end exclusive. */
    public record Position(Media kind, String slot, String region) {
        public Position {
            require(kind != null);
            required(slot);
            if (kind == Media.IMAGE || kind == Media.SUBTITLE) {
                required(region);
                require(region.matches("(0|[1-9][0-9]{0,8})(,(0|[1-9][0-9]{0,8})){1,3}"));
                int[] n = Arrays.stream(region.split(",")).mapToInt(Integer::parseInt).toArray();
                require(kind == Media.IMAGE ? n.length == 4 && n[2] > 0 && n[3] > 0
                        : n.length == 2 && n[0] < n[1]);
            } else {
                require(!supplied(region));
                region = null;
            }
        }
    }

    public record Target(Position location, String locale, String revision, String expected, String basis,
                         Goal goal, String operation, String changedAt) {
        public Target {
            require(location != null && goal != null && supplied(expected) && supplied(basis));
            required(locale, revision);
            limit(expected, 500);
            limit(basis, 300);
            require(!Locale.forLanguageTag(locale).getLanguage().isEmpty()
                    && Locale.forLanguageTag(locale).toLanguageTag().equals(locale));
            if (goal == Goal.CURRENT) require(operation == null && changedAt == null);
            else {
                required(operation);
                require(instant(changedAt) != null);
            }
        }

    }

    record EventKey(String source, String event, String revision) {}

    public record Evidence(Kind kind, Method method, String source, String event, String sourceRevision,
                           String reference, String mapping, String market, String locale, String sku, String variant,
                           Position location, String observedRevision, String observedAt, String receivedAt,
                           String value, Coverage coverage, String operation) {
        public Evidence {
            require(kind != null && method != null);
            required(event, sourceRevision);
            limit(source, 120);
            limit(reference, 300);
            limit(value, 500);
            for (String field : new String[]{mapping, market, locale, sku, variant, observedRevision, operation}) {
                limit(field, 120);
            }
            require(instant(receivedAt) != null);
            instant(observedAt);
            if (kind == Kind.OBSERVATION) require(coverage != null);
            else require(value == null && coverage == null);
        }

        EventKey key() {
            return new EventKey(source, event, sourceRevision);
        }

        boolean futureAt(Instant recordedAt) {
            Instant observed = instant(observedAt);
            return instant(receivedAt).isAfter(recordedAt) || observed != null && observed.isAfter(recordedAt);
        }

        String arrivalError() {
            return supplied(observedAt) && instant(observedAt).isAfter(instant(receivedAt))
                    ? "观察时间晚于收件，请核对时区" : null;
        }

        // A cleared optional control and an omitted identifier both mean "unknown".
        // Keep the submitted representation for the audit trail and the request digest.
        private static boolean sameIdentifier(String first, String second) {
            return Objects.toString(first, "").equals(Objects.toString(second, ""));
        }

        boolean sameOriginal(Evidence other) {
            // Arrival is transport metadata, not part of the external event.
            return key().equals(other.key()) && kind == other.kind && method == other.method
                    && Objects.equals(reference, other.reference) && Objects.equals(mapping, other.mapping)
                    && Objects.equals(market, other.market) && Objects.equals(locale, other.locale)
                    && Objects.equals(sku, other.sku) && Objects.equals(variant, other.variant)
                    && Objects.equals(location, other.location) && sameIdentifier(observedRevision, other.observedRevision)
                    && Objects.equals(instant(observedAt), instant(other.observedAt)) && Objects.equals(value, other.value)
                    && coverage == other.coverage && sameIdentifier(operation, other.operation);
        }

        String scopeError(Listing shop, Target target) {
            if (!shop.mapping().equals(mapping) || !shop.market().equals(market)) return "店铺或市场不符";
            if (!shop.sku().equals(sku) || !shop.variant().equals(variant)) return "商品或款式不符";
            if (!target.locale.equals(locale) || !target.location.equals(location)) return "语言或位置不符";
            return null;
        }

        String excluded(Listing shop, Target target) {
            String error = scopeError(shop, target);
            if (error != null) return error;
            if (method == Method.ORAL || !supplied(source) || !supplied(reference)) return "只有线索，需可复核来源";
            if (!supplied(observedAt)) return "缺观察时间";
            error = arrivalError();
            if (error != null) return error;
            if (kind != Kind.OBSERVATION && (!Objects.equals(operation, target.operation)
                    || !supplied(operation) || !target.revision.equals(observedRevision))) return "操作或修订不符";
            return null;
        }
    }
}
