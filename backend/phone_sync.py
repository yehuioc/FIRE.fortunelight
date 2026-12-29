"""Pair one phone over TLS and submit only confirmed entries to the local ledger."""
from __future__ import annotations

import base64
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
from hmac import compare_digest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import sqlite3
import ssl
from tempfile import NamedTemporaryFile
from threading import BoundedSemaphore, Thread

from pydantic import ValidationError

from . import store, management, light_events
from .database import DB_PATH, db
from .model import iso_date, feedback, mobile_basis
from .schemas import PhoneEntry


PRIVATE_LANS = tuple(ipaddress.ip_network(network) for network in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
))
SOURCE_LABELS = {"wechat": "微信", "alipay": "支付宝", "bank": "银行卡", "manual": "手机补记"}
MAX_ENTRY_BYTES = 4096
BOOK_TIMEZONE = timezone(timedelta(hours=8))


class EntryConflict(ValueError):
    """The submitted entry needs attention before it can be committed."""


def apply_entry(path: Path, entry: PhoneEntry) -> str:
    payload = entry.model_dump(mode="json")
    # Preserve pre-observation digests for queued retries after a Windows upgrade.
    digest = store.backup_digest({k: v for k, v in payload.items() if v is not None or k == "original_id"})
    with db(path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        previous = conn.execute("SELECT digest FROM phone_receipts WHERE id=?", (entry.id,)).fetchone()
        if previous is not None:
            if previous["digest"] != digest:
                raise EntryConflict("entry_conflict")
            return "duplicate"

        settings = store.settings(conn)
        if settings is None:
            raise EntryConflict("ledger_not_ready")
        if not iso_date(settings["birth_date"]) <= iso_date(entry.date) <= datetime.now(BOOK_TIMEZONE).date():
            raise ValueError("invalid_date")

        # A statement may have been imported while the phone was offline.
        # Exact order collisions stay blocked; ambiguous prices need explicit review.
        if entry.kind != "refund":
            if entry.order_hash and conn.execute("SELECT 1 FROM transactions WHERE entry_key=?",
                    (f"bill:{entry.source}:{entry.order_hash}",)).fetchone():
                raise EntryConflict("entry_conflict")
            if entry.capture_mode != "confirmed" and conn.execute("""
                    SELECT 1 FROM transactions WHERE occurred_on=? AND type=? AND amount_cents=?
                    AND system_kind='' AND COALESCE(entry_key,'') NOT LIKE 'phone:%' LIMIT 1""",
                    (entry.date, entry.kind, entry.amount_cents)).fetchone():
                raise EntryConflict("entry_conflict")
        if entry.order_hash and entry.kind != "refund" and conn.execute(
                "SELECT 1 FROM phone_receipts WHERE source=? AND order_hash=? AND kind!='refund'",
                (entry.source, entry.order_hash)).fetchone():
            raise EntryConflict("entry_conflict")
        today = datetime.now(BOOK_TIMEZONE).date()
        before = store.stats(conn, today)
        if entry.kind == "refund":
            apply_refund(conn, entry)
        else:
            key = f"phone:{entry.id}"
            if conn.execute("SELECT 1 FROM transactions WHERE entry_key=?", (key,)).fetchone():
                raise EntryConflict("entry_conflict")
            source = SOURCE_LABELS[entry.source]
            note = f"{source} · {entry.merchant}" if entry.merchant else source
            store.insert_transaction(conn, {"occurred_on": entry.date, "type": entry.kind,
                                            "amount": Decimal(entry.amount_cents).scaleb(-2),
                                            "category_id": management.classify(conn, note, entry.merchant)
                                            if entry.kind == "expense" else "uncategorized",
                                            "note": note, "entry_key": key})
        conn.execute(store.RECEIPT_INSERT, {**payload, "digest": digest, "occurred_on": entry.date})
        after = store.stats(conn, today)
        light_events.append(conn, entry.id, feedback(before, after, movement=entry.kind))
    light_events.committed()
    return "applied"


def apply_refund(conn: sqlite3.Connection, entry: PhoneEntry) -> None:
    original = conn.execute("SELECT kind, amount_cents FROM phone_receipts WHERE id=?", (entry.original_id,)).fetchone()
    if original is None:
        raise EntryConflict("original_not_synced")
    if original["kind"] != "expense":
        raise EntryConflict("original_changed")
    already_refunded = conn.execute("SELECT COALESCE(SUM(amount_cents),0) FROM phone_receipts WHERE original_id=?",
                                    (entry.original_id,)).fetchone()[0]
    before = original["amount_cents"] - already_refunded
    remaining = before - entry.amount_cents
    if remaining < 0:
        raise EntryConflict("refund_exceeds_expense")
    row = conn.execute("SELECT id, amount_cents, type, occurred_on FROM transactions WHERE entry_key=?",
                       (f"phone:{entry.original_id}",)).fetchone()
    if row is None or row["type"] != "expense" or row["amount_cents"] != before:
        raise EntryConflict("original_changed")
    if entry.date < row["occurred_on"]:
        raise ValueError("invalid_date")
    if remaining:
        conn.execute("UPDATE transactions SET amount=?,amount_cents=? WHERE id=?", (remaining / 100, remaining, row["id"]))
    else:
        conn.execute("DELETE FROM transactions WHERE id=?", (row["id"],))


def private_host(host: str) -> str:
    if not isinstance(host, str):
        raise ValueError("局域网地址须为 IPv4 文本")
    address = ipaddress.IPv4Address(host)
    if not any(address in network for network in PRIVATE_LANS):
        raise ValueError("请选择电脑的私有局域网 IPv4 地址")
    return str(address)


@dataclass(frozen=True)
class Pairing:
    host: str
    port: int
    token_hash: str
    identity: Path
    history: bool = False


def pairing_file(path: Path = DB_PATH) -> Path:
    return path.parent / "phone-sync" / "pairing.json"


def read_pairing(path: Path) -> Pairing | None:
    config = pairing_file(path)
    if not config.is_file():
        return None
    try:
        saved = json.loads(config.read_text(encoding="utf-8"))
        host, port = saved["host"], saved["port"]
        token_hash, name = saved["token_hash"], saved["identity"]
        if host == "iroh":
            if type(port) is not int or port != 0 or not re.fullmatch(r"iroh-[0-9a-f]{64}\.key", name):
                raise ValueError("remote identity")
        elif not private_host(host) or type(port) is not int or not 1024 <= port <= 65535:
            raise ValueError("port")
        if not re.fullmatch(r"[0-9a-f]{64}", token_hash) or host != "iroh" and not re.fullmatch(r"identity-[0-9a-f]{32}\.pem", name):
            raise ValueError("identity")
    except (TypeError, KeyError, ValueError) as exc:
        raise ValueError("手机配对配置无效，请重新配对") from exc
    return Pairing(host, port, token_hash, config.parent / name, saved.get("history") is True)


def atomic_secret(path: Path, content: bytes) -> None:
    with NamedTemporaryFile(dir=path.parent, prefix=".phone-", delete=False) as temp:
        temporary = Path(temp.name)
        try:
            temp.write(content)
            temp.flush()
            os.fsync(temp.fileno())
        except BaseException:
            temp.close()
            temporary.unlink(missing_ok=True)
            raise
    try:
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def create_pairing(host: str, port: int, path: Path = DB_PATH, *, history: bool = False) -> str:
    host = private_host(host)
    if not 1024 <= port <= 65535:
        raise ValueError("配对端口须为 1024–65535")
    try:
        original = read_pairing(path)
    except ValueError:
        original = None
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Fortune Light phone sync")])
    now = datetime.now(timezone.utc)
    certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                   .public_key(key.public_key()).serial_number(x509.random_serial_number())
                   .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=1095))
                   .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.IPv4Address(host))]), critical=False)
                   .sign(key, hashes.SHA256()))
    pin = certificate.fingerprint(hashes.SHA256()).hex()
    token = secrets.token_urlsafe(32)
    config = pairing_file(path)
    config.parent.mkdir(parents=True, exist_ok=True)
    identity = config.parent / f"identity-{pin[:32]}.pem"
    pem = certificate.public_bytes(serialization.Encoding.PEM) + key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
    return save_pairing(config, original, host, port, pin, token, history, identity, pem)


def create_remote_pairing(path: Path = DB_PATH) -> str:
    import iroh
    key = iroh.SecretKey.generate()
    pin = key.public().to_bytes().hex()
    config = pairing_file(path)
    config.parent.mkdir(parents=True, exist_ok=True)
    try:
        original = read_pairing(path)
    except ValueError:
        original = None
    return save_pairing(config, original, "iroh", 0, pin, secrets.token_urlsafe(32), True,
                        config.parent / f"iroh-{pin}.key", key.to_bytes())


def save_pairing(config, original, host, port, pin, token, history, identity, secret):
    atomic_secret(identity, secret)
    try:
        saved = {"host": host, "port": port, "token_hash": hashlib.sha256(token.encode()).hexdigest(), "identity": identity.name, "history": history}
        atomic_secret(config, json.dumps(saved).encode())
    except BaseException:
        identity.unlink(missing_ok=True)
        raise
    if original is not None and original.identity != identity:
        original.identity.unlink(missing_ok=True)
    code = json.dumps({"host": host, "port": port, "pin": pin, "token": token, "history": history}, separators=(",", ":")).encode()
    return "fortune1:" + base64.urlsafe_b64encode(code).decode().rstrip("=")


def phone_history(conn, known, today):
    """Read-only projection, never a backup or a source of replacement rows."""
    from .analytics import habit_summary
    from .model import effective_settings, cents, CATEGORIES
    raw = store.settings(conn)
    if not raw:
        return None
    settings = effective_settings(raw)
    archive = store.registration_archive(conn)
    revision = store.backup_digest([store.revision(conn), today.isoformat(), archive])
    if known == revision:
        return {"revision": revision}
    rows = store.transactions(conn)
    activity = habit_summary(rows, today=today, archive=archive)["registration_days"]
    stats = store.stats(conn, today)
    # Only fields needed by the local model. No account, note, order, or merchant identifiers.
    return {"revision": revision, "as_of": today.isoformat(),
            "show_past": stats["show_past"], "past": stats["past_cells"], "future": stats["future_cells"],
            "assets": cents(settings["initial_assets"]) if settings["use_initial_assets"] else 0,
            "manual": cents(settings["manual_daily_expense"]) if settings["expense_mode"] == "manual" else -1,
            "override": settings["tracking_days_override"],
            "registered": [day["date"] for day in activity],
            "rows": [[r["occurred_on"], r["amount_cents"] if r["type"] == "income" else -r["amount_cents"],
                      "期初" if r["system_kind"] == "opening_balance" else
                      "收入" if r["type"] == "income" else CATEGORIES.get(r["category_id"], "未分类"),
                      r["system_kind"] == "opening_balance"] for r in rows
                     if r["system_kind"] == "opening_balance" or settings["birth_date"] <= r["occurred_on"]]}


class PhoneHandler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        # Payment text, pairing credentials and request content stay out of the logs.
        pass

    def reply(self, status: int, data: dict):
        content = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(content)

    def do_POST(self):
        if self.path not in ("/v1/entries", "/v1/device-health", "/v1/history"):
            return self.reply(404, {"error": "not_found"})
        if self.headers.get("Transfer-Encoding") or self.headers.get_content_type() != "application/json":
            return self.reply(415, {"error": "expected_json"})
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,4}", lengths[0]) or not 1 <= int(lengths[0]) <= MAX_ENTRY_BYTES:
            return self.reply(413, {"error": "invalid_length"})
        # Drain the bounded body before rejecting credentials. Closing a Windows TLS
        # socket with its body in flight can reset it before the phone receives 401.
        body = self.rfile.read(int(lengths[0]))
        headers = self.headers.get_all("Authorization", [])
        token = headers[0].removeprefix("Bearer ") if len(headers) == 1 and headers[0].startswith("Bearer ") else ""
        if len(body) != int(lengths[0]):
            return self.reply(422, {"error": "invalid_entry"})
        self.reply(*dispatch(self.server, self.path, token, body))


def dispatch(server, route, token, body):
    if route not in ("/v1/entries", "/v1/device-health", "/v1/history"):
        return 404, {"error": "not_found"}
    if not isinstance(token, str) or len(body) > MAX_ENTRY_BYTES:
        return 422, {"error": "invalid_entry"}
    if not token or not compare_digest(hashlib.sha256(token.encode()).hexdigest(), server.token_hash):
        return (401, {"error": "pairing_required"})
    try:
        if route == "/v1/history":
            if not server.history:
                return (403, {"error": "history_not_granted"})
            request = json.loads(body)
            if not isinstance(request, dict) or not isinstance(request.get("revision"), str):
                return (422, {"error": "invalid_revision"})
            with db(server.ledger_path) as conn:
                conn.execute("BEGIN")
                snapshot = phone_history(conn, request["revision"], management.now_local().date())
            return (200, snapshot) if snapshot else (409, {"error": "ledger_not_ready"})
        if route == "/v1/device-health":
            health = management.DeviceHealth.model_validate_json(body)
            now = management.now_local()
            with db(server.ledger_path) as conn:
                management.observe(conn, health, now)
            with db(server.ledger_path) as conn:
                conn.execute("BEGIN")
                settings = store.settings(conn)
                reports = management.summaries(management.operating_report(conn, now=now)) if settings else []
                response = {"summaries": reports}
                if settings and health.light_feedback:
                    stats = store.stats(conn, now.date())
                    response["light_basis"] = mobile_basis(stats, settings, now.date())
            return (200, response)
        entry = PhoneEntry.model_validate_json(body, strict=True)
        status = apply_entry(server.ledger_path, entry)
    except ValidationError:
        return (422, {"error": "invalid_entry"})
    except EntryConflict as exc:
        return (409, {"error": str(exc)})
    except ValueError:
        return (422, {"error": "invalid_date"})
    except sqlite3.Error:
        return (503, {"error": "ledger_unavailable"})
    server.last_success = datetime.now().isoformat(timespec="seconds")
    return (200, {"status": status})


class PhoneServer(ThreadingHTTPServer):
    request_queue_size = 8
    allow_reuse_address = os.name != "nt"

    def __init__(self, pairing: Pairing, ledger_path: Path):
        self.ledger_path = ledger_path
        self.history = pairing.history
        self.token_hash = pairing.token_hash
        self.last_success = None
        self.capacity = BoundedSemaphore(self.request_queue_size)
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(pairing.identity)
        super().__init__((pairing.host, pairing.port), PhoneHandler)

    def server_bind(self):
        if os.name == "nt":
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def verify_request(self, request, client_address):
        if self.server_address[0] == client_address[0] == "127.0.0.1":
            return True
        try:
            private_host(client_address[0])
        except ValueError:
            return False
        return True

    def process_request(self, request, client_address):
        if not self.capacity.acquire(blocking=False):
            self.close_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.capacity.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            request.settimeout(8)
            secured = self.tls.wrap_socket(request, server_side=True)
            super().process_request_thread(secured, client_address)
        except OSError:
            self.close_request(request)
        finally:
            self.capacity.release()


def start_server(pairing: Pairing, path: Path = DB_PATH):
    if pairing.host == "iroh":
        from .remote_sync import RemoteServer
        return RemoteServer(pairing, path)
    server = PhoneServer(pairing, path)
    Thread(target=server.serve_forever, kwargs={"poll_interval": 0.25}, daemon=True).start()
    return server


def main() -> None:
    from argparse import ArgumentParser
    import sys

    parser = ArgumentParser(description="管理财富自由指南灯的手机配对")
    parser.add_argument("host", nargs="?")
    parser.add_argument("port", type=int, nargs="?")
    parser.add_argument("--unpair", action="store_true")
    parser.add_argument("--remote", action="store_true")
    parser.add_argument("--history", action="store_true")
    args = parser.parse_args()
    if args.unpair:
        try:
            original = read_pairing(DB_PATH)
        except ValueError:
            original = None
        pairing_file().unlink(missing_ok=True)
        if original is not None:
            original.identity.unlink(missing_ok=True)
        print("已撤销手机配对，正在运行的接收服务会在几秒内停止。")
        return
    if not args.remote and (args.host is None or args.port is None):
        parser.error("生成配对码需要局域网 IPv4 和端口")
    try:
        code = create_remote_pairing() if args.remote else create_pairing(args.host, args.port, history=args.history)
    except (ValueError, OSError) as exc:
        parser.exit(1, f"配对失败：{exc}\n")
    print("把配对码送到自己的手机。它允许入账及读取周月摘要，请仅在自己的设备间传递。")
    if args.remote:
        print("跨网同步会使用移动数据及公共加密中继。请勿将配对码发给任何人。")
    if args.history or args.remote:
        print("此码另允许读取收支日期、金额、分类、实际登记日期与灯阵计算参数。")
    if sys.stdout.isatty():
        try:
            import qrcode
        except ImportError:
            pass
        else:
            qr = qrcode.QRCode(border=2)
            qr.add_data(code)
            qr.print_ascii(invert=True)
    print(code)
    print("指南灯运行时会自动加载配对。重新配对会替换旧码。")


if __name__ == "__main__":
    main()
