"""Local, in-memory pairing QR. The desktop always owns its normal standalone ledger."""
import json
from pathlib import Path
import socket
import subprocess
import sys
import tkinter as tk
from tkinter import messagebox
import urllib.request

import qrcode
from .phone_sync import create_remote_pairing, pairing_file

ROOT = Path(__file__).resolve().parents[1]


def ensure_desktop():
    with socket.socket() as probe:
        probe.settimeout(0.3)
        if probe.connect_ex(("127.0.0.1", 8766)) == 0:
            return
    subprocess.Popen([str(Path(sys.executable).with_name("pythonw.exe")), str(ROOT / "run.py"),
                      "--no-browser", "--background"], cwd=ROOT, creationflags=subprocess.CREATE_NO_WINDOW)


def main():
    window = tk.Tk()
    window.title("财富自由指南灯 · 跨网配对")
    window.configure(bg="#faf6ed", padx=22, pady=15)
    window.option_add("*Font", "{Microsoft YaHei UI} 10")

    def label(text, **options):
        widget = tk.Label(window, text=text, bg="#faf6ed", fg="#263439", wraplength=470, **options)
        widget.pack(pady=4)
        return widget

    label("连接这台电脑", font=("Microsoft YaHei UI", 16, "bold"))
    note = label("手机可用流量。连接通过公共中继建立，账目端到端加密。持码者能入账、读取精简历史和摘要。请在私人环境中操作。")
    status = label("电脑保留主账本。配对后会启动本机指南灯服务。")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def check():
        try:
            with opener.open("http://127.0.0.1:8766/api/phone-sync/status", timeout=0.4) as r:
                state = json.loads(r.read(4096))
            if state.get("host") == "iroh" and state.get("status") == "listening":
                if state.get("last_success"):
                    status.configure(text="手机已连接，可以关闭此窗口。")
                    return
                status.configure(text="电脑已连接中继，等待手机同步。")
            else:
                status.configure(text="等待中继连接。如已开旧版指南灯，请关闭旧版后重新运行 run.ps1。")
        except (OSError, ValueError):
            status.configure(text="等待指南灯启动。如一直未连接，请运行 run.ps1。")
        window.after(3000, check)

    def enable_startup():
        try:
            subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-File",
                            str(ROOT / "phone-startup.ps1"), "enable"], cwd=ROOT, timeout=20,
                           creationflags=subprocess.CREATE_NO_WINDOW, check=True)
        except (OSError, subprocess.SubprocessError):
            messagebox.showwarning("未开启自启动", "Windows 未能登记登录任务。登录后仍可手动运行 run.ps1。", parent=window)
            return
        startup.configure(text="已开启登录自启动", state="disabled")

    def generate():
        if pairing_file().exists() and not messagebox.askyesno("替换配对", "原配对将失效。确定换用新码？", parent=window):
            return
        try:
            code = create_remote_pairing()
        except Exception:
            messagebox.showerror("生成失败", "请检查项目依赖和数据目录写入权限。", parent=window)
            return
        button.destroy()
        note.configure(text="用手机系统扫码，打开指南灯并保存配对。若只扫出文字，请复制到手机「设置 → Windows 配对」。请勿上传二维码。")
        qr = qrcode.QRCode(border=4)
        qr.add_data(code)
        matrix = qr.get_matrix()
        scale = max(3, min(6, (window.winfo_screenheight() - 300) // len(matrix)))
        side = len(matrix) * scale
        canvas = tk.Canvas(window, width=side, height=side, bg="white", highlightthickness=0)
        canvas.pack(pady=6)
        for y, row in enumerate(matrix):
            for x, dark in enumerate(row):
                if dark:
                    canvas.create_rectangle(x*scale, y*scale, (x+1)*scale, (y+1)*scale, fill="black", outline="")
        field = tk.Entry(window, width=46, show="*")
        field.insert(0, code)
        field.configure(state="readonly")
        field.pack(pady=4)
        tk.Button(window, text="显示 / 隐藏手动配对码",
                  command=lambda: field.configure(show="" if field.cget("show") else "*")).pack()
        try:
            ensure_desktop()
        except OSError:
            messagebox.showwarning("请启动电脑端", "请手动运行 run.ps1，配对码已生成。", parent=window)
        window.after(1000, check)

    button = tk.Button(window, text="生成私人配对码", command=generate, padx=14, pady=5)
    button.pack(pady=9)
    startup = tk.Button(window, text="可选 · 登录 Windows 后自动启动指南灯", command=enable_startup)
    startup.pack(pady=3)
    window.mainloop()


if __name__ == "__main__":
    main()
