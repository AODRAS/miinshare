"""miinshare 局域网剪贴板与文件快传本地 HTTP 服务（仅使用 Python 3 标准库）。"""

from __future__ import annotations

import argparse
import collections
import hashlib
import hmac
import ipaddress
import json
import mimetypes
import os
import queue
import re
import secrets
import socket
import sys
import threading
import time
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable
from urllib.parse import parse_qs, quote, unquote, urlencode, urlparse

from clipboard_win import (
    ClipboardError,
    get_clipboard_sequence_number,
    get_clipboard_snapshot,
    normalize_newlines,
    set_clipboard_text,
)
from qrcode_ansi import render_qr_terminal

APP_VERSION = "0.8.0"
REPO_URL = "https://github.com/AODRAS/miinshare"
DEFAULT_PORT = 0  # 0 表示自动挑选未被占用的高位随机端口 (20000-59999)
PORT_RANGE_MIN = 20000
PORT_RANGE_MAX = 59999
RESERVED_COMMON_PORTS = {
    20000, 22222, 25565, 27015, 27017, 28017, 30000, 32400, 33060,
    40000, 45876, 50000, 51413, 54320, 55555,
}
MAX_PIN_FAILURES = 5
DEFAULT_MAX_BYTES = 1024 * 1024  # 1 MB 文本上限
DEFAULT_MAX_FILE_BYTES = 200 * 1024 * 1024  # 200 MB 单文件上限
DEFAULT_POLL_INTERVAL = 1.0
DISCOVERY_UDP_PORT = 45876
DISCOVERY_INTERVAL = 2.0
MAX_HISTORY = 100
MAX_FILES = 100
CHUNK_SIZE = 64 * 1024
SSE_KEEPALIVE_SECONDS = 15.0


def get_resource_dir() -> Path:
    """兼容源码运行与 PyInstaller 单文件打包后的资源目录。"""
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        return Path(meipass)
    return Path(__file__).resolve().parent


BASE_DIR = get_resource_dir()
INDEX_HTML_PATH = BASE_DIR / "index.html"

ICON_SVG = b"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <rect width="128" height="128" rx="28" fill="#2563eb"/>
  <rect x="30" y="28" width="68" height="76" rx="10" fill="#ffffff"/>
  <rect x="46" y="18" width="36" height="18" rx="6" fill="#93c5fd"/>
  <rect x="44" y="52" width="40" height="8" rx="4" fill="#2563eb"/>
  <rect x="44" y="68" width="40" height="8" rx="4" fill="#2563eb"/>
  <rect x="44" y="84" width="26" height="8" rx="4" fill="#60a5fa"/>
</svg>"""

SW_JS = b"""// miinshare minimal service worker (no clipboard/file caching)
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));
self.addEventListener('fetch', (e) => {
  e.respondWith(fetch(e.request));
});
"""


def get_default_download_dir() -> Path:
    return Path.home() / "Downloads" / "miinshare"


def get_config_path() -> Path:
    """仅保存可选的“记住配对令牌”设置，绝不保存任何剪贴板内容。"""
    base = os.environ.get("LOCALAPPDATA") or str(Path.home())
    return Path(base) / "miinshare" / "config.json"


def load_saved_token() -> tuple[bool, str | None]:
    cfg_path = get_config_path()
    if not cfg_path.is_file():
        return False, None
    try:
        data = json.loads(cfg_path.read_text(encoding="utf-8"))
        remember = bool(data.get("remember_token", False))
        token = data.get("token")
        if remember and isinstance(token, str) and len(token) >= 16:
            return True, token
    except Exception:
        pass
    return False, None


def save_token_preference(remember: bool, token: str | None) -> None:
    cfg_path = get_config_path()
    if not remember:
        try:
            if cfg_path.exists():
                cfg_path.unlink()
        except OSError:
            pass
        return
    if not token:
        return
    cfg_path.parent.mkdir(parents=True, exist_ok=True)
    cfg_path.write_text(
        json.dumps({"remember_token": True, "token": token}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )


def sanitize_filename(raw_name: str) -> str:
    """消毒上传文件名，防止路径穿越和 Windows 非法字符。"""
    decoded = unquote(raw_name or "").replace("\\", "/")
    base = decoded.split("/")[-1].strip()
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", base).strip(" .")
    if not cleaned:
        cleaned = f"file_{datetime.now().strftime('%Y%m%d_%H%M%S')}"
    if len(cleaned) > 180:
        stem, suffix = os.path.splitext(cleaned)
        cleaned = stem[: 180 - len(suffix)] + suffix
    return cleaned


def unique_target_path(directory: Path, filename: str) -> Path:
    """若目标文件已存在，自动生成 `name (1).ext` 避免覆盖。"""
    directory.mkdir(parents=True, exist_ok=True)
    candidate = directory / filename
    if not candidate.exists():
        return candidate
    stem = candidate.stem
    suffix = candidate.suffix
    idx = 1
    while True:
        alt = directory / f"{stem} ({idx}){suffix}"
        if not alt.exists():
            return alt
        idx += 1


def generate_join_pin() -> str:
    """随机生成 4 位数字加入密码（0000-9999）。"""
    return f"{secrets.randbelow(10000):04d}"


def pick_random_free_port(bind_host: str) -> int:
    """在 20000-59999 之间随机挑选一个当前未被占用的空闲端口，自动避开常用端口。"""
    for _ in range(50):
        candidate = PORT_RANGE_MIN + secrets.randbelow(PORT_RANGE_MAX - PORT_RANGE_MIN + 1)
        if candidate in RESERVED_COMMON_PORTS:
            continue
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind((bind_host, candidate))
                return candidate
            except OSError:
                continue
    return 0


def _now_iso() -> str:
    return datetime.now().strftime("%H:%M:%S")


def _log(msg: str) -> None:
    """输出脱敏运行日志（绝不打印剪贴板正文与完整令牌）。"""
    ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def _is_rfc1918_private(ip_str: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip_str)
    except ValueError:
        return False
    return (
        addr in ipaddress.IPv4Network("192.168.0.0/16")
        or addr in ipaddress.IPv4Network("10.0.0.0/8")
        or addr in ipaddress.IPv4Network("172.16.0.0/12")
    )


def detect_lan_ips() -> list[str]:
    """探测本机真实局域网 IPv4 地址列表（按常见局域网网段优先排序，排除 TUN/回环/链路本地）。"""
    candidates: list[str] = []
    try:
        _, _, ips = socket.gethostbyname_ex(socket.gethostname())
        candidates.extend(ips)
    except OSError:
        pass

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            candidates.append(s.getsockname()[0])
    except OSError:
        pass

    unique_private: list[str] = []
    seen: set[str] = set()
    for ip in candidates:
        if ip not in seen and _is_rfc1918_private(ip):
            seen.add(ip)
            unique_private.append(ip)

    def _rank(ip: str) -> tuple[int, str]:
        if ip.startswith("192.168."):
            return (0, ip)
        if ip.startswith("10."):
            return (1, ip)
        return (2, ip)

    unique_private.sort(key=_rank)
    return unique_private


def _clean_hw_str(val: str) -> str:
    s = (val or "").strip()
    low = s.lower()
    if not s or low in {
        "system manufacturer",
        "system product name",
        "to be filled by o.e.m.",
        "default string",
        "none",
        "n/a",
        "unknown",
    }:
        return ""
    return s


def get_pc_info() -> dict[str, str]:
    """读取本机 Windows 主机名与硬件型号（纯标准库，零子进程开销）。"""
    hostname = (socket.gethostname() or "Windows-PC").strip()
    model = ""
    try:
        import winreg  # type: ignore[import-not-found]

        with winreg.OpenKey(
            winreg.HKEY_LOCAL_MACHINE,
            r"HARDWARE\DESCRIPTION\System\BIOS",
        ) as key:
            manu = ""
            prod = ""
            try:
                manu = _clean_hw_str(str(winreg.QueryValueEx(key, "SystemManufacturer")[0]))
            except OSError:
                pass
            try:
                prod = _clean_hw_str(str(winreg.QueryValueEx(key, "SystemProductName")[0]))
            except OSError:
                pass
            if manu and prod:
                model = prod if prod.lower().startswith(manu.lower()) else f"{manu} {prod}"
            else:
                model = prod or manu
    except Exception:
        pass
    display_name = f"{hostname} ({model})" if model else hostname
    return {
        "hostname": hostname,
        "model": model,
        "display_name": display_name,
    }


class ClipboardStore:
    """内存剪贴板状态、历史记录（最多 100 条）、共享文件/截图索引（最多 100 条）与 SSE 广播器。"""

    def __init__(
        self,
        max_bytes: int,
        max_file_bytes: int = DEFAULT_MAX_FILE_BYTES,
        download_dir: Path | None = None,
        pc_info: dict[str, str] | None = None,
    ) -> None:
        self.max_bytes = max_bytes
        self.max_file_bytes = max_file_bytes
        self.download_dir = download_dir or get_default_download_dir()
        self.pc_info = pc_info or get_pc_info()

        self._lock = threading.Lock()
        self._version = 0
        self._next_id = 1
        self._current: dict[str, Any] | None = None
        self._history: collections.deque[dict[str, Any]] = collections.deque(maxlen=MAX_HISTORY)
        self._files: collections.deque[dict[str, Any]] = collections.deque(maxlen=MAX_FILES)
        self._file_refs: dict[str, dict[str, Any]] = {}
        self._subscribers: set[queue.Queue[str]] = set()
        self._oversize_pc_notified = False
        self._paused = False
        self._last_image_hash: str | None = None
        self._last_files_sig: tuple[tuple[str, int, int], ...] | None = None
        self._last_phone_text: str | None = None
        self._ignore_clip_seq: int | None = None
        self._on_phone_file_cb: Callable[[dict[str, Any]], None] | None = None
        self.device_id = secrets.token_hex(6)

    def set_on_phone_file_callback(self, cb: Callable[[dict[str, Any]], None] | None) -> None:
        self._on_phone_file_cb = cb

    @property
    def paused(self) -> bool:
        with self._lock:
            return self._paused

    def set_paused(self, paused: bool) -> dict[str, Any]:
        with self._lock:
            self._paused = bool(paused)
            self._version += 1
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log("已暂停监听电脑剪贴板" if paused else "已恢复监听电脑剪贴板")
        return snapshot

    def clear_history(self) -> dict[str, Any]:
        with self._lock:
            self._current = None
            self._history.clear()
            self._files.clear()
            self._file_refs.clear()
            self._last_image_hash = None
            self._last_files_sig = None
            self._last_phone_text = None
            self._ignore_clip_seq = None
            self._version += 1
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log("已清空内存剪贴板历史与共享文件列表")
        return snapshot

    def disconnect_all_subscribers(self) -> None:
        with self._lock:
            for q in list(self._subscribers):
                try:
                    q.put_nowait("__CLOSE__")
                except queue.Full:
                    pass
            self._subscribers.clear()

    def _prune_file_refs_locked(self) -> None:
        live_ids = {item["id"] for item in self._files}
        for fid in list(self._file_refs.keys()):
            if fid not in live_ids:
                del self._file_refs[fid]

    def _build_snapshot_locked(self) -> dict[str, Any]:
        files_list = list(self._files)
        return {
            "version": self._version,
            "max_bytes": self.max_bytes,
            "max_file_bytes": self.max_file_bytes,
            "paused": self._paused,
            "pc_info": self.pc_info,
            "host_device_id": self.device_id,
            "peer_count": len(self._subscribers) + 1,
            "current": self._current,
            "history": list(self._history),
            "files": files_list,
            "latest_file": files_list[0] if files_list else None,
        }

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return self._build_snapshot_locked()

    def get_file_ref(self, file_id: str) -> dict[str, Any] | None:
        with self._lock:
            return self._file_refs.get(file_id)

    def subscribe(self) -> queue.Queue[str]:
        q: queue.Queue[str] = queue.Queue(maxsize=32)
        with self._lock:
            self._subscribers.add(q)
            self._broadcast_locked("state", self._build_snapshot_locked())
        return q

    def unsubscribe(self, q: queue.Queue[str]) -> None:
        with self._lock:
            self._subscribers.discard(q)
            self._broadcast_locked("state", self._build_snapshot_locked())

    def _broadcast_locked(self, event_name: str, payload: dict[str, Any]) -> None:
        data = f"event: {event_name}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"
        dead: list[queue.Queue[str]] = []
        for q in self._subscribers:
            try:
                q.put_nowait(data)
            except queue.Full:
                dead.append(q)
        for q in dead:
            self._subscribers.discard(q)

    def should_ignore_clip_seq(self, seq: int) -> bool:
        with self._lock:
            return self._ignore_clip_seq is not None and seq == self._ignore_clip_seq

    def update_from_pc(self, text: str) -> bool:
        """电脑端轮询发现剪贴板文本变化时调用。"""
        norm = normalize_newlines(text)
        size_bytes = len(norm.encode("utf-8"))
        if size_bytes > self.max_bytes:
            with self._lock:
                if not self._oversize_pc_notified:
                    self._oversize_pc_notified = True
                    _log(f"忽略电脑端超限剪贴板文本（{size_bytes} 字节 > 上限 {self.max_bytes} 字节）")
            return False

        with self._lock:
            self._oversize_pc_notified = False
            # 防回声：手机刚发送到电脑的同一条文本绝不再作为 pc 来源推回手机
            if self._last_phone_text is not None and norm == self._last_phone_text:
                return False
            if self._current is not None and self._current["text"] == norm:
                return False
            self._last_phone_text = None
            entry = {
                "id": self._next_id,
                "text": norm,
                "source": "pc",
                "sender_id": self.device_id,
                "sender_name": self.pc_info["display_name"],
                "timestamp": _now_iso(),
                "size_bytes": size_bytes,
            }
            self._next_id += 1
            self._version += 1
            self._current = entry
            self._history.appendleft(entry)
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log(f"检测到电脑剪贴板更新（来源=pc，大小={size_bytes} 字节，版本={snapshot['version']}）")
        return True

    def update_from_phone(
        self,
        text: str,
        sender_id: str = "",
        sender_name: str = "",
        source: str = "phone",
    ) -> dict[str, Any]:
        """远端设备（手机或其他电脑）提交文本时写入本机剪贴板并广播给房间内其他全部设备（防回声）。"""
        norm = normalize_newlines(text)
        size_bytes = len(norm.encode("utf-8"))
        if size_bytes > self.max_bytes:
            raise ValueError(f"文本超过上限（当前 {size_bytes} 字节，上限 {self.max_bytes} 字节）")

        # 先标记 _last_phone_text，防止写入剪贴板瞬间被轮询线程抢先读成 source=pc
        with self._lock:
            self._last_phone_text = norm

        set_clipboard_text(norm)
        written_seq = get_clipboard_sequence_number()

        with self._lock:
            self._oversize_pc_notified = False
            self._ignore_clip_seq = written_seq
            if self._current is not None and self._current["text"] == norm:
                return self._build_snapshot_locked()
            entry = {
                "id": self._next_id,
                "text": norm,
                "source": source if source in ("phone", "pc") else "phone",
                "sender_id": sender_id or "remote",
                "sender_name": sender_name or ("其他电脑" if source == "pc" else "手机"),
                "timestamp": _now_iso(),
                "size_bytes": size_bytes,
            }
            self._next_id += 1
            self._version += 1
            self._current = entry
            self._history.appendleft(entry)
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log(f"已写入电脑剪贴板（来源={entry['source']}，大小={size_bytes} 字节，版本={snapshot['version']}）")
        return snapshot

    def register_pc_image(self, data: bytes, mime: str, ext: str) -> bool:
        """电脑端剪贴板检测到截图/图片时登记到内存共享列表。"""
        size_bytes = len(data)
        if size_bytes <= 0 or size_bytes > self.max_file_bytes:
            return False
        digest = hashlib.sha256(data).hexdigest()
        with self._lock:
            if digest == self._last_image_hash:
                return False
            self._last_image_hash = digest
            file_id = secrets.token_urlsafe(12)
            name = f"screenshot_{datetime.now().strftime('%H%M%S')}{ext}"
            meta = {
                "id": file_id,
                "name": name,
                "size_bytes": size_bytes,
                "mime": mime,
                "kind": "image",
                "source": "pc",
                "timestamp": _now_iso(),
            }
            self._files.appendleft(meta)
            self._file_refs[file_id] = {"data": data, "meta": meta}
            self._prune_file_refs_locked()
            self._version += 1
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log(f"检测到电脑剪贴板截图（大小={size_bytes} 字节，版本={snapshot['version']}）")
        return True

    def register_pc_files(self, paths: list[str], from_clipboard: bool = True) -> list[dict[str, Any]]:
        """将电脑端本地文件登记为只读局域网共享项（不读入内存，下载时流式发送）。"""
        valid: list[tuple[Path, int, int]] = []
        for raw in paths:
            p = Path(raw)
            if not p.is_file():
                continue
            try:
                st = p.stat()
            except OSError:
                continue
            if st.st_size > self.max_file_bytes:
                _log(f"忽略超限电脑文件（{st.st_size} 字节 > 上限 {self.max_file_bytes} 字节）")
                continue
            valid.append((p, st.st_size, st.st_mtime_ns))

        if not valid:
            return []

        sig = tuple((str(p), sz, mt) for p, sz, mt in valid)
        added: list[dict[str, Any]] = []
        with self._lock:
            if from_clipboard and sig == self._last_files_sig:
                return []
            if from_clipboard:
                self._last_files_sig = sig
            for p, sz, _ in valid:
                file_id = secrets.token_urlsafe(12)
                mime, _ = mimetypes.guess_type(p.name)
                mime = mime or "application/octet-stream"
                kind = "image" if mime.startswith("image/") else "file"
                meta = {
                    "id": file_id,
                    "name": p.name,
                    "size_bytes": sz,
                    "mime": mime,
                    "kind": kind,
                    "source": "pc",
                    "timestamp": _now_iso(),
                }
                self._files.appendleft(meta)
                self._file_refs[file_id] = {"path": p, "meta": meta}
                added.append(meta)
            self._prune_file_refs_locked()
            self._version += 1
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        tag = "剪贴板文件" if from_clipboard else "手动发送文件"
        _log(f"已共享电脑{tag}（共 {len(added)} 个，版本={snapshot['version']}）")
        return added

    def register_phone_file(self, saved_path: Path, size_bytes: int, mime: str) -> dict[str, Any]:
        """手机流式上传文件保存到电脑后登记到共享列表并通知。"""
        kind = "image" if mime.startswith("image/") else "file"
        with self._lock:
            file_id = secrets.token_urlsafe(12)
            meta = {
                "id": file_id,
                "name": saved_path.name,
                "size_bytes": size_bytes,
                "mime": mime,
                "kind": kind,
                "source": "phone",
                "timestamp": _now_iso(),
            }
            self._files.appendleft(meta)
            self._file_refs[file_id] = {"path": saved_path, "meta": meta}
            self._prune_file_refs_locked()
            self._version += 1
            snapshot = self._build_snapshot_locked()
            self._broadcast_locked("state", snapshot)
        _log(f"已接收来自手机的文件（大小={size_bytes} 字节，版本={snapshot['version']}）")
        cb = self._on_phone_file_cb
        if cb is not None:
            try:
                cb(meta)
            except Exception:
                pass
        return snapshot


class MiinShareServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(
        self,
        server_address: tuple[str, int],
        token: str,
        store: ClipboardStore,
        index_html: bytes,
        join_pin: str | None = None,
    ) -> None:
        self.token = token
        self.store = store
        self.index_html = index_html
        self.stop_event = threading.Event()
        self._pin_lock = threading.Lock()
        self._join_pin: str | None = join_pin
        self._pin_failures: dict[str, int] = {}
        self._blocked_ips: set[str] = set()
        super().__init__(server_address, MiinShareHandler)

    @property
    def join_pin(self) -> str | None:
        with self._pin_lock:
            return self._join_pin

    def set_join_pin(self, pin: str | None) -> None:
        """启用、更换或关闭 4 位加入密码；更换/开启新密码时自动解封全部旧拦截设备。"""
        with self._pin_lock:
            self._join_pin = pin
            self._pin_failures.clear()
            self._blocked_ips.clear()
        if pin:
            _log("已启用/更换 4 位加入密码（旧拦截记录已重置）")
        else:
            _log("已关闭 4 位加入密码")

    def blocked_client_count(self) -> int:
        with self._pin_lock:
            return len(self._blocked_ips)

    def check_pin_access(self, client_ip: str, provided_pin: str) -> tuple[bool, int, str]:
        """校验 4 位加入密码。连续错误达 5 次直接锁定该设备直到主机换新密码。"""
        with self._pin_lock:
            expected = self._join_pin
            if not expected:
                return True, 0, ""
            if client_ip in self._blocked_ips:
                return False, 0, "加入密码错误次数超过上限，该设备已被拒绝连接，请主机更换新密码后重试"
            if provided_pin and hmac.compare_digest(provided_pin, expected):
                self._pin_failures.pop(client_ip, None)
                return True, MAX_PIN_FAILURES, ""
            if not provided_pin:
                remaining = max(0, MAX_PIN_FAILURES - self._pin_failures.get(client_ip, 0))
                return False, remaining, "主机已启用 4 位加入密码，请输入加入密码"
            fails = self._pin_failures.get(client_ip, 0) + 1
            self._pin_failures[client_ip] = fails
            if fails >= MAX_PIN_FAILURES:
                self._blocked_ips.add(client_ip)
                _log(f"设备 {client_ip} 加入密码连续输错 {fails} 次，已拒绝连接（需主机换新密码）")
                return False, 0, "加入密码错误次数达到 5 次，该设备已被拒绝连接，请主机更换新密码后重试"
            remaining = MAX_PIN_FAILURES - fails
            return False, remaining, f"加入密码错误，还可尝试 {remaining} 次"


class MiinShareHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:
        # 严禁输出原始请求路径中的 query token 或任何剪贴板内容
        parsed = urlparse(self.path)
        safe_path = parsed.path or "/"
        status = args[1] if len(args) >= 2 else "-"
        _log(f"HTTP {self.client_address[0]} {self.command} {safe_path} -> {status}")

    def _extract_token(self) -> str:
        header_token = self.headers.get("X-MiinShare-Token", "").strip()
        if header_token:
            return header_token
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query, keep_blank_values=False)
        vals = qs.get("token")
        return vals[0].strip() if vals else ""

    def _extract_pin(self) -> str:
        header_pin = self.headers.get("X-MiinShare-Pin", "").strip()
        if header_pin:
            return header_pin
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query, keep_blank_values=False)
        vals = qs.get("pin")
        return vals[0].strip() if vals else ""

    def _check_auth(self, require_pin: bool = True) -> bool:
        provided = self._extract_token()
        expected = self.server.token  # type: ignore[attr-defined]
        if not provided or not hmac.compare_digest(provided, expected):
            self._send_json(
                HTTPStatus.FORBIDDEN,
                {"error": "无权访问：缺少或错误的访问令牌 (403)"},
            )
            return False
        if require_pin:
            client_ip = self.client_address[0]
            ok, remaining, msg = self.server.check_pin_access(client_ip, self._extract_pin())  # type: ignore[attr-defined]
            if not ok:
                status = HTTPStatus.TOO_MANY_REQUESTS if remaining == 0 and "拒绝连接" in msg else HTTPStatus.UNAUTHORIZED
                self._send_json(
                    status,
                    {
                        "error": msg,
                        "pin_required": True,
                        "blocked": remaining == 0 and "拒绝连接" in msg,
                        "remaining_attempts": remaining,
                    },
                )
                return False
        return True

    def _send_bytes(
        self,
        status: int,
        body: bytes,
        content_type: str,
    ) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, status: int, data: dict[str, Any]) -> None:
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self._send_bytes(status, body, "application/json; charset=utf-8")

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        # 静态图标与极简 Service Worker 无需 token（不含任何用户数据）
        if path == "/icon.svg":
            self._send_bytes(HTTPStatus.OK, ICON_SVG, "image/svg+xml; charset=utf-8")
            return
        if path == "/sw.js":
            self._send_bytes(HTTPStatus.OK, SW_JS, "application/javascript; charset=utf-8")
            return

        if path == "/" or path == "/index.html":
            # 首页 HTML 仅校验 token，若开启 4 位密码则由页面弹出密码输入框再鉴权 API
            if not self._check_auth(require_pin=False):
                return
            self._send_bytes(
                HTTPStatus.OK,
                self.server.index_html,  # type: ignore[attr-defined]
                "text/html; charset=utf-8",
            )
            return

        if path == "/manifest.webmanifest":
            if not self._check_auth(require_pin=False):
                return
            token = self.server.token  # type: ignore[attr-defined]
            manifest = {
                "name": "miinshare 局域网剪贴板",
                "short_name": "miinshare",
                "start_url": f"/?token={quote(token, safe='')}",
                "scope": "/",
                "display": "standalone",
                "background_color": "#f4f6f9",
                "theme_color": "#2563eb",
                "icons": [
                    {
                        "src": "/icon.svg",
                        "sizes": "any",
                        "type": "image/svg+xml",
                        "purpose": "any maskable",
                    }
                ],
                "share_target": {
                    "action": f"/share?token={quote(token, safe='')}",
                    "method": "GET",
                    "params": {
                        "title": "title",
                        "text": "text",
                        "url": "url",
                    },
                },
            }
            body = json.dumps(manifest, ensure_ascii=False).encode("utf-8")
            self._send_bytes(HTTPStatus.OK, body, "application/manifest+json; charset=utf-8")
            return

        if path == "/share":
            if not self._check_auth(require_pin=False):
                return
            qs = parse_qs(parsed.query, keep_blank_values=False)
            parts: list[str] = []
            for key in ("text", "url"):
                val = (qs.get(key) or [""])[0].strip()
                if val and val not in parts:
                    parts.append(val)
            if not parts:
                title = (qs.get("title") or [""])[0].strip()
                if title:
                    parts.append(title)
            shared_text = "\n".join(parts)
            redirect_qs = urlencode({"token": self.server.token, "shared": shared_text})  # type: ignore[attr-defined]
            self.send_response(HTTPStatus.FOUND)
            self.send_header("Location", f"/?{redirect_qs}")
            self.send_header("Content-Length", "0")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            return

        if not self._check_auth(require_pin=True):
            return

        if path == "/api/state":
            self._send_json(HTTPStatus.OK, self.server.store.snapshot())  # type: ignore[attr-defined]
            return

        if path == "/api/events":
            self._handle_sse()
            return

        if path.startswith("/api/files/"):
            file_id = path[len("/api/files/") :].strip("/")
            qs = parse_qs(parsed.query, keep_blank_values=False)
            inline = (qs.get("inline") or ["0"])[0] == "1"
            self._handle_file_download(file_id, inline=inline)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "接口不存在"})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path == "/api/verify-pin":
            if not self._check_auth(require_pin=False):
                return
            raw_len = int(self.headers.get("Content-Length") or "0")
            pin = self._extract_pin()
            if not pin and 0 < raw_len <= 1024:
                try:
                    obj = json.loads(self.rfile.read(raw_len).decode("utf-8"))
                    pin = str(obj.get("pin") or "").strip()
                except Exception:
                    pass
            ok, remaining, msg = self.server.check_pin_access(self.client_address[0], pin)  # type: ignore[attr-defined]
            if not ok:
                status = HTTPStatus.TOO_MANY_REQUESTS if remaining == 0 and "拒绝连接" in msg else HTTPStatus.UNAUTHORIZED
                self._send_json(
                    status,
                    {
                        "ok": False,
                        "error": msg,
                        "pin_required": True,
                        "blocked": remaining == 0 and "拒绝连接" in msg,
                        "remaining_attempts": remaining,
                    },
                )
                return
            self._send_json(HTTPStatus.OK, {"ok": True, "state": self.server.store.snapshot()})  # type: ignore[attr-defined]
            return

        if not self._check_auth(require_pin=True):
            return

        if parsed.path == "/api/clear":
            snapshot = self.server.store.clear_history()  # type: ignore[attr-defined]
            self._send_json(HTTPStatus.OK, snapshot)
            return

        if parsed.path == "/api/files":
            self._handle_file_upload()
            return

        if parsed.path != "/api/clipboard":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "接口不存在"})
            return

        store: ClipboardStore = self.server.store  # type: ignore[attr-defined]
        max_bytes = store.max_bytes

        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "缺少 Content-Length"})
            return
        try:
            content_length = int(raw_len)
        except ValueError:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "无效的 Content-Length"})
            return

        hard_limit = max_bytes * 6 + 4096
        if content_length < 0 or content_length > hard_limit:
            self._send_json(
                HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                {
                    "error": f"文本超过上限（上限 {max_bytes} 字节）",
                    "max_bytes": max_bytes,
                },
            )
            return

        raw_body = self.rfile.read(content_length)
        try:
            payload = json.loads(raw_body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "请求体必须为合法 UTF-8 JSON"})
            return

        if not isinstance(payload, dict) or not isinstance(payload.get("text"), str):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "缺少字符串字段 text"})
            return

        text = payload["text"]
        size_bytes = len(normalize_newlines(text).encode("utf-8"))
        if size_bytes > max_bytes:
            self._send_json(
                HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                {
                    "error": f"文本超过上限（当前 {size_bytes} 字节，上限 {max_bytes} 字节）",
                    "size_bytes": size_bytes,
                    "max_bytes": max_bytes,
                },
            )
            return

        sender_id = str(payload.get("sender_id") or self.headers.get("X-Device-Id") or "").strip()[:48]
        sender_name = unquote(str(payload.get("sender_name") or self.headers.get("X-Device-Name") or "")).strip()[:80]
        source = str(payload.get("source") or "phone").strip()
        try:
            snapshot = store.update_from_phone(
                text,
                sender_id=sender_id,
                sender_name=sender_name,
                source=source,
            )
        except ValueError as exc:
            self._send_json(
                HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                {"error": str(exc), "max_bytes": max_bytes},
            )
            return
        except ClipboardError as exc:
            self._send_json(
                HTTPStatus.INTERNAL_SERVER_ERROR,
                {"error": f"写入电脑剪贴板失败：{exc}"},
            )
            return

        self._send_json(HTTPStatus.OK, snapshot)

    def _handle_file_download(self, file_id: str, inline: bool = False) -> None:
        store: ClipboardStore = self.server.store  # type: ignore[attr-defined]
        ref = store.get_file_ref(file_id)
        if ref is None:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "文件不存在或已失效"})
            return

        meta = ref["meta"]
        mime = meta.get("mime") or "application/octet-stream"
        filename = meta.get("name") or "download.bin"
        disp_type = "inline" if inline else "attachment"
        encoded_name = quote(filename, safe="")
        ascii_fallback = re.sub(r"[^\x20-\x7e]", "_", filename).replace('"', "_") or "download"

        if "data" in ref:
            data: bytes = ref["data"]
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(len(data)))
            self.send_header(
                "Content-Disposition",
                f'{disp_type}; filename="{ascii_fallback}"; filename*=UTF-8\'\'{encoded_name}',
            )
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(data)
            return

        file_path: Path = ref["path"]
        if not file_path.is_file():
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "电脑端原文件已移动或删除"})
            return

        try:
            size = file_path.stat().st_size
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(size))
            self.send_header(
                "Content-Disposition",
                f'{disp_type}; filename="{ascii_fallback}"; filename*=UTF-8\'\'{encoded_name}',
            )
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            with file_path.open("rb") as fp:
                while True:
                    chunk = fp.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        except OSError as exc:
            _log(f"读取共享文件失败：{exc}")

    def _handle_file_upload(self) -> None:
        store: ClipboardStore = self.server.store  # type: ignore[attr-defined]
        max_file_bytes = store.max_file_bytes

        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "缺少 Content-Length"})
            return
        try:
            content_length = int(raw_len)
        except ValueError:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "无效的 Content-Length"})
            return

        if content_length <= 0:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "不能上传空文件"})
            return
        if content_length > max_file_bytes:
            self._send_json(
                HTTPStatus.REQUEST_ENTITY_TOO_LARGE,
                {
                    "error": f"文件超过上限（当前 {content_length} 字节，上限 {max_file_bytes} 字节）",
                    "max_file_bytes": max_file_bytes,
                },
            )
            return

        raw_name = self.headers.get("X-File-Name", "")
        safe_name = sanitize_filename(raw_name)
        mime = (self.headers.get("Content-Type") or "").split(";")[0].strip()
        if not mime or mime == "application/octet-stream":
            guessed, _ = mimetypes.guess_type(safe_name)
            mime = guessed or "application/octet-stream"

        store.download_dir.mkdir(parents=True, exist_ok=True)
        tmp_path = store.download_dir / f".uploading_{secrets.token_hex(8)}.part"
        written = 0
        try:
            with tmp_path.open("wb") as fp:
                remaining = content_length
                while remaining > 0:
                    chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        break
                    fp.write(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)
            if written != content_length:
                tmp_path.unlink(missing_ok=True)
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "文件上传未完整接收"})
                return
            target = unique_target_path(store.download_dir, safe_name)
            tmp_path.replace(target)
        except OSError as exc:
            tmp_path.unlink(missing_ok=True)
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": f"保存文件失败：{exc}"})
            return

        snapshot = store.register_phone_file(target, written, mime)
        self._send_json(
            HTTPStatus.OK,
            {
                "saved_name": target.name,
                "size_bytes": written,
                "state": snapshot,
            },
        )

    def _handle_sse(self) -> None:
        store: ClipboardStore = self.server.store  # type: ignore[attr-defined]
        stop_event: threading.Event = self.server.stop_event  # type: ignore[attr-defined]

        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "keep-alive")
        self.send_header("X-Accel-Buffering", "no")
        self.end_headers()

        q = store.subscribe()
        try:
            init_data = f"event: state\ndata: {json.dumps(store.snapshot(), ensure_ascii=False)}\n\n"
            self.wfile.write(init_data.encode("utf-8"))
            self.wfile.flush()

            while not stop_event.is_set():
                try:
                    msg = q.get(timeout=SSE_KEEPALIVE_SECONDS)
                    if msg == "__CLOSE__":
                        break
                    self.wfile.write(msg.encode("utf-8"))
                    self.wfile.flush()
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        finally:
            store.unsubscribe(q)


def _ingest_pc_clipboard(store: ClipboardStore) -> None:
    snap = get_clipboard_snapshot()
    if snap is None:
        return
    kind = snap["kind"]
    if kind == "text":
        store.update_from_pc(snap["text"])
    elif kind == "files":
        store.register_pc_files(snap["paths"], from_clipboard=True)
    elif kind == "image":
        store.register_pc_image(snap["data"], snap["mime"], snap["ext"])


def token_fingerprint(token: str) -> str:
    """返回令牌的短 SHA-256 指纹，用于局域网 UDP 发现匹配而不泄露明文令牌。"""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()[:12]


def _get_broadcast_targets(bind_host: str) -> list[str]:
    targets = ["255.255.255.255"]
    try:
        parts = bind_host.split(".")
        if len(parts) == 4 and all(p.isdigit() for p in parts):
            subnet_bcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255"
            if subnet_bcast not in targets:
                targets.append(subnet_bcast)
    except Exception:
        pass
    return targets


def _discovery_broadcast_loop(
    server: MiinShareServer,
    bind_host: str,
    actual_port: int,
    stop_event: threading.Event,
) -> None:
    """每 2 秒向局域网广播不含明文令牌的发现信标，供手机端核对电脑名称/型号后确认连接。"""
    pc_info = server.store.pc_info
    targets = _get_broadcast_targets(bind_host)
    sock: socket.socket | None = None
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            sock.bind((bind_host, 0))
        except OSError:
            pass
        while not stop_event.is_set():
            beacon = json.dumps(
                {
                    "app": "miinshare",
                    "v": 2,
                    "host": bind_host,
                    "port": actual_port,
                    "name": pc_info["hostname"],
                    "hostname": pc_info["hostname"],
                    "model": pc_info["model"],
                    "display_name": pc_info["display_name"],
                    "device_type": "pc",
                    "pin_required": bool(server.join_pin),
                    "token_fp": token_fingerprint(server.token),
                },
                ensure_ascii=False,
            ).encode("utf-8")
            for dst in targets:
                try:
                    sock.sendto(beacon, (dst, DISCOVERY_UDP_PORT))
                except OSError:
                    pass
            stop_event.wait(DISCOVERY_INTERVAL)
    except OSError:
        pass
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass


def _clipboard_poll_loop(
    store: ClipboardStore,
    stop_event: threading.Event,
    interval: float,
) -> None:
    last_seq = get_clipboard_sequence_number()
    while not stop_event.is_set():
        if not store.paused:
            seq = get_clipboard_sequence_number()
            if seq != last_seq:
                last_seq = seq
                if store.should_ignore_clip_seq(seq):
                    stop_event.wait(interval)
                    continue
                try:
                    _ingest_pc_clipboard(store)
                except ClipboardError as exc:
                    _log(f"读取电脑剪贴板失败（稍后重试）：{exc}")
        stop_event.wait(interval)


def _configure_stdio_utf8() -> None:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if callable(reconfigure):
            try:
                reconfigure(encoding="utf-8")
            except Exception:
                pass


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="miinshare 局域网剪贴板与文件快传本地服务（仅使用 Python 3 标准库）",
    )
    parser.add_argument(
        "--host",
        default=None,
        help="监听的局域网 IPv4 地址（默认自动探测本机局域网私有 IP）",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help="监听端口（默认 0，自动在 20000-59999 挑选未被占用的随机端口）",
    )
    parser.add_argument(
        "--join-pin",
        action="store_true",
        help="启用 4 位随机数字加入密码（错误 5 次锁定该设备，需换新密码）",
    )
    parser.add_argument(
        "--max-bytes",
        type=int,
        default=DEFAULT_MAX_BYTES,
        help=f"允许同步的单条文本上限（UTF-8 字节，默认 {DEFAULT_MAX_BYTES} 即 1 MB）",
    )
    parser.add_argument(
        "--max-file-bytes",
        type=int,
        default=DEFAULT_MAX_FILE_BYTES,
        help=f"允许互传的单文件上限（字节，默认 {DEFAULT_MAX_FILE_BYTES} 即 200 MB）",
    )
    parser.add_argument(
        "--download-dir",
        default=None,
        help="手机上传文件的电脑保存目录（默认 ~/Downloads/miinshare）",
    )
    parser.add_argument(
        "--poll-interval",
        type=float,
        default=DEFAULT_POLL_INTERVAL,
        help=f"电脑剪贴板轮询间隔秒数（默认 {DEFAULT_POLL_INTERVAL} 秒）",
    )
    parser.add_argument(
        "--remember-token",
        action="store_true",
        help="启用固定配对令牌（持久化保存令牌以便免重扫码，默认关闭）",
    )
    parser.add_argument(
        "--no-qr",
        action="store_true",
        help="启动时不打印终端二维码",
    )
    parser.add_argument(
        "--light-terminal",
        action="store_true",
        help="浅色终端背景模式（反转二维码前景色）",
    )
    return parser.parse_args(argv)


def start_background_server(
    host: str | None = None,
    port: int = DEFAULT_PORT,
    max_bytes: int = DEFAULT_MAX_BYTES,
    max_file_bytes: int = DEFAULT_MAX_FILE_BYTES,
    download_dir: Path | None = None,
    poll_interval: float = DEFAULT_POLL_INTERVAL,
    auto_fallback_port: bool = False,
    remember_token: bool | None = None,
    enable_join_pin: bool = False,
) -> tuple[MiinShareServer, str, str, int, list[str], bool]:
    """启动后台 HTTP 服务与剪贴板轮询线程，供 CLI 与 GUI 复用。"""
    if max_bytes <= 0:
        raise ValueError("max_bytes 必须大于 0")
    if max_file_bytes <= 0:
        raise ValueError("max_file_bytes 必须大于 0")
    if not (0.2 <= poll_interval <= 10.0):
        raise ValueError("poll_interval 应在 0.2 到 10.0 秒之间")
    if not INDEX_HTML_PATH.is_file():
        raise FileNotFoundError(f"找不到前端页面文件 {INDEX_HTML_PATH}")

    index_html = INDEX_HTML_PATH.read_bytes()
    lan_ips = detect_lan_ips()
    if host:
        bind_host = host
    elif lan_ips:
        bind_host = lan_ips[0]
    else:
        bind_host = "127.0.0.1"
        _log("警告：未检测到局域网私有 IP，回退监听 127.0.0.1（可用 --host 手动指定）")

    saved_remember, saved_token = load_saved_token()
    use_remember = saved_remember if remember_token is None else remember_token
    if use_remember and saved_token:
        token = saved_token
    else:
        token = secrets.token_urlsafe(24)
        if use_remember:
            save_token_preference(True, token)

    store = ClipboardStore(
        max_bytes=max_bytes,
        max_file_bytes=max_file_bytes,
        download_dir=download_dir or get_default_download_dir(),
    )

    try:
        _ingest_pc_clipboard(store)
    except ClipboardError as exc:
        _log(f"初始化读取剪贴板失败（稍后继续轮询）：{exc}")

    initial_pin = generate_join_pin() if enable_join_pin else None
    server: MiinShareServer | None = None
    last_err: OSError | None = None
    if port == 0:
        chosen = pick_random_free_port(bind_host)
        ports_to_try = [chosen, 0] if chosen > 0 else [0]
    else:
        ports_to_try = [port]
        if auto_fallback_port:
            ports_to_try.extend(range(port + 1, port + 21))

    for candidate_port in ports_to_try:
        try:
            server = MiinShareServer(
                (bind_host, candidate_port),
                token,
                store,
                index_html,
                join_pin=initial_pin,
            )
            break
        except OSError as exc:
            last_err = exc
    if server is None:
        assert last_err is not None
        raise last_err

    actual_port = server.server_address[1]
    url = f"http://{bind_host}:{actual_port}/?token={token}"

    poll_thread = threading.Thread(
        target=_clipboard_poll_loop,
        args=(store, server.stop_event, poll_interval),
        name="clipboard-poller",
        daemon=True,
    )
    poll_thread.start()

    serve_thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.5},
        name="http-server",
        daemon=True,
    )
    serve_thread.start()

    discovery_thread = threading.Thread(
        target=_discovery_broadcast_loop,
        args=(server, bind_host, actual_port, server.stop_event),
        name="lan-discovery",
        daemon=True,
    )
    discovery_thread.start()
    return server, url, bind_host, actual_port, lan_ips, use_remember


def rotate_server_token(server: MiinShareServer, remember: bool) -> str:
    """立即更换新的随机令牌并断开旧实时连接。"""
    new_token = secrets.token_urlsafe(24)
    server.token = new_token
    server.store.disconnect_all_subscribers()
    if remember:
        save_token_preference(True, new_token)
    _log("已重置访问令牌，旧连接已失效")
    return new_token


def stop_background_server(server: MiinShareServer) -> None:
    """优雅停止后台 HTTP 服务并清空内存状态。"""
    server.stop_event.set()
    server.store.disconnect_all_subscribers()
    server.shutdown()
    server.server_close()


def main(argv: list[str] | None = None) -> int:
    _configure_stdio_utf8()
    args = parse_args(argv)

    try:
        server, url, bind_host, actual_port, lan_ips, _ = start_background_server(
            host=args.host,
            port=args.port,
            max_bytes=args.max_bytes,
            max_file_bytes=args.max_file_bytes,
            download_dir=Path(args.download_dir) if args.download_dir else None,
            poll_interval=args.poll_interval,
            auto_fallback_port=False,
            remember_token=True if args.remember_token else None,
            enable_join_pin=bool(args.join_pin),
        )
    except (ValueError, FileNotFoundError, OSError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 1

    print("=" * 56, flush=True)
    print(f"miinshare v{APP_VERSION} 局域网剪贴板与文件快传已启动", flush=True)
    print(f"本机设备：{server.store.pc_info['display_name']}", flush=True)
    if server.join_pin:
        print(f"4 位加入密码：{server.join_pin}（错误 5 次锁定该设备）", flush=True)
    print(f"访问地址：{url}", flush=True)
    print(
        f"监听地址：{bind_host}:{actual_port} | 文本上限：{args.max_bytes} 字节 | 单文件上限：{args.max_file_bytes // (1024 * 1024)} MB",
        flush=True,
    )
    print(f"文件接收目录：{server.store.download_dir}", flush=True)
    if len(lan_ips) > 1 and not args.host:
        others = ", ".join(lan_ips[1:])
        print(f"其他检测到的局域网 IP：{others}（如需切换请用 --host <IP>）", flush=True)
    print("提示：支持电脑 Ctrl+C 复制文本/截图/文件推送到手机，以及手机双向上传文件。", flush=True)
    if not args.no_qr:
        print("\n手机扫码打开：", flush=True)
        print(render_qr_terminal(url, border=2, invert=not args.light_terminal), flush=True)
    print("=" * 56, flush=True)
    print("按 Ctrl+C 停止服务。\n", flush=True)

    try:
        while not server.stop_event.is_set():
            time.sleep(0.5)
    except KeyboardInterrupt:
        _log("收到中断信号，正在停止服务...")
    finally:
        stop_background_server(server)
        _log("服务已停止，内存剪贴板历史与临时共享索引已清空。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
