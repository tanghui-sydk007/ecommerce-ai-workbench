package io.github.aiops.workbench.connector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.aiops.workbench.evidence.Revisions.DataClass;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnvelopeValidatorTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

    @Test
    void validatesAllElevenSampleEnvelopesFromRepoFixtureWithFullParity() throws Exception {
        String content;
        try (var in = EnvelopeValidatorTest.class.getResourceAsStream("/connector/sample_envelopes.json")) {
            assertTrue(in != null, "Missing classpath /connector/sample_envelopes.json fixture");
            content = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        Path repoFixture = Path.of("..", "ops", "sandbox", "seed", "sample_envelopes.json");
        if (Files.exists(repoFixture)) {
            assertEquals(Files.readString(repoFixture), content,
                    "Test resource sample_envelopes.json drifted from ops/sandbox/seed/sample_envelopes.json");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> records = JSON.readValue(content, List.class);
        assertEquals(11, records.size());
        for (int i = 0; i < records.size(); i++) {
            var errors = EnvelopeValidator.validateRawMap(records.get(i), NOW);
            assertTrue(errors.isEmpty(), "Expected sample envelope " + i + " to pass, got: " + errors);
        }

        // Cross-language SHA-256 digest parity with Python ops/sandbox/contract.py on sample_envelopes.json[0].
        Map<String, Object> first = records.getFirst();
        @SuppressWarnings("unchecked")
        var firstEnv = new ConnectorEnvelope(
                (String) first.get("contractVersion"), (String) first.get("recordType"),
                (String) first.get("sourceSystem"), (String) first.get("connectionId"),
                (String) first.get("sourceEventId"), (String) first.get("sourceRevision"),
                (String) first.get("observedAt"), (String) first.get("receivedAt"),
                (String) first.get("dataClass"), (String) first.get("locator"),
                (Map<String, Object>) first.get("payload"));
        assertEquals("8a9f6688fd7b181c955c5111e844650baa2f88159414991eecfd4857bb008573",
                EnvelopeValidator.validateAndNormalize(firstEnv, NOW).contentDigest());
    }

    @Test
    void rejectsTenantOverrideSensitiveKeysNulMapKeysWhitespaceTimestampsAndCurrencyScaleMismatches() {
        // Tenant override & sensitive nested keys (including street, postal, card, contactFullName) rejected; safe controls allowed.
        for (String sensitiveKey : List.of("street", "billingStreet", "postal", "shippingPostal",
                "card", "paymentCard", "cardLast4", "contactFullName", "person_full_name", "customerEmail")) {
            assertTrue(EnvelopeValidator.isForbiddenPayloadKey(sensitiveKey), "Should reject PII key: " + sensitiveKey);
        }
        for (String safeKey : List.of("cardboard", "automobile", "headphone", "restoreId", "color")) {
            assertFalse(EnvelopeValidator.isForbiddenPayloadKey(safeKey), "Should allow safe key: " + safeKey);
        }

        var withTenantAndPii = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T09:00:00+09:00", "2026-12-12T09:00:10+09:00",
                "TEST", "odoo://product.product/1",
                Map.of(
                        "productRef", "CABLE-01", "variantRef", "B", "sku", "CABLE-01-B",
                        "title", "Cable Tray",
                        "attributes", Map.of("merchantId", "evil", "billingStreet", "123 Main", "note\u0000x", "nul")));
        var errs = EnvelopeValidator.validate(withTenantAndPii, NOW);
        assertTrue(errs.stream().anyMatch(e -> "FORBIDDEN_TENANT_OVERRIDE".equals(e.code())));
        assertTrue(errs.stream().anyMatch(e -> "SENSITIVE_FIELD".equals(e.code())));
        assertTrue(errs.stream().anyMatch(e -> "INVALID_FIELD".equals(e.code()) && e.message().contains("NUL")));

        // Whitespace-padded timestamps rejected consistently by validate() (never crashing validateAndNormalize).
        var paddedTs = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", " 2026-12-12T09:00:00+09:00 ", "2026-12-12T09:00:10+09:00",
                "TEST", "odoo://product.product/1",
                Map.of("productRef", "P1", "variantRef", "V1", "sku", "S1", "title", "T", "attributes", Map.of()));
        assertTrue(EnvelopeValidator.validate(paddedTs, NOW).stream()
                .anyMatch(e -> "INVALID_TIMESTAMP".equals(e.code())));

        // Inverted timestamps and missing timezone offset rejected
        var badTime = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T09:05:00+09:00", "2026-12-12T09:00:00+09:00",
                "TEST", "odoo://product.product/1",
                Map.of("productRef", "P1", "variantRef", "V1", "sku", "S1", "title", "T", "attributes", Map.of()));
        assertTrue(EnvelopeValidator.validate(badTime, NOW).stream()
                .anyMatch(e -> "TIMESTAMP_ORDER".equals(e.code())));

        var naiveTs = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T09:00:00", "2026-12-12T09:01:00+09:00",
                "TEST", "odoo://product.product/1",
                Map.of("productRef", "P1", "variantRef", "V1", "sku", "S1", "title", "T", "attributes", Map.of()));
        assertTrue(EnvelopeValidator.validate(naiveTs, NOW).stream()
                .anyMatch(e -> "MISSING_TIMEZONE".equals(e.code())));

        // Currency precision: JPY requires 0 decimals; USD requires 2 decimals
        var badJpy = new ConnectorEnvelope(
                "1.0", "fulfillment.order_line", "odoo-sandbox", "conn-odoo-01",
                "line:1", "1", "2026-12-12T09:00:00+09:00", "2026-12-12T09:00:10+09:00",
                "TEST", "odoo://sale.order.line/1",
                Map.of("orderRef", "O1", "lineRef", "L1", "storeRef", "JP-1", "market", "JP",
                        "sku", "S1", "variantRef", "B", "quantity", 1,
                        "orderedAt", "2026-12-12T08:00:00+09:00", "amount", "3980.00", "currency", "JPY"));
        assertTrue(EnvelopeValidator.validate(badJpy, NOW).stream()
                .anyMatch(e -> "INVALID_AMOUNT".equals(e.code())));

        // Unknown top-level key rejected in raw map
        var raw = new LinkedHashMap<String, Object>();
        raw.put("contractVersion", "1.0");
        raw.put("merchantId", "forged");
        raw.put("extraField", "nope");
        var rawErrs = EnvelopeValidator.validateRawMap(raw, NOW);
        assertTrue(rawErrs.stream().anyMatch(e -> "FORBIDDEN_TENANT_OVERRIDE".equals(e.code())));
        assertTrue(rawErrs.stream().anyMatch(e -> "UNKNOWN_FIELD".equals(e.code())));
    }

    @Test
    void rechecksTheWriteTimeAgainstTheParsedReceiptWithoutDroppingEarlierErrors() {
        var refund = new ConnectorEnvelope("1.0", "fulfillment.return_refund", "odoo-sandbox", "conn-clock",
                "refund:1", "1", "2024-02-02T11:00:00+09:00", "2024-02-02T11:00:10+09:00",
                "TEST", "odoo://refund/1",
                Map.of("orderRef", "O1", "eventKind", "REFUND", "amount", "108", "currency", "JPY"));
        Instant received = Instant.parse("2024-02-02T02:00:10Z");
        Instant earlier = received.minusNanos(1);
        var checked = EnvelopeValidator.check(refund, NOW);
        assertTrue(checked.errorsAt(received).isEmpty());
        assertEquals("FUTURE_TIMESTAMP", checked.errorsAt(earlier).getFirst().code());
        assertEquals(EnvelopeValidator.validate(refund, earlier), checked.errorsAt(earlier));
        assertEquals(EnvelopeValidator.validate(refund, earlier), EnvelopeValidator.check(refund, earlier).errorsAt(NOW));
        assertThrows(IllegalArgumentException.class, () -> EnvelopeValidator.validateAndNormalize(refund, earlier));
    }

    @Test
    void contentDigestIsUtcAndKeyOrderNormalized() {
        var mapA = new LinkedHashMap<String, Object>();
        mapA.put("color", "black");
        mapA.put("widthMm", 32);
        var envA = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T09:00:00+09:00", "2026-12-12T09:00:10+09:00",
                "TEST", "odoo://product.product/1",
                Map.of("productRef", "P1", "variantRef", "B", "sku", "S1", "title", "Tray", "attributes", mapA));

        var mapB = new LinkedHashMap<String, Object>();
        mapB.put("widthMm", 32);
        mapB.put("color", "black");
        var envB = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T00:00:00Z", "2026-12-12T00:00:10Z",
                "TEST", "odoo://product.product/1",
                Map.of("title", "Tray", "sku", "S1", "variantRef", "B", "productRef", "P1", "attributes", mapB));

        var valA = EnvelopeValidator.validateAndNormalize(envA, NOW);
        var valB = EnvelopeValidator.validateAndNormalize(envB, NOW);
        assertEquals(valA.contentDigest(), valB.contentDigest());

        var envC = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-01",
                "product:1", "1", "2026-12-12T00:00:00Z", "2026-12-12T00:00:10Z",
                "TEST", "odoo://product.product/1",
                Map.of("title", "Tray V2", "sku", "S1", "variantRef", "B", "productRef", "P1", "attributes", mapB));
        assertNotEquals(valA.contentDigest(), EnvelopeValidator.validateAndNormalize(envC, NOW).contentDigest());
    }

    @Test
    void odooSandboxNormalizerTranslatesRecordsPreservesNumericRevisionAndStripsNestedSensitiveAttributes() {
        var variant = OdooSandboxNormalizer.normalizeVariant(
                "conn-odoo-east-01", "2026-12-12T09:00:00+09:00", "2026-12-12T09:00:05+09:00", DataClass.TEST,
                Map.of(
                        "id", 101,
                        "write_revision", 2,
                        "product_tmpl_code", "CABLE-01",
                        "variant_code", "B",
                        "default_code", "CABLE-01-B",
                        "name", "Under-Desk Cable Tray Model B",
                        "attributes", Map.of(
                                "color", "matte-black",
                                "customerEmail", "leak@example.com",
                                "billingStreet", "secret-st",
                                "nested", Map.of("merchantId", "forged", "contactFullName", "Jane", "material", "steel"))));
        assertEquals("2", variant.sourceRevision());
        assertTrue(EnvelopeValidator.validate(variant, NOW).isEmpty());
        @SuppressWarnings("unchecked")
        var attrs = (Map<String, Object>) variant.payload().get("attributes");
        assertFalse(attrs.containsKey("customerEmail"));
        assertFalse(attrs.containsKey("billingStreet"));
        @SuppressWarnings("unchecked")
        var nested = (Map<String, Object>) attrs.get("nested");
        assertFalse(nested.containsKey("merchantId"));
        assertFalse(nested.containsKey("contactFullName"));
        assertEquals("steel", nested.get("material"));

        var lot = OdooSandboxNormalizer.normalizeLot(
                "conn-odoo-east-01", "2026-12-12T09:01:00+09:00", "2026-12-12T09:01:05+09:00", DataClass.TEST,
                Map.of(
                        "id", 4021, "name", "B2", "variant_code", "B",
                        "x_spec_digest", "sha256:b2", "x_effective_from", "2026-12-12T00:00:00-05:00",
                        "x_source_document_ref", "manual-b2#page-2"));
        assertTrue(EnvelopeValidator.validate(lot, NOW).isEmpty());

        // Blank lot name must be rejected (no generic fallback lot).
        assertThrows(IllegalArgumentException.class, () -> OdooSandboxNormalizer.normalizeLot(
                "conn-odoo-east-01", "2026-12-12T09:01:00+09:00", "2026-12-12T09:01:05+09:00", DataClass.TEST,
                Map.of("id", 4022, "name", " ", "variant_code", "B",
                        "x_spec_digest", "sha256:b2", "x_effective_from", "2026-12-12T00:00:00-05:00",
                        "x_source_document_ref", "manual-b2#page-2")));

        var orderLine = OdooSandboxNormalizer.normalizeOrderLine(
                "conn-odoo-east-01", "2026-12-12T09:10:00+09:00", "2026-12-12T09:10:05+09:00", DataClass.TEST,
                Map.ofEntries(
                        Map.entry("id", 8801), Map.entry("order_name", "JP-ORD-204"), Map.entry("line_ref", "L1"),
                        Map.entry("store_ref", "JP-MAIN"), Map.entry("market", "JP"), Map.entry("sku", "CABLE-01-B"),
                        Map.entry("variant_code", "B"), Map.entry("product_uom_qty", 1),
                        Map.entry("date_order", "2026-12-01T10:00:00+09:00"),
                        Map.entry("price_subtotal_str", "3980"), Map.entry("currency_code", "JPY")));
        assertTrue(EnvelopeValidator.validate(orderLine, NOW).isEmpty());
        assertFalse(orderLine.payload().containsKey("lotProof")); // Never inferred from orderedAt.

        var refund = OdooSandboxNormalizer.normalizeReturnRefund(
                "conn-odoo-east-01", "2026-12-12T09:20:00-05:00", "2026-12-12T09:20:10-05:00", DataClass.TEST,
                Map.of("id", 7701, "order_name", "US-ORD-301", "event_kind", "PARTIAL_REFUND",
                        "amount_str", "12.50", "currency_code", "USD", "settlement_ref", "SET-1", "item_count", 1));
        assertTrue(EnvelopeValidator.validate(refund, NOW).isEmpty());

        // Malformed item_count string is rejected instead of silently dropped.
        assertThrows(IllegalArgumentException.class, () -> OdooSandboxNormalizer.normalizeReturnRefund(
                "conn-odoo-east-01", "2026-12-12T09:20:00-05:00", "2026-12-12T09:20:10-05:00", DataClass.TEST,
                Map.of("id", 7702, "order_name", "US-ORD-301", "event_kind", "PARTIAL_REFUND",
                        "amount_str", "12.50", "currency_code", "USD", "item_count", "-3")));
    }

    @Test
    void acceptsSandboxDataClassAndRejectsUnsupportedDataClass() {
        var sandboxLot = OdooSandboxNormalizer.normalizeLot(
                "conn-odoo-east-01", "2026-12-12T09:01:00+09:00", "2026-12-12T09:01:05+09:00", DataClass.SANDBOX,
                Map.of(
                        "id", 4099, "name", "B2", "variant_code", "B",
                        "x_spec_digest", "sha256:b2", "x_effective_from", "2026-12-12T00:00:00-05:00",
                        "x_source_document_ref", "manual-b2#page-2"));
        assertTrue(EnvelopeValidator.validate(sandboxLot, NOW).isEmpty());
        assertEquals(DataClass.SANDBOX, EnvelopeValidator.validateAndNormalize(sandboxLot, NOW).dataClass());

        var badClass = new ConnectorEnvelope(
                "1.0", "catalog.variant", "odoo-sandbox", "conn-odoo-east-01",
                "product.product:99", "1", "2026-12-12T09:00:00+09:00", "2026-12-12T09:00:05+09:00",
                "PRODUCTION", "odoo://product.product/99",
                Map.of("productRef", "P1", "variantRef", "B", "sku", "S1", "title", "T", "attributes", Map.of()));
        assertTrue(EnvelopeValidator.validate(badClass, NOW).stream()
                .anyMatch(e -> "INVALID_DATA_CLASS".equals(e.code())));
    }
}
