"""Offline unit tests for the read-only Odoo JSON-RPC sync adapter (zero network calls)."""

from __future__ import annotations

from datetime import datetime, timezone
import io
import json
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
    @staticmethod
    def _samples():
        return {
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

    def test_sync_readonly_translates_all_four_models_into_valid_sandbox_envelopes(self):
        transport, calls = _mock_transport(self._samples())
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

    def _rows(self, *sizes):
        return {
            model: [dict(sample[0], id=i + 1, write_date="2020-01-01 00:00:00") for i in range(size)]
            for (model, sample), size in zip(self._samples().items(), sizes, strict=True)
        }

    @staticmethod
    def _report(start, size, overrides=None):
        overrides = overrides or {}
        results = []
        for i in range(start, start + size):
            status = overrides.get(i, "ACCEPTED")
            results.append({
                "status": status,
                "envelopeId": None if status == "REJECTED" else f"aaaaaaaa-0000-4000-8000-{i + 1:012x}",
                "conflictId": f"bbbbbbbb-0000-4000-8000-{i + 1:012x}" if status == "CONFLICTED" else None,
            })
        return {
            **{key: sum(item["status"] == key.upper() for item in results)
               for key in ("accepted", "deduplicated", "conflicted", "rejected")},
            "results": results,
        }

    def _push_cli(self, rows, replies, *, limit=None):
        transport, reads = _mock_transport(rows)
        env = {"ODOO_API_KEY": "fixture-key", "WORKBENCH_API_TOKEN": "fixture-token"}
        store_id = "22222222-2222-2222-2222-222222222222"
        object_id = "55555555-5555-5555-5555-555555555555"
        argv = [
            "--db", "sandbox", "--user", "reader", "--connection-id", "conn-fixture",
            "--push-url", "http://127.0.0.1:18080", "--workspace", "CASE", "--timeout", "7",
            "--store-id", store_id, "--object-id", object_id,
        ]
        if limit is not None:
            argv.extend(["--limit", str(limit)])
        with (
            mock.patch.dict(os.environ, env, clear=True),
            mock.patch.object(odoo_sync, "_default_urllib_transport", transport),
            mock.patch.object(odoo_sync, "_default_workbench_push_transport", side_effect=replies) as send,
            mock.patch("sys.stdout", new=io.StringIO()) as out,
            mock.patch("sys.stderr", new=io.StringIO()) as err,
        ):
            rc = odoo_sync.main(argv)
        self.assertNotIn("fixture-token", out.getvalue() + err.getvalue())
        self.assertEqual([r["body"]["params"]["args"][-1]["limit"] for r in reads[1:]], [limit or 200] * 4)
        batches = []
        for call in send.call_args_list:
            endpoint, payload, token, timeout = call.args
            self.assertEqual(endpoint, "http://127.0.0.1:18080/api/v1/connectors/ingest")
            self.assertEqual((token, timeout), ("fixture-token", 7))
            self.assertEqual((payload["storeId"], payload["workspace"], payload["objectId"]), (store_id, "CASE", object_id))
            batches.append([item["sourceEventId"] for item in payload["envelopes"]])
        return rc, batches, json.loads(out.getvalue()) if out.getvalue() else None, err.getvalue()

    def test_push_cli_preserves_order_and_checks_empty_scope(self):
        for sizes, expected in (
            ((0, 0, 0, 0), [0]), ((1, 2, 1, 2), [6]), ((200, 200, 100, 0), [500]),
            ((200, 200, 100, 1), [500, 1]), ((200, 200, 200, 200), [500, 300]),
        ):
            with self.subTest(sizes=sizes):
                rows = self._rows(*sizes)
                replies = [self._report(i * 500, size) for i, size in enumerate(expected)]
                rc, batches, report, err = self._push_cli(rows, replies)
                self.assertEqual(rc, 0, err)
                self.assertEqual(list(map(len, batches)), expected)
                self.assertEqual([event for batch in batches for event in batch],
                                 [f"{model}:{row['id']}" for model, items in rows.items() for row in items])
                self.assertEqual(report, self._report(0, sum(sizes)))

    def test_push_cli_validates_duplicates_and_conflicts_before_splitting(self):
        rows = self._rows(200, 200, 200, 200)
        lines = rows["sale.order.line"]
        lines[100] = dict(lines[99])
        lines[101] = dict(lines[99], product_uom_qty=3)
        outcomes = {500: "DEDUPLICATED"}
        first, last = self._report(0, 500), self._report(500, 299, outcomes)
        expected = self._report(0, 799, outcomes)
        last["results"][0]["envelopeId"] = first["results"][-1]["envelopeId"]
        expected["results"][500]["envelopeId"] = expected["results"][499]["envelopeId"]
        rc, batches, report, err = self._push_cli(rows, [first, last])
        self.assertEqual(rc, 1, err)
        self.assertIn("REVISION_CONFLICT", err)
        self.assertEqual(batches[0][-1], batches[1][0])
        self.assertEqual(batches[1][1], "sale.order.line:103")
        self.assertEqual(report, expected)

    def test_push_cli_aggregates_item_failures_and_keeps_valid_siblings(self):
        outcomes = {0: "REJECTED", 499: "DEDUPLICATED", 500: "CONFLICTED", 799: "REJECTED"}
        replies = [self._report(0, 500, outcomes), self._report(500, 300, outcomes)]
        rc, batches, report, err = self._push_cli(self._rows(200, 200, 200, 200), replies)
        self.assertEqual(rc, 1, err)
        self.assertEqual(list(map(len, batches)), [500, 300])
        self.assertEqual(report, self._report(0, 800, outcomes))

    def test_push_cli_allows_repeated_references_for_the_same_event_revision(self):
        for status, expected_code in (("DEDUPLICATED", 0), ("CONFLICTED", 1)):
            with self.subTest(status=status):
                rows = self._rows(200, 200, 101, 0)
                lines = rows["sale.order.line"]
                overrides = {401: status, 500: status}
                first = self._report(0, 500, overrides)
                last = self._report(500, 1, overrides)
                if status == "DEDUPLICATED":
                    lines[1] = dict(lines[0])
                    first["results"][401]["envelopeId"] = first["results"][400]["envelopeId"]
                lines[100] = dict(lines[1])
                last["results"][0]["envelopeId"] = first["results"][401]["envelopeId"].upper()
                rc, batches, report, err = self._push_cli(rows, [first, last])
                self.assertEqual(rc, expected_code, err)
                self.assertEqual(list(map(len, batches)), [500, 1])
                self.assertEqual(batches[0][401], batches[1][0])
                self.assertEqual(report[status.lower()], 2)
                self.assertEqual(report["results"], first["results"] + last["results"])

    def test_push_cli_stops_on_replayed_dedup_receipt_in_final_or_middle_batch(self):
        for limit in (250, 300):
            with self.subTest(limit=limit):
                rows = self._rows(limit, limit, limit, limit)
                rows["sale.order.line"][0]["product_uom_qty"] = 3
                total = 4 * limit
                statuses = dict.fromkeys(range(total), "DEDUPLICATED")
                statuses[2 * limit] = "CONFLICTED"
                first, second = self._report(0, 500, statuses), self._report(500, 500, statuses)
                tail = [self._report(1000, 200, statuses)] if total > 1000 else []
                rc, batches, report, err = self._push_cli(rows, [first, second, *tail], limit=limit)
                self.assertEqual(rc, 1, err)
                self.assertEqual(report, self._report(0, total, statuses))
                self.assertEqual(list(map(len, batches)), [500, 500, 200] if tail else [500, 500])

                rc, batches, report, err = self._push_cli(rows, [first, first, *tail], limit=limit)
                self.assertEqual(rc, 2, err)
                self.assertEqual(list(map(len, batches)), [500, 500])
                self.assertEqual(report, {"complete": False, "confirmed": first, "unknown": 500, "notSent": total - 1000})
                self.assertIn(f"confirmed=500 unknown=500 not_sent={total - 1000}", err)

    def test_push_cli_distinguishes_revisions_and_statuses_within_a_batch(self):
        rows = self._rows(2, 0, 0, 0)
        products = rows["product.product"]
        products[1] = dict(products[0], write_revision=3)
        for left, right in (("DEDUPLICATED", "DEDUPLICATED"), ("CONFLICTED", "CONFLICTED"),
                            ("DEDUPLICATED", "CONFLICTED"), ("CONFLICTED", "ACCEPTED"), ("ACCEPTED", "DEDUPLICATED")):
            with self.subTest(left=left, right=right):
                reply = self._report(0, 2, {0: left, 1: right})
                rc, batches, report, err = self._push_cli(rows, [reply])
                self.assertEqual(rc, 1 if "CONFLICTED" in (left, right) else 0, err)
                self.assertEqual(report, reply)
                self.assertEqual(batches[0][0], batches[0][1])
                reply["results"][1]["envelopeId"] = reply["results"][0]["envelopeId"].upper()
                rc, batches, report, err = self._push_cli(rows, [reply])
                self.assertEqual(rc, 2, err)
                self.assertIsNone(report)
                self.assertIn("confirmed=0 unknown=2 not_sent=0", err)

    def test_push_cli_rejects_changed_id_or_new_insert_for_known_event(self):
        rows = self._rows(200, 200, 101, 0)
        lines = rows["sale.order.line"]
        lines[100] = dict(lines[99])
        for left, right in (("DEDUPLICATED", "DEDUPLICATED"), ("CONFLICTED", "CONFLICTED"),
                            ("ACCEPTED", "ACCEPTED"), ("DEDUPLICATED", "ACCEPTED")):
            with self.subTest(left=left, right=right):
                first = self._report(0, 500, {499: left})
                last = self._report(500, 1, {500: right})
                if left == "DEDUPLICATED" and right == "ACCEPTED":
                    last["results"][0]["envelopeId"] = first["results"][-1]["envelopeId"]
                rc, batches, report, err = self._push_cli(rows, [first, last])
                self.assertEqual(rc, 2, err)
                self.assertEqual(batches[0][-1], batches[1][0])
                self.assertEqual(report, {"complete": False, "confirmed": first, "unknown": 1, "notSent": 0})

    def test_push_cli_requires_valid_ids_for_existing_records(self):
        for status in ("DEDUPLICATED", "CONFLICTED"):
            for invalid in (None, "not-a-uuid"):
                with self.subTest(status=status, invalid=invalid):
                    reply = self._report(0, 1, {0: status})
                    reply["results"][0]["envelopeId"] = invalid
                    rc, batches, report, err = self._push_cli(self._rows(1, 0, 0, 0), [reply])
                    self.assertEqual(rc, 2, err)
                    self.assertIsNone(report)
                    self.assertIn("confirmed=0 unknown=1 not_sent=0", err)

    def test_push_cli_rejects_missing_invalid_or_repeated_new_ids_in_one_batch(self):
        first_id = self._report(0, 1)["results"][0]["envelopeId"]
        for fields in ({}, {"envelopeId": None}, {"envelopeId": ""}, {"envelopeId": 7},
                       {"envelopeId": "invalid"}, {"envelopeId": first_id}, {"envelopeId": first_id.upper()}):
            with self.subTest(fields=fields):
                reply = self._report(0, 2)
                reply["results"][1] = {"status": "ACCEPTED", **fields}
                rc, batches, report, err = self._push_cli(self._rows(2, 0, 0, 0), [reply])
                self.assertEqual(rc, 2, err)
                self.assertEqual(list(map(len, batches)), [2])
                self.assertIsNone(report)
                self.assertIn("confirmed=0 unknown=2 not_sent=0", err)

    def test_push_cli_stops_on_replayed_middle_or_final_receipt(self):
        for limit in (250, 300):
            with self.subTest(limit=limit):
                rows = self._rows(limit, limit, limit, limit)
                total = 4 * limit
                first = self._report(0, 500)
                tail = [self._report(1000, total - 1000)] if total > 1000 else []
                rc, batches, report, err = self._push_cli(rows, [first, self._report(500, 500), *tail], limit=limit)
                self.assertEqual(rc, 0, err)
                self.assertEqual(list(map(len, batches)), [500, 500, 200] if tail else [500, 500])
                self.assertEqual(report, self._report(0, total))

                rc, batches, report, err = self._push_cli(rows, [first, self._report(0, 500), *tail], limit=limit)
                self.assertEqual(rc, 2, err)
                self.assertEqual(list(map(len, batches)), [500, 500])
                self.assertEqual(report, {"complete": False, "confirmed": first, "unknown": 500, "notSent": total - 1000})
                self.assertIn(f"confirmed=500 unknown=500 not_sent={total - 1000}", err)

    def test_push_cli_stops_on_unknown_batch_and_preserves_only_confirmed_results(self):
        first = self._report(0, 500, {1: "DEDUPLICATED"})
        reused = self._report(500, 500)
        reused["results"][-1]["envelopeId"] = first["results"][0]["envelopeId"].upper()
        wrong_reference = self._report(500, 500, {999: "CONFLICTED"})
        wrong_reference["results"][-1]["envelopeId"] = first["results"][1]["envelopeId"]
        missing = self._report(500, 500)
        del missing["results"][-1]["envelopeId"]
        for reason, second in (
            ("transport", odoo_sync.OdooTransportError("failed fixture-token")),
            ("short", self._report(500, 499)),
            ("inconsistent", dict(self._report(500, 500), accepted=499, rejected=1)),
            ("one reused ID", reused),
            ("conflict refers to a different deduplicated event", wrong_reference),
            ("one missing ID", missing),
        ):
            with self.subTest(reason=reason):
                replies = [first, second, self._report(1000, 200)]
                rc, batches, report, err = self._push_cli(self._rows(300, 300, 300, 300), replies, limit=300)
                self.assertEqual(rc, 2, err)
                self.assertEqual(list(map(len, batches)), [500, 500])
                self.assertIn("confirmed=500 unknown=500 not_sent=200", err)
                self.assertEqual(report, {"complete": False, "confirmed": first, "unknown": 500, "notSent": 200})

    def test_push_cli_never_treats_missing_or_invalid_receipts_as_success(self):
        good = self._report(0, 1)
        for response in ({}, dict(good, accepted=True), dict(good, results=[{"status": "UNKNOWN"}]),
                         dict(good, results=[None]), dict(good, results=[])):
            with self.subTest(response=response):
                rc, batches, report, err = self._push_cli(self._rows(1, 0, 0, 0), [response])
                self.assertEqual(rc, 2, err)
                self.assertEqual(len(batches), 1)
                self.assertIsNone(report)
                self.assertIn("confirmed=0 unknown=1 not_sent=0", err)

    def test_low_level_push_still_refuses_501_before_transport(self):
        send = mock.Mock()
        with self.assertRaisesRegex(ValueError, "501 exceeds maximum 500"):
            odoo_sync.push_envelopes(
                [{}] * 501, push_url="http://127.0.0.1:18080", api_token="fixture-token",
                store_id="22222222-2222-2222-2222-222222222222", workspace="PRODUCT",
                object_id="55555555-5555-5555-5555-555555555555", transport=send,
            )
        send.assert_not_called()


if __name__ == "__main__":
    unittest.main()
