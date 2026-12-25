"""Behavior tests for external read-only integration contract & Odoo sandbox isolation."""

from copy import deepcopy
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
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
        self.assertGreaterEqual(len(records), 11)
        report = contract.validate_batch(records, ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, len(records))
        self.assertEqual(report.deduplicated, 0)
        self.assertEqual(report.conflicted, 0)
        self.assertEqual(report.rejected, 0)
        self.assertEqual(
            report.accepted + report.deduplicated + report.conflicted + report.rejected,
            len(records),
        )

    def test_rejects_client_supplied_tenant_or_store_override_at_any_depth_or_case(self):
        lot_payload = {
            "variantRef": "B", "lotRef": "B2", "specDigest": "sha256:abc",
            "effectiveFrom": "2026-12-12T00:00:00+09:00", "sourceDocumentRef": "manual-b2",
        }
        for forbidden in ("merchantId", "merchant_id", "MERCHANT_ID", "merchant-id", "storeId", "store_id", "tenantId"):
            env = base_envelope("catalog.lot", dict(lot_payload), **{forbidden: "evil-id"})
            errors = contract.validate_envelope(env, ingested_at=INGESTED_AT)
            self.assertIn("FORBIDDEN_TENANT_OVERRIDE", {e.code for e in errors}, f"top-level {forbidden}")

        for nested_payload in (
            {**lot_payload, "merchantId": "evil-m"},
            {**lot_payload, "store_id": "evil-s"},
            {**lot_payload, "meta": {"tenant_id": "evil-t"}},
        ):
            env = base_envelope("catalog.lot", nested_payload)
            errors = contract.validate_envelope(env, ingested_at=INGESTED_AT)
            self.assertIn("FORBIDDEN_TENANT_OVERRIDE", {e.code for e in errors}, f"payload {nested_payload}")

        # Normal control: storeRef inside supply_window / order_line remains valid
        valid_sw = base_envelope(
            "catalog.supply_window",
            {
                "storeRef": "US-MAIN", "market": "US", "externalListing": "L-US",
                "activeLotRefs": ["B2"], "validFrom": "2026-12-12T00:00:00-05:00", "timezone": "America/New_York",
            },
        )
        self.assertEqual(contract.validate_envelope(valid_sw, ingested_at=INGESTED_AT), [])

    def test_data_class_aligns_with_revisions_enum_including_sandbox(self):
        payload = {"productRef": "CABLE-01", "variantRef": "B", "sku": "CABLE-01-B", "title": "Tray", "attributes": {}}
        for allowed in ("DEMO", "TEST", "LIVE", "SANDBOX"):
            self.assertEqual(contract.validate_envelope(base_envelope("catalog.variant", payload, dataClass=allowed), ingested_at=INGESTED_AT), [])
        sandbox_env = base_envelope("catalog.variant", payload, dataClass="SANDBOX")
        self.assertIn("INVALID_DATA_CLASS", {e.code for e in contract.validate_envelope(sandbox_env, ingested_at=INGESTED_AT, allow_sandbox_class=False)})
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

    def test_order_line_enforces_ascii_iso4217_amount_precision_and_allows_zero_replacement(self):
        base_line = {
            "orderRef": "ORD-1001", "lineRef": "L1", "storeRef": "JP-MAIN", "market": "JP",
            "sku": "CABLE-01-B", "variantRef": "B", "quantity": 1, "orderedAt": "2026-12-01T10:00:00+09:00",
        }
        for amount, currency in (("3980", "JPY"), ("29.99", "USD"), ("0", "JPY"), ("0.00", "USD")):
            env = base_envelope("fulfillment.order_line", {**base_line, "amount": amount, "currency": currency})
            self.assertEqual(contract.validate_envelope(env, ingested_at=INGESTED_AT), [], f"{amount} {currency}")

        for amount, currency in (
            ("3980.50", "JPY"), ("29.9", "USD"), ("-10", "JPY"), (29.99, "USD"), ("29.99", "usd"),
            ("３９８０", "JPY"),  # fullwidth non-ASCII digits must be rejected
        ):
            env = base_envelope("fulfillment.order_line", {**base_line, "amount": amount, "currency": currency})
            codes = {e.code for e in contract.validate_envelope(env, ingested_at=INGESTED_AT)}
            self.assertTrue({"INVALID_AMOUNT", "INVALID_CURRENCY"} & codes, f"{amount} {currency} -> {codes}")

    def test_rejects_sensitive_pii_or_credential_keys_in_top_level_and_payload_variants(self):
        base_msg = {
            "threadRef": "TH-1", "messageRef": "M-1", "direction": "INBOUND",
            "redactedText": "Does it fit 35 mm?", "attachments": [],
            "sentAt": "2026-12-12T09:50:00+09:00",
        }
        # Top-level unknown/sensitive keys
        top_bad = base_envelope("support.message", dict(base_msg), apiToken="sk-secret", extraUnknown="x")
        top_codes = {e.code for e in contract.validate_envelope(top_bad, ingested_at=INGESTED_AT)}
        self.assertIn("SENSITIVE_FIELD", top_codes)
        self.assertIn("UNKNOWN_FIELD", top_codes)

        # Payload common PII & credential naming variants
        for bad_key in (
            "customerEmail", "email1", "phoneNumber", "zipCode", "postalCode",
            "addressLine1", "cardNumber", "recipientName", "fullName", "privateKey", "JWTtoken",
        ):
            bad_support = base_envelope("support.message", {**base_msg, bad_key: "redacted-test"})
            codes = {e.code for e in contract.validate_envelope(bad_support, ingested_at=INGESTED_AT)}
            self.assertIn("SENSITIVE_FIELD", codes, bad_key)

    def test_unhashable_fields_rejected_without_crashing_batch_and_cli_handles_bad_input(self):
        good = base_envelope(
            "catalog.variant",
            {"productRef": "CABLE-01", "variantRef": "B", "sku": "CABLE-01-B", "title": "Tray", "attributes": {}},
        )
        malformed = [
            base_envelope([], {}),
            base_envelope("catalog.variant", good["payload"], dataClass={}),
            base_envelope("channel.page_observation", {
                "externalListing": "L-JP", "location": {"kind": "IMAGE", "slot": "img-1"},
                "observedValue": "35 mm", "coverage": [], "method": "FILE",
            }),
            base_envelope("support.message", {
                "threadRef": "TH-1", "messageRef": "M-1", "direction": {},
                "redactedText": "hi", "attachments": [], "sentAt": "2026-12-12T09:50:00+09:00",
            }),
        ]
        report = contract.validate_batch([good, *malformed], ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, 1)
        self.assertEqual(report.rejected, len(malformed))
        self.assertEqual(report.total, 1 + len(malformed))

        missing_rc = subprocess.run(
            [sys.executable, "-I", "-B", "-X", "utf8", str(ROOT / "contract.py"), str(ROOT / "nonexistent.json")],
            capture_output=True, text=True,
        )
        self.assertEqual(missing_rc.returncode, 2)
        self.assertNotIn("Traceback", missing_rc.stderr)

    def test_batch_dedup_isolates_connections_and_detects_data_class_or_payload_conflict(self):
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
        same_copy["receivedAt"] = "2026-12-12T10:02:00+09:00"
        other_connection = deepcopy(obs)
        other_connection["connectionId"] = "conn-odoo-west-02"
        diff_data_class = deepcopy(obs)
        diff_data_class["dataClass"] = "LIVE"
        conflicting_payload = deepcopy(obs)
        conflicting_payload["payload"]["observedValue"] = "45 mm"
        invalid = base_envelope("channel.page_observation", {"externalListing": "L-JP"})

        report = contract.validate_batch(
            [obs, same_copy, other_connection, diff_data_class, conflicting_payload, invalid],
            ingested_at=INGESTED_AT,
        )
        self.assertEqual(report.accepted, 2)  # east + west connections both accepted independently
        self.assertEqual(report.deduplicated, 1)  # same_copy on east
        self.assertEqual(report.conflicted, 2)  # diff_data_class + conflicting_payload on east
        self.assertEqual(report.rejected, 1)
        self.assertEqual(report.total, 6)

    def test_enforces_payload_field_types_structures_and_window_order(self):
        cases = [
            ("catalog.variant", {"productRef": 123, "variantRef": True, "sku": [], "title": {}, "attributes": "bad"}),
            ("catalog.lot", {"variantRef": "B", "lotRef": "B2", "specDigest": "s", "effectiveFrom": "not-a-date", "sourceDocumentRef": "m"}),
            ("catalog.supply_window", {
                "storeRef": "US", "market": "US", "externalListing": "L-US", "activeLotRefs": ["B2"],
                "validFrom": "2026-12-12T10:00:00Z", "validTo": "2026-12-12T09:00:00Z", "timezone": "UTC",
            }),
            ("fulfillment.shipment", {"orderRef": "O1", "packageRef": "P1", "lineRefs": [], "status": "SHIPPED"}),
            ("fulfillment.return_refund", {"orderRef": "O1", "eventKind": "REFUND", "amount": "10.00", "currency": "USD", "itemCount": -3}),
            ("channel.submission_receipt", {"operationId": "op1", "externalListing": "L1", "location": {}, "targetRevision": "V2", "status": "ACCEPTED"}),
            ("support.message", {"threadRef": "T1", "messageRef": "M1", "direction": "INBOUND", "redactedText": "ok", "attachments": "not-a-list", "sentAt": "2026-12-12T09:00:00Z"}),
        ]
        for rtype, payload in cases:
            errs = contract.validate_envelope(base_envelope(rtype, payload), ingested_at=INGESTED_AT)
            self.assertTrue(errs, f"Expected validation error for {rtype}: {payload}")

    def test_odoo_sandbox_compose_binds_loopback_only_and_readme_down_command_requires_no_secret(self):
        compose = (ROOT / "compose.odoo.yaml").read_text(encoding="utf-8")
        ports = re.findall(r'-\s*"([^"]+:\d+)"', compose)
        self.assertTrue(ports, "Expected explicit port mappings in compose.odoo.yaml")
        for mapping in ports:
            self.assertTrue(mapping.startswith("127.0.0.1:"), f"Sandbox port must bind loopback only: {mapping}")
        self.assertNotIn("ai-ops-workbench", compose)
        self.assertNotIn("15432:", compose)
        self.assertNotIn("18080:", compose)

        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        self.assertIn("docker compose -p workbench-odoo-sandbox down -v", readme)
        self.assertNotIn("docker compose -f ops/sandbox/compose.odoo.yaml down -v", readme)

    def test_rejects_flat_unseparated_tenant_and_sensitive_keys_in_payload(self):
        base_msg = {
            "threadRef": "TH-1", "messageRef": "M-1", "direction": "INBOUND",
            "redactedText": "ok", "attachments": [], "sentAt": "2026-12-12T09:50:00+09:00",
        }
        for flat_tenant in ("merchantid", "MERCHANTID", "storeid", "tenantid"):
            errs = contract.validate_envelope(base_envelope("support.message", {**base_msg, flat_tenant: "m1"}), ingested_at=INGESTED_AT)
            self.assertIn("FORBIDDEN_TENANT_OVERRIDE", {e.code for e in errs}, flat_tenant)
        for flat_pii in (
            "phonenumber", "mobilenumber", "customermobile", "addressline1",
            "shippingaddress", "billingaddress", "customername", "creditcard", "accesskey",
        ):
            errs = contract.validate_envelope(base_envelope("support.message", {**base_msg, flat_pii: "x"}), ingested_at=INGESTED_AT)
            self.assertIn("SENSITIVE_FIELD", {e.code for e in errs}, flat_pii)
        # Normal controls must not be false-positived by compact substring checks
        normal_attrs = {
            "automobile": "sedan",
            "automobileType": "compact",
            "immobile": False,
            "cardboard": "double-wall",
            "headphone": "over-ear",
            "productName": "Cable Tray",
            "storeRef": "store-alias-1",
            "restoreId": "snap-1",
        }
        normal = base_envelope(
            "catalog.variant",
            {"productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T", "attributes": normal_attrs},
        )
        self.assertEqual(contract.validate_envelope(normal, ingested_at=INGESTED_AT), [])

    def test_batch_conflict_covers_locator_and_normalized_observed_at(self):
        obs = base_envelope(
            "channel.page_observation",
            {
                "externalListing": "L-JP",
                "location": {"kind": "IMAGE", "slot": "image-2"},
                "observedValue": "35 mm",
                "coverage": "CLEAR",
                "method": "FILE",
            },
        )
        same_instant_utc = deepcopy(obs)
        same_instant_utc["observedAt"] = "2026-12-12T01:00:00Z"  # equals 10:00+09:00
        diff_locator = deepcopy(obs)
        diff_locator["locator"] = "odoo://stock.lot/9999"
        diff_observed = deepcopy(obs)
        diff_observed["observedAt"] = "2026-12-12T10:00:01+09:00"

        report = contract.validate_batch([obs, same_instant_utc, diff_locator, diff_observed], ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, 1)
        self.assertEqual(report.deduplicated, 1)
        self.assertEqual(report.conflicted, 2)
        self.assertEqual(report.rejected, 0)

    def test_cli_handles_binary_non_utf8_file_and_api_rejects_non_string_or_tuple_nested_keys(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad_path = Path(tmp) / "invalid_utf8.bin"
            bad_path.write_bytes(b"\x80\x81\xff\xfe")
            proc = subprocess.run(
                [sys.executable, "-I", "-B", "-X", "utf8", str(ROOT / "contract.py"), str(bad_path)],
                capture_output=True, text=True,
            )
            self.assertEqual(proc.returncode, 2)
            self.assertNotIn("Traceback", proc.stderr)
            self.assertIn("utf-8", proc.stderr.lower())

        non_str_key = base_envelope(
            "catalog.variant",
            {"productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T", "attributes": {1: "a", "b": "c"}},
        )
        report = contract.validate_batch([non_str_key], ingested_at=INGESTED_AT)
        self.assertEqual(report.accepted, 0)
        self.assertEqual(report.rejected, 1)
        self.assertIn("INVALID_FIELD", {e.code for e in report.errors[0]})

        tuple_forbidden = base_envelope(
            "catalog.variant",
            {
                "productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T",
                "attributes": {"items": ({"merchantId": "evil", "email": "a@b.c"},)},
            },
        )
        codes = {e.code for e in contract.validate_envelope(tuple_forbidden, ingested_at=INGESTED_AT)}
        self.assertIn("FORBIDDEN_TENANT_OVERRIDE", codes)
        self.assertIn("SENSITIVE_FIELD", codes)

        tuple_non_str = base_envelope(
            "catalog.variant",
            {
                "productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T",
                "attributes": {"items": ({1: "a", "b": "c"},)},
            },
        )
        tuple_report = contract.validate_batch([tuple_non_str], ingested_at=INGESTED_AT)
        self.assertEqual(tuple_report.accepted, 0)
        self.assertEqual(tuple_report.rejected, 1)
        self.assertIn("INVALID_FIELD", {e.code for e in tuple_report.errors[0]})

        tuple_ok = base_envelope(
            "catalog.variant",
            {
                "productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T",
                "attributes": {"items": ({"color": "black"},)},
            },
        )
        self.assertEqual(contract.validate_envelope(tuple_ok, ingested_at=INGESTED_AT), [])

    def test_java_parity_for_extended_pii_tenant_keys_nul_nan_and_strict_iso8601(self):
        for forbidden_key in (
            "merchantIds", "storeIds", "tenantIds", "primaryMerchantId", "target_store_id",
            "ssn", "passport", "phones", "mobiles", "addresses", "bearer", "credential",
            "credentials", "customerphone", "buyerphone", "customeraddress", "buyeraddress",
            "sessionId", "authHeader", "userName", "1phone", "2card", "", "   ",
        ):
            self.assertTrue(contract.is_forbidden_payload_key(forbidden_key), forbidden_key)
        for safe_key in ("cardboard", "automobile", "headphone", "restoreId", "storeRef", "color"):
            self.assertFalse(contract.is_forbidden_payload_key(safe_key), safe_key)

        nul_and_nan = base_envelope(
            "catalog.variant",
            {"productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T", "attributes": {"note": "a\x00b", "w": float("nan")}},
        )
        codes = {e.code for e in contract.validate_envelope(nul_and_nan, ingested_at=INGESTED_AT)}
        self.assertIn("INVALID_FIELD", codes)

        for non_java_ts in ("2026-12-12 10:00:00+09:00", "2026-12-12T10:00:00+0900", " 2026-12-12T10:00:00+09:00 "):
            bad_ts = base_envelope(
                "catalog.variant",
                {"productRef": "C1", "variantRef": "B", "sku": "S1", "title": "T", "attributes": {}},
                observedAt=non_java_ts,
            )
            self.assertIn("INVALID_TIMESTAMP", {e.code for e in contract.validate_envelope(bad_ts, ingested_at=INGESTED_AT)}, non_java_ts)


if __name__ == "__main__":
    unittest.main()
