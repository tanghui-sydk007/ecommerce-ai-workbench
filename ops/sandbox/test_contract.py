"""Behavior tests for external read-only integration contract & Odoo sandbox isolation."""

from copy import deepcopy
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import unittest

import contract

ROOT = Path(__file__).resolve().parent
INGESTED_AT = datetime(2026, 12, 12, 16, 0, 0, tzinfo=timezone.utc)


def base_envelope(record_type: str, payload: dict, **overrides) -> dict:
    doc = {
        "contractVersion": "1.0",
        "recordType": record_type,
        "sourceSystem": "odoo-sandbox",
        "connectionId": "conn-odoo-east-01",
        "sourceEventId": f"{record_type}:evt-1",
        "sourceRevision": "1",
        "observedAt": "2026-12-12T10:00:00+09:00",
        "receivedAt": "2026-12-12T10:01:00+09:00",
        "dataClass": "TEST",
        "locator": "odoo://stock.lot/4021",
        "payload": payload,
    }
    doc.update(overrides)
    return doc


class ContractBehaviorTest(unittest.TestCase):
    def test_valid_seed_envelopes_all_accepted_and_totals_match(self):
        seed_path = ROOT / "seed/sample_envelopes.json"
        records = json.loads(seed_path.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(records), 8)
        report = contract.validate_batch(records, ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, len(records))
        self.assertEqual(report.deduplicated, 0)
        self.assertEqual(report.conflicted, 0)
        self.assertEqual(report.rejected, 0)
        self.assertEqual(
            report.accepted + report.deduplicated + report.conflicted + report.rejected,
            len(records),
        )

    def test_rejects_client_supplied_tenant_or_store_override(self):
        for forbidden in ("merchantId", "merchant_id", "storeId", "store_id"):
            env = base_envelope(
                "catalog.lot",
                {"variantRef": "B", "lotRef": "B2", "specDigest": "sha256:abc",
                 "effectiveFrom": "2026-12-12T00:00:00+09:00", "sourceDocumentRef": "manual-b2"},
                **{forbidden: "00000000-0000-0000-0000-000000000001"},
            )
            errors = contract.validate_envelope(env, ingested_at=INGESTED_AT)
            self.assertIn("FORBIDDEN_TENANT_OVERRIDE", {e.code for e in errors}, forbidden)

    def test_data_class_aligns_with_current_revisions_enum_until_sandbox_enabled(self):
        payload = {"productRef": "CABLE-01", "variantRef": "B", "sku": "CABLE-01-B", "title": "Tray", "attributes": {}}
        for allowed in ("DEMO", "TEST", "LIVE"):
            self.assertEqual(contract.validate_envelope(base_envelope("catalog.variant", payload, dataClass=allowed), ingested_at=INGESTED_AT), [])
        sandbox_env = base_envelope("catalog.variant", payload, dataClass="SANDBOX")
        self.assertIn("INVALID_DATA_CLASS", {e.code for e in contract.validate_envelope(sandbox_env, ingested_at=INGESTED_AT)})
        self.assertEqual(contract.validate_envelope(sandbox_env, ingested_at=INGESTED_AT, allow_sandbox_class=True), [])
        prod_env = base_envelope("catalog.variant", payload, dataClass="PRODUCTION")
        self.assertIn("INVALID_DATA_CLASS", {e.code for e in contract.validate_envelope(prod_env, ingested_at=INGESTED_AT, allow_sandbox_class=True)})

    def test_rejects_inverted_or_future_timestamps_and_missing_timezone(self):
        payload = {"productRef": "CABLE-01", "variantRef": "B", "sku": "CABLE-01-B", "title": "Tray", "attributes": {}}
        inverted = base_envelope("catalog.variant", payload, observedAt="2026-12-12T11:00:00+09:00", receivedAt="2026-12-12T10:00:00+09:00")
        self.assertIn("TIMESTAMP_ORDER", {e.code for e in contract.validate_envelope(inverted, ingested_at=INGESTED_AT)})

        future = base_envelope("catalog.variant", payload, observedAt="2099-01-01T10:00:00+09:00", receivedAt="2099-01-01T10:01:00+09:00")
        self.assertIn("FUTURE_TIMESTAMP", {e.code for e in contract.validate_envelope(future, ingested_at=INGESTED_AT)})

        naive = base_envelope("catalog.variant", payload, observedAt="2026-12-12T10:00:00")
        self.assertIn("MISSING_TIMEZONE", {e.code for e in contract.validate_envelope(naive, ingested_at=INGESTED_AT)})

    def test_order_line_enforces_iso4217_amount_precision_and_allows_zero_replacement(self):
        base_line = {
            "orderRef": "ORD-1001", "lineRef": "L1", "storeRef": "JP-MAIN", "market": "JP",
            "sku": "CABLE-01-B", "variantRef": "B", "quantity": 1, "orderedAt": "2026-12-01T10:00:00+09:00",
        }
        # Valid: JPY integer, USD 2 decimals, zero-amount replacement order
        for amount, currency in (("3980", "JPY"), ("29.99", "USD"), ("0", "JPY"), ("0.00", "USD")):
            env = base_envelope("fulfillment.order_line", {**base_line, "amount": amount, "currency": currency})
            self.assertEqual(contract.validate_envelope(env, ingested_at=INGESTED_AT), [], f"{amount} {currency}")

        # Invalid: JPY decimal, USD wrong scale, negative amount, float instead of string, lowercase currency
        for amount, currency in (("3980.50", "JPY"), ("29.9", "USD"), ("-10", "JPY"), (29.99, "USD"), ("29.99", "usd")):
            env = base_envelope("fulfillment.order_line", {**base_line, "amount": amount, "currency": currency})
            codes = {e.code for e in contract.validate_envelope(env, ingested_at=INGESTED_AT)}
            self.assertTrue({"INVALID_AMOUNT", "INVALID_CURRENCY"} & codes, f"{amount} {currency} -> {codes}")

    def test_rejects_sensitive_pii_or_credential_keys_in_payload(self):
        bad_support = base_envelope(
            "support.message",
            {
                "threadRef": "TH-1", "messageRef": "M-1", "direction": "INBOUND",
                "redactedText": "Does it fit 35 mm?", "attachments": [],
                "sentAt": "2026-12-12T09:50:00+09:00", "customerEmail": "buyer@example.com",
            },
        )
        self.assertIn("SENSITIVE_FIELD", {e.code for e in contract.validate_envelope(bad_support, ingested_at=INGESTED_AT)})

    def test_batch_deduplicates_identical_events_and_flags_conflicting_revisions(self):
        obs = base_envelope(
            "channel.page_observation",
            {
                "externalListing": "L-JP",
                "location": {"kind": "IMAGE", "slot": "image-2", "region": "40,80,310,90"},
                "observedValue": "35 mm",
                "coverage": "CLEAR",
                "method": "FILE",
            },
        )
        same_copy = deepcopy(obs)
        same_copy["receivedAt"] = "2026-12-12T10:02:00+09:00"  # identical source revision & payload
        conflicting = deepcopy(obs)
        conflicting["payload"]["observedValue"] = "45 mm"  # same key, different content
        invalid = base_envelope("channel.page_observation", {"externalListing": "L-JP"})

        report = contract.validate_batch([obs, same_copy, conflicting, invalid], ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, 1)
        self.assertEqual(report.deduplicated, 1)
        self.assertEqual(report.conflicted, 1)
        self.assertEqual(report.rejected, 1)
        self.assertEqual(report.total, 4)

    def test_odoo_sandbox_compose_binds_loopback_only_and_isolates_from_main_stack(self):
        compose = (ROOT / "compose.odoo.yaml").read_text(encoding="utf-8")
        ports = re.findall(r'-\s*"([^"]+:\d+)"', compose)
        self.assertTrue(ports, "Expected explicit port mappings in compose.odoo.yaml")
        for mapping in ports:
            self.assertTrue(mapping.startswith("127.0.0.1:"), f"Sandbox port must bind loopback only: {mapping}")
        self.assertNotIn("ai-ops-workbench", compose)
        self.assertNotIn("15432:", compose)
        self.assertNotIn("18080:", compose)


if __name__ == "__main__":
    unittest.main()
