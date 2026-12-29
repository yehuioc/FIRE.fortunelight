"""官方账单解析与谨慎导入。解析只读；CLI 默认预览，--apply 才备份写入。"""
from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import re
import sqlite3
import unicodedata
from contextlib import closing
from datetime import date, datetime
from decimal import Decimal, InvalidOperation
from pathlib import Path

try:
    from .database import DB_PATH, backup_database, db, init_connection, init_db
except ImportError:
    from database import DB_PATH, backup_database, db, init_connection, init_db

ROOT = Path(__file__).resolve().parents[1]
DB = DB_PATH
IMPORTS = ROOT / "imports"
CUTOFF_DATE = "0001-01-01"
SOURCES = {"wechat", "alipay", "bank"}


def clean(value) -> str:
    text = str(value if value is not None else "").strip().strip("\ufeff").strip()
    return text.lstrip("'\t").strip()


def normalize_merchant(value) -> str:
    return re.sub(r"\s+", "", unicodedata.normalize("NFKC", clean(value))).casefold()


def order_hash(value) -> str | None:
    if isinstance(value, float) or (isinstance(value, int) and abs(value) > 9_007_199_254_740_991):
        raise ValueError("订单号被表格保存为可能丢失精度的数字，请重新导出文本订单号")
    value = clean(value)
    if not value or value in {"/", "-", "--", "无", "None"}:
        return None
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _amount(value) -> int:
    raw = clean(value).replace(",", "").replace("¥", "").replace("￥", "")
    raw = re.sub(r"^([+-])\s+", r"\1", raw)
    if not re.fullmatch(r"[+-]?\d+(?:\.\d{1,2})?", raw):
        raise ValueError("金额必须为精确到分的数字")
    try:
        number = Decimal(raw) * 100
        if not number.is_finite() or abs(number) > 9_007_199_254_740_991:
            raise ValueError("金额超出支持范围")
        return int(number)
    except InvalidOperation as exc:
        raise ValueError("金额无效") from exc


def _when(value) -> tuple[str, str | None]:
    if isinstance(value, datetime):
        return value.date().isoformat(), value.isoformat(timespec="seconds")
    if isinstance(value, date):
        return value.isoformat(), None
    raw = clean(value).replace("/", "-").replace("年", "-").replace("月", "-").replace("日", "")
    raw = re.sub(r"\s+", " ", raw)
    if re.fullmatch(r"\d{8}", raw):
        raw = f"{raw[:4]}-{raw[4:6]}-{raw[6:]}"
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            parsed = datetime.strptime(raw, fmt)
            return parsed.date().isoformat(), parsed.isoformat(timespec="seconds") if "%S" in fmt else None
        except ValueError:
            continue
    raise ValueError("日期或交易时间无效")


ALIASES = {
    "when": ("交易时间", "交易日期", "记账日期", "记账日", "日期", "入账日期", "入账日"),
    "amount": ("金额(元)", "金额（元）", "金额", "交易金额", "交易金额(元)", "交易金额（元）", "发生额", "发生额(元)", "收支金额", "收入/支出金额", "收入/支出金额(元)", "收入/支出金额（元）"),
    "direction": ("收/支", "收支", "收支类型", "借贷标志", "收/付款"),
    "merchant": ("交易对方", "对方户名", "对方名称", "对方账户名称", "户名"),
    "product": ("商品", "商品说明", "摘要", "说明", "用途", "交易摘要"),
    "status": ("当前状态", "交易状态", "状态"),
    "order": ("交易单号", "交易订单号", "交易流水号", "流水号", "业务流水号"),
    "merchant_order": ("商户单号", "商户订单号"),
    "method": ("支付方式", "收/付款方式", "付款方式"),
    "category": ("交易类型", "交易分类"),
    "note": ("备注",),
    "debit": ("支出金额", "借方发生额", "借方发生额(元)", "借方金额"),
    "credit": ("收入金额", "贷方发生额", "贷方发生额(元)", "贷方金额"),
}


def _header_key(value) -> str:
    return re.sub(r"\s+", "", clean(value))


def _mapping(header) -> dict:
    found = {_header_key(value): i for i, value in enumerate(header)}
    return {key: next((found[alias] for alias in aliases if alias in found), None) for key, aliases in ALIASES.items()}


def _is_header(row) -> bool:
    fields = _mapping(row)
    return fields["when"] is not None and (fields["amount"] is not None or fields["debit"] is not None or fields["credit"] is not None)


def _read_rows(path: Path) -> list:
    suffix = path.suffix.lower()
    if suffix == ".csv":
        raw = path.read_bytes()
        for encoding in ("utf-8-sig", "gb18030"):
            try:
                content = raw.decode(encoding, errors="strict")
            except UnicodeError:
                continue
            rows = list(csv.reader(io.StringIO(content)))
            if any(_is_header(row) for row in rows):
                return list(enumerate(rows, 1))
        raise ValueError("CSV 编码或表头无法识别（支持 UTF-8/GB18030）")
    if suffix == ".xlsx":
        try:
            import openpyxl
        except ImportError as exc:
            raise ValueError("读取 XLSX 需要安装 backend/requirements-import.txt") from exc
        with path.open("rb") as stream:
            workbook = openpyxl.load_workbook(stream, read_only=True, data_only=True)
            try:
                return list(enumerate(workbook.active.iter_rows(values_only=True), 1))
            finally:
                workbook.close()
    if suffix == ".pdf":
        try:
            import fitz
        except ImportError as exc:
            raise ValueError("读取 PDF 需要安装 backend/requirements-import.txt") from exc
        rows = []
        with fitz.open(str(path)) as document:
            for page_index, page in enumerate(document):
                for table in page.find_tables().tables:
                    for row_index, row in enumerate(table.extract()):
                        rows.append((f"p{page_index + 1}:r{row_index + 1}", row))
        if not rows:
            raise ValueError("PDF 未识别到结构化表格；请使用原始 CSV，扫描件不能可靠对账")
        return rows
    raise ValueError("仅支持 CSV / XLSX / 结构化 PDF")


def parse_bill(path: Path, source: str | None = None) -> dict:
    """不写账本。保留订单哈希、秒级交易时间及不可解析行，避免静默缩小分母。"""
    path = Path(path)
    if source is not None and source not in SOURCES:
        raise ValueError("账单来源须为 wechat、alipay 或 bank")
    try:
        raw_rows = _read_rows(path)
    except (ValueError, OSError):
        raise
    except Exception as exc:
        # Archive/XML/PDF libraries have distinct corruption exceptions. Keep them
        # at the parser boundary so uploaded corrupt files cannot become HTTP 500.
        raise ValueError(f"文件无法解析（{type(exc).__name__}），请重新导出原始账单") from exc
    header_index = next((i for i, (_, row) in enumerate(raw_rows) if _is_header(row)), None)
    if header_index is None:
        raise ValueError("账单表头无法识别")
    header = raw_rows[header_index][1]
    fields = _mapping(header)
    if source is None:
        joined = " ".join(clean(v) for _, row in raw_rows[:header_index + 1] for v in row)
        if "微信" in joined or "微信" in path.name or ("商品" in header and "交易单号" in header):
            source = "wechat"
        elif "支付宝" in joined or "alipay" in path.name.lower() or "交易订单号" in header:
            source = "alipay"
        else:
            source = "bank"
    result = {"file": path.name, "source": source, "records": [], "errors": [], "warnings": []}
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    occurrences = {}
    order_values = {}
    for row_number, row in raw_rows[header_index + 1:]:
        if not any(clean(value) for value in row) or _is_header(row):
            continue
        first = clean(row[0]) if row else ""
        if first.startswith(("---", "===", "共", "合计", "总计", "说明", "注：", "注:", "导出", "温馨提示", "收入：", "收入:", "支出：", "支出:", "不计收支：", "不计收支:")):
            continue
        def get(key):
            index = fields[key]
            return row[index] if index is not None and index < len(row) else ""
        try:
            occurred_on, occurred_at = _when(get("when"))
            amount_value = get("amount")
            direction = clean(get("direction"))
            if not clean(amount_value) and (fields["debit"] is not None or fields["credit"] is not None):
                debit = abs(_amount(get("debit"))) if clean(get("debit")) not in {"", "-", "/"} else 0
                credit = abs(_amount(get("credit"))) if clean(get("credit")) not in {"", "-", "/"} else 0
                if bool(debit) == bool(credit):
                    raise ValueError("收入与支出金额无法唯一判断")
                signed = -debit if debit else credit
            else:
                signed = _amount(amount_value)
            amount = abs(signed)
            if amount == 0:
                raise ValueError("零金额行不用于验收，请核对原账单")
            category, state = clean(get("category")), clean(get("status"))
            product = clean(get("product"))
            if "支出" in direction or direction in {"支", "借", "借方"}:
                kind = "expense"
            elif "收入" in direction or direction in {"收", "贷", "贷方"}:
                kind = "income"
            elif "不计" in direction or "中性" in direction:
                kind = "transfer"
            elif source == "bank" and (signed < 0 or clean(amount_value).startswith("+") or fields["debit"] is not None or fields["credit"] is not None):
                kind = "expense" if signed < 0 else "income"
            else:
                raise ValueError("无法判断收支方向；银行无符号金额须有收支或借贷列")
            if source == "bank" and ((signed < 0 and kind == "income") or (clean(amount_value).startswith("+") and kind == "expense")):
                raise ValueError("银行金额符号与收支方向冲突")
            reason = ""
            if state and not any(word in state for word in ("成功", "完成", "已支付", "已收款", "已收钱", "已转账", "已到账", "已扣款", "入账", "退款", "失败", "关闭", "取消", "未支付", "待支付", "待收款", "处理中", "进行中")):
                raise ValueError("无法判断交易状态是否完成，请核对该行原始状态")
            if any(word in state for word in ("失败", "已关闭", "已取消", "未支付", "待支付", "待收款", "处理中", "进行中")):
                kind, reason = "excluded", "账单标注未成功支付"
            elif "退款" in category or (kind != "expense" and "退款" in product):
                kind, reason = "refund", "退款另列，不作为新消费或新增收入"
            elif kind == "transfer":
                reason = "不计收支或内部资金移动，非消费样本"
            elif any(word in category + (product if source == "bank" else "") for word in ("转账", "红包", "提现", "充值", "还款", "理财", "基金", "证券")):
                kind, reason = "transfer", "资金移动或理财，非消费样本"
            merchant = clean(get("merchant"))
            note = " | ".join(dict.fromkeys(value for value in (merchant, product, clean(get("note"))) if value and value not in {"/", "-"}))
            order = order_hash(get("order"))
            if order:
                identity = (kind, occurred_on, amount)
                if order in order_values and order_values[order] != identity:
                    raise ValueError("同一订单存在冲突的收支、日期或金额")
                order_values[order] = identity
            signature = json.dumps([occurred_on, occurred_at, kind, amount, merchant, note], ensure_ascii=False)
            occurrences[signature] = occurrences.get(signature, 0) + 1
            key = f"bill:{source}:{order}" if order else "bill:" + hashlib.sha256(f"{digest}:{signature}:{occurrences[signature]}".encode()).hexdigest()
            result["records"].append({"id": f"{digest[:16]}:{row_number}", "source": source, "file": path.name,
                "row": row_number, "occurred_on": occurred_on, "occurred_at": occurred_at,
                "kind": kind, "amount_cents": amount, "merchant": merchant, "order_hash": order,
                "merchant_order_hash": order_hash(get("merchant_order")), "method": clean(get("method")),
                "note": note[:500], "entry_key": key, "reason": reason})
        except (ValueError, TypeError) as exc:
            result["errors"].append({"file": path.name, "row": row_number, "reason": str(exc)})
    if not result["records"] and not result["errors"]:
        result["warnings"].append("账单没有可读取的交易行")
    return result


def ensure_schema(conn: sqlite3.Connection) -> None:
    init_connection(conn)


def _import_compat(path: Path, conn: sqlite3.Connection, source: str) -> dict:
    """Legacy parser entry points retain their stats shape, using the one parser."""
    parsed = parse_bill(path, source)
    stats = {"total": len(parsed["records"]) + len(parsed["errors"]), "inserted": 0, "duped": 0,
             "skipped_cutoff": 0, "skipped_parse": len(parsed["errors"]), "income_amt": 0.0, "expense_amt": 0.0}
    selected = [item for item in parsed["records"] if item["occurred_on"] >= CUTOFF_DATE]
    preview = import_preview(conn, selected)
    if parsed["errors"] or preview["blocked"]:
        raise ValueError("账单存在解析错误或疑似重复，未写入，请先只读对账")
    for item in parsed["records"]:
        if item["occurred_on"] < CUTOFF_DATE:
            stats["skipped_cutoff"] += 1
            continue
        if item["kind"] not in {"income", "expense"}:
            stats["skipped_parse"] += 1
            continue
        cursor = conn.execute("""INSERT OR IGNORE INTO transactions
            (occurred_on,type,amount,amount_cents,note,created_at,entry_key) VALUES(?,?,?,?,?,?,?)""",
            (item["occurred_on"], item["kind"], item["amount_cents"] / 100, item["amount_cents"],
             item["note"], datetime.now().isoformat(), item["entry_key"]))
        if cursor.rowcount:
            stats["inserted"] += 1
            stats["income_amt" if item["kind"] == "income" else "expense_amt"] += item["amount_cents"] / 100
        else:
            stats["duped"] += 1
    conn.commit()
    return stats


def import_wechat_xlsx(path, conn):
    return _import_compat(path, conn, "wechat")


def import_alipay_csv(path, conn):
    return _import_compat(path, conn, "alipay")


def import_icbc_csv(path, conn):
    return _import_compat(path, conn, "bank")


def import_icbc_pdf(path, conn):
    return _import_compat(path, conn, "bank")


def import_preview(conn: sqlite3.Connection, records: list[dict]) -> dict:
    """No writes. A date/amount collision is blocked, never silently called a duplicate."""
    cursor = conn.execute("SELECT * FROM transactions")
    columns = [column[0] for column in cursor.description]
    existing = [dict(zip(columns, row)) for row in cursor.fetchall()]
    phone_orders = {}
    receipt_columns = {row[1] for row in conn.execute("PRAGMA table_info(phone_receipts)")}
    if {"source", "order_hash"} <= receipt_columns:
        phone_orders = {f"phone:{row[0]}": (row[1], row[2]) for row in conn.execute("SELECT id,source,order_hash FROM phone_receipts WHERE order_hash IS NOT NULL")}
    def distinct_order(item, old):
        if not item.get("order_hash"):
            return False
        source, old_order = old.get("source"), old.get("order_hash")
        key = old.get("entry_key") or ""
        if key.startswith(f"bill:{item['source']}:"):
            source, old_order = item["source"], key.rsplit(":", 1)[-1]
        elif key in phone_orders:
            source, old_order = phone_orders[key]
        return source == item["source"] and bool(old_order) and old_order != item["order_hash"]
    seen_keys = {item.get("entry_key") for item in existing if item.get("entry_key")}
    seen_in_batch = set()
    new, blocked, already = [], [], []
    for item in records:
        if item["kind"] not in {"expense", "income"}:
            continue
        key = item["entry_key"]
        if key in seen_keys or key in seen_in_batch:
            already.append(item)
            continue
        collisions = [old for old in existing if old["occurred_on"] == item["occurred_on"]
                      and old["type"] == item["kind"] and old["amount_cents"] == item["amount_cents"] and not distinct_order(item, old)]
        cross_file = [old for old in new + blocked if old["id"] != item["id"]
                      and old["id"].split(":", 1)[0] != item["id"].split(":", 1)[0] and old["occurred_on"] == item["occurred_on"]
                      and old["kind"] == item["kind"] and old["amount_cents"] == item["amount_cents"] and not distinct_order(item, old)]
        if collisions or cross_file:
            blocked.append({**item, "reason": "与已入账或其他账单同日同额，须先确认是否同一消费；本次整批不写入"})
        else:
            new.append(item)
        seen_in_batch.add(key)
    return {"new": new, "blocked": blocked, "already": already}


def main() -> None:
    parser = argparse.ArgumentParser(description="官方账单先预览；手机和跨文件疑似重复会阻止整批写入。")
    parser.add_argument("paths", nargs="*", type=Path)
    parser.add_argument("--source", choices=sorted(SOURCES), help="明确指定所有输入的来源；不指定时根据表头判断")
    parser.add_argument("--since")
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    since = date.fromisoformat(args.since).isoformat() if args.since else "0001-01-01"
    files = args.paths or sorted(p for p in IMPORTS.rglob("*") if p.is_file() and p.suffix.lower() in {".xlsx", ".csv", ".pdf"})
    if not files:
        parser.error("未找到支持的账单，请传入文件路径或放入 imports/。")
    parsed = []
    errors = []
    for path in files:
        try:
            result = parse_bill(path, args.source)
        except (ValueError, OSError) as exc:
            parser.error(str(exc))
        parsed.extend(item for item in result["records"] if item["occurred_on"] >= since)
        errors.extend(result["errors"])
        print(json.dumps({"file": path.name, "records": len(result["records"]), "errors": result["errors"]}, ensure_ascii=False))
    if DB.is_file():
        with closing(sqlite3.connect(f"{DB.as_uri()}?mode=ro", uri=True)) as conn:
            preview = import_preview(conn, parsed)
    else:
        with closing(sqlite3.connect(":memory:")) as conn:
            ensure_schema(conn)
            preview = import_preview(conn, parsed)
    print(json.dumps({"preview_rows": len(parsed), "new_rows": len(preview["new"]), "already_imported": len(preview["already"]),
                      "blocked_rows": len(preview["blocked"]), "parse_errors": len(errors),
                      "income": sum(x["amount_cents"] for x in preview["new"] if x["kind"] == "income") / 100,
                      "expense": sum(x["amount_cents"] for x in preview["new"] if x["kind"] == "expense") / 100}, ensure_ascii=False))
    if not args.apply:
        print("仅预览，未修改账本。疑似重复、解析错误及资金移动需先核对。")
        return
    if errors or preview["blocked"]:
        parser.exit(2, "安全停止：存在无法解析或疑似重复的账单，整批未写入。请先使用只读对账。\n")
    if not preview["new"]:
        print("没有新增记录，账本未改变。")
        return
    init_db(DB)
    backup = backup_database(DB, "before-bill-import")
    with db(DB) as conn:
        conn.execute("BEGIN IMMEDIATE")
        final = import_preview(conn, parsed)
        if final["blocked"]:
            raise ValueError("预览后账本改变，存在疑似重复，整批回滚")
        for item in final["new"]:
            conn.execute("""INSERT OR IGNORE INTO transactions
                (occurred_on,type,amount,amount_cents,note,created_at,entry_key) VALUES(?,?,?,?,?,?,?)""",
                (item["occurred_on"], item["kind"], item["amount_cents"] / 100, item["amount_cents"],
                 item["note"], datetime.now().isoformat(), item["entry_key"]))
    print(f"写入完成，恢复备份：{backup}")


if __name__ == "__main__":
    main()
