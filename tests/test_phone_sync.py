"""Test outcomes with disposable ledgers and the actual HTTPS receiver."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import base64
import hashlib
from http.client import HTTPConnection, HTTPSConnection
from importlib.util import find_spec
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

from backend import store
from backend.database import db, init_db
from backend.phone_sync import BOOK_TIMEZONE, EntryConflict, Pairing, apply_entry, create_pairing, private_host, read_pairing, start_server
from backend.schemas import PhoneEntry, SettingsIn


TMP = Path(__file__).resolve().parents[1] / "tmp"
TMP.mkdir(exist_ok=True)


class PhoneSyncTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(dir=TMP)
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "ledger.db"
        init_db(self.path)
        with db(self.path) as conn:
            store.write_settings(conn, SettingsIn(birth_date="2000-01-01").model_dump(mode="json"))

    def entry(self, key, **fields):
        data = {"id": key, "date": datetime.now(BOOK_TIMEZONE).date().isoformat(), "amount_cents": 3800,
                "kind": "expense", "source": "wechat", "merchant": "同一家店", **fields}
        return PhoneEntry.model_validate(data)

    def ledger_rows(self):
        with db(self.path) as conn:
            return store.transactions(conn)

    def test_phone_date_uses_beijing_day_at_utc_boundary(self):
        instant = datetime(2026, 11, 1, 16, 15, tzinfo=timezone.utc)
        with patch("backend.phone_sync.datetime", wraps=datetime) as clock:
            clock.now.side_effect = instant.astimezone
            self.assertEqual(apply_entry(self.path, self.entry("at-midnight", date="2026-11-02")), "applied")
            with self.assertRaisesRegex(ValueError, "invalid_date"):
                apply_entry(self.path, self.entry("tomorrow", date="2026-11-03"))

    @unittest.skipUnless(find_spec("iroh"), "optional cross-network dependencies")
    def test_remote_pairing_auth_scope_rotation_and_unpair(self):
        from backend.phone_sync import create_remote_pairing, pairing_file
        from backend.remote_sync import RemoteServer
        code = create_remote_pairing(self.path)
        pin = json.loads(base64.urlsafe_b64decode(code[9:] + "==="))
        old = read_pairing(self.path)
        self.assertEqual(old.host, "iroh")
        self.assertNotIn(pin["token"], pairing_file(self.path).read_text("utf8"))
        self.assertEqual(old.identity.stem, "iroh-" + pin["pin"])
        with patch("backend.remote_sync.threading.Thread.start"):
            server = RemoteServer(old, self.path)
        def request(route, token=pin["token"], body=None):
            return server._request(json.dumps({"route": route, "token": token,
                                               "body": body or {"revision": ""}}).encode())
        self.assertEqual(request("/v1/history", "invalid")[0], 401)
        self.assertEqual(request("/api/backup")[0], 404)
        self.assertEqual(request("/v1/entries", body={"id": "x" * 5000})[0], 422)
        self.assertEqual(request("/v1/history")[0], 200)
        entry = self.entry("replay").model_dump(mode="json")
        self.assertEqual(request("/v1/entries", body=entry)[1]["status"], "applied")
        self.assertEqual(request("/v1/entries", body=entry)[1]["status"], "duplicate")
        self.assertEqual(len(self.ledger_rows()), 1)
        create_remote_pairing(self.path)
        self.assertFalse(old.identity.exists())
        self.assertEqual(request("/v1/history")[0], 401)
        pairing_file(self.path).unlink()
        self.assertEqual(request("/v1/entries", body=entry)[0], 401)

    def test_refund_replay_and_backup_restore(self):
        purchase = self.entry("purchase")
        refund = self.entry("refund", kind="refund", amount_cents=1800, original_id="purchase")
        with self.assertRaisesRegex(EntryConflict, "original_not_synced"):
            apply_entry(self.path, refund)
        self.assertEqual(apply_entry(self.path, purchase), "applied")
        self.assertEqual(apply_entry(self.path, refund), "applied")
        self.assertEqual(apply_entry(self.path, refund), "duplicate")
        self.assertEqual(self.ledger_rows()[0]["amount_cents"], 2000)

        with self.assertRaisesRegex(EntryConflict, "refund_exceeds_expense"):
            apply_entry(self.path, self.entry("bad", kind="refund", amount_cents=2001, original_id="purchase"))
        remaining = self.entry("refund-rest", kind="refund", amount_cents=2000, original_id="purchase")
        self.assertEqual(apply_entry(self.path, remaining), "applied")
        self.assertEqual(self.ledger_rows(), [])
        with db(self.path) as conn:
            restored = store.validate_backup(store.export_backup(conn))
            store.restore_backup(conn, restored)
        self.assertEqual(apply_entry(self.path, purchase), "duplicate")
        self.assertEqual(apply_entry(self.path, remaining), "duplicate")
        self.assertEqual(self.ledger_rows(), [])

    def test_phone_refund_after_local_manual_adjustment_needs_review(self):
        apply_entry(self.path, self.entry("edited"))
        with db(self.path) as conn:
            conn.execute("UPDATE transactions SET amount=20,amount_cents=2000 WHERE entry_key='phone:edited'")
        with self.assertRaisesRegex(EntryConflict, "original_changed"):
            apply_entry(self.path, self.entry("retry-refund", kind="refund", amount_cents=1800, original_id="edited"))
        self.assertEqual(self.ledger_rows()[0]["amount_cents"], 2000)

    @unittest.skipUnless(find_spec("cryptography"), "Install requirements-phone.txt to exercise the pairing launcher")
    def test_running_app_recovers_busy_receiver_and_applies_unpair(self):
        with socket.socket() as blocker, socket.socket() as local_port:
            for address in socket.gethostbyname_ex(socket.gethostname())[2]:
                try:
                    blocker.bind((private_host(address), 0))
                    break
                except (ValueError, OSError):
                    continue
            else:
                self.skipTest("No bindable private IPv4 interface")
            blocker.listen()
            host, port = blocker.getsockname()
            local_port.bind(("127.0.0.1", 0))
            ui = local_port.getsockname()[1]
            local_port.close()
            env = {**os.environ, "FORTUNE_DB_PATH": str(self.path), "FORTUNE_PHONE_SYNC_ENABLED": "1"}
            server = subprocess.Popen([sys.executable, "-m", "uvicorn", "backend.main:app", "--no-access-log",
                                       "--host", "127.0.0.1", "--port", str(ui)], env=env, stdout=subprocess.DEVNULL,
                                      stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))

            def wait_status(expected):
                deadline = time.monotonic() + 18
                seen = None
                while time.monotonic() < deadline and server.poll() is None:
                    connection = HTTPConnection("127.0.0.1", ui, timeout=2)
                    try:
                        connection.request("GET", "/api/phone-sync/status")
                        seen = json.loads(connection.getresponse().read())["status"]
                        if seen == expected:
                            return
                    except OSError:
                        pass
                    finally:
                        connection.close()
                    time.sleep(.15)
                self.fail(f"Expected receiver status {expected}, last status {seen}, app exit {server.poll()}")

            try:
                wait_status("disabled")
                launch = [sys.executable, "run.py"]
                pairing = subprocess.run([*launch, "--pair-phone", host, "--phone-port", str(port)], env=env,
                                         check=True, capture_output=True)
                wait_status("unavailable")
                blocker.close()
                wait_status("listening")
                payload = next(line.removeprefix(b"fortune1:") for line in pairing.stdout.splitlines()
                               if line.startswith(b"fortune1:"))
                details = json.loads(base64.urlsafe_b64decode(payload + b"=" * (-len(payload) % 4)))
                certificate = read_pairing(self.path).identity.read_text().split("-----END CERTIFICATE-----", 1)[0]
                secure = ssl.create_default_context(cadata=certificate + "-----END CERTIFICATE-----\n")
                stream = HTTPConnection("127.0.0.1", ui, timeout=5)
                self.addCleanup(stream.close)
                stream.request("GET", "/api/light-events")
                feed = stream.getresponse()
                self.addCleanup(feed.close)
                self.assertEqual(feed.readline().strip(), b": connected")
                self.assertEqual(feed.readline().strip(), b"")
                connection = HTTPSConnection(host, port, context=secure, timeout=5)
                try:
                    body = self.entry("live", amount_cents=1575).model_dump_json().encode("utf-8")
                    connection.request("POST", "/v1/entries", body,
                                       {"Content-Type": "application/json", "Authorization": "Bearer " + details["token"]})
                    response = connection.getresponse()
                    self.assertEqual((response.status, json.loads(response.read())), (200, {"status": "applied"}))
                finally:
                    connection.close()
                browser_api = HTTPConnection("127.0.0.1", ui, timeout=5)
                try:
                    browser_api.request("GET", "/api/state")
                    self.assertEqual(feed.readline().strip(), b"data: refresh")
                    feed.close()
                    stream.close()
                    state = json.loads(browser_api.getresponse().read())
                    self.assertEqual(state["latest_phone_event"]["animation"], "extinguish")
                    self.assertEqual(state["latest_phone_event"]["id"], "live")
                    rows = state["transactions"]
                    self.assertEqual([row["amount_cents"] for row in rows], [1575])
                finally:
                    browser_api.close()
                subprocess.run([*launch, "--unpair-phone"], env=env, check=True,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                wait_status("disabled")
            finally:
                server.terminate()
                server.wait(timeout=10)

    @unittest.skipUnless(find_spec("cryptography"), "Install requirements-phone.txt to test TLS pairing")
    def test_tls_auth_retry_same_price_distinct_and_concurrent(self):
        code = create_pairing("192.168.1.45", 8767, self.path)
        payload = code.removeprefix("fortune1:")
        details = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
        saved = read_pairing(self.path)
        cert_text = saved.identity.read_text().split("-----END CERTIFICATE-----", 1)[0] + "-----END CERTIFICATE-----\n"
        self.assertNotIn(details["token"], (saved.identity.parent / "pairing.json").read_text())
        self.assertEqual(hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert_text)).hexdigest(), details["pin"])
        context = ssl.create_default_context(cadata=cert_text)
        # Fixture listens on 127.0.0.1 instead of the LAN IP in the certificate.
        context.check_hostname = False
        receiver = start_server(Pairing("127.0.0.1", 0, saved.token_hash, saved.identity), self.path)
        self.addCleanup(receiver.server_close)
        self.addCleanup(receiver.shutdown)

        def submit(entry, token=details["token"], *, delayed_body=False, route="/v1/entries"):
            if isinstance(entry, PhoneEntry):
                entry = entry.model_dump(mode="json")
            connection = HTTPSConnection("127.0.0.1", receiver.server_port, context=context, timeout=5)
            try:
                body = json.dumps(entry).encode("utf-8")
                headers = {"Content-Type": "application/json", "Authorization": f"Bearer {token}"}
                if delayed_body:
                    connection.putrequest("POST", "/v1/entries")
                    for name, value in headers.items():
                        connection.putheader(name, value)
                    connection.putheader("Content-Length", str(len(body)))
                    connection.endheaders()
                    time.sleep(.08)
                    connection.send(body)
                else:
                    connection.request("POST", route, body, headers)
                response = connection.getresponse()
                return response.status, json.loads(response.read())
            finally:
                connection.close()

        self.assertEqual(submit({"revision": ""}, route="/v1/history")[0], 403)
        health = dict(device_id="android", observed_at=int(time.time() * 1000), capture_enabled=True,
                      sources=["wechat", "alipay", "bank"], notification_granted=True, notification_connected=True,
                      notifications_allowed=True, accessibility_granted=True, accessibility_connected=True,
                      exact_alarm_allowed=True, pending_sync_count=0, review_count=0, unknown_format_count=0,
                      manual_seconds_today=15, checked_today=True, notification_replies_today=0, reminder_enabled=True)
        path = "/v1/device-health"
        self.assertEqual(submit(health, "wrong", route=path)[0], 401)
        self.assertEqual(submit(health | {"unexpected": "no"}, route=path)[0], 422)
        status, response = submit(health, route=path)
        self.assertEqual(status, 200)
        self.assertEqual(len(response["summaries"]), 2)
        self.assertNotIn("light_basis", response)
        status, result = submit(health | {"light_feedback": True}, route=path)
        self.assertEqual(status, 200)
        self.assertEqual(result["light_basis"]["daily_cost_cents"], 10000)
        with db(self.path) as conn:
            self.assertEqual(conn.execute("SELECT seconds FROM device_observations").fetchone()[0], 15)
        purchase = self.entry("first", merchant="测试店 1234567890")
        self.assertEqual(submit(purchase, "wrong", delayed_body=True), (401, {"error": "pairing_required"}))
        self.assertEqual(submit(purchase.model_dump() | {"amount_cents": True}), (422, {"error": "invalid_entry"}))
        self.assertEqual(self.ledger_rows(), [])
        with ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(submit, (purchase, purchase)))
        self.assertCountEqual(outcomes, [(200, {"status": "applied"}), (200, {"status": "duplicate"})])
        self.assertEqual(submit(self.entry("first", amount_cents=3801)), (409, {"error": "entry_conflict"}))
        self.assertEqual(submit(self.entry("second", merchant=purchase.merchant)), (200, {"status": "applied"}))
        rows = self.ledger_rows()
        self.assertEqual([row["amount_cents"] for row in rows], [3800, 3800])
        self.assertNotIn("1234567890", rows[0]["note"])
