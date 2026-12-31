"""miinshare Windows 客户端模式：加入另一台电脑或安卓主机实现 PC↔PC / 多设备同步。"""

from __future__ import annotations

import http.client
import json
import mimetypes
import secrets
import socket
import threading
import time
from pathlib import Path
from typing import Any, Callable
from urllib.parse import parse_qs, quote, urlparse

from clipboard_win import (
    ClipboardError,
    get_clipboard_sequence_number,
    get_clipboard_snapshot,
    normalize_newlines,
    set_clipboard_text,
)
from server import (
    CHUNK_SIZE,
    DISCOVERY_UDP_PORT,
    get_default_download_dir,
    get_pc_info,
    sanitize_filename,
    unique_target_path,
)


def parse_pairing_url(raw_url: str) -> tuple[str, int, str] | None:
    """解析 http://host:port/?token=xxx 为 (host, port, token)。"""
    raw = (raw_url or "").strip()
    if not raw:
        return None
    parsed = urlparse(raw)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        return None
    qs = parse_qs(parsed.query, keep_blank_values=False)
    token = (qs.get("token") or [""])[0].strip()
    if not token:
        return None
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    return parsed.hostname, port, token


class LanDiscoveryScanner:
    """Windows 端局域网 UDP 45876 监听器，发现附近其他电脑或手机主机。"""

    def __init__(self, own_port_getter: Callable[[], int] | None = None) -> None:
        self._own_port_getter = own_port_getter
        self._lock = threading.Lock()
        self._peers: dict[str, dict[str, Any]] = {}
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._sock: socket.socket | None = None

    def start(self) -> None:
        if self._thread is not None:
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="pc-udp-scanner", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None
        self._thread = None

    def get_peers(self) -> list[dict[str, Any]]:
        now = time.monotonic()
        own_port = self._own_port_getter() if self._own_port_getter else -1
        result: list[dict[str, Any]] = []
        with self._lock:
            stale = [k for k, v in self._peers.items() if now - v["seen"] > 10.0]
            for k in stale:
                del self._peers[k]
            for v in self._peers.values():
                if own_port > 0 and v["port"] == own_port and v.get("hostname") == get_pc_info()["hostname"]:
                    continue
                result.append(dict(v))
        result.sort(key=lambda x: x["seen"], reverse=True)
        return result

    def _run(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("", DISCOVERY_UDP_PORT))
        except OSError:
            sock.close()
            return
        sock.settimeout(2.0)
        self._sock = sock
        try:
            while not self._stop.is_set():
                try:
                    data, _ = sock.recvfrom(2048)
                except socket.timeout:
                    continue
                except OSError:
                    break
                try:
                    obj = json.loads(data.decode("utf-8", errors="replace"))
                except Exception:
                    continue
                if obj.get("app") != "miinshare":
                    continue
                host = str(obj.get("host") or "").strip()
                port = int(obj.get("port") or 0)
                if not host or port <= 0:
                    continue
                key = f"{host}:{port}"
                with self._lock:
                    self._peers[key] = {
                        "host": host,
                        "port": port,
                        "hostname": str(obj.get("hostname") or obj.get("name") or host),
                        "display_name": str(obj.get("display_name") or obj.get("name") or host),
                        "device_type": str(obj.get("device_type") or "pc"),
                        "token_fp": str(obj.get("token_fp") or ""),
                        "seen": time.monotonic(),
                    }
        finally:
            try:
                sock.close()
            except OSError:
                pass


class MiinSharePcClient:
    """Windows 客户端同步引擎：连接另一台 PC 或安卓主机，实现多设备双向剪贴板与文件同步。"""

    def __init__(
        self,
        host: str,
        port: int,
        token: str,
        join_pin: str = "",
        download_dir: Path | None = None,
        poll_interval: float = 1.0,
        on_state: Callable[[dict[str, Any]], None] | None = None,
        on_status: Callable[[str], None] | None = None,
    ) -> None:
        self.host = host
        self.port = port
        self.token = token
        self.join_pin = (join_pin or "").strip()
        self.download_dir = download_dir or get_default_download_dir()
        self.poll_interval = poll_interval
        self.on_state = on_state
        self.on_status = on_status

        self.client_id = secrets.token_hex(6)
        self.pc_info = get_pc_info()
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._paused = False
        self._latest_state: dict[str, Any] = {}
        self._last_remote_text: str | None = None
        self._last_sent_text: str | None = None
        self._ignore_clip_seq: int | None = None
        self._last_applied_text_id: int = -1

    @property
    def paused(self) -> bool:
        with self._lock:
            return self._paused

    def set_paused(self, paused: bool) -> None:
        with self._lock:
            self._paused = bool(paused)

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return dict(self._latest_state)

    def start(self) -> None:
        self._stop.clear()
        threading.Thread(target=self._sse_loop, name="pc-client-sse", daemon=True).start()
        threading.Thread(target=self._poll_loop, name="pc-client-poll", daemon=True).start()

    def stop(self) -> None:
        self._stop.set()

    def _emit_status(self, msg: str) -> None:
        if self.on_status:
            try:
                self.on_status(msg)
            except Exception:
                pass

    def send_text(self, text: str) -> tuple[bool, str]:
        norm = normalize_newlines(text)
        with self._lock:
            self._last_sent_text = norm
        body = json.dumps(
            {
                "text": norm,
                "sender_id": self.client_id,
                "sender_name": self.pc_info["display_name"],
                "source": "pc",
            },
            ensure_ascii=False,
        ).encode("utf-8")
        conn = http.client.HTTPConnection(self.host, self.port, timeout=6.0)
        try:
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "X-MiinShare-Token": self.token,
                "X-Device-Id": self.client_id,
                "X-Device-Name": quote(self.pc_info["display_name"], safe=""),
            }
            if self.join_pin:
                headers["X-MiinShare-Pin"] = self.join_pin
            conn.request("POST", "/api/clipboard", body=body, headers=headers)
            resp = conn.getresponse()
            raw = resp.read()
            if resp.status == 200:
                st = json.loads(raw.decode("utf-8"))
                self._handle_incoming_state(st, apply_clipboard=False)
                return True, "已发送到同步组"
            if resp.status == 403:
                return False, "令牌无效或主机已重置 (403)"
            try:
                err = json.loads(raw.decode("utf-8")).get("error", f"HTTP {resp.status}")
            except Exception:
                err = f"HTTP {resp.status}"
            return False, str(err)
        except Exception as exc:
            return False, f"连接失败：{exc}"
        finally:
            conn.close()

    def upload_file(self, path: Path) -> tuple[bool, str]:
        if not path.is_file():
            return False, "文件不存在"
        size = path.stat().st_size
        mime, _ = mimetypes.guess_type(path.name)
        mime = mime or "application/octet-stream"
        conn = http.client.HTTPConnection(self.host, self.port, timeout=60.0)
        try:
            conn.putrequest("POST", "/api/files")
            conn.putheader("X-MiinShare-Token", self.token)
            if self.join_pin:
                conn.putheader("X-MiinShare-Pin", self.join_pin)
            conn.putheader("X-File-Name", quote(path.name, safe=""))
            conn.putheader("Content-Type", mime)
            conn.putheader("Content-Length", str(size))
            conn.endheaders()
            with path.open("rb") as fp:
                while True:
                    chunk = fp.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    conn.send(chunk)
            resp = conn.getresponse()
            raw = resp.read()
            if resp.status == 200:
                obj = json.loads(raw.decode("utf-8"))
                if "state" in obj:
                    self._handle_incoming_state(obj["state"], apply_clipboard=False)
                return True, f"已上传：{obj.get('saved_name', path.name)}"
            return False, f"上传失败 (HTTP {resp.status})"
        except Exception as exc:
            return False, f"上传失败：{exc}"
        finally:
            conn.close()

    def download_file(self, file_id: str, filename: str) -> tuple[bool, str]:
        conn = http.client.HTTPConnection(self.host, self.port, timeout=60.0)
        try:
            hdrs = {"X-MiinShare-Token": self.token}
            if self.join_pin:
                hdrs["X-MiinShare-Pin"] = self.join_pin
            conn.request(
                "GET",
                f"/api/files/{quote(file_id, safe='')}",
                headers=hdrs,
            )
            resp = conn.getresponse()
            if resp.status != 200:
                resp.read()
                return False, f"下载失败 (HTTP {resp.status})"
            safe_name = sanitize_filename(filename)
            target = unique_target_path(self.download_dir, safe_name)
            with target.open("wb") as fp:
                while True:
                    chunk = resp.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    fp.write(chunk)
            return True, str(target)
        except Exception as exc:
            return False, f"下载失败：{exc}"
        finally:
            conn.close()

    def _handle_incoming_state(self, state: dict[str, Any], apply_clipboard: bool = True) -> None:
        with self._lock:
            self._latest_state = state
            cur = state.get("current")
            should_apply = False
            text_to_apply = ""
            if apply_clipboard and isinstance(cur, dict):
                cur_id = int(cur.get("id") or 0)
                cur_text = str(cur.get("text") or "")
                sender_id = str(cur.get("sender_id") or "")
                if (
                    cur_id != self._last_applied_text_id
                    and cur_text
                    and sender_id != self.client_id
                    and cur_text != self._last_sent_text
                ):
                    self._last_applied_text_id = cur_id
                    self._last_remote_text = cur_text
                    should_apply = True
                    text_to_apply = cur_text

        if should_apply:
            try:
                set_clipboard_text(text_to_apply)
                seq = get_clipboard_sequence_number()
                with self._lock:
                    self._ignore_clip_seq = seq
            except ClipboardError:
                pass

        if self.on_state:
            try:
                self.on_state(state)
            except Exception:
                pass

    def _sse_loop(self) -> None:
        retry = 1.5
        first_seen = False
        while not self._stop.is_set():
            conn: http.client.HTTPConnection | None = None
            try:
                self._emit_status(f"正在连接 {self.host}:{self.port}…")
                conn = http.client.HTTPConnection(self.host, self.port, timeout=35.0)
                qs = f"token={quote(self.token, safe='')}"
                if self.join_pin:
                    qs += f"&pin={quote(self.join_pin, safe='')}"
                conn.request(
                    "GET",
                    f"/api/events?{qs}",
                    headers={"Accept": "text/event-stream", "Cache-Control": "no-cache"},
                )
                resp = conn.getresponse()
                if resp.status == 403:
                    self._emit_status("令牌无效或主机已重置 (403)")
                    break
                if resp.status in (401, 429):
                    err_raw = resp.read().decode("utf-8", errors="replace")
                    try:
                        err_msg = json.loads(err_raw).get("error", "加入密码校验失败")
                    except Exception:
                        err_msg = "加入密码校验失败或已被拒绝连接"
                    self._emit_status(err_msg)
                    break
                if resp.status != 200:
                    raise RuntimeError(f"HTTP {resp.status}")
                retry = 1.5
                self._emit_status(f"已加入同步组 ({self.host}:{self.port})")
                while not self._stop.is_set():
                    line_bytes = resp.fp.readline()
                    if not line_bytes:
                        break
                    line = line_bytes.decode("utf-8", errors="replace").strip()
                    if line.startswith("data: "):
                        try:
                            st = json.loads(line[6:])
                            self._handle_incoming_state(st, apply_clipboard=first_seen)
                            first_seen = True
                        except Exception:
                            pass
            except Exception:
                if not self._stop.is_set():
                    self._emit_status(f"连接断开，{retry:.0f}秒后重连…")
            finally:
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
            if not self._stop.is_set():
                self._stop.wait(retry)
                retry = min(10.0, retry * 2)

    def _poll_loop(self) -> None:
        last_seq = get_clipboard_sequence_number()
        while not self._stop.is_set():
            if not self.paused:
                seq = get_clipboard_sequence_number()
                if seq != last_seq:
                    last_seq = seq
                    with self._lock:
                        ignored = self._ignore_clip_seq is not None and seq == self._ignore_clip_seq
                    if not ignored:
                        try:
                            snap = get_clipboard_snapshot()
                            if snap and snap["kind"] == "text":
                                text = snap["text"]
                                with self._lock:
                                    same_remote = self._last_remote_text is not None and text == self._last_remote_text
                                if not same_remote and text:
                                    self.send_text(text)
                            elif snap and snap["kind"] == "files":
                                for p in snap["paths"]:
                                    self.upload_file(Path(p))
                        except ClipboardError:
                            pass
            self._stop.wait(self.poll_interval)
