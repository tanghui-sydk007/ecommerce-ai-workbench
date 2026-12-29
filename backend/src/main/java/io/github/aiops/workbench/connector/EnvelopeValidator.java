package io.github.aiops.workbench.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import io.github.aiops.workbench.connector.ConnectorEnvelope.ValidationError;
import io.github.aiops.workbench.evidence.Revisions.DataClass;
import io.github.aiops.workbench.security.FieldSetPruner;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic contract v1.0 validator with full parity to {@code ops/sandbox/contract.py}.
 * Rejects client tenant/store overrides, PII/secret keys, non-JSON values, NUL bytes,
 * missing timezone offsets, inverted/future timestamps, and invalid ISO-4217 money precision.
 */
public final class EnvelopeValidator {
    public static final String CONTRACT_VERSION = "1.0";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern ASCII_CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern ASCII_DECIMAL = Pattern.compile("^\\d+(?:\\.\\d+)?$");
    private static final Pattern NON_LETTERS = Pattern.compile("[^a-z]");
    private static final Pattern CAMEL_UPPER = Pattern.compile("([A-Z]+)([A-Z][a-z])");
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-zA-Z0-9]+");
    private static final Pattern TRAILING_DIGITS = Pattern.compile("\\d+$");
    private static final Set<String> TENANT_OVERRIDE_COMPACT = Set.of(
            "merchantid", "merchantids", "storeid", "storeids", "tenantid", "tenantids");
    private static final Set<String> EXTRA_SENSITIVE_TOKENS = Set.of("street", "postal", "card");
    private static final Set<String> ALLOWED_TOP_KEYS = Set.of(
            "contractVersion", "recordType", "sourceSystem", "connectionId",
            "sourceEventId", "sourceRevision", "observedAt", "receivedAt",
            "dataClass", "locator", "payload");
    private static final Set<String> COVERAGE_VALUES = Set.of("CLEAR", "PARTIAL", "UNREADABLE", "FAILED");
    private static final Set<String> DIRECTION_VALUES = Set.of("INBOUND", "OUTBOUND");
    private static final Map<String, Integer> ISO_CURRENCY_SCALE = Map.ofEntries(
            Map.entry("JPY", 0), Map.entry("KRW", 0), Map.entry("VND", 0),
            Map.entry("USD", 2), Map.entry("EUR", 2), Map.entry("GBP", 2),
            Map.entry("CNY", 2), Map.entry("CAD", 2), Map.entry("AUD", 2),
            Map.entry("SGD", 2), Map.entry("HKD", 2));

    private enum FieldKind { STR, MAP, LIST, STR_LIST, POS_INT, ISO_TS, LOCATION }

    private static final Map<String, Map<String, FieldKind>> SCHEMAS = buildSchemas();
    private static final ValidationError FUTURE_TIMESTAMP = new ValidationError("FUTURE_TIMESTAMP", "receivedAt",
            "observedAt and receivedAt must not be later than ingestedAt");

    public record ValidatedEnvelope(
            ConnectorEnvelope envelope,
            Instant observedAt,
            Instant receivedAt,
            DataClass dataClass,
            String contentDigest,
            String canonicalPayloadJson) {}

    private EnvelopeValidator() {}

    public static Set<String> supportedRecordTypes() {
        return SCHEMAS.keySet();
    }

    /** Returns true if a key is forbidden as either a tenant override or sensitive PII/credential key. */
    public static boolean isForbiddenPayloadKey(String key) {
        if (key == null || key.isBlank() || key.indexOf('\u0000') >= 0) return true;
        return isTenantOverrideKey(key) || isSensitiveKey(key);
    }

    /** Validate a raw untrusted JSON object map (enforcing strict top-level key allowlist). */
    public static List<ValidationError> validateRawMap(Map<?, ?> raw, Instant ingestedAt) {
        return checkRaw(raw, ingestedAt).errors();
    }

    static Validation checkRaw(Map<?, ?> raw, Instant ingestedAt) {
        var errors = new ArrayList<ValidationError>();
        if (raw == null) {
            errors.add(new ValidationError("INVALID_ENVELOPE", "$", "Envelope must be a JSON object"));
            return new Validation(null, null, null, errors);
        }
        for (Object rawKey : raw.keySet()) {
            if (!(rawKey instanceof String k)) {
                errors.add(new ValidationError("UNKNOWN_FIELD", String.valueOf(rawKey), "Top-level keys must be strings"));
                continue;
            }
            if (k.indexOf('\u0000') >= 0) {
                errors.add(new ValidationError("INVALID_FIELD", k, "Top-level key must not contain NUL bytes"));
                continue;
            }
            if (!ALLOWED_TOP_KEYS.contains(k)) {
                if (isTenantOverrideKey(k)) {
                    errors.add(new ValidationError("FORBIDDEN_TENANT_OVERRIDE", k,
                            "Server binds tenant/store; reject client field " + k));
                } else if (isSensitiveKey(k)) {
                    errors.add(new ValidationError("SENSITIVE_FIELD", k, "Forbidden sensitive top-level key: " + k));
                } else {
                    errors.add(new ValidationError("UNKNOWN_FIELD", k, "Unsupported top-level key: " + k));
                }
            }
        }
        var envelope = new ConnectorEnvelope(
                asStringOrNull(raw.get("contractVersion")),
                asStringOrNull(raw.get("recordType")),
                asStringOrNull(raw.get("sourceSystem")),
                asStringOrNull(raw.get("connectionId")),
                asStringOrNull(raw.get("sourceEventId")),
                asStringOrNull(raw.get("sourceRevision")),
                asStringOrNull(raw.get("observedAt")),
                asStringOrNull(raw.get("receivedAt")),
                asStringOrNull(raw.get("dataClass")),
                asStringOrNull(raw.get("locator")),
                toStringObjectMapOrNull(raw.get("payload"), errors));
        return check(envelope, ingestedAt, errors);
    }

    /** Validate a typed {@link ConnectorEnvelope} against contract v1.0. */
    public static List<ValidationError> validate(ConnectorEnvelope env, Instant ingestedAt) {
        return check(env, ingestedAt).errors();
    }

    static Validation check(ConnectorEnvelope env, Instant ingestedAt) {
        return check(env, ingestedAt, new ArrayList<>());
    }

    private static Validation check(ConnectorEnvelope env, Instant ingestedAt, List<ValidationError> errors) {
        if (env == null) {
            errors.add(new ValidationError("INVALID_ENVELOPE", "$", "Envelope must not be null"));
            return new Validation(null, null, null, errors);
        }
        Instant now = ingestedAt != null ? ingestedAt : Instant.now();

        if (!CONTRACT_VERSION.equals(env.contractVersion())) {
            errors.add(new ValidationError("INVALID_VERSION", "contractVersion",
                    "Unsupported contractVersion, expected " + CONTRACT_VERSION));
        }

        boolean validRecordType = env.recordType() != null && SCHEMAS.containsKey(env.recordType());
        if (!validRecordType) {
            errors.add(new ValidationError("UNKNOWN_RECORD_TYPE", "recordType",
                    "Unsupported recordType: " + env.recordType()));
        }

        checkBoundedString(env.sourceSystem(), "sourceSystem", 64, errors);
        checkBoundedString(env.connectionId(), "connectionId", 64, errors);
        checkBoundedString(env.sourceEventId(), "sourceEventId", 256, errors);
        checkBoundedString(env.sourceRevision(), "sourceRevision", 128, errors);
        checkBoundedString(env.locator(), "locator", 512, errors);

        if (!isValidDataClass(env.dataClass())) {
            errors.add(new ValidationError("INVALID_DATA_CLASS", "dataClass",
                    "dataClass must be one of [DEMO, LIVE, SANDBOX, TEST]"));
        }

        Instant observed = parseIsoTs(env.observedAt(), "observedAt", errors);
        Instant received = parseIsoTs(env.receivedAt(), "receivedAt", errors);
        if (observed != null && received != null) {
            if (observed.isAfter(received)) {
                errors.add(new ValidationError("TIMESTAMP_ORDER", "observedAt",
                        "observedAt must not be later than receivedAt"));
            }
            if (observed.isAfter(now) || received.isAfter(now)) {
                errors.add(FUTURE_TIMESTAMP);
            }
        }

        if (env.payload() == null) {
            errors.add(new ValidationError("INVALID_PAYLOAD", "payload", "payload must be a JSON object"));
            return new Validation(env, observed, received, errors);
        }

        scanValue(env.payload(), "payload", errors);

        if (validRecordType) {
            Map<String, Object> payload = env.payload();
            var parsedTimes = new LinkedHashMap<String, Instant>();
            for (var entry : SCHEMAS.get(env.recordType()).entrySet()) {
                String field = entry.getKey();
                FieldKind kind = entry.getValue();
                if (!payload.containsKey(field)) {
                    errors.add(new ValidationError("MISSING_FIELD", "payload." + field,
                            "Missing required payload field: " + field));
                } else {
                    Instant ts = validateTypedField(field, kind, payload.get(field), errors);
                    if (ts != null) parsedTimes.put(field, ts);
                }
            }
            String rt = env.recordType();
            if (("fulfillment.order_line".equals(rt) || "fulfillment.return_refund".equals(rt))
                    && payload.containsKey("amount") && payload.containsKey("currency")) {
                checkMoney(payload.get("amount"), payload.get("currency"), errors);
            }
            if ("fulfillment.return_refund".equals(rt) && payload.get("itemCount") != null) {
                if (!isPosInt(payload.get("itemCount"))) {
                    errors.add(new ValidationError("INVALID_QUANTITY", "payload.itemCount",
                            "itemCount must be a positive integer"));
                }
            }
            if ("catalog.supply_window".equals(rt) && payload.get("validTo") != null) {
                Instant validTo = parseIsoTs(payload.get("validTo"), "payload.validTo", errors);
                Instant validFrom = parsedTimes.get("validFrom");
                if (validFrom != null && validTo != null && validFrom.isAfter(validTo)) {
                    errors.add(new ValidationError("TIMESTAMP_ORDER", "payload.validTo",
                            "validTo must not be earlier than validFrom"));
                }
            }
            if ("channel.page_observation".equals(rt)) {
                Object cov = payload.get("coverage");
                if (!(cov instanceof String s) || !COVERAGE_VALUES.contains(s)) {
                    errors.add(new ValidationError("INVALID_FIELD", "payload.coverage",
                            "coverage must be one of " + COVERAGE_VALUES));
                }
            }
            if ("support.message".equals(rt)) {
                Object dir = payload.get("direction");
                if (!(dir instanceof String s) || !DIRECTION_VALUES.contains(s)) {
                    errors.add(new ValidationError("INVALID_FIELD", "payload.direction",
                            "direction must be one of " + DIRECTION_VALUES));
                }
            }
        }
        return new Validation(env, observed, received, errors);
    }

    /** Validate and produce normalized UTC timestamps, canonical payload JSON, and SHA-256 content digest. */
    public static ValidatedEnvelope validateAndNormalize(ConnectorEnvelope env, Instant ingestedAt) {
        return check(env, ingestedAt).normalize();
    }

    record Validation(ConnectorEnvelope envelope, Instant observedAt, Instant receivedAt, List<ValidationError> errors) {
        Validation {
            errors = List.copyOf(errors);
        }

        // Once observedAt <= receivedAt is established, only the database clock can change this decision.
        List<ValidationError> errorsAt(Instant ingestedAt) {
            return errors.isEmpty() && receivedAt.isAfter(ingestedAt) ? List.of(FUTURE_TIMESTAMP) : errors;
        }

        ValidatedEnvelope normalize() {
            if (!errors.isEmpty()) {
                var first = errors.getFirst();
                throw new IllegalArgumentException("Envelope validation failed: " + first.code()
                        + " " + first.field() + ": " + first.message());
            }
            DataClass dataClass = DataClass.valueOf(envelope.dataClass());
            Object canonicalPayload = canonicalize(envelope.payload());
            String canonicalPayloadJson = JSON.writeValueAsString(canonicalPayload);
            String digest = computeContentDigest(envelope.recordType(), dataClass.name(), envelope.locator(),
                    observedAt, canonicalPayload);
            return new ValidatedEnvelope(envelope, observedAt, receivedAt, dataClass, digest, canonicalPayloadJson);
        }
    }

    public static String computeContentDigest(String recordType, String dataClass, String locator,
                                              Instant observedAtUtc, Object canonicalPayload) {
        String iso = observedAtUtc.toString();
        String utcIso = iso.endsWith("Z") ? iso.substring(0, iso.length() - 1) + "+00:00" : iso;
        var wrapper = new TreeMap<String, Object>();
        wrapper.put("dataClass", dataClass);
        wrapper.put("locator", locator);
        wrapper.put("observedAtUtc", utcIso);
        wrapper.put("payload", canonicalPayload);
        wrapper.put("recordType", recordType);
        return sha256Hex(JSON.writeValueAsString(wrapper));
    }

    static String sha256Hex(String input) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static Object canonicalize(Object value) {
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof String s) {
            if (s.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("NUL byte not permitted in string value");
            }
            return s;
        }
        if (value instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                throw new IllegalArgumentException("Non-finite numbers are not valid JSON");
            }
            if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                throw new IllegalArgumentException("Non-finite numbers are not valid JSON");
            }
            return n;
        }
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String k)) {
                    throw new IllegalArgumentException("Map keys must be strings");
                }
                if (k.indexOf('\u0000') >= 0) {
                    throw new IllegalArgumentException("NUL byte not permitted in map key");
                }
                sorted.put(k, canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        throw new IllegalArgumentException("Unsupported value type in JSON payload: " + value.getClass().getName());
    }

    private static void scanValue(Object obj, String prefix, List<ValidationError> errors) {
        if (obj == null || obj instanceof Boolean) return;
        if (obj instanceof String s) {
            if (s.indexOf('\u0000') >= 0) {
                errors.add(new ValidationError("INVALID_FIELD", prefix, "NUL byte not allowed in string value"));
            }
            return;
        }
        if (obj instanceof Number n) {
            if ((n instanceof Double d && (d.isNaN() || d.isInfinite()))
                    || (n instanceof Float f && (f.isNaN() || f.isInfinite()))) {
                errors.add(new ValidationError("INVALID_FIELD", prefix, "Number must be finite"));
            }
            return;
        }
        if (obj instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                Object rawKey = entry.getKey();
                String path = prefix + "." + rawKey;
                if (!(rawKey instanceof String k)) {
                    errors.add(new ValidationError("INVALID_FIELD", path, "Payload object keys must be strings"));
                } else if (k.indexOf('\u0000') >= 0) {
                    errors.add(new ValidationError("INVALID_FIELD", path, "NUL byte not allowed in map key"));
                } else if (isTenantOverrideKey(k)) {
                    errors.add(new ValidationError("FORBIDDEN_TENANT_OVERRIDE", path,
                            "Server binds tenant/store; reject client field " + k));
                } else if (isSensitiveKey(k)) {
                    errors.add(new ValidationError("SENSITIVE_FIELD", path, "Forbidden sensitive key: " + k));
                }
                scanValue(entry.getValue(), path, errors);
            }
            return;
        }
        if (obj instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                scanValue(list.get(i), prefix + "[" + i + "]", errors);
            }
            return;
        }
        errors.add(new ValidationError("INVALID_FIELD", prefix,
                "Payload values must be JSON primitives, maps, or lists"));
    }

    private static boolean isTenantOverrideKey(String key) {
        if (key == null) return false;
        String compact = NON_LETTERS.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("");
        if (TENANT_OVERRIDE_COMPACT.contains(compact)) return true;
        String lower = key.toLowerCase(Locale.ROOT);
        return (lower.contains("merchant") || lower.contains("store") || lower.contains("tenant"))
                && (lower.endsWith("_id") || lower.endsWith("_ids") || lower.endsWith("id") || lower.endsWith("ids"))
                && FieldSetPruner.isForbiddenKey(key);
    }

    private static boolean isSensitiveKey(String key) {
        if (FieldSetPruner.isForbiddenKey(key)) return true;
        String compact = NON_LETTERS.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("");
        if (compact.contains("fullname")) return true;
        var tokens = tokenizeKey(key);
        for (String tok : tokens) {
            if (EXTRA_SENSITIVE_TOKENS.contains(tok)) return true;
        }
        return tokens.contains("full") && tokens.contains("name");
    }

    private static Set<String> tokenizeKey(String key) {
        String s = CAMEL_UPPER.matcher(key).replaceAll("$1_$2");
        s = CAMEL_BOUNDARY.matcher(s).replaceAll("$1_$2");
        String[] parts = NON_ALNUM.split(s.toLowerCase(Locale.ROOT));
        var out = new java.util.LinkedHashSet<String>();
        for (String part : parts) {
            String clean = TRAILING_DIGITS.matcher(part).replaceAll("");
            if (!clean.isEmpty()) out.add(clean);
        }
        return out;
    }

    private static Instant validateTypedField(String name, FieldKind kind, Object value, List<ValidationError> errors) {
        String path = "payload." + name;
        if (value == null) {
            errors.add(new ValidationError("MISSING_FIELD", path, "Missing required payload field: " + name));
            return null;
        }
        switch (kind) {
            case STR -> {
                if (!isNonEmptyString(value)) {
                    errors.add(new ValidationError("INVALID_FIELD", path, name + " must be a non-empty string"));
                }
            }
            case MAP -> {
                if (!(value instanceof Map<?, ?>)) {
                    errors.add(new ValidationError("INVALID_FIELD", path, name + " must be a JSON object"));
                }
            }
            case LIST -> {
                if (!(value instanceof List<?>)) {
                    errors.add(new ValidationError("INVALID_FIELD", path, name + " must be a JSON array"));
                }
            }
            case STR_LIST -> {
                if (!(value instanceof List<?> list) || list.isEmpty()
                        || !list.stream().allMatch(EnvelopeValidator::isNonEmptyString)) {
                    errors.add(new ValidationError("INVALID_FIELD", path,
                            name + " must be a non-empty list of non-empty strings"));
                }
            }
            case POS_INT -> {
                if (!isPosInt(value)) {
                    errors.add(new ValidationError("INVALID_QUANTITY", path, name + " must be a positive integer"));
                }
            }
            case ISO_TS -> {
                return parseIsoTs(value, path, errors);
            }
            case LOCATION -> {
                if (!(value instanceof Map<?, ?> loc) || !isNonEmptyString(loc.get("kind"))
                        || !isNonEmptyString(loc.get("slot"))) {
                    errors.add(new ValidationError("INVALID_FIELD", path,
                            "location must be an object with non-empty kind and slot"));
                }
            }
        }
        return null;
    }

    private static void checkMoney(Object amountObj, Object currencyObj, List<ValidationError> errors) {
        if (!(currencyObj instanceof String currency) || !ASCII_CURRENCY.matcher(currency).matches()) {
            errors.add(new ValidationError("INVALID_CURRENCY", "payload.currency",
                    "currency must be 3 uppercase ISO 4217 letters"));
            return;
        }
        if (!(amountObj instanceof String amount) || !ASCII_DECIMAL.matcher(amount).matches()) {
            errors.add(new ValidationError("INVALID_AMOUNT", "payload.amount",
                    "amount must be a non-negative ASCII decimal string"));
            return;
        }
        BigDecimal dec;
        try {
            dec = new BigDecimal(amount);
        } catch (NumberFormatException e) {
            errors.add(new ValidationError("INVALID_AMOUNT", "payload.amount", "amount is not a valid decimal"));
            return;
        }
        if (dec.signum() < 0) {
            errors.add(new ValidationError("INVALID_AMOUNT", "payload.amount", "amount must be non-negative"));
            return;
        }
        Integer expectedScale = ISO_CURRENCY_SCALE.get(currency);
        if (expectedScale != null) {
            int dot = amount.indexOf('.');
            int actualScale = dot < 0 ? 0 : amount.length() - dot - 1;
            if (actualScale != expectedScale) {
                errors.add(new ValidationError("INVALID_AMOUNT", "payload.amount",
                        currency + " requires " + expectedScale + " decimal places, got " + actualScale));
            }
        }
    }

    private static Instant parseIsoTs(Object value, String field, List<ValidationError> errors) {
        if (!isNonEmptyString(value)) {
            errors.add(new ValidationError("MISSING_FIELD", field,
                    field + " must be a non-empty ISO-8601 timestamp"));
            return null;
        }
        String raw = (String) value;
        if (!raw.equals(raw.trim())) {
            errors.add(new ValidationError("INVALID_TIMESTAMP", field,
                    field + " must not contain leading or trailing whitespace"));
            return null;
        }
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException e) {
            boolean looksTimestampWithoutOffset = raw.contains("T") && !raw.endsWith("Z")
                    && !raw.matches(".*[+-]\\d{2}:?\\d{2}$");
            errors.add(new ValidationError(
                    looksTimestampWithoutOffset ? "MISSING_TIMEZONE" : "INVALID_TIMESTAMP",
                    field,
                    looksTimestampWithoutOffset
                            ? field + " must include an explicit timezone offset"
                            : field + " is not valid ISO-8601 with offset"));
            return null;
        }
    }

    private static void checkBoundedString(String value, String field, int maxLength, List<ValidationError> errors) {
        if (!isNonEmptyString(value)) {
            errors.add(new ValidationError("MISSING_FIELD", field, field + " must be a non-empty string"));
        } else if (value.indexOf('\u0000') >= 0) {
            errors.add(new ValidationError("INVALID_FIELD", field, field + " must not contain NUL bytes"));
        } else if (value.length() > maxLength) {
            errors.add(new ValidationError("INVALID_FIELD", field,
                    field + " exceeds maximum length of " + maxLength));
        }
    }

    private static boolean isNonEmptyString(Object value) {
        return value instanceof String s && !s.isBlank();
    }

    private static boolean isPosInt(Object value) {
        if (value instanceof Integer i) return i >= 1;
        if (value instanceof Long l) return l >= 1 && l <= Integer.MAX_VALUE;
        return false;
    }

    private static boolean isValidDataClass(String value) {
        if (value == null) return false;
        return "DEMO".equals(value) || "TEST".equals(value) || "LIVE".equals(value) || "SANDBOX".equals(value);
    }

    private static String asStringOrNull(Object value) {
        return value instanceof String s ? s : null;
    }

    private static Map<String, Object> toStringObjectMapOrNull(Object value, List<ValidationError> errors) {
        if (!(value instanceof Map<?, ?> map)) return null;
        var out = new LinkedHashMap<String, Object>();
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String k)) {
                errors.add(new ValidationError("INVALID_FIELD", "payload." + entry.getKey(),
                        "Payload object keys must be strings"));
            } else {
                out.put(k, entry.getValue());
            }
        }
        return out;
    }

    private static Map<String, Map<String, FieldKind>> buildSchemas() {
        var map = new LinkedHashMap<String, Map<String, FieldKind>>();
        map.put("catalog.variant", Map.of(
                "productRef", FieldKind.STR, "variantRef", FieldKind.STR, "sku", FieldKind.STR,
                "title", FieldKind.STR, "attributes", FieldKind.MAP));
        map.put("catalog.lot", Map.of(
                "variantRef", FieldKind.STR, "lotRef", FieldKind.STR, "specDigest", FieldKind.STR,
                "effectiveFrom", FieldKind.ISO_TS, "sourceDocumentRef", FieldKind.STR));
        map.put("catalog.supply_window", Map.of(
                "storeRef", FieldKind.STR, "market", FieldKind.STR, "externalListing", FieldKind.STR,
                "activeLotRefs", FieldKind.STR_LIST, "validFrom", FieldKind.ISO_TS, "timezone", FieldKind.STR));
        map.put("fulfillment.order_line", Map.of(
                "orderRef", FieldKind.STR, "lineRef", FieldKind.STR, "storeRef", FieldKind.STR,
                "market", FieldKind.STR, "sku", FieldKind.STR, "variantRef", FieldKind.STR,
                "quantity", FieldKind.POS_INT, "orderedAt", FieldKind.ISO_TS,
                "amount", FieldKind.STR, "currency", FieldKind.STR));
        map.put("fulfillment.shipment", Map.of(
                "orderRef", FieldKind.STR, "packageRef", FieldKind.STR,
                "lineRefs", FieldKind.STR_LIST, "status", FieldKind.STR));
        map.put("fulfillment.return_refund", Map.of(
                "orderRef", FieldKind.STR, "eventKind", FieldKind.STR,
                "amount", FieldKind.STR, "currency", FieldKind.STR));
        map.put("channel.listing", Map.of(
                "channel", FieldKind.STR, "storeRef", FieldKind.STR, "market", FieldKind.STR,
                "locale", FieldKind.STR, "externalListing", FieldKind.STR,
                "variantRef", FieldKind.STR, "mappingRevision", FieldKind.STR));
        map.put("channel.submission_receipt", Map.of(
                "operationId", FieldKind.STR, "externalListing", FieldKind.STR,
                "location", FieldKind.LOCATION, "targetRevision", FieldKind.STR, "status", FieldKind.STR));
        map.put("channel.page_observation", Map.of(
                "externalListing", FieldKind.STR, "location", FieldKind.LOCATION,
                "observedValue", FieldKind.STR, "coverage", FieldKind.STR, "method", FieldKind.STR));
        map.put("support.thread", Map.of(
                "channel", FieldKind.STR, "storeRef", FieldKind.STR, "threadRef", FieldKind.STR,
                "locale", FieldKind.STR, "status", FieldKind.STR));
        map.put("support.message", Map.of(
                "threadRef", FieldKind.STR, "messageRef", FieldKind.STR, "direction", FieldKind.STR,
                "redactedText", FieldKind.STR, "attachments", FieldKind.LIST, "sentAt", FieldKind.ISO_TS));
        return Map.copyOf(map);
    }
}
