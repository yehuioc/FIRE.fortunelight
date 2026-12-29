"""Synthetic official bills against disposable receipts; never open personal data."""
from __future__ import annotations

import csv
from contextlib import closing
from datetime import datetime, timedelta, timezone
from importlib.util import find_spec
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest

from backend.database import init_connection
from backend.import_bills import import_preview, order_hash, parse_bill
from backend.reconciliation import reconcile_files

ROOT = Path(__file__).resolve().parents[1]
TZ = timezone(timedelta(hours=8))
HEADER = ["交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注"]


class ReconciliationTests(unittest.TestCase):
    def setUp(self):
        (ROOT / "tmp").mkdir(exist_ok=True)
        folder = tempfile.TemporaryDirectory(dir=ROOT / "tmp")
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        self.conn = sqlite3.connect(":memory:")
        self.addCleanup(self.conn.close)
        init_connection(self.conn)
        fields = {row[1] for row in self.conn.execute("PRAGMA table_info(phone_receipts)")}
        for name, kind in {"source": "TEXT", "captured_at": "INTEGER", "merchant": "TEXT", "capture_mode": "TEXT", "order_hash": "TEXT", "occurred_on": "TEXT"}.items():
            if name not in fields:
                self.conn.execute(f"ALTER TABLE phone_receipts ADD COLUMN {name} {kind}")

    def bill(self, rows, name="wx.csv", source="wechat", encoding="utf-8-sig"):
        path = self.folder / name
        with path.open("w", encoding=encoding, newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["微信支付账单明细" if source == "wechat" else "官方账单"])
            writer.writerow(HEADER)
            writer.writerows(rows)
        return {"path": path, "source": source}

    def row(self, when="2026-12-01 12:00:00", merchant="合成咖啡店", amount="10.00", order="order-a", **fields):
        values = {"交易时间": when, "交易类型": "商户消费", "交易对方": merchant, "商品": "合成测试商品", "收/支": "支出",
                  "金额(元)": amount, "支付方式": "零钱", "当前状态": "支付成功", "交易单号": order, **fields}
        return [values.get(column, "") for column in HEADER]

    def receipt(self, key="phone-a", *, when="2026-12-01 12:00:00", merchant="合成咖啡店", amount=1000,
                order="order-a", mode="passive", source="wechat", delay=0, ledger=True):
        instant = datetime.fromisoformat(when).replace(tzinfo=TZ)
        self.conn.execute("""INSERT INTO phone_receipts
            (id,digest,kind,amount_cents,source,captured_at,merchant,capture_mode,order_hash,occurred_on)
            VALUES(?,?,'expense',?,?,?,?,?,?,?)""",
            (key, "0" * 64, amount, source, int((instant.timestamp() + delay) * 1000), merchant, mode,
             order_hash(order), instant.date().isoformat()))
        if ledger:
            self.conn.execute("""INSERT INTO transactions
                (occurred_on,type,amount,amount_cents,note,created_at,entry_key) VALUES(?,'expense',?,?,?,?,?)""",
                (instant.date().isoformat(), amount / 100, amount, merchant, when, f"phone:{key}"))

    def reconcile(self, *files, **kwargs):
        self.conn.commit()
        before = self.conn.total_changes
        self.conn.execute("PRAGMA query_only=ON")
        try:
            result = reconcile_files(self.conn, list(files), **kwargs)
        finally:
            self.conn.execute("PRAGMA query_only=OFF")
        self.assertEqual(self.conn.total_changes, before)
        return result

    def test_threshold_manual_excluded_and_read_only(self):
        rows = []
        for i in range(20):
            when = f"2026-12-01 12:{i:02}:00"
            rows.append(self.row(when=when, order=f"order-{i}"))
            self.receipt(key=f"p-{i}", when=when, order=f"order-{i}", mode="manual" if i == 19 else "passive")
        result = self.reconcile(self.bill(rows))
        self.assertEqual(result["summary"]["coverage_percent"], 95)
        self.assertEqual(result["summary"]["manual_matched"], 1)
        self.assertTrue(result["summary"]["passed"])
        self.conn.execute("UPDATE phone_receipts SET capture_mode='confirmed' WHERE id='p-18'")
        result = self.reconcile({"path": self.folder / "wx.csv", "source": "wechat"})
        self.assertEqual(result["summary"]["coverage_percent"], 90)
        self.assertFalse(result["summary"]["passed"])

    def test_exact_merchant_time_unique_and_beijing_timezone(self):
        self.receipt(when="2026-12-02 00:00:01", merchant="合成 咖啡店", order="", delay=35)
        result = self.reconcile(self.bill([self.row(when="2026-12-02 00:00:01", order="")]))
        row = result["rows"][0]
        self.assertEqual((row["status"], row["match_method"], row["time_delta_seconds"]), ("matched", "merchant_time_unique", 35))
        self.assertTrue(result["summary"]["passed"])

    def test_date_amount_similarity_and_delayed_capture_never_pass(self):
        self.receipt(order="", delay=91)
        result = self.reconcile(self.bill([self.row(order="")]))
        self.assertEqual(result["rows"][0]["status"], "suspected")
        self.assertEqual(result["summary"]["automatic_matched"], 0)
        self.conn.execute("UPDATE phone_receipts SET captured_at=captured_at-1000,merchant='合成咖啡店分店'")
        result = self.reconcile({"path": self.folder / "wx.csv", "source": "wechat"})
        self.assertEqual(result["rows"][0]["status"], "suspected")
        self.assertFalse(result["summary"]["passed"])

    def test_disagreeing_orders_override_matching_time_and_merchant(self):
        self.receipt(order="different-order")
        result = self.reconcile(self.bill([self.row()]))
        self.assertEqual(result["rows"][0]["status"], "suspected")
        self.assertEqual(result["summary"]["automatic_matched"], 0)

    def test_generic_or_date_only_cannot_establish_identity(self):
        self.receipt(order="", merchant="微信支付")
        result = self.reconcile(self.bill([self.row(order="", merchant="微信支付")]))
        self.assertEqual(result["summary"]["automatic_matched"], 0)
        self.conn.execute("UPDATE phone_receipts SET merchant='合成咖啡店'")
        result = self.reconcile(self.bill([self.row(when="2026-12-01", order="")], name="date.csv"))
        self.assertEqual(result["rows"][0]["status"], "suspected")

    def test_one_receipt_cannot_cover_two_close_same_price_purchases(self):
        self.receipt(order="", delay=40)
        result = self.reconcile(self.bill([self.row(order=""), self.row(order="", when="2026-12-01 12:00:30")]))
        self.assertEqual(result["summary"]["automatic_matched"], 0)
        self.assertEqual(result["summary"]["suspected"], 2)

    def test_two_receipts_same_official_order_are_duplicate(self):
        self.receipt()
        self.receipt(key="duplicate-id")
        result = self.reconcile(self.bill([self.row()]))
        self.assertEqual(result["summary"]["duplicate_groups"], 1)
        self.assertEqual(result["rows"][0]["status"], "duplicate")
        self.assertFalse(result["summary"]["passed"])

    def test_same_price_distinct_order_ids_remain_two_consumptions(self):
        self.receipt()
        self.receipt(key="second", order="order-b")
        result = self.reconcile(self.bill([self.row(), self.row(order="order-b")]))
        self.assertEqual(result["summary"]["automatic_matched"], 2)
        self.assertEqual(result["summary"]["duplicate_groups"], 0)
        self.assertTrue(result["summary"]["passed"])

    def test_duplicate_export_dedup_and_conflicting_order_fail(self):
        self.receipt()
        first = self.bill([self.row()])
        second = self.bill([self.row()], name="repeat.csv")
        result = self.reconcile(first, second)
        self.assertEqual(result["summary"]["official_expenses"], 1)
        self.assertTrue(result["summary"]["passed"])
        result = self.reconcile(first, self.bill([self.row(amount="11.00")], name="conflict.csv"))
        self.assertTrue(result["errors"])
        self.assertFalse(result["summary"]["passed"])

    def test_bank_wallet_overlap_cannot_inflate_denominator_or_pass(self):
        self.receipt()
        self.receipt(key="bank", source="bank", order="bank-order")
        result = self.reconcile(self.bill([self.row()]), self.bill([self.row(order="bank-order")], name="bank.csv", source="bank"))
        self.assertEqual(result["summary"]["automatic_matched"], 0)
        self.assertEqual(result["summary"]["suspected"], 2)
        self.assertFalse(result["summary"]["passed"])

    def test_phone_and_imported_ledger_row_are_suspected_duplicate(self):
        self.receipt()
        self.conn.execute("""INSERT INTO transactions
            (occurred_on,type,amount,amount_cents,note,created_at,entry_key)
            VALUES('2026-12-01','expense',10,1000,'合成咖啡店','2026-12-01','bill:legacy')""")
        result = self.reconcile(self.bill([self.row()]))
        self.assertEqual(result["rows"][0]["status"], "duplicate")
        self.assertFalse(result["summary"]["passed"])

    def test_matching_automatic_plus_phone_manual_duplicate_cannot_pass(self):
        self.receipt()
        self.receipt(key="manual-copy", source="manual", mode="manual", order="")
        result = self.reconcile(self.bill([self.row()]))
        self.assertEqual(result["rows"][0]["status"], "duplicate")
        self.assertFalse(result["summary"]["passed"])

    def test_import_allows_explicitly_distinct_orders_same_price(self):
        self.receipt()
        parsed = parse_bill(self.bill([self.row(order="different-order")])["path"], "wechat")["records"]
        preview = import_preview(self.conn, parsed)
        self.assertEqual(len(preview["new"]), 1)
        self.assertEqual(preview["blocked"], [])

    def test_refunds_transfers_income_failed_and_parse_errors(self):
        self.receipt()
        rows = [self.row(), self.row(order="refund", **{"交易类型": "商户退款", "收/支": "收入"}),
                self.row(order="transfer", **{"收/支": "不计收支"}), self.row(order="income", **{"收/支": "收入"}),
                self.row(order="failed", **{"当前状态": "交易失败"})]
        good = self.reconcile(self.bill(rows))
        self.assertEqual(good["summary"]["official_expenses"], 1)
        self.assertTrue(good["summary"]["passed"])
        bad = self.reconcile(self.bill(rows + [self.row(amount="NaN")], name="broken.csv"))
        self.assertEqual(len(bad["errors"]), 1)
        self.assertFalse(bad["summary"]["passed"])

    def test_refund_net_ledger_and_local_edit_checked(self):
        self.receipt()
        self.conn.execute("INSERT INTO phone_receipts(id,digest,kind,amount_cents,original_id) VALUES('refund',?,'refund',200,'phone-a')", ("1" * 64,))
        self.conn.execute("UPDATE transactions SET amount=8,amount_cents=800")
        bill = self.bill([self.row()])
        self.assertTrue(self.reconcile(bill)["summary"]["passed"])
        self.conn.execute("UPDATE transactions SET amount=7,amount_cents=700")
        result = self.reconcile(bill)
        self.assertEqual(result["rows"][0]["status"], "suspected")

    def test_empty_invalid_source_and_date_range(self):
        with self.assertRaises(ValueError):
            reconcile_files(self.conn, [])
        with self.assertRaises(ValueError):
            self.reconcile(self.bill([self.row()]), since="2026-12-05", until="2026-12-01")
        result = self.reconcile(self.bill([self.row()]), since="2026-12-02")
        self.assertIsNone(result["summary"]["coverage_percent"])
        self.assertFalse(result["summary"]["passed"])

    def test_alipay_gb18030_and_bank_unsigned_amount_error(self):
        alipay = self.folder / "alipay.csv"
        alipay.write_text("支付宝交易记录\n交易时间,交易对方,商品说明,收/支,金额,交易状态,交易订单号\n2026-12-01 12:00:00,合成店,商品,支出,12.34,交易成功,12345678901234567890\n", encoding="gb18030")
        parsed = parse_bill(alipay, "alipay")
        self.assertEqual(parsed["records"][0]["amount_cents"], 1234)
        self.assertEqual(parsed["records"][0]["order_hash"], order_hash("12345678901234567890"))
        bank = self.folder / "bank.csv"
        bank.write_text("日期,金额,摘要\n2026-12-01,10.00,不明确\n", encoding="utf-8-sig")
        self.assertEqual(len(parse_bill(bank, "bank")["errors"]), 1)

    def test_corrupt_xlsx_pdf_and_unknown_headers_are_visible_errors(self):
        for extension in ("xlsx", "pdf"):
            path = self.folder / f"corrupt.{extension}"
            path.write_bytes(b"invalid synthetic file")
            result = self.reconcile({"path": path, "source": "bank"})
            self.assertEqual(len(result["errors"]), 1)
            self.assertFalse(result["summary"]["passed"])

    def test_transfer_red_packet_and_card_repayment_not_consumption(self):
        result = self.reconcile(self.bill([
            self.row(order="transfer", **{"交易类型": "转账"}),
            self.row(order="redpacket", **{"交易类型": "微信红包", "收/支": "收入"}),
            self.row(order="repayment", **{"交易类型": "信用卡还款"})]))
        self.assertEqual(result["summary"]["official_expenses"], 0)
        self.assertTrue(all(row["status"] == "excluded" for row in result["rows"]))

    def test_bank_posting_date_sign_linebreak_and_ambiguous_watermark(self):
        bank = self.folder / "posting.csv"
        bank.write_text('记账日,收入/支出金额,摘要\n2026-12-01,"-\n10.00",消费\n2026-12-02,"A 12 -10.00",水印\n', encoding="utf-8-sig")
        result = parse_bill(bank, "bank")
        self.assertEqual(result["records"][0]["amount_cents"], 1000)
        self.assertEqual(result["records"][0]["kind"], "expense")
        self.assertEqual(len(result["errors"]), 1)

    def test_import_same_order_conflicting_amount_blocks_instead_of_ignoring(self):
        parsed = parse_bill(self.bill([self.row(), self.row(amount="11.00")])["path"], "wechat")
        self.assertEqual(len(parsed["errors"]), 1)

    def test_unknown_status_and_bank_contradictory_direction_are_errors(self):
        result = self.reconcile(self.bill([self.row(**{"当前状态": "未知结算标识"})]))
        self.assertEqual(len(result["errors"]), 1)
        self.assertFalse(result["summary"]["passed"])
        bank = self.folder / "contradiction.csv"
        bank.write_text("记账日,交易金额,收支\n2026-12-01,-10.00,收入\n", encoding="utf-8-sig")
        self.assertEqual(len(parse_bill(bank, "bank")["errors"]), 1)

    @unittest.skipUnless(find_spec("openpyxl"), "requirements-import.txt not installed")
    def test_wechat_xlsx_detects_header_not_fixed_row(self):
        import openpyxl
        workbook = openpyxl.Workbook()
        sheet = workbook.active
        sheet.append(["微信支付账单"])
        sheet.append(HEADER)
        sheet.append(self.row())
        path = self.folder / "wechat.xlsx"
        workbook.save(path)
        workbook.close()
        self.receipt()
        result = self.reconcile({"path": path, "source": "wechat"})
        self.assertTrue(result["summary"]["passed"])

    def test_import_blocks_phone_overlap_and_reexport_same_order_is_stable(self):
        bill = self.bill([self.row()])
        parsed = parse_bill(bill["path"], "wechat")["records"]
        again = parse_bill(self.bill([self.row()], name="second.csv")["path"], "wechat")["records"]
        self.assertEqual(parsed[0]["entry_key"], again[0]["entry_key"])
        self.receipt()
        preview = import_preview(self.conn, parsed)
        self.assertEqual(len(preview["blocked"]), 1)
        ledger = self.folder / "cli.db"
        self.conn.commit()
        target = sqlite3.connect(ledger)
        self.conn.backup(target)
        target.close()
        result = subprocess.run([sys.executable, "-B", "-X", "utf8", str(ROOT / "backend/import_bills.py"), str(bill["path"]), "--source", "wechat", "--apply"],
                                cwd=ROOT, env={**os.environ, "FORTUNE_DB_PATH": str(ledger), "PYTHONDONTWRITEBYTECODE": "1"},
                                capture_output=True, text=True, encoding="utf-8", timeout=15)
        self.assertEqual(result.returncode, 2, result.stderr)
        with closing(sqlite3.connect(ledger)) as check:
            self.assertEqual(check.execute("SELECT COUNT(*) FROM transactions").fetchone()[0], 1)
