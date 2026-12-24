package io.github.aiops.workbench.security;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.aiops.workbench.security.AccessControl.Field;

/**
 * Deterministic field-level whitelist pruner for JSON-style payloads (primitives, Maps, Iterables, arrays).
 * Keeps only fields authorized for the caller and recursively strips tenant-override and credential/PII keys.
 */
public final class FieldSetPruner {
    public record Pruned(Map<String, Object> payload, Set<String> droppedPaths) {}

    private static final Pattern CAMEL_UPPER = Pattern.compile("([A-Z]+)([A-Z][a-z])");
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-zA-Z0-9]+");
    private static final Pattern EDGE_DIGITS = Pattern.compile("^\\d+|\\d+$");
    private static final Pattern NON_LETTERS = Pattern.compile("[^a-z]");

    private static final Set<String> TENANT_SCOPE_TOKENS = Set.of("merchant", "store", "tenant");
    private static final Set<String> ID_TOKENS = Set.of("id", "ids");
    private static final Set<String> FORBIDDEN_TENANT_COMPACT = Set.of(
            "merchantid", "merchantids", "storeid", "storeids", "tenantid", "tenantids");
    private static final Set<String> SENSITIVE_TOKENS = Set.of(
            "password", "passwd", "secret", "token", "cookie", "authorization", "bearer",
            "credential", "credentials", "jwt", "email", "phone", "phones", "mobile", "mobiles",
            "address", "addresses", "iban", "ssn", "passport");
    private static final List<String> SENSITIVE_SUBSTRINGS = List.of(
            "password", "passwd", "secret", "token", "cookie", "authorization",
            "email", "iban", "apikey", "accesskey", "privatekey", "zipcode",
            "phonenumber", "customerphone", "buyerphone", "mobilenumber", "mobilephone",
            "customermobile", "buyermobile", "addressline", "streetaddress",
            "shippingaddress", "billingaddress", "customeraddress", "buyeraddress",
            "postalcode", "customername", "buyername", "recipientname", "fullname",
            "creditcard", "cardnumber");
    private static final List<List<String>> SENSITIVE_PAIRS = List.of(
            List.of("api", "key"), List.of("access", "key"), List.of("private", "key"),
            List.of("session", "id"), List.of("auth", "header"),
            List.of("credit", "card"), List.of("card", "number"), List.of("zip", "code"),
            List.of("postal", "code"), List.of("customer", "name"), List.of("buyer", "name"),
            List.of("recipient", "name"));

    private FieldSetPruner() {}

    /**
     * Prune grouped field payloads strictly to {@code allowedFields}, recursively stripping
     * tenant-override and credential/PII keys from every retained section.
     * Returned maps and lists are deeply unmodifiable.
     */
    public static Pruned prune(Set<Field> allowedFields, Map<Field, Map<String, Object>> sections) {
        if (allowedFields == null || sections == null) {
            throw new IllegalArgumentException("Allowed fields and sections are required");
        }
        var kept = new LinkedHashMap<String, Object>();
        var dropped = new LinkedHashSet<String>();
        for (var entry : sections.entrySet()) {
            Field field = entry.getKey();
            if (field == null) {
                throw new IllegalArgumentException("Field key must not be null");
            }
            String sectionName = field.name().toLowerCase(Locale.ROOT);
            if (!allowedFields.contains(field)) {
                dropped.add(sectionName);
                continue;
            }
            kept.put(sectionName, sanitizeMap(entry.getValue(), sectionName, dropped));
        }
        return new Pruned(Collections.unmodifiableMap(kept), Set.copyOf(dropped));
    }

    public static boolean isForbiddenKey(String key) {
        if (key == null || key.isBlank()) return true;
        var tokens = tokenize(key);
        String canonical = String.join("_", tokens);
        String compact = NON_LETTERS.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("");
        if (tokens.isEmpty() && compact.isEmpty()) return true;
        var tokenSet = Set.copyOf(tokens);
        if (FORBIDDEN_TENANT_COMPACT.contains(compact) || hasTenantIdTokens(tokenSet)) {
            return true;
        }
        for (String tok : tokenSet) {
            if (SENSITIVE_TOKENS.contains(tok)) return true;
        }
        if (canonical.equals("full_name") || canonical.startsWith("full_name_") || canonical.endsWith("_full_name")
                || canonical.contains("_full_name_")) {
            return true;
        }
        for (String sub : SENSITIVE_SUBSTRINGS) {
            if (compact.contains(sub)) return true;
        }
        for (var pair : SENSITIVE_PAIRS) {
            if (tokenSet.contains(pair.get(0)) && tokenSet.contains(pair.get(1))) return true;
        }
        return false;
    }

    private static boolean hasTenantIdTokens(Set<String> tokenSet) {
        boolean hasScope = false;
        boolean hasId = false;
        for (String tok : tokenSet) {
            if (TENANT_SCOPE_TOKENS.contains(tok)) hasScope = true;
            if (ID_TOKENS.contains(tok)) hasId = true;
        }
        return hasScope && hasId;
    }

    private static Map<String, Object> sanitizeMap(Map<String, Object> input, String prefix, Set<String> dropped) {
        var result = new LinkedHashMap<String, Object>();
        if (input == null) return Collections.unmodifiableMap(result);
        for (var entry : input.entrySet()) {
            String key = entry.getKey();
            String path = prefix + "." + key;
            if (isForbiddenKey(key)) {
                dropped.add(path);
                continue;
            }
            result.put(key, sanitizeValue(entry.getValue(), path, dropped));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Object sanitizeValue(Object value, String path, Set<String> dropped) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> rawMap) {
            var nested = new LinkedHashMap<String, Object>();
            for (var e : rawMap.entrySet()) {
                if (!(e.getKey() instanceof String k) || isForbiddenKey(k)) {
                    dropped.add(path + "." + e.getKey());
                    continue;
                }
                nested.put(k, sanitizeValue(e.getValue(), path + "." + k, dropped));
            }
            return Collections.unmodifiableMap(nested);
        }
        if (value instanceof Iterable<?> iterable) {
            var out = new ArrayList<Object>();
            int i = 0;
            for (Object item : iterable) {
                out.add(sanitizeValue(item, path + "[" + i++ + "]", dropped));
            }
            return Collections.unmodifiableList(out);
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            var out = new ArrayList<Object>(len);
            for (int i = 0; i < len; i++) {
                out.add(sanitizeValue(Array.get(value, i), path + "[" + i + "]", dropped));
            }
            return Collections.unmodifiableList(out);
        }
        return value;
    }

    private static List<String> tokenize(String key) {
        String s = CAMEL_UPPER.matcher(key).replaceAll("$1_$2");
        s = CAMEL_BOUNDARY.matcher(s).replaceAll("$1_$2");
        String[] parts = NON_ALNUM.split(s.toLowerCase(Locale.ROOT));
        var tokens = new ArrayList<String>(parts.length);
        for (String p : parts) {
            String clean = EDGE_DIGITS.matcher(p).replaceAll("");
            if (!clean.isEmpty()) tokens.add(clean);
        }
        return tokens;
    }
}
