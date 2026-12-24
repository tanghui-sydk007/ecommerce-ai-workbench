"""Standard read-only external integration contract validator (zero external deps)."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import json
import math
from pathlib import Path
import re
import sys
from typing import Any

CONTRACT_VERSION = "1.0"
BASE_DATA_CLASSES = frozenset({"DEMO", "TEST", "LIVE"})
ALLOWED_TOP_KEYS = frozenset({
    "contractVersion", "recordType", "sourceSystem", "connectionId",
    "sourceEventId", "sourceRevision", "observedAt", "receivedAt",
    "dataClass", "locator", "payload",
})
TENANT_SCOPE_TOKENS = frozenset({"merchant", "store", "tenant"})
ID_TOKENS = frozenset({"id", "ids"})
FORBIDDEN_TENANT_CANONICAL = frozenset({"merchant_id", "merchant_ids", "store_id", "store_ids", "tenant_id", "tenant_ids"})
FORBIDDEN_TENANT_COMPACT = frozenset({"merchantid", "merchantids", "storeid", "storeids", "tenantid", "tenantids"})
SENSITIVE_SINGLE_TOKENS = frozenset({
    "email", "phone", "phones", "mobile", "mobiles", "address", "addresses",
    "street", "postal", "zipcode", "iban", "ssn", "passport",
    "password", "passwd", "secret", "token", "cookie", "authorization",
    "bearer", "credential", "credentials", "jwt", "card",
})
SENSITIVE_TOKEN_PAIRS = frozenset({
    ("zip", "code"), ("postal", "code"), ("api", "key"), ("private", "key"), ("access", "key"),
    ("session", "id"), ("auth", "header"), ("credit", "card"), ("card", "number"),
    ("customer", "name"), ("buyer", "name"), ("recipient", "name"), ("user", "name"), ("full", "name"),
})
ISO_CURRENCY_SCALE = {
    "JPY": 0, "KRW": 0, "VND": 0,
    "USD": 2, "EUR": 2, "GBP": 2, "CNY": 2, "CAD": 2, "AUD": 2, "SGD": 2, "HKD": 2,
}
COVERAGE_VALUES = frozenset({"CLEAR", "PARTIAL", "UNREADABLE", "FAILED"})
DIRECTION_VALUES = frozenset({"INBOUND", "OUTBOUND"})
STRICT_ISO_TS_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$")
NAIVE_ISO_TS_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?$")

# Each entry maps field -> expected kind: "str", "dict", "list", "str_list", "int", "location", "iso_ts", "money"
REQUIRED_PAYLOAD_SCHEMA: dict[str, dict[str, str]] = {
    "catalog.variant": {
        "productRef": "str", "variantRef": "str", "sku": "str", "title": "str", "attributes": "dict",
    },
    "catalog.lot": {
        "variantRef": "str", "lotRef": "str", "specDigest": "str", "effectiveFrom": "iso_ts", "sourceDocumentRef": "str",
    },
    "catalog.supply_window": {
        "storeRef": "str", "market": "str", "externalListing": "str", "activeLotRefs": "str_list",
        "validFrom": "iso_ts", "timezone": "str",
    },
    "fulfillment.order_line": {
        "orderRef": "str", "lineRef": "str", "storeRef": "str", "market": "str", "sku": "str",
        "variantRef": "str", "quantity": "pos_int", "orderedAt": "iso_ts", "amount": "str", "currency": "str",
    },
    "fulfillment.shipment": {
        "orderRef": "str", "packageRef": "str", "lineRefs": "str_list", "status": "str",
    },
    "fulfillment.return_refund": {
        "orderRef": "str", "eventKind": "str", "amount": "str", "currency": "str",
    },
    "channel.listing": {
        "channel": "str", "storeRef": "str", "market": "str", "locale": "str",
        "externalListing": "str", "variantRef": "str", "mappingRevision": "str",
    },
    "channel.submission_receipt": {
        "operationId": "str", "externalListing": "str", "location": "location",
        "targetRevision": "str", "status": "str",
    },
    "channel.page_observation": {
        "externalListing": "str", "location": "location", "observedValue": "str",
        "coverage": "str", "method": "str",
    },
    "support.thread": {
        "channel": "str", "storeRef": "str", "threadRef": "str", "locale": "str", "status": "str",
    },
    "support.message": {
        "threadRef": "str", "messageRef": "str", "direction": "str",
        "redactedText": "str", "attachments": "list", "sentAt": "iso_ts",
    },
}


@dataclass(frozen=True)
class ValidationError:
    code: str
    field: str
    message: str


@dataclass(frozen=True)
class BatchReport:
    accepted: int
    deduplicated: int
    conflicted: int
    rejected: int
    errors: dict[int, tuple[ValidationError, ...]]

    @property
    def total(self) -> int:
        return self.accepted + self.deduplicated + self.conflicted + self.rejected


def _non_empty_str(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip()) and "\x00" not in value


def _is_pos_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value >= 1


def _key_tokens(key: str) -> list[str]:
    s = re.sub(r"([A-Z]+)([A-Z][a-z])", r"\1_\2", key)
    s = re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", s)
    raw_tokens = re.split(r"[^a-zA-Z0-9]+", s.lower())
    cleaned = [re.sub(r"^\d+|\d+$", "", tok) for tok in raw_tokens]
    return [tok for tok in cleaned if tok]


SENSITIVE_SUBSTRINGS = (
    "password", "passwd", "secret", "token", "cookie", "authorization",
    "email", "iban", "apikey", "accesskey", "privatekey", "zipcode",
    "phonenumber", "customerphone", "buyerphone", "mobilenumber", "mobilephone",
    "customermobile", "buyermobile", "addressline", "streetaddress",
    "shippingaddress", "billingaddress", "customeraddress", "buyeraddress",
    "postalcode", "customername", "buyername", "recipientname", "fullname",
    "creditcard", "cardnumber",
)


def _classify_forbidden_key(key: str) -> str | None:
    if not key or not key.strip():
        return "INVALID_FIELD"
    tokens = _key_tokens(key)
    canonical = "_".join(tokens)
    compact = re.sub(r"[^a-z]", "", key.lower())
    if not tokens and not compact:
        return "INVALID_FIELD"
    token_set = set(tokens)
    if (
        canonical in FORBIDDEN_TENANT_CANONICAL
        or compact in FORBIDDEN_TENANT_COMPACT
        or (bool(token_set & TENANT_SCOPE_TOKENS) and bool(token_set & ID_TOKENS))
    ):
        return "FORBIDDEN_TENANT_OVERRIDE"
    if token_set & SENSITIVE_SINGLE_TOKENS:
        return "SENSITIVE_FIELD"
    if any(sub in compact for sub in SENSITIVE_SUBSTRINGS):
        return "SENSITIVE_FIELD"
    for left, right in SENSITIVE_TOKEN_PAIRS:
        if left in token_set and right in token_set:
            return "SENSITIVE_FIELD"
    return None


def is_forbidden_payload_key(key: str) -> bool:
    """Return True if key is blank, contains NUL, or is a forbidden tenant override / PII / credential key."""
    return not isinstance(key, str) or "\x00" in key or _classify_forbidden_key(key) is not None


def _scan_keys(obj: Any, prefix: str, errors: list[ValidationError]) -> None:
    if isinstance(obj, dict):
        for k, v in obj.items():
            path = f"{prefix}.{k}" if prefix else str(k)
            if not isinstance(k, str):
                errors.append(ValidationError("INVALID_FIELD", path, "Payload object keys must be strings"))
            elif "\x00" in k:
                errors.append(ValidationError("INVALID_FIELD", path, "Payload object key must not contain NUL bytes"))
            else:
                code = _classify_forbidden_key(k)
                if code == "FORBIDDEN_TENANT_OVERRIDE":
                    errors.append(ValidationError(code, path, f"Server binds tenant/store; reject client field {k}"))
                elif code == "SENSITIVE_FIELD":
                    errors.append(ValidationError(code, path, f"Forbidden sensitive key: {k}"))
                elif code == "INVALID_FIELD":
                    errors.append(ValidationError(code, path, f"Invalid blank/non-identifier payload key: {k!r}"))
            _scan_keys(v, path, errors)
    elif isinstance(obj, (list, tuple)):
        for i, item in enumerate(obj):
            _scan_keys(item, f"{prefix}[{i}]", errors)
    elif isinstance(obj, str):
        if "\x00" in obj:
            errors.append(ValidationError("INVALID_FIELD", prefix, "Payload string value must not contain NUL bytes"))
    elif isinstance(obj, float):
        if not math.isfinite(obj):
            errors.append(ValidationError("INVALID_FIELD", prefix, "Payload numeric value must be finite"))


def _parse_iso_ts(value: Any, field: str, errors: list[ValidationError]) -> datetime | None:
    if not _non_empty_str(value):
        errors.append(ValidationError("MISSING_FIELD", field, f"{field} must be a non-empty ISO-8601 timestamp"))
        return None
    if value != value.strip():
        errors.append(ValidationError("INVALID_TIMESTAMP", field, f"{field} must not have surrounding whitespace"))
        return None
    if NAIVE_ISO_TS_RE.fullmatch(value):
        errors.append(ValidationError("MISSING_TIMEZONE", field, f"{field} must include an explicit timezone offset"))
        return None
    if not STRICT_ISO_TS_RE.fullmatch(value):
        errors.append(ValidationError("INVALID_TIMESTAMP", field, f"{field} is not strict ISO-8601 (YYYY-MM-DDTHH:MM:SSZ or ±HH:MM)"))
        return None
    raw = value[:-1] + "+00:00" if value.endswith("Z") else value
    try:
        dt = datetime.fromisoformat(raw)
    except ValueError:
        errors.append(ValidationError("INVALID_TIMESTAMP", field, f"{field} is not a valid calendar ISO-8601 timestamp"))
        return None
    if dt.tzinfo is None or dt.utcoffset() is None:
        errors.append(ValidationError("MISSING_TIMEZONE", field, f"{field} must include an explicit timezone offset"))
        return None
    return dt


def _check_money(amount: Any, currency: Any, errors: list[ValidationError]) -> None:
    if not isinstance(currency, str) or not re.fullmatch(r"[A-Z]{3}", currency, re.ASCII):
        errors.append(ValidationError("INVALID_CURRENCY", "payload.currency", "currency must be 3 uppercase ISO 4217 letters"))
        return
    if not isinstance(amount, str) or not re.fullmatch(r"\d+(?:\.\d+)?", amount, re.ASCII):
        errors.append(ValidationError("INVALID_AMOUNT", "payload.amount", "amount must be a non-negative ASCII decimal string"))
        return
    try:
        dec = Decimal(amount)
    except InvalidOperation:
        errors.append(ValidationError("INVALID_AMOUNT", "payload.amount", "amount is not a valid decimal"))
        return
    if dec < 0:
        errors.append(ValidationError("INVALID_AMOUNT", "payload.amount", "amount must be non-negative"))
        return
    expected_scale = ISO_CURRENCY_SCALE.get(currency)
    if expected_scale is not None:
        actual_scale = len(amount.split(".", 1)[1]) if "." in amount else 0
        if actual_scale != expected_scale:
            errors.append(
                ValidationError(
                    "INVALID_AMOUNT",
                    "payload.amount",
                    f"{currency} requires {expected_scale} decimal places, got {actual_scale}",
                )
            )


def _normalize_utc(ts: str) -> str:
    raw = ts[:-1] + "+00:00" if ts.endswith("Z") else ts
    return datetime.fromisoformat(raw).astimezone(timezone.utc).isoformat()


def _content_digest(
    record_type: str, data_class: str, locator: str, observed_at: str, payload: dict[str, Any]
) -> str:
    canonical = json.dumps(
        {
            "recordType": record_type,
            "dataClass": data_class,
            "locator": locator,
            "observedAtUtc": _normalize_utc(observed_at),
            "payload": payload,
        },
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=False,
        allow_nan=False,
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _validate_typed_field(name: str, expected: str, value: Any, errors: list[ValidationError]) -> Any:
    path = f"payload.{name}"
    if value is None:
        errors.append(ValidationError("MISSING_FIELD", path, f"Missing required payload field: {name}"))
        return None
    if expected == "str":
        if not _non_empty_str(value):
            errors.append(ValidationError("INVALID_FIELD", path, f"{name} must be a non-empty string"))
    elif expected == "dict":
        if not isinstance(value, dict):
            errors.append(ValidationError("INVALID_FIELD", path, f"{name} must be a JSON object"))
    elif expected == "list":
        if not isinstance(value, list):
            errors.append(ValidationError("INVALID_FIELD", path, f"{name} must be a JSON array"))
    elif expected == "str_list":
        if not isinstance(value, list) or not value or not all(_non_empty_str(x) for x in value):
            errors.append(ValidationError("INVALID_FIELD", path, f"{name} must be a non-empty list of non-empty strings"))
    elif expected == "pos_int":
        if not _is_pos_int(value):
            errors.append(ValidationError("INVALID_QUANTITY", path, f"{name} must be a positive integer"))
    elif expected == "iso_ts":
        return _parse_iso_ts(value, path, errors)
    elif expected == "location":
        if not isinstance(value, dict) or not _non_empty_str(value.get("kind")) or not _non_empty_str(value.get("slot")):
            errors.append(ValidationError("INVALID_FIELD", path, "location must be an object with non-empty kind and slot"))
    return value


def validate_envelope(
    doc: Any,
    *,
    ingested_at: datetime | None = None,
    allow_sandbox_class: bool = True,
) -> list[ValidationError]:
    errors: list[ValidationError] = []
    if not isinstance(doc, dict):
        return [ValidationError("INVALID_ENVELOPE", "$", "Envelope must be a JSON object")]

    for k in doc:
        if not isinstance(k, str):
            errors.append(ValidationError("UNKNOWN_FIELD", str(k), "Top-level keys must be strings"))
            continue
        if k not in ALLOWED_TOP_KEYS:
            forbidden = _classify_forbidden_key(k)
            if forbidden == "FORBIDDEN_TENANT_OVERRIDE":
                errors.append(ValidationError(forbidden, k, f"Server binds tenant/store; reject client field {k}"))
            elif forbidden == "SENSITIVE_FIELD":
                errors.append(ValidationError(forbidden, k, f"Forbidden sensitive top-level key: {k}"))
            else:
                errors.append(ValidationError("UNKNOWN_FIELD", k, f"Unsupported top-level key: {k}"))

    if doc.get("contractVersion") != CONTRACT_VERSION:
        errors.append(ValidationError("INVALID_VERSION", "contractVersion", f"Unsupported contractVersion, expected {CONTRACT_VERSION}"))

    record_type = doc.get("recordType")
    valid_record_type = isinstance(record_type, str) and record_type in REQUIRED_PAYLOAD_SCHEMA
    if not valid_record_type:
        errors.append(ValidationError("UNKNOWN_RECORD_TYPE", "recordType", f"Unsupported recordType: {record_type!r}"))

    for req in ("sourceSystem", "connectionId", "sourceEventId", "sourceRevision", "locator"):
        if not _non_empty_str(doc.get(req)):
            errors.append(ValidationError("MISSING_FIELD", req, f"{req} must be a non-empty string"))

    allowed_classes = BASE_DATA_CLASSES | ({"SANDBOX"} if allow_sandbox_class else set())
    data_class = doc.get("dataClass")
    if not isinstance(data_class, str) or data_class not in allowed_classes:
        errors.append(ValidationError("INVALID_DATA_CLASS", "dataClass", f"dataClass must be one of {sorted(allowed_classes)}"))

    now = ingested_at if ingested_at is not None else datetime.now(timezone.utc)
    if now.tzinfo is None:
        raise ValueError("ingested_at must be timezone-aware")
    observed = _parse_iso_ts(doc.get("observedAt"), "observedAt", errors)
    received = _parse_iso_ts(doc.get("receivedAt"), "receivedAt", errors)
    if observed is not None and received is not None:
        if observed > received:
            errors.append(ValidationError("TIMESTAMP_ORDER", "observedAt", "observedAt must not be later than receivedAt"))
        if observed > now or received > now:
            errors.append(ValidationError("FUTURE_TIMESTAMP", "receivedAt", "observedAt and receivedAt must not be later than ingestedAt"))

    payload = doc.get("payload")
    if not isinstance(payload, dict):
        errors.append(ValidationError("INVALID_PAYLOAD", "payload", "payload must be a JSON object"))
        return errors

    _scan_keys(payload, "payload", errors)

    if valid_record_type:
        parsed_fields: dict[str, Any] = {}
        for field, kind in REQUIRED_PAYLOAD_SCHEMA[record_type].items():
            if field not in payload:
                errors.append(ValidationError("MISSING_FIELD", f"payload.{field}", f"Missing required payload field: {field}"))
            else:
                parsed_fields[field] = _validate_typed_field(field, kind, payload[field], errors)

        if record_type in ("fulfillment.order_line", "fulfillment.return_refund") and "amount" in payload and "currency" in payload:
            _check_money(payload["amount"], payload["currency"], errors)
        if record_type == "fulfillment.return_refund" and "itemCount" in payload and payload["itemCount"] is not None:
            if not _is_pos_int(payload["itemCount"]):
                errors.append(ValidationError("INVALID_QUANTITY", "payload.itemCount", "itemCount must be a positive integer"))
        if record_type == "catalog.supply_window" and "validTo" in payload and payload["validTo"] is not None:
            valid_to = _parse_iso_ts(payload["validTo"], "payload.validTo", errors)
            valid_from = parsed_fields.get("validFrom")
            if isinstance(valid_from, datetime) and valid_to is not None and valid_from > valid_to:
                errors.append(ValidationError("TIMESTAMP_ORDER", "payload.validTo", "validTo must not be earlier than validFrom"))
        if record_type == "channel.page_observation":
            cov = payload.get("coverage")
            if not isinstance(cov, str) or cov not in COVERAGE_VALUES:
                errors.append(ValidationError("INVALID_FIELD", "payload.coverage", f"coverage must be one of {sorted(COVERAGE_VALUES)}"))
        if record_type == "support.message":
            direction = payload.get("direction")
            if not isinstance(direction, str) or direction not in DIRECTION_VALUES:
                errors.append(ValidationError("INVALID_FIELD", "payload.direction", f"direction must be one of {sorted(DIRECTION_VALUES)}"))

    return errors


def validate_batch(
    records: list[Any],
    *,
    ingested_at: datetime | None = None,
    allow_sandbox_class: bool = True,
) -> BatchReport:
    accepted = 0
    deduplicated = 0
    conflicted = 0
    rejected = 0
    errors_by_index: dict[int, tuple[ValidationError, ...]] = {}
    seen: dict[tuple[str, str, str, str], str] = {}

    for idx, doc in enumerate(records):
        errs = validate_envelope(doc, ingested_at=ingested_at, allow_sandbox_class=allow_sandbox_class)
        if errs:
            rejected += 1
            errors_by_index[idx] = tuple(errs)
            continue
        dedup_key = (doc["connectionId"], doc["sourceSystem"], doc["sourceEventId"], doc["sourceRevision"])
        digest = _content_digest(doc["recordType"], doc["dataClass"], doc["locator"], doc["observedAt"], doc["payload"])
        prev = seen.get(dedup_key)
        if prev is None:
            seen[dedup_key] = digest
            accepted += 1
        elif prev == digest:
            deduplicated += 1
        else:
            conflicted += 1
            errors_by_index[idx] = (
                ValidationError("REVISION_CONFLICT", "sourceRevision", "Same connection/source key and revision with different content or metadata"),
            )

    return BatchReport(
        accepted=accepted,
        deduplicated=deduplicated,
        conflicted=conflicted,
        rejected=rejected,
        errors=errors_by_index,
    )


def main(argv: list[str]) -> int:
    if len(argv) not in (1, 2) or (len(argv) == 2 and argv[1] not in ("--allow-sandbox", "--disallow-sandbox")):
        print("Usage: python3 -I -B -X utf8 ops/sandbox/contract.py <envelopes.json> [--allow-sandbox|--disallow-sandbox]", file=sys.stderr)
        return 2
    path = Path(argv[0])
    try:
        records = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        print(f"Failed to read JSON envelopes from {path}: {exc}", file=sys.stderr)
        return 2
    if not isinstance(records, list):
        print("Expected a JSON array of envelopes", file=sys.stderr)
        return 2
    allow_sandbox = not (len(argv) == 2 and argv[1] == "--disallow-sandbox")
    report = validate_batch(records, allow_sandbox_class=allow_sandbox)
    print(
        f"total={report.total} accepted={report.accepted} deduplicated={report.deduplicated} "
        f"conflicted={report.conflicted} rejected={report.rejected}"
    )
    for idx, errs in sorted(report.errors.items()):
        for err in errs:
            print(f"[{idx}] {err.code} {err.field}: {err.message}", file=sys.stderr)
    return 0 if report.rejected == 0 and report.conflicted == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
