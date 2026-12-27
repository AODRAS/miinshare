"""Windows 剪贴板读写模块（纯 Python 标准库 ctypes 调用 Win32 API）。

支持：
- 纯文本：CF_UNICODETEXT (读写)
- 截图/图片：CF_DIB (只读，自动用标准库 zlib 编码为 PNG，不支持格式回退 BMP)
- 文件列表：CF_HDROP (只读，支持资源管理器 Ctrl+C 复制的单个或多个文件)
"""

from __future__ import annotations

import ctypes
import struct
import threading
import time
import zlib
from ctypes import wintypes
from pathlib import Path

CF_DIB = 8
CF_UNICODETEXT = 13
CF_HDROP = 15
GMEM_MOVEABLE = 0x0002

_user32 = ctypes.WinDLL("user32", use_last_error=True)
_kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
_shell32 = ctypes.WinDLL("shell32", use_last_error=True)

_user32.OpenClipboard.argtypes = [wintypes.HWND]
_user32.OpenClipboard.restype = wintypes.BOOL

_user32.CloseClipboard.argtypes = []
_user32.CloseClipboard.restype = wintypes.BOOL

_user32.EmptyClipboard.argtypes = []
_user32.EmptyClipboard.restype = wintypes.BOOL

_user32.IsClipboardFormatAvailable.argtypes = [wintypes.UINT]
_user32.IsClipboardFormatAvailable.restype = wintypes.BOOL

_user32.GetClipboardData.argtypes = [wintypes.UINT]
_user32.GetClipboardData.restype = wintypes.HANDLE

_user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
_user32.SetClipboardData.restype = wintypes.HANDLE

_user32.GetClipboardSequenceNumber.argtypes = []
_user32.GetClipboardSequenceNumber.restype = wintypes.DWORD

_kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
_kernel32.GlobalAlloc.restype = wintypes.HGLOBAL

_kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
_kernel32.GlobalLock.restype = wintypes.LPVOID

_kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
_kernel32.GlobalUnlock.restype = wintypes.BOOL

_kernel32.GlobalFree.argtypes = [wintypes.HGLOBAL]
_kernel32.GlobalFree.restype = wintypes.HGLOBAL

_kernel32.GlobalSize.argtypes = [wintypes.HGLOBAL]
_kernel32.GlobalSize.restype = ctypes.c_size_t

_shell32.DragQueryFileW.argtypes = [wintypes.HANDLE, wintypes.UINT, wintypes.LPWSTR, wintypes.UINT]
_shell32.DragQueryFileW.restype = wintypes.UINT

_lock = threading.Lock()


class ClipboardError(RuntimeError):
    """剪贴板读写失败异常。"""


def get_clipboard_sequence_number() -> int:
    """获取 Windows 剪贴板全局变更序号，未变化时可跳过打开剪贴板。"""
    return int(_user32.GetClipboardSequenceNumber())


def _open_clipboard(retries: int = 8, delay: float = 0.025) -> None:
    for attempt in range(retries):
        if _user32.OpenClipboard(None):
            return
        if attempt + 1 < retries:
            time.sleep(delay)
    err = ctypes.get_last_error()
    raise ClipboardError(f"无法打开系统剪贴板 (Win32 error={err})")


def normalize_newlines(text: str) -> str:
    """将换行符统一为 LF，便于跨端比对与展示。"""
    return text.replace("\r\n", "\n").replace("\r", "\n")


def get_clipboard_text() -> str | None:
    """读取 Windows 系统剪贴板中的纯文本；若当前无文本格式则返回 None。"""
    with _lock:
        _open_clipboard()
        try:
            if not _user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
                return None
            handle = _user32.GetClipboardData(CF_UNICODETEXT)
            if not handle:
                return None
            ptr = _kernel32.GlobalLock(handle)
            if not ptr:
                err = ctypes.get_last_error()
                raise ClipboardError(f"锁定剪贴板内存失败 (Win32 error={err})")
            try:
                text = ctypes.wstring_at(ptr)
            finally:
                _kernel32.GlobalUnlock(handle)
            return normalize_newlines(text)
        finally:
            _user32.CloseClipboard()


def set_clipboard_text(text: str) -> None:
    """将纯文本写入 Windows 系统剪贴板（UTF-16-LE，支持中文、emoji、多行）。"""
    win_text = normalize_newlines(text).replace("\n", "\r\n")
    raw = win_text.encode("utf-16-le") + b"\x00\x00"

    with _lock:
        _open_clipboard()
        hmem = None
        try:
            if not _user32.EmptyClipboard():
                err = ctypes.get_last_error()
                raise ClipboardError(f"清空剪贴板失败 (Win32 error={err})")

            hmem = _kernel32.GlobalAlloc(GMEM_MOVEABLE, len(raw))
            if not hmem:
                err = ctypes.get_last_error()
                raise ClipboardError(f"分配剪贴板内存失败 (Win32 error={err})")

            ptr = _kernel32.GlobalLock(hmem)
            if not ptr:
                err = ctypes.get_last_error()
                raise ClipboardError(f"锁定新剪贴板内存失败 (Win32 error={err})")
            try:
                ctypes.memmove(ptr, raw, len(raw))
            finally:
                _kernel32.GlobalUnlock(hmem)

            if not _user32.SetClipboardData(CF_UNICODETEXT, hmem):
                err = ctypes.get_last_error()
                raise ClipboardError(f"写入剪贴板失败 (Win32 error={err})")
            hmem = None
        finally:
            if hmem is not None:
                _kernel32.GlobalFree(hmem)
            _user32.CloseClipboard()


def _png_chunk(tag: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(tag + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)


def _dib_to_image(dib: bytes) -> tuple[bytes, str, str] | None:
    """将 CF_DIB 转换为 (bytes, mime, ext)；优先编码为无损 PNG，特殊格式回退 BMP。"""
    if len(dib) < 40:
        return None
    header_size = struct.unpack_from("<I", dib, 0)[0]
    if header_size < 40 or header_size > len(dib):
        return None
    width, height_signed, planes, bpp, compression = struct.unpack_from("<iiHHI", dib, 4)
    clr_used = struct.unpack_from("<I", dib, 32)[0]
    if width <= 0 or height_signed == 0 or planes != 1:
        return None

    height = abs(height_signed)
    bottom_up = height_signed > 0

    # 24-bit 或 32-bit 未压缩 RGB / BITFIELDS 优先直接转无损 PNG（体积小、手机浏览器原生支持）
    if bpp in (24, 32) and compression in (0, 3):
        pixel_offset = header_size
        if compression == 3 and header_size == 40:
            pixel_offset += 12
        stride = ((width * bpp + 31) // 32) * 4
        needed = pixel_offset + stride * height
        if needed <= len(dib):
            try:
                raw_rows = bytearray()
                src_mv = memoryview(dib)
                row_range = range(height - 1, -1, -1) if bottom_up else range(height)
                if bpp == 24:
                    color_type = 2  # RGB
                    for r in row_range:
                        raw_rows.append(0)  # filter type 0
                        base = pixel_offset + r * stride
                        row = src_mv[base : base + width * 3]
                        # BGR -> RGB
                        rgb = bytearray(width * 3)
                        rgb[0::3] = row[2::3]
                        rgb[1::3] = row[1::3]
                        rgb[2::3] = row[0::3]
                        raw_rows.extend(rgb)
                else:
                    color_type = 2  # RGB（Windows 截图 32-bit DIB 的 alpha 通道常全为 0，丢弃 alpha 避免全透明）
                    for r in row_range:
                        raw_rows.append(0)
                        base = pixel_offset + r * stride
                        row = src_mv[base : base + width * 4]
                        rgb = bytearray(width * 3)
                        rgb[0::3] = row[2::4]
                        rgb[1::3] = row[1::4]
                        rgb[2::3] = row[0::4]
                        raw_rows.extend(rgb)

                ihdr = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
                idat = zlib.compress(bytes(raw_rows), level=6)
                png = (
                    b"\x89PNG\r\n\x1a\n"
                    + _png_chunk(b"IHDR", ihdr)
                    + _png_chunk(b"IDAT", idat)
                    + _png_chunk(b"IEND", b"")
                )
                return png, "image/png", ".png"
            except Exception:
                pass

    # 回退：直接封装为标准 BMP
    palette_entries = clr_used if clr_used else (1 << bpp if bpp <= 8 else 0)
    extra_masks = 12 if (compression == 3 and header_size == 40) else 0
    pixel_offset = 14 + header_size + extra_masks + palette_entries * 4
    file_size = 14 + len(dib)
    bmp_header = struct.pack("<2sIHHI", b"BM", file_size, 0, 0, pixel_offset)
    return bmp_header + dib, "image/bmp", ".bmp"


def get_clipboard_snapshot() -> dict | None:
    """一次性探测当前剪贴板内容，按优先级返回：
    - {"kind": "files", "paths": [str, ...]}
    - {"kind": "image", "data": bytes, "mime": str, "ext": str}
    - {"kind": "text", "text": str}
    - 或 None（剪贴板为空或不支持的格式）
    """
    with _lock:
        _open_clipboard()
        try:
            # 1. 资源管理器复制的文件（CF_HDROP）
            if _user32.IsClipboardFormatAvailable(CF_HDROP):
                hdrop = _user32.GetClipboardData(CF_HDROP)
                if hdrop:
                    count = _shell32.DragQueryFileW(hdrop, 0xFFFFFFFF, None, 0)
                    paths: list[str] = []
                    for i in range(count):
                        length = _shell32.DragQueryFileW(hdrop, i, None, 0)
                        if length > 0:
                            buf = ctypes.create_unicode_buffer(length + 1)
                            _shell32.DragQueryFileW(hdrop, i, buf, length + 1)
                            p = Path(buf.value)
                            if p.is_file():
                                paths.append(str(p))
                    if paths:
                        return {"kind": "files", "paths": paths}

            # 2. 纯文本（优先于图片，避免富文本/Word 同时带 DIB 误判为图片）
            if _user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
                handle = _user32.GetClipboardData(CF_UNICODETEXT)
                if handle:
                    ptr = _kernel32.GlobalLock(handle)
                    if ptr:
                        try:
                            text = ctypes.wstring_at(ptr)
                        finally:
                            _kernel32.GlobalUnlock(handle)
                        return {"kind": "text", "text": normalize_newlines(text)}

            # 3. 截图/位图（CF_DIB）
            if _user32.IsClipboardFormatAvailable(CF_DIB):
                handle = _user32.GetClipboardData(CF_DIB)
                if handle:
                    size = _kernel32.GlobalSize(handle)
                    if 40 <= size <= 64 * 1024 * 1024:
                        ptr = _kernel32.GlobalLock(handle)
                        if ptr:
                            try:
                                dib = ctypes.string_at(ptr, size)
                            finally:
                                _kernel32.GlobalUnlock(handle)
                            converted = _dib_to_image(dib)
                            if converted is not None:
                                img_bytes, mime, ext = converted
                                return {
                                    "kind": "image",
                                    "data": img_bytes,
                                    "mime": mime,
                                    "ext": ext,
                                }
            return None
        finally:
            _user32.CloseClipboard()
