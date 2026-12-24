"""Standard read-only external integration contract validator (zero external deps)."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import json
from pathlib import Path
import re
import sys
from typing import Any

CONTRACT_VERSION = "1.0"
BASE_DATA_CLASSES = frozenset({"DEMO", "TEST", "LIVE"})
FORBIDDEN_TOP_KEYS = frozenset({"merchantId", "merchant_id", "storeId", "store_id", "tenantId", "tenant_id"})
SENSITIVE_KEY_RE = re.compile(
    r"(?:^|_|-)(?:email|phone|mobile|address|street|zipcode|postal|card|iban|password|secret|token|apikey|api_key|cookie|authorization|customer_name|buyer_name)$",
    re.IGNORECASE,
)
ISO_CURRENCY_SCALE = {
    "JPY": 0, "KRW": 0, "VND": 0,
    "USD": 2, "EUR": 2, "GBP": 2, "CNY": 2, "CAD": 2, "AUD": 2, "SGD": 2, "HKD": 2,
}
COVERAGE_VALUES = frozenset({"CLEAR", "PARTIAL", "UNREADABLE", "FAILED"})
DIRECTION_VALUES = frozenset({"INBOUND", "OUTBOUND"})

REQUIRED_PAYLOAD_FIELDS: dict[str, tuple[str, ...]] = {
    "catalog.variant": ("productRef", "variantRef", "sku", "title", "attributes"),
    "catalog.lot": ("variantRef", "lotRef", "specDigest", "effectiveFrom", "sourceDocumentRef"),
    "catalog.supply_window": ("storeRef", "market", "externalListing", "activeLotRefs", "validFrom", "timezone"),
    "fulfillment.order_line": ("orderRef", "lineRef", "storeRef", "market", "sku", "variantRef", "quantity", "orderedAt", "amount", "currency"),
    "fulfillment.shipment": ("orderRef", "packageRef", "lineRefs", "status"),
    "fulfillment.return_refund": ("orderRef", "eventKind", "amount", "currency"),
    "channel.listing": ("channel", "storeRef", "market", "locale", "externalListing", "variantRef", "mappingRevision"),
    "channel.submission_receipt": ("operationId", "externalListing", "location", "targetRevision", "status"),
    "channel.page_observation": ("externalListing", "location", "observedValue", "coverage", "method"),
    "support.thread": ("channel", "storeRef", "threadRef", "locale", "status"),
    "support.message": ("threadRef", "messageRef", "direction", "redactedText", "attachments", "sentAt"),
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
    return isinstance(value, str) and bool(value.strip())


def _parse_iso_ts(value: Any, field: str, errors: list[ValidationError]) -> datetime | None:
    if not _non_empty_str(value):
        errors.append(ValidationError("MISSING_FIELD", field, f"{field} must be a non-empty ISO-8601 timestamp"))
        return None
    raw = value.replace("Z", "+00:00") if value.endswith("Z") else value
    try:
        dt = datetime.fromisoformat(raw)
    except ValueError:
        errors.append(ValidationError("INVALID_TIMESTAMP", field, f"{field} is not valid ISO-8601"))
        return None
    if dt.tzinfo is None or dt.utcoffset() is None:
        errors.append(ValidationError("MISSING_TIMEZONE", field, f"{field} must include an explicit timezone offset"))
        return None
    return dt


def _normalize_key(key: str) -> str:
    return re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", key).lower()


def _scan_sensitive_keys(obj: Any, prefix: str, errors: list[ValidationError]) -> None:
    if isinstance(obj, dict):
        for k, v in obj.items():
            path = f"{prefix}.{k}" if prefix else str(k)
            if isinstance(k, str) and SENSITIVE_KEY_RE.search(_normalize_key(k)):
                errors.append(ValidationError("SENSITIVE_FIELD", path, f"Forbidden sensitive key in payload: {k}"))
            _scan_sensitive_keys(v, path, errors)
    elif isinstance(obj, list):
        for i, item in enumerate(obj):
            _scan_sensitive_keys(item, f"{prefix}[{i}]", errors)


def _check_money(amount: Any, currency: Any, errors: list[ValidationError]) -> None:
    if not isinstance(currency, str) or not re.fullmatch(r"[A-Z]{3}", currency):
        errors.append(ValidationError("INVALID_CURRENCY", "payload.currency", "currency must be 3 uppercase ISO 4217 letters"))
        return
    if not isinstance(amount, str) or not re.fullmatch(r"\d+(?:\.\d+)?", amount):
        errors.append(ValidationError("INVALID_AMOUNT", "payload.amount", "amount must be a non-negative decimal string"))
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


def _payload_digest(record_type: str, payload: dict[str, Any]) -> str:
    canonical = json.dumps({"recordType": record_type, "payload": payload}, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def validate_envelope(
    doc: Any,
    *,
    ingested_at: datetime | None = None,
    allow_sandbox_class: bool = False,
) -> list[ValidationError]:
    errors: list[ValidationError] = []
    if not isinstance(doc, dict):
        return [ValidationError("INVALID_ENVELOPE", "$", "Envelope must be a JSON object")]

    for key in FORBIDDEN_TOP_KEYS:
        if key in doc:
            errors.append(ValidationError("FORBIDDEN_TENANT_OVERRIDE", key, f"Server binds tenant/store; reject client field {key}"))

    if doc.get("contractVersion") != CONTRACT_VERSION:
        errors.append(ValidationError("INVALID_VERSION", "contractVersion", f"Unsupported contractVersion, expected {CONTRACT_VERSION}"))

    record_type = doc.get("recordType")
    if record_type not in REQUIRED_PAYLOAD_FIELDS:
        errors.append(ValidationError("UNKNOWN_RECORD_TYPE", "recordType", f"Unsupported recordType: {record_type}"))

    for req in ("sourceSystem", "connectionId", "sourceEventId", "sourceRevision", "locator"):
        if not _non_empty_str(doc.get(req)):
            errors.append(ValidationError("MISSING_FIELD", req, f"{req} must be a non-empty string"))

    allowed_classes = BASE_DATA_CLASSES | ({"SANDBOX"} if allow_sandbox_class else set())
    data_class = doc.get("dataClass")
    if data_class not in allowed_classes:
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

    _scan_sensitive_keys(payload, "payload", errors)

    if record_type in REQUIRED_PAYLOAD_FIELDS:
        for field in REQUIRED_PAYLOAD_FIELDS[record_type]:
            if field not in payload or payload[field] is None:
                errors.append(ValidationError("MISSING_FIELD", f"payload.{field}", f"Missing required payload field: {field}"))
            elif isinstance(payload[field], str) and not payload[field].strip():
                errors.append(ValidationError("MISSING_FIELD", f"payload.{field}", f"Empty required payload field: {field}"))

        if record_type in ("fulfillment.order_line", "fulfillment.return_refund") and "amount" in payload and "currency" in payload:
            _check_money(payload["amount"], payload["currency"], errors)
        if record_type == "fulfillment.order_line":
            qty = payload.get("quantity")
            if not isinstance(qty, int) or isinstance(qty, bool) or qty < 1:
                errors.append(ValidationError("INVALID_QUANTITY", "payload.quantity", "quantity must be a positive integer"))
            if "orderedAt" in payload:
                _parse_iso_ts(payload.get("orderedAt"), "payload.orderedAt", errors)
        if record_type == "catalog.supply_window":
            lots = payload.get("activeLotRefs")
            if not isinstance(lots, list) or not lots or not all(_non_empty_str(x) for x in lots):
                errors.append(ValidationError("INVALID_FIELD", "payload.activeLotRefs", "activeLotRefs must be a non-empty list of strings"))
            if "validFrom" in payload:
                _parse_iso_ts(payload.get("validFrom"), "payload.validFrom", errors)
        if record_type == "channel.page_observation":
            if payload.get("coverage") not in COVERAGE_VALUES:
                errors.append(ValidationError("INVALID_FIELD", "payload.coverage", f"coverage must be one of {sorted(COVERAGE_VALUES)}"))
        if record_type == "support.message":
            if payload.get("direction") not in DIRECTION_VALUES:
                errors.append(ValidationError("INVALID_FIELD", "payload.direction", f"direction must be one of {sorted(DIRECTION_VALUES)}"))
            if "sentAt" in payload:
                _parse_iso_ts(payload.get("sentAt"), "payload.sentAt", errors)

    return errors


def validate_batch(
    records: list[Any],
    *,
    ingested_at: datetime | None = None,
    allow_sandbox_class: bool = False,
) -> BatchReport:
    accepted = 0
    deduplicated = 0
    conflicted = 0
    rejected = 0
    errors_by_index: dict[int, tuple[ValidationError, ...]] = {}
    seen: dict[tuple[str, str, str], str] = {}

    for idx, doc in enumerate(records):
        errs = validate_envelope(doc, ingested_at=ingested_at, allow_sandbox_class=allow_sandbox_class)
        if errs:
            rejected += 1
            errors_by_index[idx] = tuple(errs)
            continue
        dedup_key = (doc["sourceSystem"], doc["sourceEventId"], doc["sourceRevision"])
        digest = _payload_digest(doc["recordType"], doc["payload"])
        prev = seen.get(dedup_key)
        if prev is None:
            seen[dedup_key] = digest
            accepted += 1
        elif prev == digest:
            deduplicated += 1
        else:
            conflicted += 1
            errors_by_index[idx] = (
                ValidationError("REVISION_CONFLICT", "sourceRevision", "Same source key and revision with different payload"),
            )

    return BatchReport(
        accepted=accepted,
        deduplicated=deduplicated,
        conflicted=conflicted,
        rejected=rejected,
        errors=errors_by_index,
    )


def main(argv: list[str]) -> int:
    if len(argv) not in (1, 2) or (len(argv) == 2 and argv[1] != "--allow-sandbox"):
        print("Usage: python3 -I -B -X utf8 ops/sandbox/contract.py <envelopes.json> [--allow-sandbox]", file=sys.stderr)
        return 2
    path = Path(argv[0])
    records = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(records, list):
        print("Expected a JSON array of envelopes", file=sys.stderr)
        return 2
    report = validate_batch(records, allow_sandbox_class=(len(argv) == 2))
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
