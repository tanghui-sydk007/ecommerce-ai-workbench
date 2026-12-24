package io.github.aiops.workbench.security;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.aiops.workbench.security.AccessControl.Field;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FieldSetPrunerTest {
    @Test
    void keepsOnlyAuthorizedFieldSectionsAndStripsTenantAndSensitiveKeysRecursively() {
        var summary = new LinkedHashMap<String, Object>();
        summary.put("title", "Desk Cable Tray");
        summary.put("full_product_name", "Under-Desk Steel Cable Tray");
        summary.put("productFullName", "Under-Desk Steel Cable Tray B");
        summary.put("automobile", "sedan");
        summary.put("cardboard", "double-wall");
        summary.put("headphone", "studio");
        summary.put("restoreId", "snap-1");
        summary.put("storeRef", "jp-main");
        summary.put("storeName", "Japan Flagship");
        summary.put("nullableNote", null);
        summary.put("merchantId", "evil-merchant");
        summary.put("storeid", "evil-store");
        summary.put("targetMerchantId", "evil-target");
        summary.put("override_store_id", "evil-override");
        summary.put("x_tenant_id", "evil-x-tenant");
        summary.put("merchant_ids", List.of("m1"));
        summary.put("accessKey", "AKIA123");
        summary.put("1phone", "090-1234");
        summary.put("phones", List.of("090"));
        summary.put("addresses", List.of("Tokyo"));
        summary.put("customerphone", "090");
        summary.put("sessionId", "sess-1");
        summary.put("bearer", "raw-token");
        summary.put("___", "symbol-only");
        summary.put("nested", List.of(Map.of(
                "sku", "SKU-1",
                "customerEmail", "buyer@example.com",
                "shippingaddress", "123 Main St",
                "tenant_id", "evil-tenant")));
        var nonStringKeyMap = new HashMap<Object, Object>();
        nonStringKeyMap.put(1, "bad-int-key");
        nonStringKeyMap.put("ok", "kept");
        summary.put("mixedMap", nonStringKeyMap);
        summary.put("arrayItems", new Object[]{
                Map.of("sku", "SKU-2", "merchantId", "evil-arr", "email", "arr@example.com")
        });

        var original = Map.<String, Object>of("excerpt", "天板は40mmです。", "phoneNumber", "090-0000-0000");
        var attachment = Map.<String, Object>of("filename", "label.jpg");

        var pruned = FieldSetPruner.prune(
                Set.of(Field.SUMMARY),
                Map.of(Field.SUMMARY, summary, Field.ORIGINAL, original, Field.ATTACHMENT, attachment));

        assertEquals(Set.of("summary"), pruned.payload().keySet());
        for (String expectedDrop : List.of(
                "original", "attachment",
                "summary.merchantId", "summary.storeid", "summary.targetMerchantId",
                "summary.override_store_id", "summary.x_tenant_id", "summary.merchant_ids",
                "summary.accessKey", "summary.1phone", "summary.phones", "summary.addresses",
                "summary.customerphone", "summary.sessionId", "summary.bearer", "summary.___",
                "summary.nested[0].customerEmail", "summary.nested[0].shippingaddress", "summary.nested[0].tenant_id",
                "summary.mixedMap.1",
                "summary.arrayItems[0].merchantId", "summary.arrayItems[0].email")) {
            assertTrue(pruned.droppedPaths().contains(expectedDrop), "Expected dropped path: " + expectedDrop);
        }

        @SuppressWarnings("unchecked")
        var keptSummary = (Map<String, Object>) pruned.payload().get("summary");
        assertEquals("Desk Cable Tray", keptSummary.get("title"));
        assertEquals("Under-Desk Steel Cable Tray", keptSummary.get("full_product_name"));
        assertEquals("Under-Desk Steel Cable Tray B", keptSummary.get("productFullName"));
        assertEquals("sedan", keptSummary.get("automobile"));
        assertEquals("double-wall", keptSummary.get("cardboard"));
        assertEquals("studio", keptSummary.get("headphone"));
        assertEquals("snap-1", keptSummary.get("restoreId"));
        assertEquals("jp-main", keptSummary.get("storeRef"));
        assertEquals("Japan Flagship", keptSummary.get("storeName"));
        assertTrue(keptSummary.containsKey("nullableNote"));
        assertNull(keptSummary.get("nullableNote"));

        @SuppressWarnings("unchecked")
        var arrayList = (List<Map<String, Object>>) keptSummary.get("arrayItems");
        assertEquals(Map.of("sku", "SKU-2"), arrayList.getFirst());

        // Returned maps and lists are deeply unmodifiable
        assertThrows(UnsupportedOperationException.class, () -> keptSummary.put("x", "y"));
        assertThrows(UnsupportedOperationException.class, () -> arrayList.add(Map.of()));
        assertThrows(UnsupportedOperationException.class, () -> arrayList.getFirst().put("x", "y"));
    }

    @Test
    void rejectsNullArgumentsAndNullFieldKeyAndHandlesNullSectionMap() {
        assertThrows(IllegalArgumentException.class, () -> FieldSetPruner.prune(null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> FieldSetPruner.prune(Set.of(), null));
        var withNullKey = new HashMap<Field, Map<String, Object>>();
        withNullKey.put(null, Map.of("k", "v"));
        assertThrows(IllegalArgumentException.class, () -> FieldSetPruner.prune(Set.of(Field.SUMMARY), withNullKey));

        var withNullSection = new HashMap<Field, Map<String, Object>>();
        withNullSection.put(Field.SUMMARY, null);
        var pruned = FieldSetPruner.prune(Set.of(Field.SUMMARY), withNullSection);
        assertEquals(Map.of("summary", Map.of()), pruned.payload());
        assertTrue(pruned.droppedPaths().isEmpty());
    }
}
