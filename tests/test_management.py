"""Real data paths on disposable ledgers. Simulated days do not establish field uptime."""
from datetime import datetime, timedelta
from pathlib import Path
import hashlib
import tempfile
import unittest

from backend import management as m, store
from backend.database import db, init_db
from backend.schemas import PhoneEntry, SettingsIn, SnapshotIn
from backend.phone_sync import apply_entry, EntryConflict


def sample(instant, **overrides):
    ms = int(instant.timestamp() * 1000)
    return m.DeviceHealth.model_validate(dict(
        device_id="test-device", observed_at=ms, capture_enabled=True, sources=["wechat", "bank", "alipay"],
        notification_granted=True, notification_connected=True, notifications_allowed=True,
        exact_alarm_allowed=True, accessibility_granted=True, accessibility_connected=True,
        pending_sync_count=0, review_count=0, last_capture_at=ms, unknown_format_count=0,
        last_sync_at=ms, manual_seconds_today=0, notification_replies_today=0, checked_today=False,
        reminder_enabled=True) | overrides)


class ManagementTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parents[1] / "tmp")
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "book.db"
        init_db(self.path)
        self.conn = db(self.path)
        self.addCleanup(self.conn.close)
        store.write_settings(self.conn, SettingsIn(birth_date="2000-01-01").model_dump(mode="json"))
        self.conn.commit()
        self.now = datetime(2025, 4, 9, 9, tzinfo=m.BOOK_TIMEZONE)

    def report(self):
        return m.operating_report(self.conn, now=self.now)

    def tx(self, day, amount, kind="expense", note="", **extra):
        store.insert_transaction(self.conn, dict(occurred_on=day, type=kind, amount=amount, note=note, **extra))

    def test_absence_is_not_zero_and_disconnection_is_visible(self):
        self.tx("2025-03-31", 999, "income", system_kind="opening_balance")
        r = self.report()
        self.assertIsNone(r["health"]["last_entry"])
        self.assertIsNone(r["week"]["expense"])
        self.assertIsNone(r["month"]["income"])
        self.assertIsNone(r["runway_days"])
        self.assertIsNone(r["health"]["review_seconds"])
        stale = self.now - timedelta(hours=7)
        m.observe(self.conn, sample(stale, notification_granted=False, accessibility_connected=False,
                                    pending_sync_count=5, unknown_format_count=1), stale)
        r = self.report()
        self.assertEqual(r["health"]["queued"], 5)
        for term in ("过期", "权限", "服务未连接", "未识别", "等待同步"):
            self.assertIn(term, "".join(r["alerts"]))

    def test_unattended_requires_observations_and_no_known_intervention(self):
        for offset in range(30, 0, -1):
            for hour in (1, 7, 13, 19):
                t = (self.now - offset * m.DAY).replace(hour=hour)
                m.observe(self.conn, sample(t), t)
        result = self.report()["health"]
        self.assertEqual((result["continuous_days"], result["unattended_days"]), (30, 30))
        for offset, data in ((8, dict(manual_seconds_today=31)), (16, dict(notification_replies_today=1)),
                             (24, dict(accessibility_connected=False))):
            t = self.now - offset * m.DAY
            m.observe(self.conn, sample(t, **data), t)
        result = self.report()["health"]
        self.assertEqual((result["unattended_days"], result["over_limit_days"], result["reply_days"]), (7, 1, 1))
        self.conn.execute("DELETE FROM device_observations WHERE day='2025-04-06'")
        self.assertEqual(self.report()["health"]["continuous_days"], 2)

    def test_calendar_month_snapshots_and_recurring_costs(self):
        self.tx("2025-02-02", 1000, "income")
        self.tx("2025-03-02", 1200, "income")
        for day in ("2025-01-14", "2025-02-14", "2025-03-14"):
            self.tx(day, 10, note="微信 · 电影会员")
        self.tx("2025-03-22", 300)
        self.tx("2025-03-22", 7000, "income", system_kind="opening_balance")
        for day, assets, debt in (("2025-02-28", 5000, 500), ("2025-03-31", 5900, 400)):
            self.conn.execute(store.SNAPSHOT_SAVE, SnapshotIn(date=day, assets=assets, debt=debt, available=2000).as_record())
        r = self.report()
        month = r["month"]
        self.assertEqual(month["net_worth_change"], 1000)
        self.assertEqual(month["net"], 890)
        self.assertEqual(month["savings_pct"], 74.17)
        self.assertEqual((month["income_change_pct"], month["expense_change_pct"]), (20, 3000))
        self.assertEqual((month["daily_cost"], r["runway_days"]), (10, 200))
        self.assertEqual(r["recurring"], [dict(name="电影会员", amount=10, count=3, last="2025-03-14")])
        backup = store.export_backup(self.conn)
        store.restore_backup(self.conn, store.validate_backup(backup))
        self.assertEqual(self.report()["snapshots"], r["snapshots"])
        backup["wealth_snapshots"][0]["available"] = 5001
        with self.assertRaises(ValueError):
            store.validate_backup(backup)

    def test_week_compares_only_when_all_four_have_records(self):
        self.tx("2025-04-06", 125, category_id="meal")
        for i in range(1, 4):
            self.tx((self.now.date() - timedelta(days=3 + i * 7)).isoformat(), 100)
        self.assertIsNone(self.report()["week"]["average"])
        self.tx("2025-03-09", 100)
        report = self.report()
        self.assertEqual(report["week"]["change_pct"], 25)
        self.assertIn("正餐", m.summaries(report)[0]["body"])

    def test_phone_evidence_unique_and_old_retries_idempotent(self):
        fields = dict(id="abc", date="2025-04-06", amount_cents=2500, kind="expense", source="wechat",
                      merchant="阳光餐厅", original_id=None)
        old = PhoneEntry(**fields)
        apply_entry(self.path, old)
        self.assertEqual(self.conn.execute("SELECT digest FROM phone_receipts").fetchone()[0], store.backup_digest(fields))
        self.assertEqual(apply_entry(self.path, old), "duplicate")
        entry = PhoneEntry(**(fields | dict(id="new", capture_mode="passive", captured_at=1743926400000,
                                            order_hash=hashlib.sha256(b"mock-receipt").hexdigest())))
        apply_entry(self.path, entry)
        with self.assertRaises(EntryConflict):
            apply_entry(self.path, entry.model_copy(update={"id": "second-channel"}))
        self.assertEqual(self.report()["week"]["categories"], [dict(name="正餐", amount=50)])
        store.restore_backup(self.conn, store.validate_backup(store.export_backup(self.conn)))
        self.assertEqual(self.conn.execute("SELECT capture_mode FROM phone_receipts WHERE id='new'").fetchone()[0], "passive")
        with self.assertRaises(ValueError):
            PhoneEntry(**(entry.model_dump() | {"source": "manual"}))

    def test_import_before_delayed_delivery_stops_even_with_new_phone_id(self):
        order = "a" * 64
        self.tx("2025-04-06", 25, entry_key=f"bill:wechat:{order}")
        self.conn.commit()
        entry = PhoneEntry(id="later", date="2025-04-06", source="wechat", kind="expense",
                           amount_cents=2500, captured_at=1743926400000, capture_mode="passive", order_hash=order)
        with self.assertRaises(EntryConflict):
            apply_entry(self.path, entry)
        with self.assertRaises(EntryConflict):
            apply_entry(self.path, entry.model_copy(update={"capture_mode": "confirmed"}))
        other = entry.model_copy(update={"order_hash": None})
        with self.assertRaises(EntryConflict):
            apply_entry(self.path, other)
        apply_entry(self.path, other.model_copy(update={"capture_mode": "confirmed"}))
        self.assertEqual(len(store.transactions(self.conn)), 2)
