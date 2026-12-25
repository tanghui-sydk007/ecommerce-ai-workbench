"""Offline unit tests for the read-only Odoo JSON-RPC sync adapter (zero network calls)."""

from __future__ import annotations

from datetime import datetime, timezone
import io
import os
import socket
from typing import Any
import unittest
from unittest import mock
import urllib.request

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
                    "write_date": "2026-12-12 01:00:00.500000",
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
                        "ssn": "123-45-6789",
                        "sessionId": "sess-1",
                        "userName": "alice",
                        "1phone": "555-0100",
                        "primaryMerchantId": "evil",
                        "merchantIds": ["evil"],
                        "   ": "blank-key",
                        "nested": {"merchantId": "evil", "contactFullName": "Jane", "passport": "P1", "thicknessMm": 32},
                    },
                }
            ],
            "stock.lot": [
                {
                    "id": 4021,
                    "write_date": "2026-12-12 10:00:00+09:00",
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

        by_type = {env["recordType"]: env for env in result.envelopes}
        self.assertEqual(set(by_type.keys()), {
            "catalog.variant", "catalog.lot", "fulfillment.order_line", "fulfillment.return_refund",
        })
        for env in result.envelopes:
            self.assertEqual(env["dataClass"], "SANDBOX")
            self.assertEqual(env["sourceSystem"], "odoo-sandbox")

        # Strict canonical ISO-8601 output (fractional trailing zeros stripped; Postgres space replaced with T).
        self.assertEqual(by_type["catalog.variant"]["observedAt"], "2026-12-12T01:00:00.5Z")
        self.assertEqual(by_type["catalog.lot"]["observedAt"], "2026-12-12T10:00:00+09:00")

        attrs = by_type["catalog.variant"]["payload"]["attributes"]
        self.assertEqual(attrs["color"], "matte-black")
        self.assertEqual(attrs["cardboard"], "double-wall")
        for forbidden in (
            "customerEmail", "billingStreet", "ssn", "sessionId", "userName",
            "1phone", "primaryMerchantId", "merchantIds", "   ",
        ):
            self.assertNotIn(forbidden, attrs)
        self.assertEqual(attrs["nested"], {"thicknessMm": 32})

        # Order line coerces 2.0 -> 2 and never infers lotProof from date_order.
        order_payload = by_type["fulfillment.order_line"]["payload"]
        self.assertEqual(order_payload["quantity"], 2)
        self.assertNotIn("lotProof", order_payload)
        self.assertEqual(order_payload["orderedAt"], "2026-12-01T01:00:00Z")

        # Verify only 1 authenticate + 4 search_read calls occurred.
        self.assertEqual(len(calls), 5)
        self.assertEqual(calls[0]["body"]["params"]["method"], "authenticate")
        for rpc in calls[1:]:
            self.assertEqual(rpc["body"]["params"]["args"][4], "search_read")

    def test_blocks_any_non_read_only_rpc_unwhitelisted_model_field_or_live_stamping(self):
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
        # Unhashable model / non-list args raise ReadOnlyViolationError instead of TypeError.
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("object", "execute_kw", ["db", 1, "k", ["unhashable"], "search_read", []])
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("object", "execute_kw", "not-a-list")  # type: ignore[arg-type]
        # Empty or non-whitelisted fields in search_read are rejected.
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.search_read("product.product", fields=())
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.search_read("product.product", fields=("id", "email"))
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("db", "drop", ["odoo_sandbox"])
        with self.assertRaises(odoo_sync.ReadOnlyViolationError):
            client.call_jsonrpc("common", "login", ["db", "u", "p"])

        # Sandbox sync refuses stamping odoo-sandbox records as LIVE or DEMO.
        for bad_dc in ("LIVE", "DEMO", "PRODUCTION"):
            with self.assertRaises(ValueError, msg=bad_dc):
                odoo_sync.sync_readonly(client, connection_id="conn-odoo-sandbox-01", data_class=bad_dc)

    def test_url_ssrf_proxy_redirect_dns_and_response_size_guards(self):
        self.assertEqual(odoo_sync.validate_base_url("http://127.0.0.1:18069/"), "http://127.0.0.1:18069")
        self.assertEqual(odoo_sync.validate_base_url("http://localhost:18069"), "http://localhost:18069")
        self.assertEqual(
            odoo_sync.validate_base_url("https://odoo.example.com", allow_remote_https=True),
            "https://odoo.example.com",
        )

        for bad_url in (
            "http://10.0.0.5:8069",
            "http://odoo.example.com",
            "https://odoo.example.com",
            "http://user:pass@127.0.0.1:18069",
            "http://127.0.0.1:18069?debug=1",
            "http://127.0.0.1:18069#frag",
            "file:///etc/passwd",
            "http://127.0.0.1:18069\r\nX-Injected: 1",
            "http://127.0.0.1\t:18069",
            "http://127.0.0.1:18069/foo\x1fbar",
            "http://2130706433:18069",
            "http://0177.0.0.1:18069",
        ):
            with self.assertRaises(ValueError, msg=bad_url):
                odoo_sync.validate_base_url(bad_url)

        for bad_remote in (
            "http://odoo.example.com",
            "https://169.254.169.254",
            "https://10.0.0.8",
            "https://100.64.0.1",
            "https://100.100.100.200",
            "https://[::ffff:100.100.100.200]",
            "https://[::ffff:169.254.169.254]",
            "https://2130706433",
        ):
            with self.assertRaises(ValueError, msg=bad_remote):
                odoo_sync.validate_base_url(bad_remote, allow_remote_https=True)

        # Ambient HTTP_PROXY/HTTPS_PROXY must NEVER activate any ProxyHandler on the direct opener.
        with mock.patch.dict(os.environ, {"HTTP_PROXY": "http://192.0.2.1:8080", "HTTPS_PROXY": "http://192.0.2.1:8080"}):
            opener = odoo_sync._build_direct_opener()
            active_proxies = [h for h in opener.handlers if isinstance(h, urllib.request.ProxyHandler) and h.proxies]
            self.assertEqual(active_proxies, [])
            self.assertTrue(any(isinstance(h, odoo_sync._PinnedHTTPHandler) for h in opener.handlers))
            self.assertTrue(any(isinstance(h, odoo_sync._PinnedHTTPSHandler) for h in opener.handlers))

        # DNS resolution guard blocks CGNAT/IMDS/private/IPv4-mapped IPv6 answers.
        for bad_ip in ("100.100.100.200", "100.64.0.1", "169.254.169.254", "10.0.0.1", "::ffff:100.100.100.200"):
            with mock.patch.object(
                socket, "getaddrinfo",
                return_value=[(socket.AF_INET6 if ":" in bad_ip else socket.AF_INET, socket.SOCK_STREAM, 6, "", (bad_ip, 443))],
            ):
                with self.assertRaises(odoo_sync.OdooTransportError, msg=bad_ip):
                    odoo_sync._resolve_verified_ip("odoo.example.com", 443, require_public=True)

        # Redirect handler blocks 301/302/307/308 redirects.
        handler = odoo_sync._NoRedirectHandler()
        for code in (301, 302, 307, 308):
            with self.assertRaises(odoo_sync.OdooTransportError):
                handler.redirect_request(None, None, code, "Moved", {}, "https://evil.example/jsonrpc")

        # Oversized (> MAX_RESPONSE_BYTES) HTTP response is rejected.
        class _FakeOversizedResponse:
            status = 200
            def read(self, n: int = -1) -> bytes:
                return b"x" * (odoo_sync.MAX_RESPONSE_BYTES + 1)
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False

        fake_opener = mock.Mock()
        fake_opener.open.return_value = _FakeOversizedResponse()
        with mock.patch.object(odoo_sync, "_build_direct_opener", return_value=fake_opener):
            with self.assertRaises(odoo_sync.OdooTransportError):
                odoo_sync._default_urllib_transport("http://127.0.0.1:18069/jsonrpc", {"id": 1}, 5.0)

    def test_isolates_invalid_dates_nul_nan_bad_contract_rows_and_redacts_secrets(self):
        fixtures = {
            "product.product": [
                {
                    "id": 102, "write_date": "2026-02-30 12:00:00",  # impossible calendar date
                    "product_tmpl_code": "C1", "variant_code": "B", "default_code": "S1", "name": "Bad Date",
                },
                {
                    "id": 103, "write_date": "2026-12-12 01:00:00",
                    "product_tmpl_code": "C1", "variant_code": "B", "default_code": "S1", "name": "Nul\x00Name",
                },
                {
                    "id": 104, "write_date": "2026-12-12 01:00:00",
                    "product_tmpl_code": "C1", "variant_code": "B", "default_code": "S1", "name": "NaN Attr",
                    "attributes": {"weight": float("nan")},
                },
            ],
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
                {
                    # Passes normalization, fails contract JPY decimal precision -> excluded from result.envelopes!
                    "id": 9003, "order_name": "O3", "line_ref": "L1", "store_ref": "JP-1",
                    "market": "JP", "sku": "S1", "variant_code": "B", "product_uom_qty": 1,
                    "date_order": "2026-12-01 01:00:00", "price_subtotal_str": "3980.50", "currency_code": "JPY",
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
        # 7 normalization errors isolated; 1 contract-rejected JPY decimal row excluded from result.envelopes;
        # 2 valid siblings pass and remain in result.envelopes.
        self.assertEqual(len(result.normalization_errors), 7)
        self.assertEqual(result.report.accepted, 2)
        self.assertEqual(result.report.rejected, 1)
        self.assertEqual(len(result.envelopes), 2)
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

        # CLI missing ODOO_API_KEY exits 2 without traceback.
        with mock.patch.dict(os.environ, {}, clear=True), mock.patch("sys.stderr", new=io.StringIO()) as err_buf:
            rc = odoo_sync.main(["--db", "odoo_sandbox", "--user", "ro", "--connection-id", "conn-odoo-01"])
        self.assertEqual(rc, 2)
        self.assertIn("ODOO_API_KEY", err_buf.getvalue())

    def test_push_envelopes_validates_scope_ssrf_redacts_token_and_cli_enforces_env_token(self):
        captured: list[dict[str, Any]] = []

        def fake_push(endpoint: str, payload: dict[str, Any], token: str, timeout: float) -> dict[str, Any]:
            captured.append({"endpoint": endpoint, "payload": payload, "token": token, "timeout": timeout})
            return {"accepted": len(payload["envelopes"]), "deduplicated": 0, "conflicted": 0, "rejected": 0, "results": []}

        store_id = "22222222-2222-2222-2222-222222222222"
        obj_id = "55555555-5555-5555-5555-555555555555"
        res = odoo_sync.push_envelopes(
            [{"recordType": "catalog.lot"}],
            push_url="http://127.0.0.1:18080/",
            api_token="wb_live_secret_tok",
            store_id=store_id,
            workspace="PRODUCT",
            object_id=obj_id,
            transport=fake_push,
        )
        self.assertEqual(res["accepted"], 1)
        self.assertEqual(captured[0]["endpoint"], "http://127.0.0.1:18080/api/v1/connectors/ingest")
        self.assertEqual(captured[0]["token"], "wb_live_secret_tok")
        self.assertEqual(captured[0]["payload"]["storeId"], store_id)
        self.assertEqual(captured[0]["payload"]["workspace"], "PRODUCT")
        self.assertEqual(captured[0]["payload"]["objectId"], obj_id)

        # SSRF / bad UUID / bad workspace / control char in token all rejected before transport.
        with self.assertRaises(ValueError):
            odoo_sync.push_envelopes([], push_url="http://10.0.0.1:18080", api_token="t", store_id=store_id, workspace="PRODUCT", object_id=obj_id, transport=fake_push)
        with self.assertRaises(ValueError):
            odoo_sync.push_envelopes([], push_url="http://127.0.0.1:18080", api_token="t", store_id="bad-uuid", workspace="PRODUCT", object_id=obj_id, transport=fake_push)
        with self.assertRaises(ValueError):
            odoo_sync.push_envelopes([], push_url="http://127.0.0.1:18080", api_token="t\r\nX: 1", store_id=store_id, workspace="PRODUCT", object_id=obj_id, transport=fake_push)

        # Error message redacts Bearer token.
        def failing_push(endpoint: str, payload: dict[str, Any], token: str, timeout: float) -> dict[str, Any]:
            raise odoo_sync.OdooTransportError(f"failed with {token}")

        with self.assertRaises(odoo_sync.OdooTransportError) as ctx:
            odoo_sync.push_envelopes([], push_url="http://127.0.0.1:18080", api_token="wb_secret_redact_me",
                                     store_id=store_id, workspace="PRODUCT", object_id=obj_id, transport=failing_push)
        self.assertNotIn("wb_secret_redact_me", str(ctx.exception))
        self.assertIn("[REDACTED]", str(ctx.exception))

        # CLI --push-url without WORKBENCH_API_TOKEN exits 2.
        with mock.patch.dict(os.environ, {"ODOO_API_KEY": "k"}, clear=True), mock.patch("sys.stderr", new=io.StringIO()) as err_buf:
            rc = odoo_sync.main([
                "--db", "odoo_sandbox", "--user", "ro", "--connection-id", "conn-odoo-01",
                "--push-url", "http://127.0.0.1:18080", "--store-id", store_id, "--object-id", obj_id,
            ])
        self.assertEqual(rc, 2)
        self.assertIn("WORKBENCH_API_TOKEN", err_buf.getvalue())


if __name__ == "__main__":
    unittest.main()
