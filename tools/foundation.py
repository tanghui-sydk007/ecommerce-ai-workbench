"""本机正式底座（Auth/RBAC + AI Runtime + Connector SPI）启动与端到端 HTTP 冒烟。"""

from contextlib import closing
from http.client import HTTPConnection, HTTPException
import json
from pathlib import Path
import secrets
from urllib.parse import urlencode
from uuid import uuid4

import smoke


def settings() -> dict[str, str]:
    admin_password = secrets.token_urlsafe(24)
    operator_password = secrets.token_urlsafe(24)
    while operator_password == admin_password:
        operator_password = secrets.token_urlsafe(24)
    return {
        "SPRING_PROFILES_ACTIVE": "foundation",
        "WORKBENCH_AUTH_MODE": "dual",
        "WORKBENCH_FOUNDATION_MERCHANT_ID": str(uuid4()),
        "WORKBENCH_FOUNDATION_STORE_ID": str(uuid4()),
        "WORKBENCH_FOUNDATION_OBJECT_ID": str(uuid4()),
        "WORKBENCH_FOUNDATION_ADMIN_ID": str(uuid4()),
        "WORKBENCH_FOUNDATION_OPERATOR_ID": str(uuid4()),
        "WORKBENCH_FOUNDATION_ADMIN_PASSWORD": admin_password,
        "WORKBENCH_FOUNDATION_OPERATOR_PASSWORD": operator_password,
    }


def instructions(runtime: dict[str, str]) -> None:
    print(f"正式底座管理台 http://{smoke.HOST}:{runtime['SERVER_PORT']}/#/settings")
    print("以下一次性本地坐标与临时口令仅用于本次一次性回环环境，请勿分享或保存日志。")
    print("merchantId      :", runtime["WORKBENCH_FOUNDATION_MERCHANT_ID"])
    print("storeId         :", runtime["WORKBENCH_FOUNDATION_STORE_ID"])
    print("objectId        :", runtime["WORKBENCH_FOUNDATION_OBJECT_ID"])
    print("evidenceRevision: 2 (workspace=PRODUCT, dataClass=SANDBOX)")
    print("admin 账号      : username=admin", "subjectId=" + runtime["WORKBENCH_FOUNDATION_ADMIN_ID"],
          "password=" + runtime["WORKBENCH_FOUNDATION_ADMIN_PASSWORD"])
    print("operator 账号   : username=operator", "subjectId=" + runtime["WORKBENCH_FOUNDATION_OPERATOR_ID"],
          "password=" + runtime["WORKBENCH_FOUNDATION_OPERATOR_PASSWORD"])
    print("按 Ctrl+C 停止应用并清理本次临时数据库与缓存。", flush=True)


def request(port: int, method: str, path: str, token: str | None = None, body: dict | None = None,
            expected: int = 200):
    label = path.partition("?")[0]
    headers = {"Accept": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    payload = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        payload = json.dumps(body)
    try:
        with closing(HTTPConnection(smoke.HOST, port, timeout=12)) as connection:
            connection.request(method, path, payload, headers)
            with connection.getresponse() as response:
                raw = response.read()
                if response.status != expected:
                    raise RuntimeError(f"FOUNDATION {method} {label} 预期 HTTP {expected}，实际 HTTP {response.status}")
                if not raw:
                    return None
                try:
                    return json.loads(raw)
                except ValueError:
                    raise RuntimeError(f"FOUNDATION {method} {label} 未返回有效 JSON") from None
    except (OSError, HTTPException) as error:
        raise RuntimeError(f"FOUNDATION {method} {label} 失败（{type(error).__name__}）") from None


def _login(port: int, merchant_id: str, username: str, password: str) -> dict:
    data = request(port, "POST", "/api/v1/auth/login", body={
        "merchantId": merchant_id,
        "username": username,
        "password": password,
    }, expected=200)
    if not isinstance(data, dict) or not isinstance(data.get("accessToken"), str) or not data["accessToken"]:
        raise RuntimeError("登录响应缺少有效 accessToken")
    return data


def verify(jar: Path, java: str, env: dict[str, str]) -> None:
    cfg = settings()
    runtime = env | cfg
    merchant_id = cfg["WORKBENCH_FOUNDATION_MERCHANT_ID"]
    store_id = cfg["WORKBENCH_FOUNDATION_STORE_ID"]
    object_id = cfg["WORKBENCH_FOUNDATION_OBJECT_ID"]
    admin_id = cfg["WORKBENCH_FOUNDATION_ADMIN_ID"]
    operator_id = cfg["WORKBENCH_FOUNDATION_OPERATOR_ID"]

    scope_query = urlencode({"storeId": store_id, "workspace": "PRODUCT", "objectId": object_id})

    with smoke.running(jar, java, runtime) as port:
        # 1. Fail-closed without bearer token on all three /api/v1/** pillars.
        request(port, "GET", "/api/v1/auth/me", expected=401)
        request(port, "GET", "/api/v1/ai/capabilities?" + scope_query, expected=401)
        request(port, "GET", "/api/v1/connectors/connections?" + scope_query, expected=401)

        # 2. Formal local login + /auth/me verification.
        admin_session = _login(port, merchant_id, "admin", cfg["WORKBENCH_FOUNDATION_ADMIN_PASSWORD"])
        operator_session = _login(port, merchant_id, "operator", cfg["WORKBENCH_FOUNDATION_OPERATOR_PASSWORD"])
        admin_token = admin_session["accessToken"]
        operator_token = operator_session["accessToken"]

        me = request(port, "GET", "/api/v1/auth/me", token=admin_token, expected=200)
        if me.get("merchantId") != merchant_id or me.get("subjectId") != admin_id:
            raise RuntimeError("正式会话 /api/v1/auth/me 身份核对异常")

        # 3. Field-level RBAC: operator denied -> admin grants -> operator reads -> admin revokes -> denied again.
        request(port, "GET", "/api/v1/ai/capabilities?" + scope_query, token=operator_token, expected=403)
        request(port, "GET", "/api/v1/connectors/connections?" + scope_query, token=operator_token, expected=403)

        grant_body = {
            "storeId": store_id,
            "targetSubjectId": operator_id,
            "workspace": "PRODUCT",
            "objectId": object_id,
            "field": "SUMMARY",
            "action": "READ",
            "reason": "foundation-smoke-grant",
        }
        grant_res = request(port, "POST", "/api/v1/admin/access/grants", token=admin_token, body=grant_body, expected=200)
        if not grant_res.get("changed"):
            raise RuntimeError("字段级授权未生效")
        grants = request(port, "GET", "/api/v1/admin/access/grants?" + urlencode({
            "storeId": store_id, "targetSubjectId": operator_id,
        }), token=admin_token, expected=200)
        if not grants:
            raise RuntimeError("授权回读为空")
        request(port, "GET", "/api/v1/ai/capabilities?" + scope_query, token=operator_token, expected=200)

        revoke_res = request(port, "DELETE", "/api/v1/admin/access/grants", token=admin_token,
                             body=grant_body | {"reason": "foundation-smoke-revoke"}, expected=200)
        if not revoke_res.get("changed"):
            raise RuntimeError("字段级撤权未生效")
        request(port, "GET", "/api/v1/ai/capabilities?" + scope_query, token=operator_token, expected=403)

        # 4. AI Runtime lifecycle: register DRAFT -> trial (rev=2) -> activate -> execute -> audit readback.
        cap = request(port, "POST", "/api/v1/ai/capabilities", token=admin_token, body={
            "storeId": store_id,
            "workspace": "PRODUCT",
            "objectId": object_id,
            "code": "spec.extract",
            "version": "v1",
            "purpose": "SPEC_REVIEW",
            "allowedFields": ["SUMMARY"],
            "tier": "FAST",
            "providerMode": "FIXED_OFFLINE",
            "maxUnits": 5,
        }, expected=200)
        if cap.get("status") != "DRAFT":
            raise RuntimeError("AI 能力登记状态异常")

        exec_payload = {
            "storeId": store_id,
            "workspace": "PRODUCT",
            "objectId": object_id,
            "requestId": str(uuid4()),
            "evidenceRevision": 2,
            "sections": {"SUMMARY": {"title": "Cable Tray B2"}},
        }
        trial = request(port, "POST", "/api/v1/ai/capabilities/spec.extract/v1/trial",
                        token=admin_token, body=exec_payload, expected=200)
        if trial.get("status") != "SUCCEEDED":
            raise RuntimeError("AI 能力试跑状态异常")

        active = request(port, "POST", "/api/v1/ai/capabilities/spec.extract/v1/activate",
                         token=admin_token, body={"storeId": store_id, "workspace": "PRODUCT", "objectId": object_id},
                         expected=200)
        if active.get("status") != "ACTIVE":
            raise RuntimeError("AI 能力激活状态异常")

        executed = request(port, "POST", "/api/v1/ai/capabilities/spec.extract/v1/execute",
                           token=admin_token, body=exec_payload | {"requestId": str(uuid4())}, expected=200)
        if executed.get("status") != "SUCCEEDED":
            raise RuntimeError("AI 能力执行状态异常")

        audits = request(port, "GET", "/api/v1/ai/audit?" + scope_query, token=admin_token, expected=200)
        if not isinstance(audits, list) or len(audits) < 2:
            raise RuntimeError("AI 运行审计回读不足")

        # 5. Connector SPI: register -> batch ingest SANDBOX + dedup + forged merchantId reject -> readback.
        conn_id = "odoo-sandbox-smoke"
        conn = request(port, "POST", "/api/v1/connectors/connections", token=admin_token, body={
            "storeId": store_id,
            "workspace": "PRODUCT",
            "objectId": object_id,
            "connectionId": conn_id,
            "sourceSystem": "odoo-sandbox",
            "adapterKind": "ODOO_SANDBOX",
        }, expected=200)
        if conn.get("status") != "ACTIVE":
            raise RuntimeError("连接器注册状态异常")

        valid_env = {
            "contractVersion": "1.0",
            "recordType": "catalog.lot",
            "sourceSystem": "odoo-sandbox",
            "connectionId": conn_id,
            "sourceEventId": "lot-smoke-001",
            "sourceRevision": "rev-1",
            "observedAt": "2026-12-12T09:00:00+09:00",
            "receivedAt": "2026-12-12T09:01:00+09:00",
            "dataClass": "SANDBOX",
            "locator": "odoo://stock.lot/lot-smoke-001",
            "payload": {
                "variantRef": "B",
                "lotRef": "LOT-SMOKE-001",
                "specDigest": "sha256:lot-smoke-001",
                "effectiveFrom": "2026-12-12T00:00:00Z",
                "sourceDocumentRef": "manual-smoke-001",
            },
        }
        forged_env = dict(valid_env, sourceEventId="lot-smoke-forged", merchantId=str(uuid4()))
        report = request(port, "POST", "/api/v1/connectors/ingest", token=admin_token, body={
            "storeId": store_id,
            "workspace": "PRODUCT",
            "objectId": object_id,
            "envelopes": [valid_env, valid_env, forged_env],
        }, expected=200)
        if (report.get("accepted"), report.get("deduplicated"), report.get("conflicted"), report.get("rejected")) != (1, 1, 0, 1):
            raise RuntimeError("连接器批量入库统计异常")
        stored = request(port, "GET", "/api/v1/connectors/envelopes?" + urlencode({
            "storeId": store_id, "workspace": "PRODUCT", "objectId": object_id, "connectionId": conn_id,
        }), token=admin_token, expected=200)
        if not isinstance(stored, list) or len(stored) != 1 or stored[0].get("dataClass") != "SANDBOX":
            raise RuntimeError("连接器已入库信封回读异常")

        # 6. Logout revokes session immediately.
        logout = request(port, "POST", "/api/v1/auth/logout", token=admin_token, expected=200)
        if not logout.get("revoked"):
            raise RuntimeError("退出登录未撤销令牌")
        request(port, "GET", "/api/v1/auth/me", token=admin_token, expected=401)

    print("正式底座 HTTP 冒烟通过，已验证认证、字段级授权/撤权、AI 生命周期审计、连接器 SANDBOX 入库与退出失效。", flush=True)
