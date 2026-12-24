package io.github.aiops.workbench.connector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.aiops.workbench.evidence.Revisions.DataClass;

/**
 * Pure read-only thin adapter translating Odoo Community sandbox JSON-RPC record maps
 * into platform-agnostic {@link ConnectorEnvelope} v1.0 records.
 * Enforces contract invariants: recursively strips PII/tenant keys with full contract parity,
 * preserves numeric or string write revisions, refuses blank lots, refuses missing payment
 * currency/amount, and never infers lot proof from order timestamps.
 */
public final class OdooSandboxNormalizer {
    public static final String SOURCE_SYSTEM = "odoo-sandbox";

    private OdooSandboxNormalizer() {}

    public static ConnectorEnvelope normalizeVariant(
            String connectionId, String observedAt, String receivedAt, DataClass dataClass,
            Map<String, Object> odooProduct) {
        requireInputs(connectionId, observedAt, receivedAt, dataClass, odooProduct);
        String id = requireRef(odooProduct.get("id"), "id");
        String revision = optionalRevision(odooProduct.get("write_revision"));
        String sku = requireString(odooProduct.get("default_code"), "default_code");
        String title = requireString(odooProduct.get("name"), "name");
        String productRef = requireString(odooProduct.get("product_tmpl_code"), "product_tmpl_code");
        String variantRef = requireString(odooProduct.get("variant_code"), "variant_code");

        Map<String, Object> safeAttrs = Map.of();
        Object rawAttrs = odooProduct.get("attributes");
        if (rawAttrs instanceof Map<?, ?> attrMap) {
            safeAttrs = sanitizeMap(attrMap);
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("productRef", productRef);
        payload.put("variantRef", variantRef);
        payload.put("sku", sku);
        payload.put("title", title);
        payload.put("attributes", safeAttrs);

        return new ConnectorEnvelope(
                EnvelopeValidator.CONTRACT_VERSION, "catalog.variant", SOURCE_SYSTEM, connectionId,
                "product.product:" + id, revision, observedAt, receivedAt, dataClass.name(),
                "odoo://product.product/" + id, Map.copyOf(payload));
    }

    public static ConnectorEnvelope normalizeLot(
            String connectionId, String observedAt, String receivedAt, DataClass dataClass,
            Map<String, Object> odooLot) {
        requireInputs(connectionId, observedAt, receivedAt, dataClass, odooLot);
        String id = requireRef(odooLot.get("id"), "id");
        String revision = optionalRevision(odooLot.get("write_revision"));
        // Never coerce unknown/blank lot names into a generic fallback lot.
        String lotRef = requireString(odooLot.get("name"), "name");
        String variantRef = requireString(odooLot.get("variant_code"), "variant_code");
        String specDigest = requireString(odooLot.get("x_spec_digest"), "x_spec_digest");
        String effectiveFrom = requireString(odooLot.get("x_effective_from"), "x_effective_from");
        String sourceDoc = requireString(odooLot.get("x_source_document_ref"), "x_source_document_ref");

        var payload = new LinkedHashMap<String, Object>();
        payload.put("variantRef", variantRef);
        payload.put("lotRef", lotRef);
        payload.put("specDigest", specDigest);
        payload.put("effectiveFrom", effectiveFrom);
        payload.put("sourceDocumentRef", sourceDoc);

        return new ConnectorEnvelope(
                EnvelopeValidator.CONTRACT_VERSION, "catalog.lot", SOURCE_SYSTEM, connectionId,
                "stock.lot:" + id, revision, observedAt, receivedAt, dataClass.name(),
                "odoo://stock.lot/" + id, Map.copyOf(payload));
    }

    public static ConnectorEnvelope normalizeOrderLine(
            String connectionId, String observedAt, String receivedAt, DataClass dataClass,
            Map<String, Object> odooLine) {
        requireInputs(connectionId, observedAt, receivedAt, dataClass, odooLine);
        String id = requireRef(odooLine.get("id"), "id");
        String revision = optionalRevision(odooLine.get("write_revision"));
        String orderRef = requireString(odooLine.get("order_name"), "order_name");
        String lineRef = requireString(odooLine.get("line_ref"), "line_ref");
        String storeRef = requireString(odooLine.get("store_ref"), "store_ref");
        String market = requireString(odooLine.get("market"), "market");
        String sku = requireString(odooLine.get("sku"), "sku");
        String variantRef = requireString(odooLine.get("variant_code"), "variant_code");
        Object qtyObj = odooLine.get("product_uom_qty");
        if (!(qtyObj instanceof Number n) || n.intValue() < 1 || n.doubleValue() != n.intValue()) {
            throw new IllegalArgumentException("Odoo order line quantity must be a positive integer");
        }
        String orderedAt = requireString(odooLine.get("date_order"), "date_order");
        // Payment amount and currency must be explicitly present; never backfill from defaults.
        String amount = requireString(odooLine.get("price_subtotal_str"), "price_subtotal_str");
        String currency = requireString(odooLine.get("currency_code"), "currency_code");

        var payload = new LinkedHashMap<String, Object>();
        payload.put("orderRef", orderRef);
        payload.put("lineRef", lineRef);
        payload.put("storeRef", storeRef);
        payload.put("market", market);
        payload.put("sku", sku);
        payload.put("variantRef", variantRef);
        payload.put("quantity", n.intValue());
        payload.put("orderedAt", orderedAt);
        payload.put("amount", amount);
        payload.put("currency", currency);
        // Only carry explicit shipment/lot proof if provided; never infer lot from orderedAt.
        if (odooLine.get("lot_proof") instanceof String lotProof && !lotProof.isBlank()) {
            payload.put("lotProof", lotProof.trim());
        }

        return new ConnectorEnvelope(
                EnvelopeValidator.CONTRACT_VERSION, "fulfillment.order_line", SOURCE_SYSTEM, connectionId,
                "sale.order.line:" + id, revision, observedAt, receivedAt, dataClass.name(),
                "odoo://sale.order.line/" + id, Map.copyOf(payload));
    }

    public static ConnectorEnvelope normalizeReturnRefund(
            String connectionId, String observedAt, String receivedAt, DataClass dataClass,
            Map<String, Object> odooMove) {
        requireInputs(connectionId, observedAt, receivedAt, dataClass, odooMove);
        String id = requireRef(odooMove.get("id"), "id");
        String revision = optionalRevision(odooMove.get("write_revision"));
        String orderRef = requireString(odooMove.get("order_name"), "order_name");
        String eventKind = requireString(odooMove.get("event_kind"), "event_kind");
        String amount = requireString(odooMove.get("amount_str"), "amount_str");
        String currency = requireString(odooMove.get("currency_code"), "currency_code");

        var payload = new LinkedHashMap<String, Object>();
        payload.put("orderRef", orderRef);
        payload.put("eventKind", eventKind);
        payload.put("amount", amount);
        payload.put("currency", currency);
        if (odooMove.get("settlement_ref") instanceof String s && !s.isBlank()) {
            payload.put("settlementRef", s.trim());
        }
        Object itemCount = odooMove.get("item_count");
        // Odoo uses boolean false for unset optional fields; reject any other non-positive-int type.
        if (itemCount != null && !Boolean.FALSE.equals(itemCount)) {
            if (!(itemCount instanceof Number n) || n.intValue() < 1 || n.doubleValue() != n.intValue()) {
                throw new IllegalArgumentException("item_count must be a positive integer");
            }
            payload.put("itemCount", n.intValue());
        }

        return new ConnectorEnvelope(
                EnvelopeValidator.CONTRACT_VERSION, "fulfillment.return_refund", SOURCE_SYSTEM, connectionId,
                "account.move:" + id, revision, observedAt, receivedAt, dataClass.name(),
                "odoo://account.move/" + id, Map.copyOf(payload));
    }

    private static Map<String, Object> sanitizeMap(Map<?, ?> input) {
        var out = new LinkedHashMap<String, Object>();
        for (var entry : input.entrySet()) {
            if (!(entry.getKey() instanceof String k) || EnvelopeValidator.isForbiddenPayloadKey(k)) {
                continue;
            }
            out.put(k, sanitizeValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object sanitizeValue(Object value) {
        if (value instanceof Map<?, ?> nested) {
            return sanitizeMap(nested);
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(sanitizeValue(item));
            }
            return Collections.unmodifiableList(out);
        }
        return value;
    }

    private static void requireInputs(String connectionId, String observedAt, String receivedAt,
                                      DataClass dataClass, Map<String, Object> record) {
        if (connectionId == null || connectionId.isBlank() || observedAt == null || observedAt.isBlank()
                || receivedAt == null || receivedAt.isBlank() || dataClass == null || record == null) {
            throw new IllegalArgumentException("Connection, timestamps, dataClass, and Odoo record are required");
        }
    }

    private static String requireRef(Object value, String field) {
        if (value instanceof Number n && n.longValue() > 0 && n.doubleValue() == n.longValue()) {
            return Long.toString(n.longValue());
        }
        return requireString(value, field);
    }

    private static String requireString(Object value, String field) {
        if (!(value instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Missing or blank required Odoo field: " + field);
        }
        return s.trim();
    }

    private static String optionalRevision(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) return "1";
        if (value instanceof Number n && n.longValue() >= 1 && n.doubleValue() == n.longValue()) {
            return Long.toString(n.longValue());
        }
        if (value instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        throw new IllegalArgumentException("Invalid write_revision value: " + value);
    }
}
