"""Offline unit tests for the read-only Odoo JSON-RPC sync adapter (zero network calls)."""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any
import unittest

import contract
import odoo_sync

RECEIVED_AT = datetime(2026, 12, 12, 16, 0, 0, tzinfo=timezone.utc)


def _mock_transport(fixtures: dict[str, list[dict[str, Any]]], *, auth_uid: Any = 7, fail_model: str | None = None):
    calls: list[dict[str, Any]] = []

    def transport(endpoint: str, body: dict[str, Any], timeout: float) -> dict[str, Any]:
        calls.append({"endpoint": endpoint, "body": body, "timeout": timeout})
        params = body["params"]
        service = params["service"]
        method = params["method"]
        args = params["args"]
        req_id = body["id"]
        if service == "common" and method == "authenticate":
            return {"jsonrpc": "2.0", "id": req_id, "result": auth_uid}
        if service == "object" and method == "execute_kw":
            model = args[3]
            if model == fail_model:
                return {"jsonrpc": "2.0", "id": req_id, "error": {"message": f"secret leak {args[2]}"}}
            return {"jsonrpc": "2.0", "id": req_id, "result": fixtures.get(model, [])}
        raise AssertionError(f"Unexpected RPC call: {service}.{method}")

    return transport, calls


class OdooSyncAdapterTest(unittest.TestCase):
    def test_sync_readonly_translates_all_four_models_into_valid_sandbox_envelopes(self):
        fixtures = {
            "product.product": [
                {
                    "id": 101,
                    "write_date": "2026-12-12 01:00:00",
                    "write_revision": 2,
                    "product_tmpl_code": "CABLE-01",
                    "variant_code": "B",
                    "default_code": "CABLE-01-B",
                    "name": "Under-Desk Cable Tray Model B",
                    "attributes": {
                        "color": "matte-black",
                        "cardboard": "double-wall",
                        "customerEmail": "buyer@example.com",
                        "billingStreet": "123 Hidden Ave",
                        "nested": {"merchantId": "evil", "contactFullName": "Jane", "thicknessMm": 32},
                    },
                }
            ],
            "stock.lot": [
                {
                    "id": 4021,
                    "write_date": "2026-12-12T10:00:00+09:00",
                    "write_revision": "2",
                    "name": "B2",
                    "variant_code": "B",
                    "x_spec_digest": "sha256:b2",
                    "x_effective_from": "2026-12-12 05:00:00",
                    "x_source_document_ref": "manual-b2#page-2",
                }
            ],
            "sale.order.line": [
                {
                    "id": 8801,
                    "write_date": "2026-12-12 02:00:00",
                    "write_revision": False,
                    "order_name": "JP-ORD-204",
                    "line_ref": "L1",
                    "store_ref": "JP-MAIN",
                    "market": "JP",
                    "sku": "CABLE-01-B",
                    "variant_code": "B",
                    "product_uom_qty": 2.0,
                    "date_order": "2026-12-01 01:00:00",
                    "price_subtotal_str": "7960",
                    "currency_code": "JPY",
                    "lot_proof": False,
                }
            ],
            "account.move": [
                {
                    "id": 7701,
                    "write_date": "2026-12-12 03:00:00",
                    "write_revision": 1,
                    "order_name": "US-ORD-301",
                    "event_kind": "PARTIAL_REFUND",
                    "amount_str": "12.50",
                    "currency_code": "USD",
                    "settlement_ref": "SET-1",
                    "item_count": 1,
                }
            ],
        }
        transport, calls = _mock_transport(fixtures)
        client = odoo_sync.OdooJsonRpcClient(
            base_url="http://127.0.0.1:18069",
            database="odoo_sandbox",
            username="readonly_sync",
            api_key="sandbox-key-only",
            transport=transport,
        )

        result = odoo_sync.sync_readonly(
            client,
            connection_id="conn-odoo-sandbox-01",
            data_class="SANDBOX",
            received_at=RECEIVED_AT,
            ingested_at=RECEIVED_AT,
        )

        self.assertEqual(len(result.normalization_errors), 0)
        self.assertEqual(len(result.envelopes), 4)
        self.assertEqual(result.report.accepted, 4)
        self.assertEqual(result.report.deduplicated, 0)
        self.assertEqual(result.report.conflicted, 0)
        self.assertEqual(result.report.rejected, 0)

        # Every emitted envelope is tagged SANDBOX and strips PII/tenant keys while preserving safe controls.
        by_type = {env["recordType"]: env for env in result.envelopes}
        self.assertEqual(set(by_type.keys()), {
            "catalog.variant", "catalog.lot", "fulfillment.order_line", "fulfillment.return_refund",
        })
        for env in result.envelopes:
            self.assertEqual(env["dataClass"], "SANDBOX")
            self.assertEqual(env["sourceSystem"], "odoo-sandbox")

        attrs = by_type["catalog.variant"]["payload"]["attributes"]
        self.assertEqual(attrs["color"], "matte-black")
        self.assertEqual(attrs["cardboard"], "double-wall")
        self.assertNotIn("customerEmail", attrs)
        self.assertNotIn("billingStreet", attrs)
        self.assertNotIn("merchantId", attrs["nested"])
        self.assertNotIn("contactFullName", attrs["nested"])
        self.assertEqual(attrs["nested"]["thicknessMm"], 32)

        # Order line must coerce integer float 2.0 -> 2 and never infer lotProof from date_order.
        order_payload = by_type["fulfillment.order_line"]["payload"]
        self.assertEqual(order_payload["quantity"], 2)
        self.assertNotIn("lotProof", order_payload)
        self.assertEqual(order_payload["orderedAt"], "2026-12-01T01:00:00Z")

        # Verify only 1 authenticate + 4 search_read calls occurred.
        self.assertEqual(len(calls), 5)
        self.assertEqual(calls[0]["body"]["params"]["method"], "authenticate")
        for rpc in calls[1:]:
            self.assertEqual(rpc["body"]["params"]["args"][4], "search_read")

    def test_blocks_any_non_read_only_rpc_or_unwhitelisted_model(self):
        transport, _ = _mock_transport({})
        client = odoo_sync.OdooJsonRpcClient(
            base_url="http://127.0.0.1:18069",
            database="odoo_sandbox",
            username="readonly_sync",
            api_key="k",
            transport=transport,
        )
        for bad_method in ("create", "write", "unlink", "action_confirm", "read"):
            with self.assertRaises(odoo_sync.ReadOnlyViolationError):
                client.call_jsonrpc("object", "execute_kw", ["db", 1, "k", "product.product", bad_method, []])
        for bad_model in ("res.users", "ir.config_parameter", "account.payment"):
            with self.assertRaises(odoo_sync.ReadOnlyViolationError):
                client.search_read(bad_model)
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("db", "drop", ["odoo_sandbox"])
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("common", "login", ["db", "u", "p"])

    def test_url_guard_enforces_loopback_default_and_blocks_insecure_or_private_remote_urls(self):
        self.assertEqual(odoo_sync.validate_base_url("http://127.0.0.1:18069/"), "http://127.0.0.1:18069")
        self.assertEqual(odoo_sync.validate_base_url("http://localhost:18069"), "http://localhost:18069")
        self.assertEqual(
            odoo_sync.validate_base_url("https://odoo.example.com", allow_remote_https=True),
            "https://odoo.example.com",
        )

        for bad_url in (
            "http://10.0.0.5:8069",
            "http://odoo.example.com",
            "https://odoo.example.com",  # rejected without allow_remote_https=True
            "http://user:pass@127.0.0.1:18069",
            "http://127.0.0.1:18069?debug=1",
            "http://127.0.0.1:18069#frag",
            "file:///etc/passwd",
            "http://127.0.0.1:18069\r\nX-Injected: 1",
        ):
            with self.assertRaises(ValueError, msg=bad_url):
                odoo_sync.validate_base_url(bad_url)

        for bad_remote in ("http://odoo.example.com", "https://169.254.169.254", "https://10.0.0.8"):
            with self.assertRaises(ValueError, msg=bad_remote):
                odoo_sync.validate_base_url(bad_remote, allow_remote_https=True)

    def test_enforces_blank_lot_missing_currency_bool_quantity_isolation_and_secret_redaction(self):
        fixtures = {
            "stock.lot": [
                {
                    "id": 4022, "name": "   ", "variant_code": "B",
                    "x_spec_digest": "sha256:b2", "x_effective_from": "2026-12-12 00:00:00",
                    "x_source_document_ref": "manual-b2",
                },
                {
                    "id": 4023, "name": "B3", "variant_code": "B",
                    "x_spec_digest": "sha256:b3", "x_effective_from": "2026-12-12 00:00:00",
                    "x_source_document_ref": "manual-b3",
                },
            ],
            "sale.order.line": [
                {
                    "id": 9001, "order_name": "O1", "line_ref": "L1", "store_ref": "JP-1",
                    "market": "JP", "sku": "S1", "variant_code": "B", "product_uom_qty": True,
                    "date_order": "2026-12-01 01:00:00", "price_subtotal_str": "100", "currency_code": "JPY",
                },
                {
                    "id": 9002, "order_name": "O2", "line_ref": "L1", "store_ref": "JP-1",
                    "market": "JP", "sku": "S1", "variant_code": "B", "product_uom_qty": 1,
                    "date_order": "2026-12-01 01:00:00", "price_subtotal_str": "100", "currency_code": False,
                },
            ],
            "account.move": [
                {
                    "id": 7702, "order_name": "US-1", "event_kind": "REFUND",
                    "amount_str": "10.00", "currency_code": "USD", "item_count": -2,
                },
                {
                    "id": 7703, "order_name": "US-2", "event_kind": "REFUND",
                    "amount_str": "10.00", "currency_code": "USD", "item_count": False, "settlement_ref": False,
                },
            ],
        }
        transport, _ = _mock_transport(fixtures)
        client = odoo_sync.OdooJsonRpcClient(
            base_url="http://127.0.0.1:18069",
            database="odoo_sandbox",
            username="readonly_sync",
            api_key="super-secret-api-key",
            transport=transport,
        )
        result = odoo_sync.sync_readonly(
            client,
            connection_id="conn-odoo-sandbox-01",
            received_at=RECEIVED_AT,
            ingested_at=RECEIVED_AT,
        )
        # 4 malformed rows isolated into normalization_errors; 2 valid siblings still pass contract validation!
        self.assertEqual(len(result.normalization_errors), 4)
        self.assertEqual(len(result.envelopes), 2)
        self.assertEqual(result.report.accepted, 2)
        self.assertEqual(result.report.rejected, 0)
        self.assertNotIn("itemCount", result.envelopes[1]["payload"])
        self.assertNotIn("settlementRef", result.envelopes[1]["payload"])

        # Secret redaction on RPC errors.
        err_transport, _ = _mock_transport({}, fail_model="product.product")
        err_client = odoo_sync.OdooJsonRpcClient(
            base_url="http://127.0.0.1:18069",
            database="odoo_sandbox",
            username="readonly_sync",
            api_key="super-secret-api-key",
            transport=err_transport,
        )
        with self.assertRaises(odoo_sync.OdooTransportError) as ctx:
            err_client.search_read("product.product")
        self.assertNotIn("super-secret-api-key", str(ctx.exception))
        self.assertIn("[REDACTED]", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
