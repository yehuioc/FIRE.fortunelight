"""Disposable integration peer for DesktopRoundTripTest, never use the personal ledger."""
from __future__ import annotations

import os
import json
from pathlib import Path
import sys
import tempfile
import socket

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root))


def main():
    (root / "tmp").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root / "tmp", prefix="android-pc-") as folder:
        path = Path(folder) / "test.db"
        os.environ["FORTUNE_DB_PATH"] = str(path)
        from backend.database import db, init_db
        from backend import store
        from backend.phone_sync import create_pairing, read_pairing, start_server, private_host
        from backend.schemas import SettingsIn
        from backend.reconciliation import reconcile_files
        init_db(path)
        with db(path) as conn:
            store.write_settings(conn, SettingsIn(birth_date="2000-01-01").model_dump(mode="json"))
        if sys.argv[1] == "iroh":
            from backend.phone_sync import create_remote_pairing
            code = create_remote_pairing(path)
        else:
            host = private_host(sys.argv[1])
            with socket.socket() as bound:
                bound.bind((host, 0))
                port = bound.getsockname()[1]
            code = create_pairing(host, port, path, history=True)
        server = start_server(read_pairing(path), path)
        try:
            if sys.argv[1] == "iroh":
                import time
                for _ in range(300):
                    if server.ready:
                        break
                    time.sleep(0.1)
                assert server.ready, "relay unavailable"
            print(code, flush=True)
            assert sys.stdin.readline().strip() == "verify"
            with db(path) as conn:
                rows = store.transactions(conn)
                assert len(rows) == 1 and rows[0]["amount_cents"] == 1230
                observations = conn.execute("SELECT payload FROM device_observations ORDER BY received").fetchall()
                assert [json.loads(row[0])["light_feedback"] for row in observations] == [False, True]
                bill = path.parent / "wechat.csv"
                bill.write_text("交易时间,交易对方,收/支,金额(元),当前状态,交易单号\n"
                                + rows[0]["occurred_on"] + ",测试便利店,支出,12.30,支付成功,420000123456789\n", "utf8")
                report = reconcile_files(conn, [{"path": bill, "source": "wechat"}])
                assert report["summary"]["passed"] and report["summary"]["automatic_matched"] == 1, report["summary"]
                assert report["rows"][0]["match_method"] == "order_hash"
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    main()
