"""An animation may amplify a signal. It must never change a balance."""
from datetime import date, timedelta
from pathlib import Path
import tempfile
import unittest

from backend import light_events, store
from backend.database import db, init_db
from backend.model import compute, feedback, mobile_basis
from backend.phone_sync import apply_entry, PhoneEntry
from backend.schemas import SettingsIn


class LightTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parents[1] / "tmp")
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "ledger.db"
        init_db(self.path)
        self.day = date.today()
        self.s = SettingsIn(birth_date="2000-01-01", mode="advanced", expense_mode="ledger",
                            use_initial_assets=True, initial_assets=1000).model_dump(mode="json")
        with db(self.path) as conn:
            store.write_settings(conn, self.s)
            store.save_opening_balance(conn, 11000)
            store.insert_transaction(conn, dict(type="expense", amount=1000,
                occurred_on=(self.day - timedelta(days=9)).isoformat()))

    def test_cost_reprices_all_existing_days_and_preserves_real_counts(self):
        with db(self.path) as conn:
            rows = store.transactions(conn)
            stats = store.stats(conn)
        self.assertEqual(stats, compute(self.s, rows))
        basis = mobile_basis(stats, self.s, self.day)
        self.assertEqual((basis["net_days"], basis["asset_days"], basis["tracking_days"]), (100, 10, 10))
        for movement, expected in (("income", 24), ("expense", (110 - 109 / 1.1) * 24)):
            added = dict(type=movement, amount=100, occurred_on=self.day.isoformat())
            after = compute(self.s, rows + [added], self.day)
            result = feedback(stats, after, movement=movement)
            self.assertAlmostEqual(result["equivalent_hours"], expected)
            self.assertEqual(result["delta"], after["lit_count"] - stats["lit_count"])

    def test_summary_and_model_agree_for_exclusions_and_overrides(self):
        with db(self.path) as conn:
            for d in ("1999-12-31", (self.day + timedelta(days=1)).isoformat(), self.day.isoformat()):
                store.insert_transaction(conn, dict(type="expense", amount="0.01", occurred_on=d))
            for override in (0, 12):
                for mode in ("quick", "advanced"):
                    store.write_settings(conn, self.s | dict(mode=mode, tracking_days_override=override))
                    self.assertEqual(store.stats(conn), compute(store.settings(conn), store.transactions(conn)))

    def test_mobile_receipt_retry_refund_and_restore(self):
        payment = PhoneEntry(id="event1", source="wechat", amount_cents=500, date=self.day.isoformat(), kind="expense")
        refund = PhoneEntry(id="event2", source="wechat", amount_cents=500, date=self.day.isoformat(),
                            kind="refund", original_id="event1")
        for entry in (payment, refund):
            self.assertEqual(apply_entry(self.path, entry), "applied")
            self.assertEqual(apply_entry(self.path, entry), "duplicate")
        with db(self.path) as conn:
            events = light_events.recent(conn)
            self.assertEqual([e["animation"] for e in events], ["extinguish", "light_up"])
            self.assertEqual(events[0]["equivalent_hours"], events[1]["equivalent_hours"])
            self.assertNotIn("stats", events[0])
            saved = store.export_backup(conn)
            store.restore_backup(conn, store.validate_backup(saved))
            self.assertEqual(light_events.recent(conn), [])
        self.assertEqual(apply_entry(self.path, payment), "duplicate")
        with db(self.path) as conn:
            self.assertEqual(light_events.recent(conn), [])
