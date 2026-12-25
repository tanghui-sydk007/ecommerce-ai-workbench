from contextlib import contextmanager
import json
from pathlib import Path
import unittest
from unittest.mock import patch

import foundation


class FoundationSmokeTest(unittest.TestCase):
    def test_verify_exercises_auth_rbac_ai_connector_and_logout_without_leaking_secrets(self):
        captured_runtime = {}
        granted = {"active": False}
        logged_out = {"admin": False}
        calls = []

        @contextmanager
        def fake_running(jar, java, runtime):
            captured_runtime.update(runtime)
            yield 19999

        def fake_request(method, path, payload, headers):
            calls.append((method, path.partition("?")[0]))
            auth = headers.get("Authorization")
            body = json.loads(payload) if payload else None
            merchant = captured_runtime["WORKBENCH_FOUNDATION_MERCHANT_ID"]
            admin_id = captured_runtime["WORKBENCH_FOUNDATION_ADMIN_ID"]

            def reply(status, data=None):
                resp = http.return_value.getresponse.return_value.__enter__.return_value
                resp.status = status
                resp.read.return_value = b"" if data is None else json.dumps(data).encode("utf-8")

            if path == "/api/v1/auth/login" and method == "POST":
                token = "wb_admin_tok" if body["username"] == "admin" else "wb_op_tok"
                reply(200, {"accessToken": token})
                return
            if auth is None or (auth == "Bearer wb_admin_tok" and logged_out["admin"]):
                reply(401, {"error": "unauthorized"})
                return
            if path == "/api/v1/auth/me" and method == "GET":
                reply(200, {"merchantId": merchant, "subjectId": admin_id})
                return
            if path == "/api/v1/auth/logout" and method == "POST":
                logged_out["admin"] = True
                reply(200, {"revoked": True})
                return
            if path.startswith("/api/v1/ai/capabilities?") and method == "GET":
                if auth == "Bearer wb_op_tok" and not granted["active"]:
                    reply(403, {"error": "forbidden"})
                else:
                    reply(200, [])
                return
            if path.startswith("/api/v1/connectors/connections?") and method == "GET":
                reply(403 if auth == "Bearer wb_op_tok" else 200, {"error": "forbidden"} if auth == "Bearer wb_op_tok" else [])
                return
            if path == "/api/v1/admin/access/grants" and method == "POST":
                granted["active"] = True
                reply(200, {"changed": True})
                return
            if path.startswith("/api/v1/admin/access/grants?") and method == "GET":
                reply(200, [{"field": "SUMMARY", "action": "READ"}])
                return
            if path == "/api/v1/admin/access/grants" and method == "DELETE":
                granted["active"] = False
                reply(200, {"changed": True})
                return
            if path == "/api/v1/ai/capabilities" and method == "POST":
                reply(200, {"status": "DRAFT"})
                return
            if path == "/api/v1/ai/capabilities/spec.extract/v1/trial" and method == "POST":
                reply(200, {"status": "SUCCEEDED"})
                return
            if path == "/api/v1/ai/capabilities/spec.extract/v1/activate" and method == "POST":
                reply(200, {"status": "ACTIVE"})
                return
            if path == "/api/v1/ai/capabilities/spec.extract/v1/execute" and method == "POST":
                reply(200, {"status": "SUCCEEDED"})
                return
            if path.startswith("/api/v1/ai/audit?") and method == "GET":
                reply(200, [{"auditId": "1"}, {"auditId": "2"}])
                return
            if path == "/api/v1/connectors/connections" and method == "POST":
                reply(200, {"status": "ACTIVE"})
                return
            if path == "/api/v1/connectors/ingest" and method == "POST":
                self.assertEqual(3, len(body["envelopes"]))
                self.assertIn("merchantId", body["envelopes"][2])
                reply(200, {"accepted": 1, "deduplicated": 1, "conflicted": 0, "rejected": 1, "results": []})
                return
            if path.startswith("/api/v1/connectors/envelopes?") and method == "GET":
                reply(200, [{"dataClass": "SANDBOX"}])
                return
            raise AssertionError(f"Unexpected call: {method} {path}")

        with patch("builtins.print"), patch.object(foundation.smoke, "running", fake_running), \
                patch("foundation.HTTPConnection") as http:
            http.return_value.request.side_effect = fake_request
            foundation.verify(Path("workbench.jar"), "java", {"SPRING_DATASOURCE_PASSWORD": "db-secret-value"})

        self.assertIn(("POST", "/api/v1/auth/login"), calls)
        self.assertIn(("POST", "/api/v1/admin/access/grants"), calls)
        self.assertIn(("DELETE", "/api/v1/admin/access/grants"), calls)
        self.assertIn(("POST", "/api/v1/ai/capabilities/spec.extract/v1/execute"), calls)
        self.assertIn(("POST", "/api/v1/connectors/ingest"), calls)
        self.assertIn(("POST", "/api/v1/auth/logout"), calls)

    def test_error_messages_never_echo_response_body_or_tokens(self):
        with patch("foundation.HTTPConnection") as http:
            resp = http.return_value.getresponse.return_value.__enter__.return_value
            resp.status = 500
            resp.read.return_value = b'{"secret":"super-secret-leak"}'
            with self.assertRaises(RuntimeError) as ctx:
                foundation.request(19999, "GET", "/api/v1/auth/me?token=secret-q", token="wb_tok_123", expected=200)
        message = str(ctx.exception)
        self.assertNotIn("super-secret-leak", message)
        self.assertNotIn("wb_tok_123", message)
        self.assertNotIn("secret-q", message)
