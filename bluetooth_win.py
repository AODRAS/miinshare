"""可选的 Windows 经典蓝牙 RFCOMM 近场安全握手模块（纯 Python 3 标准库 + Win32 ctypes）。

用途：
- 仅用于近距离通过加密蓝牙链路交换局域网配对信息（IP + 端口 + 一次性密钥 + 本机名称），
  拿到后再走高速 Wi-Fi 局域网同步。
- 设为完全可选：无蓝牙适配器的电脑自动优雅降级，不影响任何主功能。
"""

from __future__ import annotations

import ctypes
import json
import socket
import threading
from ctypes import wintypes
from typing import Any, Callable

# 双方约定的固定 RFCOMM 握手通道（供 PC↔PC 或直连通道使用）
BT_RFCOMM_CHANNEL = 7
BT_SERVICE_UUID = "7b5c6d10-4c9a-4d3e-9a4e-6c8b7f5a3e12"


class SYSTEMTIME(ctypes.Structure):
    _fields_ = [
        ("wYear", wintypes.WORD),
        ("wMonth", wintypes.WORD),
        ("wDayOfWeek", wintypes.WORD),
        ("wDay", wintypes.WORD),
        ("wHour", wintypes.WORD),
        ("wMinute", wintypes.WORD),
        ("wSecond", wintypes.WORD),
        ("wMilliseconds", wintypes.WORD),
    ]


class BLUETOOTH_DEVICE_SEARCH_PARAMS(ctypes.Structure):
    _fields_ = [
        ("dwSize", wintypes.DWORD),
        ("fReturnAuthenticated", wintypes.BOOL),
        ("fReturnRemembered", wintypes.BOOL),
        ("fReturnUnknown", wintypes.BOOL),
        ("fReturnConnected", wintypes.BOOL),
        ("fIssueInquiry", wintypes.BOOL),
        ("cTimeoutMultiplier", ctypes.c_ubyte),
        ("hRadio", wintypes.HANDLE),
    ]


class BLUETOOTH_DEVICE_INFO(ctypes.Structure):
    _fields_ = [
        ("dwSize", wintypes.DWORD),
        ("Address", ctypes.c_uint64),
        ("ulClassofDevice", wintypes.ULONG),
        ("fConnected", wintypes.BOOL),
        ("fRemembered", wintypes.BOOL),
        ("fAuthenticated", wintypes.BOOL),
        ("stLastSeen", SYSTEMTIME),
        ("stLastUsed", SYSTEMTIME),
        ("szName", wintypes.WCHAR * 248),
    ]


def is_bluetooth_available() -> bool:
    """检测本机 Python 与 Windows 是否具备可用的蓝牙 RFCOMM 适配器。"""
    if not hasattr(socket, "AF_BLUETOOTH") or not hasattr(socket, "BTPROTO_RFCOMM"):
        return False
    try:
        s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
        s.bind(("00:00:00:00:00:00", 0))
        s.close()
        return True
    except OSError:
        return False


def _format_bt_addr(addr_int: int) -> str:
    octets = [(addr_int >> (8 * i)) & 0xFF for i in range(5, -1, -1)]
    return ":".join(f"{b:02X}" for b in octets)


def list_paired_bluetooth_devices() -> list[dict[str, str]]:
    """枚举 Windows 系统中已配对的蓝牙设备列表（无需开启耗时扫描，瞬时返回）。"""
    try:
        btapi = ctypes.WinDLL("BluetoothAPIs.dll")
    except OSError:
        return []

    btapi.BluetoothFindFirstDevice.argtypes = [
        ctypes.POINTER(BLUETOOTH_DEVICE_SEARCH_PARAMS),
        ctypes.POINTER(BLUETOOTH_DEVICE_INFO),
    ]
    btapi.BluetoothFindFirstDevice.restype = wintypes.HANDLE
    btapi.BluetoothFindNextDevice.argtypes = [
        wintypes.HANDLE,
        ctypes.POINTER(BLUETOOTH_DEVICE_INFO),
    ]
    btapi.BluetoothFindNextDevice.restype = wintypes.BOOL
    btapi.BluetoothFindDeviceClose.argtypes = [wintypes.HANDLE]
    btapi.BluetoothFindDeviceClose.restype = wintypes.BOOL

    params = BLUETOOTH_DEVICE_SEARCH_PARAMS()
    params.dwSize = ctypes.sizeof(BLUETOOTH_DEVICE_SEARCH_PARAMS)
    params.fReturnAuthenticated = True
    params.fReturnRemembered = True
    params.fReturnConnected = True
    params.fReturnUnknown = False
    params.fIssueInquiry = False
    params.cTimeoutMultiplier = 0
    params.hRadio = None

    info = BLUETOOTH_DEVICE_INFO()
    info.dwSize = ctypes.sizeof(BLUETOOTH_DEVICE_INFO)

    devices: list[dict[str, str]] = []
    seen: set[str] = set()
    handle = btapi.BluetoothFindFirstDevice(ctypes.byref(params), ctypes.byref(info))
    if not handle:
        return []
    try:
        while True:
            mac = _format_bt_addr(int(info.Address))
            name = (info.szName or mac).strip() or mac
            if mac not in seen:
                seen.add(mac)
                devices.append({"name": name, "mac": mac})
            if not btapi.BluetoothFindNextDevice(handle, ctypes.byref(info)):
                break
    finally:
        btapi.BluetoothFindDeviceClose(handle)
    return devices


class BluetoothPairingServer:
    """主机端可选蓝牙握手监听服务：近场蓝牙传输局域网 URL + 一次性令牌。"""

    def __init__(
        self,
        get_payload: Callable[[], dict[str, Any]],
        channel: int = BT_RFCOMM_CHANNEL,
        on_event: Callable[[str], None] | None = None,
    ) -> None:
        self._get_payload = get_payload
        self._channel = channel
        self._on_event = on_event
        self._stop = threading.Event()
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self.active = False

    def start(self) -> tuple[bool, str]:
        if not is_bluetooth_available():
            return False, "本机未检测到可用蓝牙适配器"
        try:
            sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
            sock.bind(("00:00:00:00:00:00", self._channel))
            sock.listen(4)
            sock.settimeout(1.5)
        except OSError as exc:
            return False, f"蓝牙通道 {self._channel} 启动失败：{exc}"

        self._sock = sock
        self._stop.clear()
        self.active = True
        self._thread = threading.Thread(target=self._loop, name="bt-pairing-server", daemon=True)
        self._thread.start()
        return True, f"蓝牙安全握手已开启（RFCOMM 通道 {self._channel}）"

    def stop(self) -> None:
        self._stop.set()
        self.active = False
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None

    def _loop(self) -> None:
        assert self._sock is not None
        try:
            while not self._stop.is_set():
                try:
                    client, addr = self._sock.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                try:
                    client.settimeout(5.0)
                    payload = self._get_payload()
                    raw = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
                    client.sendall(raw)
                    if self._on_event:
                        self._on_event(f"已通过蓝牙向近场设备 ({addr[0]}) 发送配对密钥")
                except Exception:
                    pass
                finally:
                    try:
                        client.close()
                    except OSError:
                        pass
        finally:
            self.active = False


def fetch_pairing_via_bluetooth(
    mac: str,
    channel: int = BT_RFCOMM_CHANNEL,
    timeout: float = 8.0,
) -> tuple[bool, dict[str, Any] | str]:
    """通过蓝牙 RFCOMM 连接到目标已配对设备获取局域网 URL 与一次性密钥。"""
    if not is_bluetooth_available():
        return False, "本机未检测到可用蓝牙适配器"
    sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
    sock.settimeout(timeout)
    try:
        sock.connect((mac, channel))
        chunks: list[bytes] = []
        while True:
            data = sock.recv(4096)
            if not data:
                break
            chunks.append(data)
            if b"\n" in data:
                break
        raw = b"".join(chunks).decode("utf-8", errors="replace").strip()
        obj = json.loads(raw)
        if not isinstance(obj, dict) or not obj.get("url"):
            return False, "对端返回的蓝牙握手数据无效"
        return True, obj
    except Exception as exc:
        return False, f"蓝牙连接失败（请确认对端已开启蓝牙安全握手且已在系统配对）：{exc}"
    finally:
        try:
            sock.close()
        except OSError:
            pass
