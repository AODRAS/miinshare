"""miinshare 桌面二维码弹窗 + 同步记录面板 + Windows 系统托盘常驻入口。"""

from __future__ import annotations

import argparse
import ctypes
import os
import subprocess
import threading
import tkinter as tk
import webbrowser
from pathlib import Path
from tkinter import filedialog, messagebox

from bluetooth_win import (
    BluetoothPairingServer,
    fetch_pairing_via_bluetooth,
    is_bluetooth_available,
    list_paired_bluetooth_devices,
)
from clipboard_win import ClipboardError, set_clipboard_text
from pc_client import LanDiscoveryScanner, MiinSharePcClient, parse_pairing_url
from qrcode_ansi import make_qr_matrix
from server import (
    APP_VERSION,
    DEFAULT_MAX_BYTES,
    DEFAULT_MAX_FILE_BYTES,
    DEFAULT_POLL_INTERVAL,
    DEFAULT_PORT,
    MAX_FILES,
    MAX_HISTORY,
    REPO_URL,
    generate_join_pin,
    rotate_server_token,
    save_token_preference,
    start_background_server,
    stop_background_server,
)
from tray_win import WindowsTrayIcon


def _enable_dpi_awareness() -> None:
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="miinshare 局域网剪贴板与文件快传（二维码弹窗 + 托盘常驻）")
    parser.add_argument("--host", default=None, help="监听的局域网 IPv4 地址")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"监听端口（默认 {DEFAULT_PORT}）")
    parser.add_argument("--max-bytes", type=int, default=DEFAULT_MAX_BYTES, help="单条文本上限（字节）")
    parser.add_argument("--max-file-bytes", type=int, default=DEFAULT_MAX_FILE_BYTES, help="单文件上限（字节）")
    parser.add_argument("--download-dir", default=None, help="手机上传文件的保存目录")
    parser.add_argument("--poll-interval", type=float, default=DEFAULT_POLL_INTERVAL, help="剪贴板轮询间隔（秒）")
    parser.add_argument("--remember-token", action="store_true", help="记住配对令牌（重启免重扫码）")
    parser.add_argument("--join-pin", action="store_true", help="启用 4 位随机数字加入密码")
    return parser.parse_args(argv)


def _format_size(n: int) -> str:
    if n < 1024:
        return f"{n} B"
    if n < 1024 * 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n / (1024 * 1024):.2f} MB"


def _draw_qr_on_canvas(canvas: tk.Canvas, url: str, module_px: int = 6, quiet_modules: int = 4) -> None:
    matrix = make_qr_matrix(url)
    size = len(matrix)
    total_px = (size + quiet_modules * 2) * module_px
    canvas.config(width=total_px, height=total_px, bg="#ffffff")
    canvas.delete("all")
    offset = quiet_modules * module_px
    for r, row in enumerate(matrix):
        y0 = offset + r * module_px
        y1 = y0 + module_px
        for c, bit in enumerate(row):
            if bit:
                x0 = offset + c * module_px
                canvas.create_rectangle(x0, y0, x0 + module_px, y1, fill="#000000", outline="")


def main(argv: list[str] | None = None) -> int:
    _enable_dpi_awareness()
    args = _parse_args(argv)

    root = tk.Tk()
    root.title(f"miinshare v{APP_VERSION} · 局域网剪贴板与文件快传")
    root.configure(bg="#f4f6f9")
    root.minsize(780, 560)

    try:
        server, url, bind_host, actual_port, lan_ips, remember_init = start_background_server(
            host=args.host,
            port=args.port,
            max_bytes=args.max_bytes,
            max_file_bytes=args.max_file_bytes,
            download_dir=Path(args.download_dir) if args.download_dir else None,
            poll_interval=args.poll_interval,
            auto_fallback_port=True,
            remember_token=True if args.remember_token else None,
            enable_join_pin=bool(args.join_pin),
        )
    except Exception as exc:
        root.withdraw()
        messagebox.showerror("miinshare 启动失败", f"无法启动局域网剪贴板服务：\n{exc}")
        root.destroy()
        return 1

    current_url = {"value": url}
    closing = {"done": False}
    balloon_shown = {"done": False}
    active_tab = {"name": "text"}  # "text" | "files"
    last_rendered_version = {"value": -1}
    displayed_items: list[dict] = []
    joined_client: dict[str, MiinSharePcClient | None] = {"instance": None}
    bt_available = is_bluetooth_available()
    bt_server: BluetoothPairingServer | None = None

    scanner = LanDiscoveryScanner(own_port_getter=lambda: actual_port)
    scanner.start()

    main_wrap = tk.Frame(root, bg="#f4f6f9", padx=16, pady=14)
    main_wrap.pack(fill="both", expand=True)

    # ===== 左侧栏：二维码 + 控制 =====
    left_col = tk.Frame(main_wrap, bg="#f4f6f9", width=360)
    left_col.pack(side="left", fill="y", padx=(0, 14))

    header = tk.Frame(left_col, bg="#f4f6f9")
    header.pack(fill="x", pady=(0, 8))
    tk.Label(
        header,
        text=f"miinshare v{APP_VERSION}",
        font=("Microsoft YaHei UI", 14, "bold"),
        bg="#f4f6f9",
        fg="#18202c",
    ).pack(side="left")
    run_badge = tk.Label(
        header,
        text="● 多设备主机",
        font=("Microsoft YaHei UI", 10, "bold"),
        bg="#f4f6f9",
        fg="#16a34a",
    )
    run_badge.pack(side="right")

    pc_info = server.store.pc_info
    pc_badge = tk.Frame(left_col, bg="#eff6ff", bd=1, relief="solid", padx=8, pady=5)
    pc_badge.pack(fill="x", pady=(0, 8))
    tk.Label(
        pc_badge,
        text=f"本机设备：{pc_info['display_name']}",
        font=("Microsoft YaHei UI", 9, "bold"),
        bg="#eff6ff",
        fg="#1e3a8a",
        anchor="w",
    ).pack(fill="x")
    tk.Label(
        pc_badge,
        text="手机端弹出连接确认时，请核对此设备名称后再允许连接",
        font=("Microsoft YaHei UI", 8),
        bg="#eff6ff",
        fg="#475569",
        anchor="w",
    ).pack(fill="x")

    qr_card = tk.Frame(left_col, bg="#ffffff", bd=1, relief="solid", padx=8, pady=8)
    qr_card.pack(pady=(0, 8))
    qr_canvas = tk.Canvas(qr_card, bg="#ffffff", highlightthickness=0)
    qr_canvas.pack()
    _draw_qr_on_canvas(qr_canvas, current_url["value"], module_px=6, quiet_modules=4)

    tk.Label(
        left_col,
        text="同一 Wi-Fi 下手机扫码配对（已配对设备支持局域网自动发现重连）",
        font=("Microsoft YaHei UI", 8),
        bg="#f4f6f9",
        fg="#475569",
        wraplength=340,
        justify="center",
    ).pack(pady=(0, 6))

    url_var = tk.StringVar(value=current_url["value"])
    tk.Entry(
        left_col,
        textvariable=url_var,
        state="readonly",
        readonlybackground="#ffffff",
        fg="#1e293b",
        font=("Consolas", 8),
        relief="solid",
        bd=1,
        width=46,
    ).pack(fill="x", ipady=4, pady=(0, 8))

    feedback_var = tk.StringVar(value="")

    btn_row = tk.Frame(left_col, bg="#f4f6f9")
    btn_row.pack(fill="x", pady=(0, 6))

    def on_copy_url() -> None:
        try:
            set_clipboard_text(current_url["value"])
            feedback_var.set("已复制访问地址到电脑剪贴板")
        except ClipboardError as exc:
            feedback_var.set(f"复制失败：{exc}")

    def on_open_browser() -> None:
        webbrowser.open(current_url["value"])
        feedback_var.set("已在默认浏览器打开页面")

    tk.Button(
        btn_row,
        text="复制地址",
        command=on_copy_url,
        font=("Microsoft YaHei UI", 9),
        bg="#2563eb",
        fg="#ffffff",
        activebackground="#1d4ed8",
        activeforeground="#ffffff",
        relief="flat",
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(0, 5))

    tk.Button(
        btn_row,
        text="浏览器打开",
        command=on_open_browser,
        font=("Microsoft YaHei UI", 9),
        bg="#ffffff",
        fg="#18202c",
        activebackground="#e2e8f0",
        relief="solid",
        bd=1,
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(5, 0))

    file_row = tk.Frame(left_col, bg="#f4f6f9")
    file_row.pack(fill="x", pady=(0, 6))

    def on_send_files() -> None:
        paths = filedialog.askopenfilenames(title="选择要发送的文件")
        if not paths:
            return
        cli = joined_client["instance"]
        if cli is not None:
            def _upload_bg() -> None:
                ok_cnt = 0
                for p_str in paths:
                    ok, _ = cli.upload_file(Path(p_str))
                    if ok:
                        ok_cnt += 1
                root.after(0, lambda: feedback_var.set(f"已上传 {ok_cnt}/{len(paths)} 个文件到同步组"))

            threading.Thread(target=_upload_bg, daemon=True).start()
            feedback_var.set(f"正在上传 {len(paths)} 个文件到同步组…")
            return
        added = server.store.register_pc_files(list(paths), from_clipboard=False)
        if added:
            feedback_var.set(f"已共享 {len(added)} 个文件到同步组，请在其他设备点击保存")
        else:
            feedback_var.set("未添加文件（可能超过单文件大小上限）")

    def on_open_downloads() -> None:
        dl_dir = server.store.download_dir
        dl_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.startfile(str(dl_dir))
            feedback_var.set("已打开手机文件接收目录")
        except OSError as exc:
            feedback_var.set(f"打开目录失败：{exc}")

    tk.Button(
        file_row,
        text="发送文件到手机…",
        command=on_send_files,
        font=("Microsoft YaHei UI", 9),
        bg="#ffffff",
        fg="#2563eb",
        activebackground="#eff6ff",
        relief="solid",
        bd=1,
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(0, 5))

    tk.Button(
        file_row,
        text="打开接收文件夹",
        command=on_open_downloads,
        font=("Microsoft YaHei UI", 9),
        bg="#ffffff",
        fg="#334155",
        activebackground="#e2e8f0",
        relief="solid",
        bd=1,
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(5, 0))

    ctrl_row = tk.Frame(left_col, bg="#f4f6f9")
    ctrl_row.pack(fill="x", pady=(0, 6))

    pause_btn = tk.Button(
        ctrl_row,
        text="暂停监听",
        font=("Microsoft YaHei UI", 9),
        bg="#ffffff",
        fg="#334155",
        activebackground="#e2e8f0",
        relief="solid",
        bd=1,
        pady=5,
        cursor="hand2",
    )

    def on_toggle_pause() -> None:
        next_paused = not server.store.paused
        server.store.set_paused(next_paused)
        if next_paused:
            pause_btn.config(text="恢复监听", fg="#d97706")
            run_badge.config(text="● 已暂停", fg="#d97706")
            feedback_var.set("已暂停电脑剪贴板监听（复制密码时更安全）")
        else:
            pause_btn.config(text="暂停监听", fg="#334155")
            run_badge.config(text="● 运行中", fg="#16a34a")
            feedback_var.set("已恢复电脑剪贴板监听")

    def on_clear_history() -> None:
        server.store.clear_history()
        feedback_var.set("已清空内存同步记录")

    pause_btn.config(command=on_toggle_pause)
    pause_btn.pack(side="left", expand=True, fill="x", padx=(0, 5))

    tk.Button(
        ctrl_row,
        text="清空记录",
        command=on_clear_history,
        font=("Microsoft YaHei UI", 9),
        bg="#ffffff",
        fg="#334155",
        activebackground="#e2e8f0",
        relief="solid",
        bd=1,
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(5, 0))

    # 多设备组网 & 可选蓝牙安全握手行
    mesh_row = tk.Frame(left_col, bg="#f4f6f9")
    mesh_row.pack(fill="x", pady=(0, 6))

    join_btn = tk.Button(
        mesh_row,
        text="加入其他电脑/手机…",
        font=("Microsoft YaHei UI", 8),
        bg="#ffffff",
        fg="#0f766e",
        activebackground="#f0fdfa",
        relief="solid",
        bd=1,
        pady=4,
        cursor="hand2",
    )
    bt_btn = tk.Button(
        mesh_row,
        text="蓝牙安全握手(关)" if bt_available else "无蓝牙适配器",
        font=("Microsoft YaHei UI", 8),
        bg="#ffffff",
        fg="#475569" if bt_available else "#94a3b8",
        relief="solid",
        bd=1,
        pady=4,
        state="normal" if bt_available else "disabled",
        cursor="hand2" if bt_available else "arrow",
    )

    def leave_joined_room() -> None:
        cli = joined_client["instance"]
        if cli is not None:
            cli.stop()
            joined_client["instance"] = None
        server.store.set_paused(False)
        join_btn.config(text="加入其他电脑/手机…", fg="#0f766e")
        run_badge.config(text="● 主机运行中", fg="#16a34a")
        feedback_var.set("已退出外部同步组，恢复本机主机模式")
        last_rendered_version["value"] = -1

    def connect_to_remote(raw_url: str, display_hint: str = "", join_pin: str = "") -> None:
        parsed = parse_pairing_url(raw_url)
        if not parsed:
            messagebox.showwarning("地址无效", "请提供包含 ?token=... 的完整局域网配对地址")
            return
        r_host, r_port, r_token = parsed
        old = joined_client["instance"]
        if old is not None:
            old.stop()
        # 加入外部房间时暂停本机主机轮询，防止双写冲突
        server.store.set_paused(True)
        cli = MiinSharePcClient(
            host=r_host,
            port=r_port,
            token=r_token,
            join_pin=join_pin,
            download_dir=server.store.download_dir,
            poll_interval=args.poll_interval,
            on_state=lambda st: root.after(0, lambda: render_records(st, force=False)),
            on_status=lambda msg: root.after(0, lambda: feedback_var.set(msg)),
        )
        joined_client["instance"] = cli
        cli.start()
        join_btn.config(text="退出同步组(切回主机)", fg="#b91c1c")
        run_badge.config(text="● 已加入同步组", fg="#2563eb")
        feedback_var.set(f"正在加入同步组：{display_hint or f'{r_host}:{r_port}'}")
        last_rendered_version["value"] = -1

    def open_join_dialog() -> None:
        if joined_client["instance"] is not None:
            leave_joined_room()
            return

        dlg = tk.Toplevel(root)
        dlg.title("加入其他电脑或手机同步组")
        dlg.configure(bg="#f4f6f9")
        dlg.resizable(False, False)
        dlg.transient(root)
        dlg.grab_set()

        wrap = tk.Frame(dlg, bg="#f4f6f9", padx=16, pady=14)
        wrap.pack(fill="both", expand=True)

        tk.Label(
            wrap,
            text="粘贴对方主机的局域网地址（或通过蓝牙近场安全接收密钥）",
            font=("Microsoft YaHei UI", 9, "bold"),
            bg="#f4f6f9",
            fg="#18202c",
        ).pack(anchor="w", pady=(0, 6))

        peers = scanner.get_peers()
        peer_desc = (
            "附近发现的主机：" + " | ".join(f"{p['display_name']} ({p['host']}:{p['port']})" for p in peers)
            if peers
            else "暂未在局域网发现其他在线主机（确保对方已启动 miinshare 主机）"
        )
        tk.Label(
            wrap,
            text=peer_desc,
            font=("Microsoft YaHei UI", 8),
            bg="#f4f6f9",
            fg="#2563eb" if peers else "#64748b",
            wraplength=420,
            justify="left",
        ).pack(anchor="w", pady=(0, 8))

        entry_var = tk.StringVar()
        tk.Entry(
            wrap,
            textvariable=entry_var,
            font=("Consolas", 9),
            width=54,
            relief="solid",
            bd=1,
        ).pack(fill="x", ipady=5, pady=(0, 6))

        pin_join_row = tk.Frame(wrap, bg="#f4f6f9")
        pin_join_row.pack(fill="x", pady=(0, 8))
        tk.Label(
            pin_join_row,
            text="4位加入密码（对方开启时填写）：",
            font=("Microsoft YaHei UI", 8),
            bg="#f4f6f9",
            fg="#475569",
        ).pack(side="left")
        join_pin_var = tk.StringVar()
        tk.Entry(
            pin_join_row,
            textvariable=join_pin_var,
            font=("Consolas", 10, "bold"),
            width=8,
            relief="solid",
            bd=1,
        ).pack(side="left", padx=(6, 0), ipady=2)

        bt_status_var = tk.StringVar(value="")

        def on_bt_fetch() -> None:
            bt_devs = list_paired_bluetooth_devices()
            if not bt_devs:
                bt_status_var.set("未发现系统已配对的蓝牙设备，请先在 Windows 蓝牙设置配对")
                return
            pick = tk.Toplevel(dlg)
            pick.title("选择已配对蓝牙设备")
            pick.configure(bg="#f4f6f9")
            pick.transient(dlg)
            pick.grab_set()
            lb = tk.Listbox(pick, width=42, height=8, font=("Microsoft YaHei UI", 9))
            lb.pack(padx=12, pady=(12, 8))
            for d in bt_devs:
                lb.insert("end", f"{d['name']}  ({d['mac']})")

            def do_connect_bt() -> None:
                sel = lb.curselection()
                if not sel:
                    return
                dev = bt_devs[sel[0]]
                pick.destroy()
                bt_status_var.set(f"正在通过蓝牙连接 {dev['name']} 获取配对密钥…")

                def _worker() -> None:
                    ok, res = fetch_pairing_via_bluetooth(dev["mac"])

                    def _done() -> None:
                        if ok and isinstance(res, dict):
                            got_url = str(res.get("url", ""))
                            got_name = str((res.get("pc_info") or {}).get("display_name") or dev["name"])
                            entry_var.set(got_url)
                            if messagebox.askyesno(
                                "蓝牙握手成功，确认连接？",
                                f"对端设备：{got_name}\n地址：{got_url.split('?')[0]}\n\n确认加入该设备的同步组？",
                                parent=dlg,
                            ):
                                jp = join_pin_var.get().strip()
                                dlg.destroy()
                                connect_to_remote(got_url, got_name, jp)
                        else:
                            bt_status_var.set(str(res))

                    root.after(0, _done)

                threading.Thread(target=_worker, daemon=True).start()

            tk.Button(
                pick,
                text="通过蓝牙获取密钥",
                command=do_connect_bt,
                bg="#2563eb",
                fg="#ffffff",
                relief="flat",
                pady=5,
            ).pack(fill="x", padx=12, pady=(0, 12))

        row_btns = tk.Frame(wrap, bg="#f4f6f9")
        row_btns.pack(fill="x", pady=(0, 6))
        tk.Button(
            row_btns,
            text="确认加入同步组",
            command=lambda: (
                lambda u, p: (dlg.destroy(), connect_to_remote(u, "", p))
            )(entry_var.get(), join_pin_var.get().strip()),
            font=("Microsoft YaHei UI", 9),
            bg="#2563eb",
            fg="#ffffff",
            relief="flat",
            pady=5,
        ).pack(side="left", expand=True, fill="x", padx=(0, 6))
        if bt_available:
            tk.Button(
                row_btns,
                text="蓝牙接收密钥(可选)",
                command=on_bt_fetch,
                font=("Microsoft YaHei UI", 9),
                bg="#ffffff",
                fg="#2563eb",
                relief="solid",
                bd=1,
                pady=5,
            ).pack(side="left", expand=True, fill="x", padx=(6, 0))

        tk.Label(
            wrap,
            textvariable=bt_status_var,
            font=("Microsoft YaHei UI", 8),
            bg="#f4f6f9",
            fg="#2563eb",
            wraplength=420,
        ).pack(anchor="w")

    def on_toggle_bt_server() -> None:
        nonlocal bt_server
        if bt_server is not None and bt_server.active:
            bt_server.stop()
            bt_server = None
            bt_btn.config(text="蓝牙安全握手(关)", fg="#475569", bg="#ffffff")
            feedback_var.set("已关闭蓝牙安全握手监听")
            return
        srv = BluetoothPairingServer(
            get_payload=lambda: {
                "app": "miinshare",
                "url": current_url["value"],
                "pc_info": server.store.pc_info,
                "device_type": "pc",
            },
            on_event=lambda msg: root.after(0, lambda: feedback_var.set(msg)),
        )
        ok, msg = srv.start()
        if ok:
            bt_server = srv
            bt_btn.config(text="蓝牙安全握手(开)", fg="#166534", bg="#dcfce7")
        feedback_var.set(msg)

    join_btn.config(command=open_join_dialog)
    bt_btn.config(command=on_toggle_bt_server)
    join_btn.pack(side="left", expand=True, fill="x", padx=(0, 5))
    bt_btn.pack(side="left", expand=True, fill="x", padx=(5, 0))

    # 可选 4 位加入密码行（错 5 次锁定该设备，换新密码解锁）
    pin_row = tk.Frame(left_col, bg="#f4f6f9")
    pin_row.pack(fill="x", pady=(0, 6))

    pin_enabled_var = tk.BooleanVar(value=bool(server.join_pin))
    pin_display_var = tk.StringVar(value=f"密码：{server.join_pin}" if server.join_pin else "未启用")

    def on_toggle_pin() -> None:
        if pin_enabled_var.get():
            new_pin = generate_join_pin()
            server.set_join_pin(new_pin)
            pin_display_var.set(f"密码：{new_pin}")
            pin_rotate_btn.config(state="normal")
            feedback_var.set(f"已启用 4 位加入密码：{new_pin}（错 5 次拒绝该设备，需换新密码）")
        else:
            server.set_join_pin(None)
            pin_display_var.set("未启用")
            pin_rotate_btn.config(state="disabled")
            feedback_var.set("已关闭 4 位加入密码")

    def on_rotate_pin() -> None:
        new_pin = generate_join_pin()
        server.set_join_pin(new_pin)
        pin_enabled_var.set(True)
        pin_display_var.set(f"密码：{new_pin}")
        feedback_var.set(f"已更换新密码：{new_pin}（已清零并解封旧锁定设备）")

    tk.Checkbutton(
        pin_row,
        text="4位加入密码",
        variable=pin_enabled_var,
        command=on_toggle_pin,
        font=("Microsoft YaHei UI", 8),
        bg="#f4f6f9",
        activebackground="#f4f6f9",
        fg="#334155",
        cursor="hand2",
    ).pack(side="left")

    tk.Label(
        pin_row,
        textvariable=pin_display_var,
        font=("Consolas", 10, "bold"),
        bg="#f4f6f9",
        fg="#dc2626",
        padx=6,
    ).pack(side="left")

    pin_rotate_btn = tk.Button(
        pin_row,
        text="换新密码",
        command=on_rotate_pin,
        font=("Microsoft YaHei UI", 8),
        bg="#ffffff",
        fg="#475569",
        relief="solid",
        bd=1,
        padx=7,
        pady=1,
        state="normal" if server.join_pin else "disabled",
        cursor="hand2",
    )
    pin_rotate_btn.pack(side="right")

    token_row = tk.Frame(left_col, bg="#f4f6f9")
    token_row.pack(fill="x", pady=(0, 6))

    remember_var = tk.BooleanVar(value=remember_init)

    def on_toggle_remember() -> None:
        rem = bool(remember_var.get())
        save_token_preference(rem, server.token if rem else None)
        feedback_var.set(
            "已记住配对令牌（配合自动发现，重启电脑后手机自动重连）"
            if rem
            else "已关闭记住令牌（下次启动将重新生成随机令牌）"
        )

    def on_reset_token() -> None:
        new_token = rotate_server_token(server, bool(remember_var.get()))
        new_url = f"http://{bind_host}:{actual_port}/?token={new_token}"
        current_url["value"] = new_url
        url_var.set(new_url)
        _draw_qr_on_canvas(qr_canvas, new_url, module_px=6, quiet_modules=4)
        feedback_var.set("已生成新令牌并刷新二维码，旧连接已失效")

    tk.Checkbutton(
        token_row,
        text="记住配对令牌（重启自动重连）",
        variable=remember_var,
        command=on_toggle_remember,
        font=("Microsoft YaHei UI", 8),
        bg="#f4f6f9",
        activebackground="#f4f6f9",
        fg="#334155",
        cursor="hand2",
    ).pack(side="left")

    tk.Button(
        token_row,
        text="重置令牌",
        command=on_reset_token,
        font=("Microsoft YaHei UI", 8),
        bg="#ffffff",
        fg="#475569",
        relief="solid",
        bd=1,
        padx=7,
        pady=1,
        cursor="hand2",
    ).pack(side="right")

    status_var = tk.StringVar(
        value=f"监听 {bind_host}:{actual_port} | 文本 0/{MAX_HISTORY} | 文件 0/{MAX_FILES}"
    )
    tk.Label(
        left_col,
        textvariable=status_var,
        font=("Microsoft YaHei UI", 8),
        bg="#f4f6f9",
        fg="#64748b",
    ).pack(pady=(0, 2))

    tk.Label(
        left_col,
        textvariable=feedback_var,
        font=("Microsoft YaHei UI", 8),
        bg="#f4f6f9",
        fg="#2563eb",
        wraplength=340,
    ).pack(pady=(0, 4))

    repo_link = tk.Label(
        left_col,
        text="GitHub 开源仓库：github.com/AODRAS/miinshare",
        font=("Microsoft YaHei UI", 8, "underline"),
        bg="#f4f6f9",
        fg="#2563eb",
        cursor="hand2",
    )
    repo_link.pack(pady=(0, 6))
    repo_link.bind("<Button-1>", lambda _e: webbrowser.open(REPO_URL))

    bottom_row = tk.Frame(left_col, bg="#f4f6f9")
    bottom_row.pack(fill="x", side="bottom")

    tray: WindowsTrayIcon | None = None

    def show_window() -> None:
        if closing["done"]:
            return
        root.deiconify()
        root.lift()
        root.focus_force()

    def hide_to_tray() -> None:
        if closing["done"]:
            return
        if tray is not None:
            root.withdraw()
            if not balloon_shown["done"]:
                balloon_shown["done"] = True
                tray.show_balloon("miinshare 仍在后台运行", "点击右下角托盘图标可随时恢复窗口。")
        else:
            on_exit()

    def on_exit() -> None:
        if closing["done"]:
            return
        closing["done"] = True
        scanner.stop()
        if bt_server is not None:
            bt_server.stop()
        if joined_client["instance"] is not None:
            joined_client["instance"].stop()
        if tray is not None:
            tray.stop()
        try:
            stop_background_server(server)
        finally:
            root.destroy()

    tk.Button(
        bottom_row,
        text="隐藏到托盘",
        command=hide_to_tray,
        font=("Microsoft YaHei UI", 9),
        bg="#e2e8f0",
        fg="#1e293b",
        activebackground="#cbd5e1",
        relief="flat",
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(0, 5))

    tk.Button(
        bottom_row,
        text="停止服务并退出",
        command=on_exit,
        font=("Microsoft YaHei UI", 9),
        bg="#fee2e2",
        fg="#b91c1c",
        activebackground="#fecaca",
        activeforeground="#991b1b",
        relief="flat",
        pady=5,
        cursor="hand2",
    ).pack(side="left", expand=True, fill="x", padx=(5, 0))

    # ===== 右侧栏：同步与互传记录面板（最近 100 条）=====
    right_col = tk.Frame(main_wrap, bg="#ffffff", bd=1, relief="solid", padx=12, pady=12)
    right_col.pack(side="right", fill="both", expand=True)

    tab_bar = tk.Frame(right_col, bg="#ffffff")
    tab_bar.pack(fill="x", pady=(0, 8))

    tab_text_btn = tk.Button(
        tab_bar,
        text="剪贴板记录 (0)",
        font=("Microsoft YaHei UI", 9, "bold"),
        relief="flat",
        padx=10,
        pady=5,
        cursor="hand2",
    )
    tab_file_btn = tk.Button(
        tab_bar,
        text="文件/截图互传 (0)",
        font=("Microsoft YaHei UI", 9),
        relief="flat",
        padx=10,
        pady=5,
        cursor="hand2",
    )
    tab_text_btn.pack(side="left", padx=(0, 6))
    tab_file_btn.pack(side="left")

    list_frame = tk.Frame(right_col, bg="#ffffff")
    list_frame.pack(fill="both", expand=True)

    scrollbar = tk.Scrollbar(list_frame)
    scrollbar.pack(side="right", fill="y")

    record_listbox = tk.Listbox(
        list_frame,
        yscrollcommand=scrollbar.set,
        font=("Microsoft YaHei UI", 9),
        bg="#f8fafc",
        fg="#1e293b",
        selectbackground="#dbeafe",
        selectforeground="#1e3a8a",
        relief="solid",
        bd=1,
        activestyle="none",
    )
    record_listbox.pack(side="left", fill="both", expand=True)
    scrollbar.config(command=record_listbox.yview)

    # 选中详情预览框
    detail_box = tk.Text(
        right_col,
        height=5,
        font=("Microsoft YaHei UI", 9),
        bg="#f8fafc",
        fg="#334155",
        relief="solid",
        bd=1,
        wrap="word",
        state="disabled",
    )
    detail_box.pack(fill="x", pady=(8, 8))

    action_row = tk.Frame(right_col, bg="#ffffff")
    action_row.pack(fill="x")

    primary_rec_btn = tk.Button(
        action_row,
        text="复制选中文本到电脑剪贴板",
        font=("Microsoft YaHei UI", 9),
        bg="#2563eb",
        fg="#ffffff",
        activebackground="#1d4ed8",
        activeforeground="#ffffff",
        relief="flat",
        pady=5,
        cursor="hand2",
    )
    primary_rec_btn.pack(fill="x")

    def _set_detail(text: str) -> None:
        detail_box.config(state="normal")
        detail_box.delete("1.0", "end")
        detail_box.insert("1.0", text)
        detail_box.config(state="disabled")

    def _selected_item() -> dict | None:
        sel = record_listbox.curselection()
        if not sel:
            return None
        idx = sel[0]
        if 0 <= idx < len(displayed_items):
            return displayed_items[idx]
        return None

    def on_list_select(_event=None) -> None:
        item = _selected_item()
        if item is None:
            return
        if active_tab["name"] == "text":
            _set_detail(item.get("text", ""))
        else:
            src = "手机上传" if item.get("source") == "phone" else "电脑共享"
            kind = "截图/图片" if item.get("kind") == "image" else "文件"
            _set_detail(
                f"类型：{src} · {kind}\n"
                f"文件名：{item.get('name', '')}\n"
                f"大小：{_format_size(int(item.get('size_bytes', 0)))} | 时间：{item.get('timestamp', '')}"
            )

    def on_primary_record_action(_event=None) -> None:
        item = _selected_item()
        if item is None:
            feedback_var.set("请先在右侧列表选择一条记录")
            return
        if active_tab["name"] == "text":
            try:
                set_clipboard_text(item.get("text", ""))
                feedback_var.set("已将选中历史重新写入电脑剪贴板")
            except ClipboardError as exc:
                feedback_var.set(f"写入剪贴板失败：{exc}")
            return

        cli = joined_client["instance"]
        if cli is not None:
            fid = item.get("id", "")
            fname = item.get("name", "download.bin")
            feedback_var.set(f"正在下载：{fname}…")

            def _dl_bg() -> None:
                ok, res = cli.download_file(fid, fname)
                root.after(0, lambda: feedback_var.set(f"已保存到：{res}" if ok else res))

            threading.Thread(target=_dl_bg, daemon=True).start()
            return

        ref = server.store.get_file_ref(item.get("id", ""))
        if ref and "path" in ref and Path(ref["path"]).exists():
            p = Path(ref["path"])
            try:
                subprocess.Popen(["explorer", "/select,", str(p)])
                feedback_var.set(f"已在资源管理器中定位：{p.name}")
            except OSError:
                on_open_downloads()
        else:
            on_open_downloads()

    record_listbox.bind("<<ListboxSelect>>", on_list_select)
    record_listbox.bind("<Double-Button-1>", on_primary_record_action)
    primary_rec_btn.config(command=on_primary_record_action)

    def update_tab_styles() -> None:
        if active_tab["name"] == "text":
            tab_text_btn.config(bg="#2563eb", fg="#ffffff", font=("Microsoft YaHei UI", 9, "bold"))
            tab_file_btn.config(bg="#f1f5f9", fg="#334155", font=("Microsoft YaHei UI", 9))
            primary_rec_btn.config(text="复制选中文本到电脑剪贴板")
        else:
            tab_file_btn.config(bg="#2563eb", fg="#ffffff", font=("Microsoft YaHei UI", 9, "bold"))
            tab_text_btn.config(bg="#f1f5f9", fg="#334155", font=("Microsoft YaHei UI", 9))
            primary_rec_btn.config(text="在资源管理器中定位选中文件 / 打开接收目录")

    def render_records(snap: dict, force: bool = False) -> None:
        hist = snap.get("history") or []
        files = snap.get("files") or []
        tab_text_btn.config(text=f"剪贴板记录 ({len(hist)})")
        tab_file_btn.config(text=f"文件/截图互传 ({len(files)})")
        if not force and snap.get("version") == last_rendered_version["value"]:
            return
        last_rendered_version["value"] = snap.get("version", -1)

        displayed_items.clear()
        record_listbox.delete(0, "end")
        if active_tab["name"] == "text":
            for item in hist:
                displayed_items.append(item)
                src = "手机" if item.get("source") == "phone" else "电脑"
                one_line = (item.get("text") or "").replace("\n", " ↵ ").strip()
                if len(one_line) > 42:
                    one_line = one_line[:42] + "…"
                record_listbox.insert(
                    "end",
                    f"[{src} {item.get('timestamp', '')}] {one_line}",
                )
            if not hist:
                _set_detail("暂无剪贴板同步记录（复制文本或在手机发送后会显示在这里，最多保留 100 条，退出清空）")
            else:
                _set_detail(hist[0].get("text", ""))
        else:
            for item in files:
                displayed_items.append(item)
                src = "手机" if item.get("source") == "phone" else "电脑"
                kind = "图" if item.get("kind") == "image" else "文"
                sz = _format_size(int(item.get("size_bytes", 0)))
                record_listbox.insert(
                    "end",
                    f"[{src}·{kind} {item.get('timestamp', '')}] {item.get('name', '')} ({sz})",
                )
            if not files:
                _set_detail("暂无文件或截图互传记录（电脑 Ctrl+C 复制文件/截图，或手机上传后会显示在这里）")
            else:
                first = files[0]
                _set_detail(
                    f"最新文件：{first.get('name', '')} ({_format_size(int(first.get('size_bytes', 0)))})\n"
                    f"接收目录：{server.store.download_dir}"
                )

    def switch_tab(name: str) -> None:
        active_tab["name"] = name
        update_tab_styles()
        render_records(server.store.snapshot(), force=True)

    tab_text_btn.config(command=lambda: switch_tab("text"))
    tab_file_btn.config(command=lambda: switch_tab("files"))
    update_tab_styles()

    tray_candidate = WindowsTrayIcon(
        tooltip=f"miinshare v{APP_VERSION} ({bind_host}:{actual_port})",
        on_show=lambda: root.after(0, show_window),
        on_copy_url=lambda: root.after(0, on_copy_url),
        on_open_browser=lambda: root.after(0, on_open_browser),
        on_toggle_pause=lambda: root.after(0, on_toggle_pause),
        on_clear_history=lambda: root.after(0, on_clear_history),
        on_exit=lambda: root.after(0, on_exit),
        is_paused=lambda: server.store.paused,
        on_send_files=lambda: root.after(0, on_send_files),
        on_open_downloads=lambda: root.after(0, on_open_downloads),
    )
    if tray_candidate.start():
        tray = tray_candidate

    def on_phone_file_received(meta: dict) -> None:
        name = meta.get("name", "新文件")
        size_txt = _format_size(int(meta.get("size_bytes", 0)))

        def _notify() -> None:
            feedback_var.set(f"收到手机文件：{name}（{size_txt}），已保存到接收目录")
            if tray is not None:
                tray.show_balloon("收到手机文件", f"{name}（{size_txt}）已保存到接收文件夹。")

        root.after(0, _notify)

    server.store.set_on_phone_file_callback(on_phone_file_received)

    def refresh_status() -> None:
        if closing["done"]:
            return
        cli = joined_client["instance"]
        if cli is not None:
            snap = cli.snapshot()
            hist_len = len(snap.get("history") or [])
            file_len = len(snap.get("files") or [])
            peers = snap.get("peer_count", 1)
            status_var.set(f"已加入 {cli.host}:{cli.port} | 在线 {peers} 台 | 文本 {hist_len} | 文件 {file_len}")
            if snap:
                render_records(snap, force=False)
        else:
            snap = server.store.snapshot()
            hist_len = len(snap.get("history") or [])
            file_len = len(snap.get("files") or [])
            peers = snap.get("peer_count", 1)
            state_txt = "已暂停" if snap.get("paused") else "主机中"
            status_var.set(
                f"{state_txt} {bind_host}:{actual_port} | 在线 {peers} 台 | 文本 {hist_len}/{MAX_HISTORY} | 文件 {file_len}/{MAX_FILES}"
            )
            render_records(snap, force=False)
        root.after(1000, refresh_status)

    root.protocol("WM_DELETE_WINDOW", hide_to_tray)

    # 居中显示窗口
    root.update_idletasks()
    win_w = max(800, root.winfo_width())
    win_h = max(580, root.winfo_height())
    scr_w = root.winfo_screenwidth()
    scr_h = root.winfo_screenheight()
    pos_x = max(0, (scr_w - win_w) // 2)
    pos_y = max(0, (scr_h - win_h) // 2)
    root.geometry(f"{win_w}x{win_h}+{pos_x}+{pos_y}")

    render_records(server.store.snapshot(), force=True)
    root.after(1000, refresh_status)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
