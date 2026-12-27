"""miinshare 第一阶段自动化验收脚本（仅使用合成测试文本，不落盘敏感内容）。"""

from __future__ import annotations

import http.client
import json
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
from urllib.parse import urlparse

BASE_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BASE_DIR))

from clipboard_win import get_clipboard_text, set_clipboard_text
from qrcode_ansi import make_qr_matrix


def http_request(
    host: str,
    port: int,
    method: str,
    path: str,
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: float = 5.0,
) -> tuple[int, bytes]:
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        conn.request(method, path, body=body, headers=headers or {})
        resp = conn.getresponse()
        data = resp.read()
        return resp.status, data
    finally:
        conn.close()


def verify_qr_structure(url: str) -> dict[str, int]:
    mat = make_qr_matrix(url)
    size = len(mat)
    assert size >= 21 and (size - 17) % 4 == 0, f"非法 QR 尺寸: {size}"
    # 验证三个 7x7 Finder Patterns 中心 3x3 全为黑模块
    for top, left in ((0, 0), (0, size - 7), (size - 7, 0)):
        for r in range(top + 2, top + 5):
            for c in range(left + 2, left + 5):
                assert mat[r][c] == 1, f"Finder 中心异常 ({r},{c})"
    return {"version": (size - 17) // 4, "size": size}


def run_verification() -> int:
    # 暂存测试前剪贴板文本（仅内存，不打印，测试完恢复）
    original_clip = None
    try:
        original_clip = get_clipboard_text()
    except Exception:
        original_clip = None

    # 使用较小上限（2048 字节）启动一份测试实例，方便快速且可靠地测试超限与 1MB 默认值逻辑
    max_bytes = 2048
    proc = subprocess.Popen(
        [
            sys.executable,
            str(BASE_DIR / "server.py"),
            "--port",
            "0",
            "--max-bytes",
            str(max_bytes),
            "--poll-interval",
            "0.5",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        cwd=str(BASE_DIR),
    )

    output_lines: list[str] = []
    url_ready = threading.Event()
    detected_url: list[str] = []

    def reader() -> None:
        assert proc.stdout is not None
        for line in proc.stdout:
            output_lines.append(line)
            m = re.search(r"访问地址：(http://[^\s]+)", line)
            if m and not detected_url:
                detected_url.append(m.group(1))
                url_ready.set()

    t_reader = threading.Thread(target=reader, daemon=True)
    t_reader.start()

    try:
        assert url_ready.wait(timeout=8.0), "服务启动超时，未输出访问地址"
        url = detected_url[0]
        parsed = urlparse(url)
        host = parsed.hostname or ""
        port = parsed.port or 0
        token = parsed.query.split("token=")[1]
        assert host and port > 0 and len(token) >= 20, f"解析启动地址失败: {url}"

        # 稍微等待二维码完整打印
        time.sleep(0.3)
        startup_text = "".join(output_lines)
        assert "█" in startup_text and ("▀" in startup_text or "▄" in startup_text), "终端未打印二维码"
        qr_info = verify_qr_structure(url)
        print(f"[PASS] 0. 启动与二维码检查通过: host={host}, port={port}, QR=V{qr_info['version']} ({qr_info['size']}x{qr_info['size']})")

        # 1. 页面发送文本 -> 电脑剪贴板一致（含中文、emoji、多行）
        test_text_1 = "合成测试文本-第一行：你好世界！\n第二行含 Emoji：🚀✨🎉🧪\n第三行符号：<>&\"'"
        payload_1 = json.dumps({"text": test_text_1}, ensure_ascii=False).encode("utf-8")
        status, body = http_request(
            host,
            port,
            "POST",
            "/api/clipboard",
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "X-MiinShare-Token": token,
            },
            body=payload_1,
        )
        assert status == 200, f"发送文本失败: status={status}, body={body!r}"
        pc_clip = get_clipboard_text()
        assert pc_clip == test_text_1, f"电脑剪贴板不一致: expected={test_text_1!r}, got={pc_clip!r}"
        print("[PASS] 1. 页面发送文本后，电脑剪贴板内容完全一致（含中文、emoji、多行）")

        # 2. 电脑剪贴板变化 -> 页面 2 秒内取到最新文本（同时验证 SSE 与 /api/state）
        test_text_2 = "电脑端合成变更文本-SYNC-CHECK-😀\n第二行验证实时推送"
        sse_received = threading.Event()
        sse_elapsed: list[float] = []
        sse_error: list[str] = []

        def sse_client() -> None:
            conn = http.client.HTTPConnection(host, port, timeout=5.0)
            try:
                conn.request("GET", f"/api/events?token={token}")
                resp = conn.getresponse()
                if resp.status != 200:
                    sse_error.append(f"SSE HTTP {resp.status}")
                    return
                # 读取行直到收到包含 test_text_2 的事件
                while True:
                    line_bytes = resp.fp.readline()
                    if not line_bytes:
                        break
                    line_str = line_bytes.decode("utf-8", errors="replace").strip()
                    if line_str.startswith("data: "):
                        obj = json.loads(line_str[6:])
                        cur = obj.get("current") or {}
                        if cur.get("text") == test_text_2:
                            sse_elapsed.append(time.monotonic())
                            sse_received.set()
                            return
            except Exception as exc:
                sse_error.append(str(exc))
            finally:
                conn.close()

        t_sse = threading.Thread(target=sse_client, daemon=True)
        t_sse.start()
        time.sleep(0.2)

        t_start = time.monotonic()
        set_clipboard_text(test_text_2)
        assert sse_received.wait(timeout=2.0), f"SSE 2 秒内未收到更新: err={sse_error}"
        elapsed = sse_elapsed[0] - t_start
        assert elapsed < 2.0, f"更新耗时超过 2 秒: {elapsed:.3f}s"

        st_code, st_body = http_request(
            host, port, "GET", "/api/state", headers={"X-MiinShare-Token": token}
        )
        assert st_code == 200
        st_json = json.loads(st_body.decode("utf-8"))
        assert (st_json.get("current") or {}).get("text") == test_text_2
        print(f"[PASS] 2. 电脑剪贴板变化后，页面在 {elapsed:.3f} 秒内收到最新文本（< 2 秒）")

        # 3. 无 token / 错 token 返回 403
        for path in ("/", "/api/state", "/api/events"):
            s_no, _ = http_request(host, port, "GET", path)
            s_bad, _ = http_request(host, port, "GET", f"{path}?token=wrong-token-123")
            assert s_no == 403, f"无 token GET {path} 期望 403，实际 {s_no}"
            assert s_bad == 403, f"错 token GET {path} 期望 403，实际 {s_bad}"
        s_post_no, _ = http_request(
            host,
            port,
            "POST",
            "/api/clipboard",
            headers={"Content-Type": "application/json"},
            body=b'{"text":"unauth"}',
        )
        s_post_bad, _ = http_request(
            host,
            port,
            "POST",
            "/api/clipboard",
            headers={"Content-Type": "application/json", "X-MiinShare-Token": "bad-token"},
            body=b'{"text":"unauth"}',
        )
        assert s_post_no == 403 and s_post_bad == 403, f"POST 鉴权异常: {s_post_no}, {s_post_bad}"
        print("[PASS] 3. 无 token / 错 token 对所有接口均返回 403")

        # 4. 超过上限的文本被拒绝并有提示（且不覆盖电脑剪贴板）
        oversize_text = "超限测试数据-" + ("A" * (max_bytes + 100))
        s_over, b_over = http_request(
            host,
            port,
            "POST",
            "/api/clipboard",
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "X-MiinShare-Token": token,
            },
            body=json.dumps({"text": oversize_text}, ensure_ascii=False).encode("utf-8"),
        )
        assert s_over == 413, f"超限文本期望 413，实际 {s_over}"
        over_json = json.loads(b_over.decode("utf-8"))
        assert "上限" in over_json.get("error", ""), f"超限提示不明确: {over_json}"
        assert get_clipboard_text() == test_text_2, "超限请求不应覆盖电脑剪贴板"
        print(f"[PASS] 4. 超限文本被拒绝 (HTTP 413)，提示：{over_json['error']}")

        # 额外检查：历史上限 100 条截断
        for idx in range(105):
            item_text = f"合成历史条目-{idx:03d}"
            sc, _ = http_request(
                host,
                port,
                "POST",
                "/api/clipboard",
                headers={
                    "Content-Type": "application/json; charset=utf-8",
                    "X-MiinShare-Token": token,
                },
                body=json.dumps({"text": item_text}, ensure_ascii=False).encode("utf-8"),
            )
            assert sc == 200
        st_code, st_body = http_request(
            host, port, "GET", "/api/state", headers={"X-MiinShare-Token": token}
        )
        st_json = json.loads(st_body.decode("utf-8"))
        assert len(st_json["history"]) == 100, f"历史条数期望 100，实际 {len(st_json['history'])}"
        assert st_json["history"][0]["text"] == "合成历史条目-104"
        print("[PASS] 4b. 历史记录上限 100 条截断与倒序排列正常")

        # 验证首页 HTML 正常返回（带 token）
        s_home, b_home = http_request(host, port, "GET", f"/?token={token}")
        assert s_home == 200 and "一键复制到手机" in b_home.decode("utf-8")
        print("[PASS] 4c. 手机端单文件中文页面正常返回")

    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5.0)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
        t_reader.join(timeout=2.0)

        # 恢复测试前的电脑剪贴板
        if original_clip is not None:
            try:
                set_clipboard_text(original_clip)
            except Exception:
                pass

    # 5. 日志中无剪贴板正文
    all_logs = "".join(output_lines)
    forbidden_snippets = [
        "合成测试文本-第一行",
        "🚀✨🎉🧪",
        "电脑端合成变更文本-SYNC-CHECK",
        "超限测试数据-",
        "合成历史条目-052",
    ]
    for snippet in forbidden_snippets:
        assert snippet not in all_logs, f"日志泄露了剪贴板正文片段: {snippet!r}"

    # 进一步检查 HTTP 请求日志中不含 token
    http_log_lines = [ln for ln in output_lines if "HTTP " in ln]
    assert len(http_log_lines) > 0, "未记录到 HTTP 访问日志"
    for ln in http_log_lines:
        assert "token=" not in ln, f"HTTP 日志泄露了 query token: {ln!r}"
    print(f"[PASS] 5. 日志检查通过（共 {len(output_lines)} 行输出，{len(http_log_lines)} 条 HTTP 日志，无任何剪贴板正文及请求 token 泄露）")
    return 0


if __name__ == "__main__":
    raise SystemExit(run_verification())
