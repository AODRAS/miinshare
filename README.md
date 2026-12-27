# miinshare

[English](#english) | [中文](#中文)

---

<a id="english"></a>
## English

**miinshare** is a lightweight, zero-cloud, LAN-only **clipboard (text, screenshot, file) sync & two-way file transfer** toolkit between your Windows PC and Android phone — featuring a **zero-dependency Windows tray app / web UI** and an optional **lightweight Android companion app** with QR scan, LAN auto-discovery, and a floating overlay bubble (no Root, no ADB).

### What's Included
1. **Windows PC Server & Tray App (`miinshare.exe` / Python 3 stdlib)**
   - **Text, Screenshot & File Clipboard Sync**: Copy text, take a screenshot (`Win+Shift+S` — encoded to lossless PNG using stdlib `zlib`), or `Ctrl+C` files in Windows Explorer (`CF_HDROP`) to push instantly to your phone.
   - **Two-Way File Transfer**: Pick files on PC to share with your phone (streamed on download, zero RAM bloat), or upload files/photos from your phone to `~/Downloads/miinshare` (auto-renaming & path-traversal safe, default 200 MB/file limit).
   - **System tray resident**: Closing the QR window minimizes to the Windows notification area; click the tray icon to reopen or right-click to send files, open the download folder, pause monitoring, copy URL, clear history, or exit.
   - **Optional Remember Pairing Token**: Defaults to a fresh random one-time token per launch (`403` on invalid/missing token). Check **Remember pairing token** to keep the same token across restarts (for PWA / Android companion reconnection) — clipboard content is **never** written to disk.
   - **LAN Auto-Discovery Broadcast & Device Identity**: Broadcasts a token-free UDP discovery beacon on port `45876` (containing host/port, PC hostname & hardware model, and a short SHA-256 token fingerprint — never the plaintext token) and displays the PC name/model on the desktop window for visual verification.
   - **Live Sync History Panel (100 Items)**: Desktop window includes a live 100-item history panel for both text clipboard sync and file/screenshot transfers (in-memory only, cleared on exit).
   - **Pause & Clear**: One-click pause when copying sensitive passwords, and one-click clear of in-memory history (up to 100 text items & 100 shared files).
   - **PWA & Web Share Target**: Add the web page to your phone's home screen and share text directly from other apps via the system Share sheet.
2. **Android Companion App (`android/`, `miinshare-android.apk`)**
   - **Built-in QR Scanner, Phone-Side Confirmation & Echo Guard**: Tap **Scan QR to Connect** to pair directly with your PC. When a paired PC is auto-discovered on LAN (UDP `45876`), the phone pops up a confirmation dialog showing the PC's hostname, hardware model, and LAN address so you can verify it is your own computer before connecting — displays the connected PC name/model at the top of the app, and prevents phone-to-PC text from echoing back.
   - **Sync & Transfer History (100 Items)**: Browse the last 100 text clipboard entries and 100 file/screenshot transfers directly in the app, with one-tap copy, resend to PC, or save to phone.
   - **Floating Overlay Bubble (Optional)**: Draggable mini overlay on top of any app. When your PC copies new text, a screenshot, or a file, it auto-expands for 6 seconds with a **Copy** / **Save** button (writes straight to phone clipboard or `Downloads/miinshare/` without switching apps) and a **Send to PC** button.
   - **PC → Phone (Notification one-tap copy / save)**: Runs a lightweight SSE foreground service; new PC text, screenshots, or files trigger a notification for one-tap copy or download.
   - **Phone → PC (Quick Settings Tile & System Share)**: Tap the **Send Clipboard to PC** tile, or share text, single/multiple photos, or any file via Android's **Share → Send to PC (miinshare)** sheet.

### Quick Start

#### 1. Windows PC
- **Recommended (EXE)**: Download `miinshare.exe` from [Releases](https://github.com/AODRAS/miinshare/releases) and double-click to launch the tray service & QR popup.
- **From source (Python 3.10+)**:
  ```powershell
  python gui_app.py        # QR popup + system tray mode
  python server.py         # Pure terminal mode
  ```

Common CLI flags (`server.py` and `gui_app.py`):
```powershell
--port 8765                # Listening port (default: 8765)
--host 192.168.1.100       # Bind to a specific LAN IP
--max-bytes 1048576        # Max UTF-8 bytes per text item (default: 1 MB)
--max-file-bytes 209715200 # Max bytes per shared/uploaded file (default: 200 MB)
--download-dir PATH        # Directory for files uploaded from phone (default: ~/Downloads/miinshare)
--poll-interval 1.0        # PC clipboard poll interval in seconds (default: 1.0)
--remember-token           # Persist pairing token across restarts (default: off)
```

#### 2. Phone
- **No-install Web / PWA**: Scan the QR code on your PC over the same Wi-Fi.
- **Android Companion App**: Download `miinshare-android.apk` from [Releases](https://github.com/AODRAS/miinshare/releases), install it, paste the full PC URL (with `?token=...`), enable notification permission, and optionally add the **Send Clipboard to PC** Quick Settings tile.

### Windows Firewall Note
`miinshare` never modifies your firewall automatically. If your phone cannot connect on the same Wi-Fi, set your network to **Private** and allow `miinshare.exe` / `python.exe` (or inbound TCP port `8765` on Private profile):
```powershell
New-NetFirewallRule -DisplayName "miinshare-8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
```

### Project Layout
- `server.py` — Local HTTP/SSE server, token auth, PWA manifest & `/share` target, in-memory history
- `gui_app.py` — Desktop QR popup + system tray launcher (`tkinter`)
- `tray_win.py` — Zero-dependency Windows system tray (`ctypes` `Shell_NotifyIconW`)
- `clipboard_win.py` — Windows clipboard read/write via Win32 `ctypes` (`CF_UNICODETEXT`)
- `qrcode_ansi.py` — Pure Python standard-library QR code encoder & terminal renderer
- `index.html` — Single-file mobile web UI with PWA support
- `android/` — Lightweight Android companion app (Kotlin, zero heavy frameworks)
- `verify_prototype.py` — Automated verification script (synthetic test strings only)

### License
**PolyForm Noncommercial License 1.0.0** with a **Free-Feature Integration Exception** — see [LICENSE](LICENSE):
- Free to use, modify, and share for any personal / noncommercial purpose.
- **No commercial repackaging / reselling** of this project as a paid or monetized wrapper.
- Commercial products may integrate this code **only if** the integrated `miinshare` feature is offered **permanently free of charge** to all users (no paywalls, VIP gates, or paid unlock limits) with attribution preserved.

---

<a id="中文"></a>
## 中文

**miinshare** 是一个零云端、纯局域网的 **剪贴板（文本 / 截图 / 文件）同步与双向文件快传** 工具，包含 **零依赖 Windows 托盘端 / 手机免安装网页端** 与可选的 **极简安卓伴生 App**（内置扫码、局域网自动发现重连与悬浮窗快捷球，免 Root、免 ADB 实现准无感双端同步）。

### 核心功能
1. **Windows 电脑端（`miinshare.exe` / 纯 Python 3 标准库）**
   - **文本 / 截图 / 文件剪贴板全同步**：电脑复制文本、`Win+Shift+S` 截图（纯标准库无损编码 PNG）或在资源管理器 `Ctrl+C` 复制文件（`CF_HDROP`），自动推送到手机端一键复制或保存。
   - **双向局域网文件快传**：电脑端可直接选择文件发给手机（流式传输不占内存）；手机端也可批量上传图片/文件到电脑 `下载\miinshare\` 目录（默认单文件上限 200 MB，防重名、防路径穿越）。
   - **系统托盘常驻**：关闭二维码窗口自动最小化到右下角托盘继续运行；单击托盘图标随时唤出，右键支持发送文件、打开接收文件夹、暂停监听、复制地址、清空历史、彻底退出。
   - **可选「记住配对令牌」**：默认每次启动生成随机一次性令牌（无/错令牌一律返回 `403`）；勾选「记住配对令牌」后重启免重扫码（方便 PWA 与安卓伴生 App 自动重连），**剪贴板正文永不落盘**。
   - **局域网自动发现与本机身份展示**：通过 UDP `45876` 广播不含明文令牌的发现信标（含 IP/端口、电脑主机名与硬件型号、令牌短指纹），并在电脑窗口顶部显式展示本机名称与型号，便于手机端逐字核对。
   - **实时同步与互传记录面板（100 条）**：电脑桌面窗口右侧内置最近 100 条剪贴板文本与 100 条文件/截图互传记录，支持一键重写入剪贴板或定位文件（仅内存保存，退出清空）。
   - **暂停监听 & 清空历史**：电脑复制密码等敏感内容时一键暂停同步；随时一键清空内存记录。
   - **PWA + 系统分享（Web Share Target）**：手机浏览器可「添加到主屏幕」，并在其他 App 中通过系统「分享」发送文本到电脑。
2. **安卓轻量伴生 App（`android/`，`miinshare-android.apk`）**
   - **内置扫码连接、手机端确认（防误连）与防回声**：点 **「扫码连接电脑」** 直接扫码配对；局域网自动发现已配对电脑时，由手机端弹出确认窗口展示电脑主机名、型号与局域网地址，经用户核对点击「确认连接」后才建立同步，并在 App 顶部实时展示当前连接设备；手机发到电脑的文本带双端防回声，不会再弹回手机。
   - **同步与互传记录（最近 100 条）**：App 内直接查看最近 100 条剪贴板同步记录与 100 条文件/截图互传记录，支持一键复制、重发到电脑或保存到手机。
   - **悬浮窗快捷球（可选）**：显示在其他应用上层的可拖动迷你悬浮球。电脑复制文本、截图或文件时自动展开 6 秒，直接点 **「复制」** 或 **「保存」**（自动写入手机剪贴板或 `Downloads/miinshare/`），也可点 **「发电脑」** 秒传。
   - **电脑 → 手机（通知栏一键复制/保存）**：后台实时 SSE 连接，电脑复制新文本、截图或文件即弹通知，点一下直接复制或保存，无需切换 App。
   - **手机 → 电脑（下拉快捷磁贴 & 系统分享）**：下拉控制中心点 **「发剪贴板到电脑」** 秒传文本；或在任意 App 选中文本、相册勾选单张/多张图片或任意文件，点 **「分享 → 发送到电脑 (miinshare)」** 直接传到电脑。

### 快速开始

#### 1. Windows 电脑端
- **推荐（EXE）**：从 [Releases](https://github.com/AODRAS/miinshare/releases) 下载 `miinshare.exe`，双击即启动并弹出二维码窗口（关闭窗口自动缩入托盘）。
- **源码运行（Python 3.10+）**：
  ```powershell
  python gui_app.py        # 二维码弹窗 + 系统托盘常驻模式
  python server.py         # 纯命令行模式
  ```

常用参数（`server.py` 与 `gui_app.py` 均支持）：
```powershell
--port 8765                # 监听端口（默认 8765）
--host 192.168.1.100       # 手动指定局域网 IP
--max-bytes 1048576        # 单条文本上限（UTF-8 字节，默认 1 MB）
--max-file-bytes 209715200 # 单文件上限（字节，默认 200 MB）
--download-dir PATH        # 手机上传文件的电脑保存目录（默认 ~/Downloads/miinshare）
--poll-interval 1.0        # 电脑剪贴板轮询间隔（秒，默认 1.0）
--remember-token           # 启用固定配对令牌（默认关闭）
```

#### 2. 手机端
- **免装网页 / PWA**：同一 Wi-Fi 下直接扫码打开即可。
- **安卓伴生 App**：从 [Releases](https://github.com/AODRAS/miinshare/releases) 下载安装 `miinshare-android.apk`，粘贴电脑端完整地址（含 `?token=...`），开启通知权限，并在下拉控制中心编辑添加「发剪贴板到电脑」磁贴即可体验准无感同步。

### Windows 防火墙放行说明
本程序**不会**自动修改防火墙。如同一 Wi-Fi 下手机连不上，请将电脑网络设为 **专用网络**，并在 Windows Defender 防火墙放行 `miinshare.exe` / `python.exe` 或 TCP `8765` 端口：
```powershell
New-NetFirewallRule -DisplayName "miinshare-8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
```

### 目录结构
- `server.py`：本地 HTTP/SSE 服务端、令牌鉴权、PWA 与 `/share` 入口、内存历史
- `gui_app.py`：桌面二维码弹窗 + 系统托盘常驻入口（`tkinter`）
- `tray_win.py`：零依赖 Windows 系统托盘模块（`ctypes` `Shell_NotifyIconW`）
- `clipboard_win.py`：Windows 剪贴板读写（Win32 `ctypes` `CF_UNICODETEXT`）
- `qrcode_ansi.py`：纯 Python 标准库 QR Code 生成与终端渲染
- `index.html`：单文件竖屏中文移动端页面（含 PWA）
- `android/`：轻量安卓伴生 App 源码（Kotlin，极简依赖）
- `verify_prototype.py`：自动化验收脚本（仅使用合成测试文本）

### 开源协议
采用 **PolyForm Noncommercial License 1.0.0 + 集成功能免费开放例外条款**，详见 [LICENSE](LICENSE)：
- 个人与非商业用途可自由使用、修改、分发；
- **禁止套壳商用**：不得将本项目单独或换皮套壳用于商业售卖或变现；
- **商业项目集成条件**：若商业产品集成了本项目代码，必须将所集成的 `miinshare` 相关功能对所有用户**单独永久免费开放**（不得设付费墙、会员限制或变相收费），并保留原作者署名与仓库链接。
