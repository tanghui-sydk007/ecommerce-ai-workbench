package io.github.aiops.workbench.security;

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
        summary.put("automobile", "sedan");
        summary.put("cardboard", "double-wall");
        summary.put("headphone", "studio");
        summary.put("restoreId", "snap-1");
        summary.put("merchantId", "evil-merchant");
        summary.put("storeid", "evil-store");
        summary.put("accessKey", "AKIA123");
        summary.put("nested", List.of(Map.of(
                "sku", "SKU-1",
                "customerEmail", "buyer@example.com",
                "shippingaddress", "123 Main St",
                "tenant_id", "evil-tenant")));

        var original = Map.<String, Object>of("excerpt", "天板は40mmです。", "phoneNumber", "090-0000-0000");
        var attachment = Map.<String, Object>of("filename", "label.jpg");

        var pruned = FieldSetPruner.prune(
                Set.of(Field.SUMMARY),
                Map.of(Field.SUMMARY, summary, Field.ORIGINAL, original, Field.ATTACHMENT, attachment));

        assertEquals(Set.of("summary"), pruned.payload().keySet());
        assertTrue(pruned.droppedPaths().contains("original"));
        assertTrue(pruned.droppedPaths().contains("attachment"));
        assertTrue(pruned.droppedPaths().contains("summary.merchantId"));
        assertTrue(pruned.droppedPaths().contains("summary.storeid"));
        assertTrue(pruned.droppedPaths().contains("summary.accessKey"));
        assertTrue(pruned.droppedPaths().contains("summary.nested[0].customerEmail"));
        assertTrue(pruned.droppedPaths().contains("summary.nested[0].shippingaddress"));
        assertTrue(pruned.droppedPaths().contains("summary.nested[0].tenant_id"));

        @SuppressWarnings("unchecked")
        var keptSummary = (Map<String, Object>) pruned.payload().get("summary");
        assertEquals("Desk Cable Tray", keptSummary.get("title"));
        assertEquals("sedan", keptSummary.get("automobile"));
        assertEquals("double-wall", keptSummary.get("cardboard"));
        assertEquals("studio", keptSummary.get("headphone"));
        assertEquals("snap-1", keptSummary.get("restoreId"));
        assertFalse(keptSummary.containsKey("merchantId"));
        assertFalse(keptSummary.containsKey("accessKey"));

        @SuppressWarnings("unchecked")
        var nestedList = (List<Map<String, Object>>) keptSummary.get("nested");
        assertEquals(Map.of("sku", "SKU-1"), nestedList.getFirst());
    }
}
