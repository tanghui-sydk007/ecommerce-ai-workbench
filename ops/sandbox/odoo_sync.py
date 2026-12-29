"""Isolated read-only Odoo Community JSON-RPC sync adapter (zero external deps).

Fetches whitelisted fields from Odoo sandbox models (`product.product`, `stock.lot`,
`sale.order.line`, `account.move`) strictly via `search_read` and emits standard
contract v1.0 `SANDBOX` envelopes validated by `ops/sandbox/contract.py`.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime, timezone
import http.client
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import socket
import ssl
import sys
from typing import Any, Callable
import urllib.error
import urllib.parse
import urllib.request

try:
    import contract
except ImportError:  # pragma: no cover - direct script execution under python -I
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import contract

SOURCE_SYSTEM = "odoo-sandbox"
DEFAULT_TIMEOUT_SECONDS = 10.0
MAX_TIMEOUT_SECONDS = 60.0
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
MAX_LIMIT = 1000

CONNECTION_ID_RE = re.compile(r"^[a-zA-Z0-9._-]{3,64}$")
ODOO_NAIVE_UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}(?:\.\d{1,6})?$")

ALLOWED_DATA_CLASSES = frozenset({"DEMO", "TEST", "LIVE", "SANDBOX"})
SANDBOX_SYNC_DATA_CLASSES = frozenset({"SANDBOX", "TEST"})
ALLOWED_MODELS = frozenset({"product.product", "stock.lot", "sale.order.line", "account.move"})
ALLOWED_ORM_METHOD = "search_read"

MODEL_FIELDS: dict[str, tuple[str, ...]] = {
    "product.product": (
        "id", "write_date", "write_revision", "product_tmpl_code", "variant_code",
        "default_code", "name", "attributes",
    ),
    "stock.lot": (
        "id", "write_date", "write_revision", "name", "variant_code",
        "x_spec_digest", "x_effective_from", "x_source_document_ref",
    ),
    "sale.order.line": (
        "id", "write_date", "write_revision", "order_name", "line_ref", "store_ref",
        "market", "sku", "variant_code", "product_uom_qty", "date_order",
        "price_subtotal_str", "currency_code", "lot_proof",
    ),
    "account.move": (
        "id", "write_date", "write_revision", "order_name", "event_kind",
        "amount_str", "currency_code", "settlement_ref", "item_count",
    ),
}

JsonRpcTransport = Callable[[str, dict[str, Any], float], dict[str, Any]]


class ReadOnlyViolationError(ValueError):
    """Raised when any non-read-only RPC service, model, field, or method is attempted."""


class OdooTransportError(RuntimeError):
    """Raised on network, HTTP, redirect, size-limit, or JSON-RPC errors (credentials redacted)."""


@dataclass(frozen=True)
class SyncResult:
    envelopes: tuple[dict[str, Any], ...]
    report: contract.BatchReport
    normalization_errors: tuple[tuple[str, int, str], ...]


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # type: ignore[override]
        raise OdooTransportError(f"Upstream HTTP redirect ({code}) is blocked for security")


def _is_loopback_host(host: str) -> bool:
    if host.lower() == "localhost":
        return True
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        return ip.ipv4_mapped.is_loopback
    return ip.is_loopback


def _is_non_public_ip(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return (
        not ip.is_global
        or ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
    )


def _looks_like_noncanonical_ip_literal(host: str) -> bool:
    """Reject decimal/octal/hex obfuscated IPv4 literals (e.g. 2130706433, 0177.0.0.1, 0x7f000001)."""
    if ":" in host:
        return False
    try:
        ipaddress.ip_address(host)
        return False
    except ValueError:
        pass
    try:
        socket.inet_aton(host)
        return True
    except OSError:
        return False


def validate_base_url(base_url: str, *, allow_remote_https: bool = False) -> str:
    """Validate Odoo sandbox base URL: loopback-only by default, HTTPS-only when remote."""
    if not isinstance(base_url, str) or not base_url.strip():
        raise ValueError("base_url must be a non-empty URL")
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in base_url):
        raise ValueError("base_url contains forbidden control characters")
    parsed = urllib.parse.urlsplit(base_url.strip())
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        raise ValueError(f"Unsupported URL scheme: {parsed.scheme!r}")
    if parsed.username is not None or parsed.password is not None:
        raise ValueError("Embedded credentials in base_url are forbidden")
    if parsed.query or parsed.fragment:
        raise ValueError("base_url must not contain query string or fragment")
    host = parsed.hostname
    if not host:
        raise ValueError("base_url must specify a hostname")
    try:
        _ = parsed.port
    except ValueError as exc:
        raise ValueError("base_url contains an invalid port") from exc
    if _looks_like_noncanonical_ip_literal(host):
        raise ValueError(f"Refusing non-canonical IP literal hostname: {host!r}")

    is_loopback = _is_loopback_host(host)
    if not is_loopback:
        if not allow_remote_https:
            raise ValueError(
                f"Refusing non-loopback Odoo host {host!r}; loopback (127.0.0.1/localhost) is required by default"
            )
        if scheme != "https":
            raise ValueError(f"Non-loopback Odoo host {host!r} requires https://")
        try:
            ip = ipaddress.ip_address(host)
        except ValueError:
            ip = None
        if ip is not None and _is_non_public_ip(ip):
            raise ValueError(f"Refusing non-public IP literal for remote Odoo host: {host!r}")

    return base_url.strip().rstrip("/")


def _resolve_verified_ip(host: str, port: int, *, require_public: bool) -> str:
    """Resolve host once, verify every returned address, and return a pinned IP for socket connect."""
    try:
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except OSError as exc:
        raise OdooTransportError(f"DNS lookup failed for {host!r}") from exc
    if not infos:
        raise OdooTransportError(f"DNS lookup returned no addresses for {host!r}")
    pinned: str | None = None
    for info in infos:
        addr = info[4][0]
        ip = ipaddress.ip_address(addr)
        if require_public:
            if _is_non_public_ip(ip):
                raise OdooTransportError(f"Blocked resolved non-public address for {host!r}")
        else:
            if not _is_loopback_host(addr):
                raise OdooTransportError(f"Blocked non-loopback resolved address for {host!r}")
        if pinned is None:
            pinned = addr
    assert pinned is not None
    return pinned


class _PinnedHTTPConnection(http.client.HTTPConnection):
    def connect(self) -> None:
        pinned = _resolve_verified_ip(self.host, self.port, require_public=not _is_loopback_host(self.host))
        self.sock = socket.create_connection((pinned, self.port), self.timeout, self.source_address)


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    def connect(self) -> None:
        pinned = _resolve_verified_ip(self.host, self.port, require_public=not _is_loopback_host(self.host))
        raw_sock = socket.create_connection((pinned, self.port), self.timeout, self.source_address)
        try:
            self.sock = self._context.wrap_socket(raw_sock, server_hostname=self.host)
        except Exception:
            raw_sock.close()
            raise


class _PinnedHTTPHandler(urllib.request.HTTPHandler):
    def http_open(self, req: urllib.request.Request):  # type: ignore[override]
        return self.do_open(_PinnedHTTPConnection, req)


class _PinnedHTTPSHandler(urllib.request.HTTPSHandler):
    def __init__(self) -> None:
        super().__init__(context=ssl.create_default_context())

    def https_open(self, req: urllib.request.Request):  # type: ignore[override]
        return self.do_open(_PinnedHTTPSConnection, req, context=self._context)


def _build_direct_opener() -> urllib.request.OpenerDirector:
    """Build a proxy-free, redirect-blocking, DNS-pinned urllib opener."""
    return urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        _PinnedHTTPHandler(),
        _PinnedHTTPSHandler(),
        _NoRedirectHandler(),
    )


def _default_urllib_transport(endpoint: str, payload: dict[str, Any], timeout: float) -> dict[str, Any]:
    body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode("utf-8")
    req = urllib.request.Request(
        endpoint,
        data=body,
        method="POST",
        headers={"Content-Type": "application/json", "Accept": "application/json"},
    )
    opener = _build_direct_opener()
    try:
        with opener.open(req, timeout=timeout) as resp:
            status = getattr(resp, "status", 200)
            if status < 200 or status >= 300:
                raise OdooTransportError(f"Odoo JSON-RPC returned HTTP {status}")
            raw = resp.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise OdooTransportError(f"Odoo JSON-RPC response exceeded {MAX_RESPONSE_BYTES} bytes")
    except OdooTransportError:
        raise
    except urllib.error.HTTPError as exc:
        raise OdooTransportError(f"Odoo JSON-RPC HTTP error {exc.code}") from None
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise OdooTransportError(f"Odoo JSON-RPC transport failed: {type(exc).__name__}") from None

    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise OdooTransportError("Odoo JSON-RPC returned invalid UTF-8 JSON") from exc
    if not isinstance(parsed, dict):
        raise OdooTransportError("Odoo JSON-RPC response must be a JSON object")
    return parsed


def _redact_secret(text: str, secret: str) -> str:
    if secret and secret in text:
        return text.replace(secret, "[REDACTED]")
    return text


class OdooJsonRpcClient:
    """Strictly read-only Odoo JSON-RPC client (`common.authenticate` + `object.execute_kw(search_read)`)."""

    def __init__(
        self,
        *,
        base_url: str,
        database: str,
        username: str,
        api_key: str,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        allow_remote_https: bool = False,
        transport: JsonRpcTransport | None = None,
    ) -> None:
        self._base_url = validate_base_url(base_url, allow_remote_https=allow_remote_https)
        self._endpoint = f"{self._base_url}/jsonrpc"
        if not isinstance(database, str) or not database.strip():
            raise ValueError("database must be a non-empty string")
        if not isinstance(username, str) or not username.strip():
            raise ValueError("username must be a non-empty string")
        if not isinstance(api_key, str) or not api_key:
            raise ValueError("api_key must be non-empty")
        if isinstance(timeout_seconds, bool) or not isinstance(timeout_seconds, (int, float)) or not math.isfinite(timeout_seconds):
            raise ValueError("timeout_seconds must be a finite number")
        if timeout_seconds <= 0 or timeout_seconds > MAX_TIMEOUT_SECONDS:
            raise ValueError(f"timeout_seconds must be in (0, {MAX_TIMEOUT_SECONDS}]")

        self._database = database.strip()
        self._username = username.strip()
        self._api_key = api_key
        self._timeout = float(timeout_seconds)
        self._transport = transport or _default_urllib_transport
        self._req_id = 0
        self._uid: int | None = None

    def call_jsonrpc(self, service: str, method: str, args: list[Any]) -> Any:
        """Low-level RPC entry guarded by a strict read-only allowlist."""
        if not isinstance(args, list):
            raise ReadOnlyViolationError("JSON-RPC args must be a list")
        if service == "common":
            if method != "authenticate":
                raise ReadOnlyViolationError(f"Blocked non-authenticate common method: {method!r}")
        elif service == "object":
            if method != "execute_kw":
                raise ReadOnlyViolationError(f"Blocked non-execute_kw object method: {method!r}")
            if len(args) < 5:
                raise ReadOnlyViolationError("execute_kw requires at least 5 positional arguments")
            model = args[3]
            orm_method = args[4]
            if not isinstance(model, str) or model not in ALLOWED_MODELS:
                raise ReadOnlyViolationError(f"Blocked non-whitelisted Odoo model: {model!r}")
            if not isinstance(orm_method, str) or orm_method != ALLOWED_ORM_METHOD:
                raise ReadOnlyViolationError(f"Blocked non-read-only Odoo ORM method: {orm_method!r}")
        else:
            raise ReadOnlyViolationError(f"Blocked non-whitelisted Odoo JSON-RPC service: {service!r}")

        self._req_id += 1
        req_id = self._req_id
        rpc_body = {
            "jsonrpc": "2.0",
            "method": "call",
            "params": {"service": service, "method": method, "args": args},
            "id": req_id,
        }
        try:
            response = self._transport(self._endpoint, rpc_body, self._timeout)
        except OdooTransportError as exc:
            raise OdooTransportError(_redact_secret(str(exc), self._api_key)) from None
        except Exception as exc:  # noqa: BLE001
            raise OdooTransportError(
                _redact_secret(f"Odoo RPC transport error: {type(exc).__name__}", self._api_key)
            ) from None

        if response.get("id") != req_id:
            raise OdooTransportError("Odoo JSON-RPC response id mismatch")
        if "error" in response and response["error"] is not None:
            err = response["error"]
            msg = err.get("message", "unknown RPC error") if isinstance(err, dict) else str(err)
            raise OdooTransportError(_redact_secret(f"Odoo JSON-RPC error: {msg}", self._api_key))
        return response.get("result")

    def authenticate(self) -> int:
        if self._uid is not None:
            return self._uid
        uid = self.call_jsonrpc("common", "authenticate", [self._database, self._username, self._api_key, {}])
        if isinstance(uid, bool) or not isinstance(uid, int) or uid < 1:
            raise OdooTransportError("Odoo authentication failed (invalid uid)")
        self._uid = uid
        return uid

    def search_read(
        self,
        model: str,
        *,
        domain: list[Any] | None = None,
        fields: tuple[str, ...] | None = None,
        limit: int = 200,
    ) -> list[dict[str, Any]]:
        if not isinstance(model, str) or model not in ALLOWED_MODELS:
            raise ReadOnlyViolationError(f"Blocked non-whitelisted Odoo model: {model!r}")
        allowed_fields = set(MODEL_FIELDS[model])
        if fields is None:
            selected_fields = list(MODEL_FIELDS[model])
        else:
            selected_fields = list(fields)
            if not selected_fields or any(not isinstance(f, str) or f not in allowed_fields for f in selected_fields):
                raise ReadOnlyViolationError(f"Blocked non-whitelisted or empty field list for {model}: {selected_fields!r}")
        if isinstance(limit, bool) or not isinstance(limit, int) or limit < 1 or limit > MAX_LIMIT:
            raise ValueError(f"limit must be an integer in [1, {MAX_LIMIT}]")
        uid = self.authenticate()
        result = self.call_jsonrpc(
            "object",
            "execute_kw",
            [
                self._database,
                uid,
                self._api_key,
                model,
                ALLOWED_ORM_METHOD,
                [domain if domain is not None else []],
                {"fields": selected_fields, "limit": limit},
            ],
        )
        if not isinstance(result, list) or not all(isinstance(row, dict) for row in result):
            raise OdooTransportError(f"Odoo search_read for {model} did not return a list of objects")
        return result


def _require_str(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"Missing or blank required Odoo field: {field}")
    if "\x00" in value:
        raise ValueError(f"Odoo field {field} must not contain NUL bytes")
    return value.strip()


def _require_ref(value: Any, field: str) -> str:
    if not isinstance(value, bool) and isinstance(value, int) and value > 0:
        return str(value)
    if not isinstance(value, bool) and isinstance(value, float) and math.isfinite(value) and value > 0 and value.is_integer():
        return str(int(value))
    return _require_str(value, field)


def _optional_revision(value: Any) -> str:
    if value is None or value is False:
        return "1"
    if not isinstance(value, bool) and isinstance(value, int) and value >= 1:
        return str(value)
    if not isinstance(value, bool) and isinstance(value, float) and math.isfinite(value) and value >= 1 and value.is_integer():
        return str(int(value))
    if isinstance(value, str) and value.strip() and "\x00" not in value:
        return value.strip()
    raise ValueError(f"Invalid write_revision value: {value!r}")


def _require_pos_int(value: Any, field: str) -> int:
    if isinstance(value, bool):
        raise ValueError(f"Odoo field {field} must be a positive integer, got bool")
    if isinstance(value, int) and value >= 1:
        return value
    if isinstance(value, float) and math.isfinite(value) and value >= 1 and value.is_integer():
        return int(value)
    raise ValueError(f"Odoo field {field} must be a positive integer")


def _format_canonical_iso(dt: datetime) -> str:
    """Format a timezone-aware datetime as strict Java OffsetDateTime-compatible ISO-8601."""
    if dt.microsecond:
        # Strip trailing microsecond zeros for deterministic cross-language formatting.
        base = dt.replace(microsecond=0).isoformat()
        frac = f"{dt.microsecond:06d}".rstrip("0")
        offset_idx = base.rfind("+") if "+" in base[10:] else base.rfind("-")
        iso = f"{base[:offset_idx]}.{frac}{base[offset_idx:]}"
    else:
        iso = dt.isoformat()
    return iso[:-6] + "Z" if iso.endswith("+00:00") else iso


def _normalize_timestamp(value: Any, field: str) -> str:
    raw = _require_str(value, field)
    if ODOO_NAIVE_UTC_RE.fullmatch(raw):
        try:
            dt = datetime.fromisoformat(raw.replace(" ", "T")).replace(tzinfo=timezone.utc)
        except ValueError as exc:
            raise ValueError(f"Invalid calendar timestamp for {field}: {raw!r}") from exc
        return _format_canonical_iso(dt)
    probe = raw[:-1] + "+00:00" if raw.endswith("Z") else raw
    try:
        dt = datetime.fromisoformat(probe)
    except ValueError as exc:
        raise ValueError(f"Invalid Odoo timestamp for {field}: {raw!r}") from exc
    if dt.tzinfo is None or dt.utcoffset() is None:
        raise ValueError(f"Odoo timestamp for {field} must include timezone offset or match Odoo UTC format")
    return _format_canonical_iso(dt)


def _sanitize_value(value: Any, path: str) -> Any:
    if isinstance(value, dict):
        return _sanitize_map(value, path)
    if isinstance(value, (list, tuple)):
        return [_sanitize_value(item, f"{path}[{i}]") for i, item in enumerate(value)]
    if isinstance(value, str):
        if "\x00" in value:
            raise ValueError(f"Odoo field {path} contains NUL byte")
        return value
    if isinstance(value, float) and not math.isfinite(value):
        raise ValueError(f"Odoo field {path} contains non-finite float")
    return value


def _sanitize_map(data: dict[Any, Any], path: str = "attributes") -> dict[str, Any]:
    out: dict[str, Any] = {}
    for k, v in data.items():
        if not isinstance(k, str) or contract.is_forbidden_payload_key(k):
            continue
        out[k] = _sanitize_value(v, f"{path}.{k}")
    return out


def _resolve_observed_at(record: dict[str, Any], fallback_observed_at: str) -> str:
    raw = record.get("write_date")
    if raw is None or raw is False or (isinstance(raw, str) and not raw.strip()):
        return fallback_observed_at
    return _normalize_timestamp(raw, "write_date")


def _validate_envelope_meta(connection_id: str, observed_at: str, received_at: str, data_class: str) -> tuple[str, str, str, str]:
    cid = _require_str(connection_id, "connectionId")
    if not CONNECTION_ID_RE.fullmatch(cid):
        raise ValueError(f"Invalid connectionId: {cid!r}")
    obs = _normalize_timestamp(observed_at, "observedAt")
    rec = _normalize_timestamp(received_at, "receivedAt")
    if data_class not in ALLOWED_DATA_CLASSES:
        raise ValueError(f"Unsupported dataClass: {data_class!r}")
    return cid, obs, rec, data_class


def normalize_variant(
    connection_id: str,
    observed_at: str,
    received_at: str,
    data_class: str,
    record: dict[str, Any],
) -> dict[str, Any]:
    cid, obs, rec_ts, dc = _validate_envelope_meta(connection_id, observed_at, received_at, data_class)
    rec_id = _require_ref(record.get("id"), "id")
    revision = _optional_revision(record.get("write_revision"))
    raw_attrs = record.get("attributes")
    safe_attrs = _sanitize_map(raw_attrs) if isinstance(raw_attrs, dict) else {}
    return {
        "contractVersion": contract.CONTRACT_VERSION,
        "recordType": "catalog.variant",
        "sourceSystem": SOURCE_SYSTEM,
        "connectionId": cid,
        "sourceEventId": f"product.product:{rec_id}",
        "sourceRevision": revision,
        "observedAt": obs,
        "receivedAt": rec_ts,
        "dataClass": dc,
        "locator": f"odoo://product.product/{rec_id}",
        "payload": {
            "productRef": _require_str(record.get("product_tmpl_code"), "product_tmpl_code"),
            "variantRef": _require_str(record.get("variant_code"), "variant_code"),
            "sku": _require_str(record.get("default_code"), "default_code"),
            "title": _require_str(record.get("name"), "name"),
            "attributes": safe_attrs,
        },
    }


def normalize_lot(
    connection_id: str,
    observed_at: str,
    received_at: str,
    data_class: str,
    record: dict[str, Any],
) -> dict[str, Any]:
    cid, obs, rec_ts, dc = _validate_envelope_meta(connection_id, observed_at, received_at, data_class)
    rec_id = _require_ref(record.get("id"), "id")
    revision = _optional_revision(record.get("write_revision"))
    # Never coerce blank/unset lot names into a generic fallback lot.
    lot_ref = _require_str(record.get("name"), "name")
    return {
        "contractVersion": contract.CONTRACT_VERSION,
        "recordType": "catalog.lot",
        "sourceSystem": SOURCE_SYSTEM,
        "connectionId": cid,
        "sourceEventId": f"stock.lot:{rec_id}",
        "sourceRevision": revision,
        "observedAt": obs,
        "receivedAt": rec_ts,
        "dataClass": dc,
        "locator": f"odoo://stock.lot/{rec_id}",
        "payload": {
            "variantRef": _require_str(record.get("variant_code"), "variant_code"),
            "lotRef": lot_ref,
            "specDigest": _require_str(record.get("x_spec_digest"), "x_spec_digest"),
            "effectiveFrom": _normalize_timestamp(record.get("x_effective_from"), "x_effective_from"),
            "sourceDocumentRef": _require_str(record.get("x_source_document_ref"), "x_source_document_ref"),
        },
    }


def normalize_order_line(
    connection_id: str,
    observed_at: str,
    received_at: str,
    data_class: str,
    record: dict[str, Any],
) -> dict[str, Any]:
    cid, obs, rec_ts, dc = _validate_envelope_meta(connection_id, observed_at, received_at, data_class)
    rec_id = _require_ref(record.get("id"), "id")
    revision = _optional_revision(record.get("write_revision"))
    payload: dict[str, Any] = {
        "orderRef": _require_str(record.get("order_name"), "order_name"),
        "lineRef": _require_str(record.get("line_ref"), "line_ref"),
        "storeRef": _require_str(record.get("store_ref"), "store_ref"),
        "market": _require_str(record.get("market"), "market"),
        "sku": _require_str(record.get("sku"), "sku"),
        "variantRef": _require_str(record.get("variant_code"), "variant_code"),
        "quantity": _require_pos_int(record.get("product_uom_qty"), "product_uom_qty"),
        "orderedAt": _normalize_timestamp(record.get("date_order"), "date_order"),
        # Payment amount and currency must be explicitly present; never backfill defaults.
        "amount": _require_str(record.get("price_subtotal_str"), "price_subtotal_str"),
        "currency": _require_str(record.get("currency_code"), "currency_code"),
    }
    # Carry explicit shipment/lot proof only; never infer lot from orderedAt.
    lot_proof = record.get("lot_proof")
    if isinstance(lot_proof, str) and lot_proof.strip():
        if "\x00" in lot_proof:
            raise ValueError("Odoo field lot_proof must not contain NUL bytes")
        payload["lotProof"] = lot_proof.strip()
    return {
        "contractVersion": contract.CONTRACT_VERSION,
        "recordType": "fulfillment.order_line",
        "sourceSystem": SOURCE_SYSTEM,
        "connectionId": cid,
        "sourceEventId": f"sale.order.line:{rec_id}",
        "sourceRevision": revision,
        "observedAt": obs,
        "receivedAt": rec_ts,
        "dataClass": dc,
        "locator": f"odoo://sale.order.line/{rec_id}",
        "payload": payload,
    }


def normalize_return_refund(
    connection_id: str,
    observed_at: str,
    received_at: str,
    data_class: str,
    record: dict[str, Any],
) -> dict[str, Any]:
    cid, obs, rec_ts, dc = _validate_envelope_meta(connection_id, observed_at, received_at, data_class)
    rec_id = _require_ref(record.get("id"), "id")
    revision = _optional_revision(record.get("write_revision"))
    payload: dict[str, Any] = {
        "orderRef": _require_str(record.get("order_name"), "order_name"),
        "eventKind": _require_str(record.get("event_kind"), "event_kind"),
        "amount": _require_str(record.get("amount_str"), "amount_str"),
        "currency": _require_str(record.get("currency_code"), "currency_code"),
    }
    settlement_ref = record.get("settlement_ref")
    if isinstance(settlement_ref, str) and settlement_ref.strip():
        if "\x00" in settlement_ref:
            raise ValueError("Odoo field settlement_ref must not contain NUL bytes")
        payload["settlementRef"] = settlement_ref.strip()
    item_count = record.get("item_count")
    if item_count is not None and item_count is not False:
        payload["itemCount"] = _require_pos_int(item_count, "item_count")
    return {
        "contractVersion": contract.CONTRACT_VERSION,
        "recordType": "fulfillment.return_refund",
        "sourceSystem": SOURCE_SYSTEM,
        "connectionId": cid,
        "sourceEventId": f"account.move:{rec_id}",
        "sourceRevision": revision,
        "observedAt": obs,
        "receivedAt": rec_ts,
        "dataClass": dc,
        "locator": f"odoo://account.move/{rec_id}",
        "payload": payload,
    }


_MODEL_NORMALIZERS = (
    ("product.product", normalize_variant),
    ("stock.lot", normalize_lot),
    ("sale.order.line", normalize_order_line),
    ("account.move", normalize_return_refund),
)


def sync_readonly(
    client: OdooJsonRpcClient,
    *,
    connection_id: str,
    data_class: str = "SANDBOX",
    received_at: datetime | None = None,
    ingested_at: datetime | None = None,
    limit: int = 200,
) -> SyncResult:
    """Pull all 4 read-only Odoo models, translate into SANDBOX/TEST envelopes, and emit only valid envelopes."""
    if not isinstance(connection_id, str) or not CONNECTION_ID_RE.fullmatch(connection_id.strip()):
        raise ValueError(f"Invalid connection_id: {connection_id!r}")
    if data_class not in SANDBOX_SYNC_DATA_CLASSES:
        raise ValueError(
            f"Odoo sandbox sync only permits data_class in {sorted(SANDBOX_SYNC_DATA_CLASSES)}, got {data_class!r}"
        )

    rec_dt = received_at if received_at is not None else datetime.now(timezone.utc).replace(microsecond=0)
    if rec_dt.tzinfo is None or rec_dt.utcoffset() is None:
        raise ValueError("received_at must be timezone-aware")
    rec_ts = _format_canonical_iso(rec_dt.astimezone(timezone.utc))
    ing_dt = ingested_at if ingested_at is not None else rec_dt

    candidates: list[dict[str, Any]] = []
    norm_errors: list[tuple[str, int, str]] = []

    for model, normalizer in _MODEL_NORMALIZERS:
        rows = client.search_read(model, limit=limit)
        for idx, row in enumerate(rows):
            try:
                obs_ts = _resolve_observed_at(row, rec_ts)
                candidates.append(normalizer(connection_id.strip(), obs_ts, rec_ts, data_class, row))
            except ValueError as exc:
                norm_errors.append((model, idx, str(exc)))

    report = contract.validate_batch(candidates, ingested_at=ing_dt, allow_sandbox_class=True)
    # Exclude contract-rejected and conflicted rows so downstream consumers never ingest invalid envelopes.
    valid_envelopes = tuple(env for idx, env in enumerate(candidates) if idx not in report.errors)
    return SyncResult(
        envelopes=valid_envelopes,
        report=report,
        normalization_errors=tuple(norm_errors),
    )


UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE)
ALLOWED_WORKSPACES = frozenset({"PRODUCT", "CASE"})
MAX_PUSH_BATCH = 500
_INGEST_STATUSES = ("ACCEPTED", "DEDUPLICATED", "CONFLICTED", "REJECTED")
_EventVersion = tuple[str, str, str, str]


def _default_workbench_push_transport(
    endpoint: str, payload: dict[str, Any], token: str, timeout: float
) -> dict[str, Any]:
    body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode("utf-8")
    req = urllib.request.Request(
        endpoint,
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Authorization": f"Bearer {token}",
        },
    )
    opener = _build_direct_opener()
    try:
        with opener.open(req, timeout=timeout) as resp:
            status = getattr(resp, "status", 200)
            if status < 200 or status >= 300:
                raise OdooTransportError(f"Workbench ingest returned HTTP {status}")
            raw = resp.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise OdooTransportError(f"Workbench ingest response exceeded {MAX_RESPONSE_BYTES} bytes")
    except OdooTransportError:
        raise
    except urllib.error.HTTPError as exc:
        raise OdooTransportError(f"Workbench ingest HTTP error {exc.code}") from None
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise OdooTransportError(f"Workbench ingest transport failed: {type(exc).__name__}") from None

    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise OdooTransportError("Workbench ingest returned invalid UTF-8 JSON") from exc
    if not isinstance(parsed, dict):
        raise OdooTransportError("Workbench ingest response must be a JSON object")
    return parsed


def push_envelopes(
    envelopes: tuple[dict[str, Any], ...] | list[dict[str, Any]],
    *,
    push_url: str,
    api_token: str,
    store_id: str,
    workspace: str,
    object_id: str,
    timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
    allow_remote_https: bool = False,
    transport: Callable[[str, dict[str, Any], str, float], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Push validated contract v1.0 envelopes to /api/v1/connectors/ingest using a proxy-free, DNS-pinned opener."""
    base = validate_base_url(push_url, allow_remote_https=allow_remote_https)
    if not isinstance(api_token, str) or not api_token.strip() or any(ord(c) < 0x20 or ord(c) == 0x7F for c in api_token):
        raise ValueError("api_token must be a non-empty single-line Bearer token")
    if not isinstance(store_id, str) or not UUID_RE.fullmatch(store_id.strip()):
        raise ValueError("store_id must be a valid UUID")
    if not isinstance(object_id, str) or not UUID_RE.fullmatch(object_id.strip()):
        raise ValueError("object_id must be a valid UUID")
    if workspace not in ALLOWED_WORKSPACES:
        raise ValueError(f"workspace must be one of {sorted(ALLOWED_WORKSPACES)}")
    if isinstance(timeout_seconds, bool) or not isinstance(timeout_seconds, (int, float)) or not math.isfinite(timeout_seconds):
        raise ValueError("timeout_seconds must be a finite number")
    if timeout_seconds <= 0 or timeout_seconds > MAX_TIMEOUT_SECONDS:
        raise ValueError(f"timeout_seconds must be in (0, {MAX_TIMEOUT_SECONDS}]")
    items = list(envelopes)
    if len(items) > MAX_PUSH_BATCH:
        raise ValueError(f"Batch size {len(items)} exceeds maximum {MAX_PUSH_BATCH}")

    endpoint = f"{base}/api/v1/connectors/ingest"
    payload = {
        "storeId": store_id.strip(),
        "workspace": workspace,
        "objectId": object_id.strip(),
        "envelopes": items,
    }
    send = transport or _default_workbench_push_transport
    try:
        return send(endpoint, payload, api_token.strip(), float(timeout_seconds))
    except OdooTransportError as exc:
        raise OdooTransportError(_redact_secret(str(exc), api_token.strip())) from None
    except Exception as exc:  # noqa: BLE001
        raise OdooTransportError(
            _redact_secret(f"Workbench ingest transport error: {type(exc).__name__}", api_token.strip())
        ) from None


def _check_push_report(
    report: dict[str, Any],
    batch: tuple[dict[str, Any], ...],
    ids_by_event: dict[_EventVersion, str],
    seen_ids: set[str],
) -> None:
    results = report.get("results") if isinstance(report, dict) else None
    if not isinstance(results, list) or len(results) != len(batch):
        raise OdooTransportError("Missing or incomplete ingest results")
    counts = dict.fromkeys(_INGEST_STATUSES, 0)
    for envelope, item in zip(batch, results, strict=True):
        status = item.get("status") if isinstance(item, dict) else None
        if not isinstance(status, str) or status not in counts:
            raise OdooTransportError("Invalid ingest status")
        counts[status] += 1
        if status == "REJECTED":
            continue

        envelope_id = item.get("envelopeId")
        if not isinstance(envelope_id, str) or not UUID_RE.fullmatch(envelope_id):
            raise OdooTransportError("Missing or invalid ingest envelopeId")
        envelope_id = envelope_id.lower()
        # Merchant and store are fixed for this push. The remaining columns form the event key.
        event = (
            envelope["connectionId"], envelope["sourceSystem"],
            envelope["sourceEventId"], envelope["sourceRevision"],
        )
        if event in ids_by_event:
            if status == "ACCEPTED" or ids_by_event[event] != envelope_id:
                raise OdooTransportError("Inconsistent ingest result for the same event revision")
        elif envelope_id in seen_ids:
            raise OdooTransportError("Ingest envelopeId refers to another event revision")
        else:
            ids_by_event[event] = envelope_id
            seen_ids.add(envelope_id)

    for status, count in counts.items():
        reported = report.get(status.lower())
        if type(reported) is not int or reported != count:
            raise OdooTransportError("Ingest counts do not match item results")


def _push_from_cli(envelopes: tuple[dict[str, Any], ...], args: argparse.Namespace, token: str) -> int:
    totals = {status.lower(): 0 for status in _INGEST_STATUSES}
    results: list[dict[str, Any]] = []
    ids_by_event: dict[_EventVersion, str] = {}
    seen_ids: set[str] = set()
    # Even an empty request must pass the server's scope check.
    for start in range(0, max(1, len(envelopes)), MAX_PUSH_BATCH):
        batch = envelopes[start:start + MAX_PUSH_BATCH]
        try:
            report = push_envelopes(
                batch,
                push_url=args.push_url,
                api_token=token,
                store_id=args.store_id,
                workspace=args.workspace,
                object_id=args.object_id,
                timeout_seconds=args.timeout,
                allow_remote_https=args.allow_remote_https,
            )
            _check_push_report(report, batch, ids_by_event, seen_ids)
        except ValueError as exc:
            print(f"Push failed: {exc}", file=sys.stderr)
            return 2
        except OdooTransportError as exc:
            remaining = len(envelopes) - start - len(batch)
            print(
                f"Push failed: {exc}. confirmed={start} unknown={len(batch)} not_sent={remaining}. "
                "Reconcile with the workbench before retrying.",
                file=sys.stderr,
            )
            if start:
                print(json.dumps({
                    "complete": False, "confirmed": {**totals, "results": results},
                    "unknown": len(batch), "notSent": remaining,
                }, indent=2, ensure_ascii=False, allow_nan=False))
            return 2
        for key in totals:
            totals[key] += report[key]
        results.extend(report["results"])

    print(json.dumps({**totals, "results": results}, indent=2, ensure_ascii=False, allow_nan=False))
    return 1 if totals["rejected"] or totals["conflicted"] else 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Read-only Odoo Community sandbox JSON-RPC envelope sync")
    parser.add_argument("--url", default="http://127.0.0.1:18069", help="Loopback Odoo URL (default http://127.0.0.1:18069)")
    parser.add_argument("--db", required=True, help="Odoo database name")
    parser.add_argument("--user", required=True, help="Odoo read-only username")
    parser.add_argument("--connection-id", required=True, help="Registered connector connectionId")
    parser.add_argument("--data-class", default="SANDBOX", choices=sorted(SANDBOX_SYNC_DATA_CLASSES))
    parser.add_argument("--limit", type=int, default=200, help=f"Max rows per model (1..{MAX_LIMIT}, default %(default)s)")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT_SECONDS, help="RPC timeout seconds")
    parser.add_argument("--allow-remote-https", action="store_true", help="Allow remote HTTPS endpoint")
    parser.add_argument("--output", help="Optional output JSON file path (prints to stdout when omitted)")
    parser.add_argument("--push-url", help=f"Workbench base URL for /api/v1/connectors/ingest (up to {MAX_PUSH_BATCH} per POST)")
    parser.add_argument("--store-id", help="Target store UUID (required with --push-url)")
    parser.add_argument("--workspace", default="PRODUCT", choices=sorted(ALLOWED_WORKSPACES))
    parser.add_argument("--object-id", help="Target scope object UUID (required with --push-url)")
    args = parser.parse_args(argv)

    api_key = os.environ.get("ODOO_API_KEY", "")
    if not api_key:
        print("ODOO_API_KEY environment variable is required (never pass secrets on the command line).", file=sys.stderr)
        return 2

    push_token = ""
    if args.push_url:
        push_token = os.environ.get("WORKBENCH_API_TOKEN", "")
        if not push_token.strip():
            print(
                "WORKBENCH_API_TOKEN environment variable is required with --push-url (never pass tokens on the command line).",
                file=sys.stderr,
            )
            return 2
        if not args.store_id or not args.object_id:
            print("--store-id and --object-id are required when --push-url is specified.", file=sys.stderr)
            return 2

    try:
        client = OdooJsonRpcClient(
            base_url=args.url,
            database=args.db,
            username=args.user,
            api_key=api_key,
            timeout_seconds=args.timeout,
            allow_remote_https=args.allow_remote_https,
        )
        result = sync_readonly(
            client,
            connection_id=args.connection_id,
            data_class=args.data_class,
            limit=args.limit,
        )
    except (ValueError, OdooTransportError) as exc:
        print(f"Sync failed: {exc}", file=sys.stderr)
        return 2

    encoded = json.dumps(list(result.envelopes), indent=2, ensure_ascii=False, allow_nan=False)
    if args.output:
        Path(args.output).write_text(encoded + "\n", encoding="utf-8")
    elif not args.push_url:
        print(encoded)

    for model, idx, msg in result.normalization_errors:
        print(f"[normalize:{model}[{idx}]] {msg}", file=sys.stderr)
    for idx, errs in sorted(result.report.errors.items()):
        for err in errs:
            print(f"[contract[{idx}]] {err.code} {err.field}: {err.message}", file=sys.stderr)

    print(
        f"synced={len(result.envelopes)} accepted={result.report.accepted} "
        f"deduplicated={result.report.deduplicated} conflicted={result.report.conflicted} "
        f"rejected={result.report.rejected} skipped={len(result.normalization_errors)}",
        file=sys.stderr,
    )

    if args.push_url:
        push_code = _push_from_cli(result.envelopes, args, push_token)
        if push_code:
            return push_code

    has_sync_errors = bool(result.normalization_errors or result.report.rejected or result.report.conflicted)
    return 1 if has_sync_errors else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
