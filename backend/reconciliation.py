"""只读官方账单对账：消费覆盖、人工补录、缺失、歧义和重复分别呈现。"""
from __future__ import annotations

from collections import defaultdict
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
import sqlite3

from .import_bills import normalize_merchant, parse_bill

BOOK_TZ = timezone(timedelta(hours=8))
GENERIC_MERCHANTS = {"", "/", "-", "商户", "商家", "收款方", "微信", "微信支付", "支付宝", "支付宝支付", "银行卡", "银行交易", "未知商户", "消费", "支付", "转账", "付款"}
MATCH_WINDOW = (-2, 90)


def _table(conn, name):
    if not conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone():
        return []
    cursor = conn.execute(f'SELECT * FROM "{name}"')
    columns = [column[0] for column in cursor.description]
    return [dict(zip(columns, row)) for row in cursor.fetchall()]


def _ledger_snapshot(conn):
    # A phone sync can commit between two SELECTs. Use one read snapshot without
    # committing or rolling back a transaction owned by the API caller.
    owned = not conn.in_transaction
    if owned:
        conn.execute("BEGIN")
    try:
        return _table(conn, "phone_receipts"), _table(conn, "transactions")
    finally:
        if owned:
            conn.rollback()


def _timestamp(item):
    value = item.get("occurred_at")
    if not value:
        return None
    parsed = datetime.fromisoformat(value)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=BOOK_TZ)
    return parsed.timestamp()


def _delta(row, receipt):
    stamp, capture = _timestamp(row), receipt.get("captured_at")
    if stamp is None or type(capture) is not int or capture <= 0:
        return None
    return round(capture / 1000 - stamp, 3)


def _strong(row, receipt):
    """Return evidence method, never use substring or amount-only matching."""
    if row["source"] != receipt.get("source") or row["occurred_on"] != receipt.get("occurred_on"):
        return None
    if row["amount_cents"] != receipt.get("amount_cents") or receipt.get("kind") != "expense":
        return None
    left, right = row.get("order_hash"), receipt.get("order_hash")
    if left and right:
        return "order_hash" if left == right else None
    merchant = normalize_merchant(row["merchant"])
    if merchant in GENERIC_MERCHANTS or merchant != normalize_merchant(receipt.get("merchant")):
        return None
    delta = _delta(row, receipt)
    if delta is not None and MATCH_WINDOW[0] <= delta <= MATCH_WINDOW[1]:
        return "merchant_time_unique"
    return None


def _possible(row, receipt):
    return (receipt.get("kind") == "expense" and receipt.get("source") in {row["source"], "manual", None}
            and receipt.get("amount_cents") == row["amount_cents"]
            and receipt.get("occurred_on") == row["occurred_on"])


def _public(row):
    return {key: row.get(key) for key in ("id", "source", "file", "row", "occurred_on", "occurred_at", "merchant", "amount_cents", "order_hash")}


def reconcile_files(conn: sqlite3.Connection, files: list[dict], *, since: str | None = None,
                    until: str | None = None) -> dict:
    """files=[{path: Path, source: wechat|alipay|bank}]. Does no SQL mutation."""
    if since is not None:
        since = date.fromisoformat(since).isoformat()
    if until is not None:
        until = date.fromisoformat(until).isoformat()
    if since and until and since > until:
        raise ValueError("开始日期不能晚于结束日期")
    if not files:
        raise ValueError("请至少上传一份官方账单")
    rows, errors, warnings = [], [], [
        "覆盖率仅针对本次上传账单中成功支出的消费样本，不能证明所有账户或未来消费均被覆盖。",
        "无双方订单号时采用同渠道、同日、同分、非通用商户规范化全等、采集时间相对交易时间在 -2 至 +90 秒且双向唯一的推定；不是平台订单身份认证。",
        "人工补记或需逐笔确认的记录不计被动自动覆盖；退款和资金移动单列。",
    ]
    sources = []
    for supplied in files:
        path, source = Path(supplied["path"]), supplied.get("source")
        if source not in {"wechat", "alipay", "bank"}:
            raise ValueError("每份账单都必须明确选择来源")
        sources.append(source)
        try:
            parsed = parse_bill(path, source)
        except (ValueError, OSError) as exc:
            errors.append({"file": path.name, "row": None, "reason": str(exc)})
            continue
        errors.extend(parsed["errors"])
        warnings.extend(parsed["warnings"])
        for row in parsed["records"]:
            if (since and row["occurred_on"] < since) or (until and row["occurred_on"] > until):
                continue
            rows.append({**row, "status": "missing" if row["kind"] == "expense" else "excluded",
                         "reason": row["reason"] or ("非消费支出，不计自动覆盖分母" if row["kind"] != "expense" else "未发现对应手机凭证"),
                         "phone_ids": [], "transaction_ids": [], "match_method": None, "time_delta_seconds": None})

    # Deduplicate exports by provider order identity, never by same price alone.
    canonical, by_export = [], {}
    for row in rows:
        if row["kind"] != "expense":
            continue
        key = (row["source"], row["order_hash"]) if row["order_hash"] else (row["source"], row["id"])
        previous = by_export.get(key)
        if previous:
            if (row["amount_cents"], row["occurred_on"]) == (previous["amount_cents"], previous["occurred_on"]):
                row["status"], row["reason"] = "excluded", "同渠道同订单的重复导出行，仅计一个消费样本"
            else:
                errors.append({"file": row["file"], "row": row["row"], "reason": "同渠道同订单出现冲突的日期或金额"})
                row["status"], row["reason"] = "suspected", "订单信息冲突，无法确定消费样本"
                canonical.append(row)
        else:
            by_export[key] = row
            canonical.append(row)

    # Wallet-bank funding legs cannot be safely deduplicated from price alone.
    overlaps, official_buckets = set(), defaultdict(list)
    for row in canonical:
        official_buckets[(row["occurred_on"], row["amount_cents"])].append(row)
    for bucket in official_buckets.values():
        present_sources = {row["source"] for row in bucket}
        if "bank" in present_sources and len(present_sources) > 1:
            overlaps.update(row["id"] for row in bucket)
        for source in present_sources:
            same_source = [row for row in bucket if row["source"] == source]
            exports = {row["id"].split(":", 1)[0] for row in same_source}
            if len(exports) > 1 and any(not row["order_hash"] for row in same_source):
                overlaps.update(row["id"] for row in same_source)
    if overlaps:
        warnings.append("同日同额的银行/支付平台流水或无订单号重叠导出可能为同一资金移动，尚未消歧，不能据此宣称通过。")

    receipts, transactions = _ledger_snapshot(conn)
    tx_by_key = {tx.get("entry_key"): tx for tx in transactions if tx.get("entry_key")}
    ledger_buckets = defaultdict(list)
    for tx in transactions:
        if tx["type"] == "expense":
            ledger_buckets[(tx["occurred_on"], tx["amount_cents"])].append(tx)
    refunds = defaultdict(int)
    for receipt in receipts:
        if receipt.get("kind") == "refund":
            refunds[receipt.get("original_id")] += receipt["amount_cents"]
    expenses = [item for item in receipts if item.get("kind") == "expense"]
    for receipt in expenses:
        tx = tx_by_key.get(f"phone:{receipt['id']}")
        # Legacy receipts have no source/date; the ledger date is weak evidence only.
        receipt["occurred_on"] = receipt.get("occurred_on") or (tx.get("occurred_on") if tx else None)
        receipt["transaction_id"] = tx["id"] if tx else None
        expected = receipt["amount_cents"] - refunds[receipt["id"]]
        receipt["ledger_consistent"] = (expected == 0 and tx is None) or (
            expected > 0 and tx is not None and tx["type"] == "expense" and tx["amount_cents"] == expected
            and tx["occurred_on"] == receipt["occurred_on"])
    if expenses and any(not item.get("capture_mode") for item in expenses):
        warnings.append("旧手机凭证缺少采集方式或来源证据，仅能核对疑似关系，不计被动覆盖。")

    receipt_buckets = defaultdict(list)
    for receipt in expenses:
        receipt_buckets[(receipt.get("occurred_on"), receipt["amount_cents"])].append(receipt)

    candidates, reverse = {}, defaultdict(list)
    for row in canonical:
        found = [(item, _strong(row, item)) for item in receipt_buckets[(row["occurred_on"], row["amount_cents"])]]
        candidates[row["id"]] = [(item, method) for item, method in found if method]
        for item, _ in candidates[row["id"]]:
            reverse[item["id"]].append(row["id"])

    duplicates, duplicate_receipts = [], set()
    by_identity = defaultdict(list)
    for item in expenses:
        if not any(_possible(row, item) for row in official_buckets[(item.get("occurred_on"), item["amount_cents"])]):
            continue
        if item.get("source") and item.get("order_hash"):
            by_identity[(item["source"], item["order_hash"])].append(item)
    for items in by_identity.values():
        if len(items) > 1:
            duplicate_receipts.update(item["id"] for item in items)
            duplicates.append({"reason": "同渠道同订单对应多次手机入账", "phone_ids": [item["id"] for item in items],
                               "transaction_ids": [item["transaction_id"] for item in items if item["transaction_id"] is not None],
                               "row_ids": [row["id"] for item in items for row in official_buckets[(item.get("occurred_on"), item["amount_cents"])] if _possible(row, item)]})

    # More than one phone ledger event claiming a single official event is unsafe,
    # even without an order id; keep it visible as a suspected duplicate group.
    for row in canonical:
        matches = candidates[row["id"]]
        if len(matches) > 1 and not all(item["id"] in duplicate_receipts for item, _ in matches):
            duplicate_receipts.update(item["id"] for item, _ in matches)
            duplicates.append({"reason": "一个账单样本存在多个强候选，疑似重复入账，需核对", "phone_ids": [item["id"] for item, _ in matches],
                               "transaction_ids": [item["transaction_id"] for item, _ in matches if item["transaction_id"] is not None], "row_ids": [row["id"]]})

        nonphone = [tx for tx in ledger_buckets[(row["occurred_on"], row["amount_cents"])]
                    if not str(tx.get("entry_key") or "").startswith("phone:")]
        if matches and nonphone:
            duplicate_receipts.update(item["id"] for item, _ in matches)
            duplicates.append({"reason": "已匹配手机消费又存在同日同额的导入或手工账目，疑似跨来源重复入账",
                               "phone_ids": [item["id"] for item, _ in matches],
                               "transaction_ids": [tx["id"] for tx in nonphone] + [item["transaction_id"] for item, _ in matches if item["transaction_id"] is not None],
                               "row_ids": [row["id"]]})

        match_ids = {item["id"] for item, _ in matches}
        extra_manual = []
        for item in receipt_buckets[(row["occurred_on"], row["amount_cents"])]:
            if item["id"] in match_ids or item.get("capture_mode") == "passive" or not _possible(row, item):
                continue
            if row["order_hash"] and item.get("order_hash") and row["order_hash"] != item["order_hash"]:
                continue
            merchant = normalize_merchant(row["merchant"])
            delta = _delta(row, item)
            if merchant not in GENERIC_MERCHANTS and merchant == normalize_merchant(item.get("merchant")) and (delta is None or MATCH_WINDOW[0] <= delta <= MATCH_WINDOW[1]):
                extra_manual.append(item)
        if matches and extra_manual:
            duplicate_receipts.update(item["id"] for item, _ in matches)
            duplicates.append({"reason": "手机消费另有同商户同额且时间接近的人工补记，疑似重复入账",
                               "phone_ids": [item["id"] for item, _ in matches] + [item["id"] for item in extra_manual],
                               "transaction_ids": [item["transaction_id"] for item, _ in matches if item["transaction_id"] is not None] + [item["transaction_id"] for item in extra_manual if item["transaction_id"] is not None],
                               "row_ids": [row["id"]]})

    for row in canonical:
        matches = candidates[row["id"]]
        possible = [item for item in receipt_buckets[(row["occurred_on"], row["amount_cents"])] if _possible(row, item)]
        associated = [item for item, _ in matches] or possible
        row["phone_ids"] = [item["id"] for item in associated]
        row["transaction_ids"] = [item["transaction_id"] for item in associated if item["transaction_id"] is not None]
        if any(item["id"] in duplicate_receipts for item in associated):
            row["status"], row["reason"] = "duplicate", "存在重复入账或多个强候选，未计自动覆盖"
        elif row["id"] in overlaps:
            row["status"], row["reason"] = "suspected", "与其他官方账单同日同额，跨来源或导出重叠未消歧"
        elif len(matches) == 1 and len(reverse[matches[0][0]["id"]]) == 1:
            item, method = matches[0]
            row["match_method"], row["time_delta_seconds"] = method, _delta(row, item)
            if not item["ledger_consistent"]:
                row["status"], row["reason"] = "suspected", "手机回执存在，但账本金额、日期或退款关系不一致"
            elif item.get("capture_mode") == "passive" and item.get("source") != "manual":
                row["status"], row["reason"] = "matched", "订单一致" if method == "order_hash" else "同渠道同分同商户及限定时间窗双向唯一推定"
            else:
                row["status"], row["reason"] = "manual", "人工补记、逐笔确认或旧凭证，不计被动自动覆盖"
        elif matches or possible:
            row["status"], row["reason"] = "suspected", "仅有同日同额或非唯一候选，不能证明被动捕获"
        else:
            # Imports and desktop manual entries are visible but never automatic.
            ledger = ledger_buckets[(row["occurred_on"], row["amount_cents"])]
            if ledger:
                row["status"], row["reason"] = "suspected", "账本有同日同额记录，但无足够手机被动采集证据"
                row["transaction_ids"] = [tx["id"] for tx in ledger]

    total = len(canonical)
    count = lambda status: sum(row["status"] == status for row in canonical)
    automatic = count("matched")
    coverage = round(automatic * 100 / total, 2) if total else None
    summary = {"official_expenses": total, "automatic_matched": automatic, "manual_matched": count("manual"),
               "missing": count("missing"), "suspected": count("suspected"), "duplicate_groups": len(duplicates),
               "coverage_percent": coverage, "coverage_target": 95, "duplicate_target": 0,
               "passed": bool(total and automatic * 100 >= total * 95 and not duplicates and not errors and not count("suspected"))}
    return {"summary": summary,
            "rows": [{**_public(row), **{key: row[key] for key in ("status", "reason", "phone_ids", "transaction_ids", "match_method", "time_delta_seconds")}} for row in rows],
            "duplicates": duplicates, "warnings": list(dict.fromkeys(warnings)), "errors": errors,
            "scope": {"since": since, "until": until, "sources": sorted(set(sources)), "read_only": True,
                      "description": "仅本次上传官方账单、所选日期范围内的成功消费支出；重复导出订单只计一次，未消歧跨渠道资金流水不通过。"}}
