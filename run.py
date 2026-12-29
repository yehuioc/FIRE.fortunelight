"""Bootstrap a private local environment once, then start Fortune Light offline."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser

ROOT = Path(__file__).resolve().parent


def main():
    parser = argparse.ArgumentParser(description="启动本地财富自由指南灯")
    parser.add_argument("--port", type=int, default=8766)
    parser.add_argument("--no-browser", action="store_true")
    parser.add_argument("--reload", action="store_true", help="开发时自动重载")
    pairing = parser.add_mutually_exclusive_group()
    pairing.add_argument("--pair-phone", metavar="局域网IPv4", help="生成新的手机配对码，替换旧配对")
    pairing.add_argument("--pair-remote", action="store_true", help="跨网加密配对并授权精简历史，替换旧配对")
    pairing.add_argument("--unpair-phone", action="store_true", help="撤销已配对设备的入账权限")
    parser.add_argument("--pair-window", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--phone-history", action="store_true", help="仅生成配对码时允许该手机读取精简历史和灯阵参数")
    parser.add_argument("--phone-port", type=int, default=8767, help="仅在配对时指定同步端口")
    parser.add_argument("--no-phone-sync", action="store_true", help="本次启动暂停手机接收服务")
    parser.add_argument("--background", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("端口须为 1–65535")
    if args.phone_history and not args.pair_phone:
        parser.error("--phone-history 只能与 --pair-phone 一起使用")
    if args.pair_phone and (not 1024 <= args.phone_port <= 65535 or args.phone_port == args.port):
        parser.error("同步端口须为 1024–65535，且不同于记账网页端口")
    if sys.version_info < (3, 10):
        parser.error("需要 Python 3.10 或更新版本")
    python = ROOT / ".venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    env = os.environ.copy()
    temporary = ROOT / "tmp"
    temporary.mkdir(exist_ok=True)
    env.update(TMP=str(temporary), TEMP=str(temporary), TMPDIR=str(temporary), PIP_CACHE_DIR=str(temporary / "pip-cache"))
    if not python.exists():
        print("首次启动：创建本项目 Python 环境。", flush=True)
        subprocess.run([sys.executable, "-m", "venv", str(ROOT / ".venv")], check=True, env=env)
    ready = subprocess.run([str(python), "-c", "import fastapi,uvicorn,pydantic; assert int(pydantic.__version__.split('.')[0]) == 2"], env=env, capture_output=True)
    if ready.returncode:
        print("首次启动：安装依赖，需要网络；后续启动可离线使用。", flush=True)
        subprocess.run([str(python), "-m", "pip", "install", "-r", str(ROOT / "backend/requirements.txt")], check=True, env=env)
    if args.pair_remote:
        check = "from importlib.metadata import version;assert version('iroh')=='1.2.0' and version('qrcode')=='8.2'"
        if subprocess.run([str(python), "-c", check], env=env, capture_output=True).returncode:
            subprocess.run([str(python), "-m", "pip", "install", "-r", str(ROOT / "backend/requirements-remote.txt")],
                           check=True, env=env)
        if args.pair_window:
            return subprocess.call([str(python), "-m", "backend.pair_window"], cwd=ROOT, env=env)
        return subprocess.call([str(python), "-m", "backend.phone_sync", "--remote"], cwd=ROOT, env=env)
    if args.pair_phone:
        available = subprocess.run([str(python), "-c", "import cryptography"], env=env, capture_output=True)
        if available.returncode:
            subprocess.run([str(python), "-m", "pip", "install", "-r", str(ROOT / "backend/requirements-phone.txt")],
                           check=True, env=env)
        return subprocess.call([str(python), "-m", "backend.phone_sync", args.pair_phone, str(args.phone_port),
                                *(["--history"] if args.phone_history else [])],
                               cwd=ROOT, env=env)
    if args.unpair_phone:
        return subprocess.call([str(python), "-m", "backend.phone_sync", "--unpair"], cwd=ROOT, env=env)
    if args.no_phone_sync:
        env["FORTUNE_PHONE_SYNC_ENABLED"] = "0"
    url = f"http://127.0.0.1:{args.port}"
    with socket.socket() as probe:
        if probe.connect_ex(("127.0.0.1", args.port)) == 0:
            print(f"端口 {args.port} 已被占用。已有指南灯可直接访问 {url}；或加 --port 换一个端口。", file=sys.stderr)
            return 2
    command = [str(python), "-m", "uvicorn", "backend.main:app", "--host", "127.0.0.1", "--port", str(args.port)]
    if args.reload:
        command.append("--reload")
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) if args.background else 0
    child = subprocess.Popen(command, cwd=ROOT, env=env, creationflags=flags)
    if not (args.no_browser or args.background):
        def open_when_ready():
            for _ in range(100):
                if child.poll() is not None:
                    return
                try:
                    with urllib.request.urlopen(url + "/api/health", timeout=0.5) as response:
                        if response.status == 200:
                            webbrowser.open(url)
                            return
                except (OSError, ValueError):
                    time.sleep(0.1)
        threading.Thread(target=open_when_ready, daemon=True).start()
    print(f"指南灯：{url}  ·  关闭此终端或按 Ctrl+C 停止。", flush=True)
    try:
        return child.wait()
    except KeyboardInterrupt:
        child.terminate()
        try:
            child.wait(timeout=5)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
