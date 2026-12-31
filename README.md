# miinshare

[English](#english) | [中文](#中文)

---

<a id="english"></a>
## English

**miinshare** is a lightweight, zero-cloud, LAN-only **multi-device clipboard (text, screenshot, file) sync & two-way file transfer** toolkit supporting **PC ↔ Phone, Phone ↔ Phone, PC ↔ PC, and arbitrary N-device sync groups** — with a zero-dependency Windows tray app, mobile web/PWA, lightweight Android companion app (can act as either Host or Client), phone-confirmed LAN discovery, draggable floating overlay, and optional **Bluetooth RFCOMM near-field key handshake** (no Root, no ADB).

### Features
1. **Windows PC Server & Tray App (`miinshare-v*.exe` / Python 3 stdlib)**
   - **Text, Screenshot & File Clipboard Sync**: Copy text, take a screenshot (`Win+Shift+S` — encoded to lossless PNG using stdlib `zlib`), or `Ctrl+C` files in Windows Explorer (`CF_HDROP`) to push instantly to your phone.
   - **Two-Way File Transfer**: Pick files on PC to share with your phone (64 KB streaming download, zero RAM bloat), or upload files/photos from your phone to `~/Downloads/miinshare` (auto-renaming & path-traversal safe, default 200 MB/file limit).
   - **System Tray Resident**: Closing the QR window minimizes to the Windows notification area; click the tray icon to reopen or right-click to send files, open the download folder, pause monitoring, copy URL, clear history, or exit.
   - **LAN Auto-Discovery & Device Identity**: Broadcasts a token-free UDP discovery beacon on port `45876` (containing host/port, PC hostname & hardware model, and a short SHA-256 token fingerprint — never the plaintext token) and displays the PC name/model on the desktop window for visual verification.
   - **Optional Remember Pairing Token**: Defaults to a fresh random one-time token per launch (`403` on invalid/missing token). Check **Remember pairing token** to keep the same token across restarts — clipboard content is **never** written to disk.
   - **Live Sync History Panel (100 Items)**: Desktop window includes a live 100-item history panel for both text clipboard sync and file/screenshot transfers (in-memory only, cleared on exit).
   - **Random High Port & Optional 4-Digit Join PIN**: Automatically picks a free random port in `20000–59999` (avoiding occupied and common ports like `8000`/`8080`). Hosts (both PC and Android) can optionally enable a random 4-digit join PIN — after **5 wrong attempts**, that device is blocked until the host rotates to a new PIN.
   - **PC ↔ PC & Multi-Device Sync**: Windows runs as a **multi-device sync host** by default (accepting multiple phones, PCs, and browsers simultaneously), or click **Join Other PC/Phone…** to join another Windows PC or an Android Phone Host.
   - **Optional Bluetooth RFCOMM Handshake**: PCs with Bluetooth can enable **Bluetooth Secure Handshake** to exchange the LAN port & one-time token over encrypted near-field Bluetooth before switching to high-speed Wi-Fi LAN (gracefully disabled on PCs without Bluetooth).
   - **PWA & Web Share Target**: Add the web page to your phone's home screen and share text directly from other apps via the system Share sheet.
2. **Android Companion App (`android/`, `miinshare-android-v*.apk`)**
   - **Phone Host Mode (Phone ↔ Phone & Multi-Device)**: Tap **Start Local Host Room** on any Android phone to launch a built-in lightweight HTTP/SSE server + on-screen QR code so other phones and PCs can join directly.
   - **Optional Bluetooth Key Handshake**: Tap **Bluetooth Receive Key (Optional)** to fetch the host's LAN URL & token over near-field Bluetooth from a paired phone or PC (permission requested only on click).
   - **Floating Overlay Bubble (Highly Recommended)**: A draggable mini pill on top of any app. When your PC copies new text, a screenshot, or a file, it auto-expands for 6 seconds with a one-tap **Copy** or **Save** button (writes straight to the phone clipboard or `Downloads/miinshare/` without switching apps), plus a **Send to PC** button for instant two-way sync.
   - **Built-in QR Scanner, Phone-Side Confirmation & Echo Guard**: Tap **Scan QR to Connect** to pair directly with your PC. When a paired PC is auto-discovered on LAN (UDP `45876`), the phone pops up a confirmation dialog showing the PC's hostname, hardware model, and LAN address so you can verify it is your own computer before connecting — displays the connected PC name/model at the top of the app, and prevents phone-to-PC text from echoing back.
   - **Sync & Transfer History (100 Items)**: Browse the last 100 text clipboard entries and 100 file/screenshot transfers directly in the app, with one-tap copy, resend to PC, or save to phone.
   - **Notification One-Tap Copy/Save, Quick Settings Tile & System Share**: Copy or save from notifications, push your phone clipboard via the **Send Clipboard to PC** Quick Settings tile, or share text, single/multiple photos, or any file via Android's **Share → Send to PC (miinshare)** sheet.

### How to Use

#### Step 1: Launch on Windows PC
1. Download the latest `miinshare-v*.exe` from [Releases](https://github.com/AODRAS/miinshare/releases) and double-click it (or run `python gui_app.py` / `python server.py` with Python 3.10+).
2. Check **Remember pairing token** on the left panel if you want automatic discovery & phone-confirmed reconnection next time you launch PC.
3. Note your **PC Device Name** shown at the top of the window (e.g. `DESKTOP-N5L2PSS (TIMI A7R)`).
4. Close the window anytime to minimize it to the system tray (right-click tray icon to exit completely).

#### Step 2: Connect Your Phone (Same Wi-Fi)
- **Option A — Android Companion App (Recommended for daily use)**:
  1. Download and install the latest `miinshare-android-v*.apk` from [Releases](https://github.com/AODRAS/miinshare/releases).
  2. Open `miinshare`, grant notification permission, and tap **Scan QR to Connect** to scan the QR code on your PC.
  3. **Highly Recommended — Enable the Floating Overlay Bubble**: Tap **Grant & Enable Floating Overlay**, allow *Display over other apps*, and return to enable it. Now you never need to switch back to the app!
- **Option B — Zero-Install Mobile Web / PWA**:
  - Simply scan the PC QR code with your phone camera/browser to open the single-file mobile web UI (no app install required).

#### Step 3: Everyday Workflows
| Direction | Action | How to Do It |
| --- | --- | --- |
| **PC → Phone (Text)** | Copy on PC (`Ctrl+C`) | Floating bubble auto-expands for 6s → tap **Copy** (or tap **Copy** on notification). |
| **PC → Phone (Screenshot / File)** | `Win+Shift+S` screenshot or `Ctrl+C` file in Explorer, or click **Send Files to Phone…** on PC | Floating bubble auto-expands → tap **Save** (saved to `Downloads/miinshare/`). |
| **Phone → PC (Text)** | Copy text on phone | Tap floating bubble → **Send to PC**, OR pull down Quick Settings → **Send Clipboard to PC**, OR **Share → Send to PC (miinshare)**. |
| **Phone → PC (Photos / Files)** | Send photos or documents | Select single/multiple photos or files → **Share → Send to PC (miinshare)**, OR use **Pick Files** in the app/web UI. Saved to `~/Downloads/miinshare` on PC. |
| **Reconnect after PC restart** | Start `miinshare` on PC | Phone discovers PC on LAN and pops up a confirmation dialog with PC hostname & model → verify it is your PC → tap **Confirm Connect**. |
| **Copying Passwords** | Pause sync temporarily | Click **Pause Monitoring** in PC window or tray right-click menu; click **Clear History** to wipe memory anytime. |

#### Optional CLI Flags (`server.py` and `gui_app.py`)
```powershell
--port 0                   # Listening port (default: 0 = random free port in 20000-59999)
--join-pin                 # Enable random 4-digit join PIN (blocks device after 5 wrong tries)
--host 192.168.1.100       # Bind to a specific LAN IP
--max-bytes 1048576        # Max UTF-8 bytes per text item (default: 1 MB)
--max-file-bytes 209715200 # Max bytes per shared/uploaded file (default: 200 MB)
--download-dir PATH        # Directory for files uploaded from phone (default: ~/Downloads/miinshare)
--poll-interval 1.0        # PC clipboard poll interval in seconds (default: 1.0)
--remember-token           # Persist pairing token across restarts (default: off)
```

### Windows Firewall Note
`miinshare` never modifies your firewall automatically. If your phone cannot connect on the same Wi-Fi, set your network to **Private** and allow `miinshare-v*.exe` / `python.exe` (or inbound TCP port `8765` on Private profile):
```powershell
New-NetFirewallRule -DisplayName "miinshare-8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
```

### Project Layout
- `server.py` — Local HTTP/SSE server, token auth, UDP `45876` discovery beacon, PWA & `/share`, streaming file API
- `gui_app.py` — Desktop QR popup, live 100-item history panel & system tray launcher (`tkinter`)
- `tray_win.py` — Zero-dependency Windows system tray (`ctypes` `Shell_NotifyIconW`)
- `clipboard_win.py` — Windows clipboard text/image/file reader & writer (`ctypes`)
- `qrcode_ansi.py` — Pure Python standard-library QR code encoder & terminal renderer
- `index.html` — Single-file mobile web UI with PWA support
- `android/` — Lightweight Android companion app (Kotlin, ZXing QR scan, floating overlay)
- `verify_prototype.py` — Automated verification script (synthetic test strings only)

### License
**PolyForm Noncommercial License 1.0.0** with a **Free-Feature Integration Exception** — see [LICENSE](LICENSE):
- Free to use, modify, and share for any personal / noncommercial purpose.
- **No commercial repackaging / reselling** of this project as a paid or monetized wrapper.
- Commercial products may integrate this code **only if** the integrated `miinshare` feature is offered **permanently free of charge** to all users (no paywalls, VIP gates, or paid unlock limits) with attribution preserved.

---

<a id="中文"></a>
## 中文

**miinshare** 是一个零云端、纯局域网的 **多设备剪贴板（文本 / 截图 / 文件）同步与双向文件快传** 工具，支持 **电脑↔手机、手机↔手机、电脑↔电脑以及不限设备类型的多台自由组合同步**——包含零依赖 Windows 托盘端、免装网页端与轻量安卓伴生端（可做主机也可加入他人），提供手机端确认防误连、可拖动悬浮球以及**可选的蓝牙近场密钥握手**（免 Root、免 ADB）。

### 核心功能
1. **Windows 电脑端（`miinshare-v*.exe` / 纯 Python 3 标准库）**
   - **文本 / 截图 / 文件剪贴板全同步**：电脑复制文本、`Win+Shift+S` 截图（纯标准库无损编码 PNG）或在资源管理器 `Ctrl+C` 复制文件（`CF_HDROP`），自动推送到手机端一键复制或保存。
   - **双向局域网文件快传**：电脑端可直接选择文件发给手机（64 KB 流式下载不占内存）；手机端也可批量上传图片/文件到电脑 `下载\miinshare\` 目录（默认单文件上限 200 MB，防重名、防路径穿越）。
   - **系统托盘常驻**：关闭二维码窗口自动最小化到右下角托盘继续运行；单击托盘图标随时唤出，右键支持发送文件、打开接收文件夹、暂停监听、复制地址、清空历史、彻底退出。
   - **局域网自动发现与本机身份展示**：通过 UDP `45876` 广播不含明文令牌的发现信标（含 IP/端口、电脑主机名与硬件型号、令牌短指纹），并在电脑窗口顶部显式展示本机名称与型号，便于手机端逐字核对。
   - **可选「记住配对令牌」**：默认每次启动生成随机一次性令牌（无/错令牌一律返回 `403`）；勾选「记住配对令牌」后重启免重扫码，**剪贴板正文永不落盘**。
   - **实时同步与互传记录面板（100 条）**：电脑桌面窗口右侧内置最近 100 条剪贴板文本与 100 条文件/截图互传记录，支持一键重写入剪贴板或定位文件（仅内存保存，退出清空）。
   - **随机高位空闲端口 & 可选 4 位加入密码**：默认自动在 `20000–59999` 挑选当前未被占用的随机端口（自动避开 `8000`/`8080` 等常用端口）。PC 主机与安卓主机均支持可选开启 4 位随机数字加入密码——同一设备**连续输错 5 次直接拒绝连接**，需主机点击「换新密码」后方可重新接入。
   - **电脑多设备主机与自由组网**：Windows 默认即为 **多设备同步主机**（可同时接入多台手机、多台电脑与浏览器），也可点击 **「加入其他电脑/手机…」** 加入另一台电脑或安卓主机（按设备 ID 精准防回声）。
   - **可选蓝牙近场安全握手**：具备蓝牙的电脑可开启 **「蓝牙安全握手」**，通过近场加密蓝牙传输局域网端口与一次性密钥，握手后再走高速 Wi-Fi 传输（无蓝牙电脑自动禁用该按钮，不影响正常使用）。
   - **PWA + 系统分享（Web Share Target）**：手机浏览器可「添加到主屏幕」，并在其他 App 中通过系统「分享」发送文本到电脑。
2. **安卓轻量伴生 App（`android/`，`miinshare-android-v*.apk`）**
   - **手机主机模式（手机↔手机 / 多台同步）**：任意安卓手机点击 **「开启本机共享房间（做主机）」** 即可作为局域网主机并弹出二维码，另一台手机扫码或电脑加入即可多端同步。
   - **可选蓝牙接收密钥**：点击 **「蓝牙接收密钥(可选)」**，从系统已配对的手机或电脑通过近场蓝牙安全获取端口与密钥，核对弹窗确认后接入局域网（按需申请蓝牙权限，不点不弹）。
   - **悬浮窗快捷球（强烈推荐开启）**：显示在其他应用顶层的可拖动迷你悬浮胶囊。电脑复制文本、截图或文件时自动展开 6 秒，直接点 **「复制」** 写入手机剪贴板或点 **「保存」** 存入 `Downloads/miinshare/`，点 **「发电脑」** 秒传手机剪贴板，全程无需切回本应用！
   - **内置扫码连接、手机端确认（防误连）与防回声**：点 **「扫码连接电脑」** 直接扫码配对；局域网自动发现已配对电脑时，由私人的手机端弹出确认窗口展示电脑主机名、型号与局域网地址，经用户核对点击「确认连接」后才建立同步，并在 App 顶部实时展示当前连接设备；手机发到电脑的文本带双端防回声，绝不会再弹回手机。
   - **同步与互传记录（最近 100 条）**：App 内直接查看最近 100 条剪贴板同步记录与 100 条文件/截图互传记录，支持一键复制、重发到电脑或保存到手机。
   - **通知栏一键复制/保存、快捷磁贴 & 系统分享**：支持通知栏快捷操作、下拉控制中心「发剪贴板到电脑」磁贴，以及在任意 App / 相册中选中文本、单张或多张图片/文件点 **「分享 → 发送到电脑 (miinshare)」**。

### 如何操作（三步上手）

#### 第一步：启动 Windows 电脑端
1. 从 [Releases](https://github.com/AODRAS/miinshare/releases) 下载最新版 `miinshare-v*.exe` 并双击运行（也可在安装 Python 3.10+ 的电脑上直接运行 `python gui_app.py` 或命令行版 `python server.py`）。
2. 如希望电脑重启后手机能自动发现并弹窗确认重连，建议勾选左侧的 **「记住配对令牌（重启自动重连）」**。
3. 留意窗口左上角蓝色条显示的 **「本机设备」** 名称与型号（例如 `DESKTOP-N5L2PSS (TIMI A7R)`），后续手机确认连接时用于核对身份。
4. 点窗口右上角 `×` 或「隐藏到托盘」即可缩入右下角系统托盘后台运行；需要彻底关闭时在窗口或托盘右键点 **「停止服务并退出」**。

#### 第二步：连接手机（确保与电脑在同一 Wi-Fi）
- **方式 A：安装安卓伴生 App（日常主力强烈推荐）**
  1. 从 [Releases](https://github.com/AODRAS/miinshare/releases) 下载安装最新版 `miinshare-android-v*.apk`。
  2. 打开 `miinshare`，允许通知权限，点击 **「扫码连接电脑」** 扫描电脑窗口上的二维码即完成配对。
  3. **强烈推荐开启「悬浮窗快捷球」**：点击 App 内的 **「授权并开启悬浮窗快捷球」**，在系统设置中勾选允许「显示在其他应用上层」后返回开启。开启后悬浮球常驻屏幕侧边可自由拖动，日常互传几乎完全不用切回 App！
- **方式 B：免安装手机网页 / PWA（临时使用）**
  - 直接用手机相机或浏览器扫描电脑二维码即可打开单文件网页端，无需安装任何 App。

#### 第三步：日常使用速查
| 场景 | 操作方式 |
| --- | --- |
| **电脑 → 手机传文本** | 电脑 `Ctrl+C` 复制文本 → 手机悬浮球自动展开 6 秒 → 点 **「复制」** 直接进手机剪贴板（也可点通知栏复制）。 |
| **电脑 → 手机传截图 / 文件** | 电脑 `Win+Shift+S` 截图、资源管理器 `Ctrl+C` 复制文件，或点电脑窗口 **「发送文件到手机…」** → 手机悬浮球自动展开 → 点 **「保存」** 自动存入手机 `Downloads/miinshare/`。 |
| **手机 → 电脑传文本** | 手机复制文本后，点悬浮球 **「发电脑」**；或下拉控制中心点 **「发剪贴板到电脑」** 磁贴；或在任意 App 选中文本点 **「分享 → 发送到电脑 (miinshare)」**。 |
| **手机 → 电脑传照片 / 文件** | 相册勾选单张/多张图片或文件管理选任意文件 → 点 **「分享 → 发送到电脑 (miinshare)」**；或在 App/网页中点「选文件/图片上传」。文件自动保存到电脑 `下载\miinshare\`。 |
| **电脑重启后重连** | 电脑重新启动 `miinshare` 后，手机自动发现并弹出确认窗口显示电脑主机名与型号 → 核对确认是自己的电脑 → 点 **「确认连接」** 即可。 |
| **电脑复制密码等敏感内容** | 在电脑窗口或托盘右键点 **「暂停监听」**；随时可点 **「清空记录」** 清除内存历史。 |

#### 常用命令行参数（`server.py` 与 `gui_app.py` 均支持）
```powershell
--port 0                   # 监听端口（默认 0，在 20000-59999 自动选空闲随机端口）
--join-pin                 # 启用 4 位随机数字加入密码（错 5 次拒绝该设备，需换新密码）
--host 192.168.1.100       # 手动指定局域网 IP
--max-bytes 1048576        # 单条文本上限（UTF-8 字节，默认 1 MB）
--max-file-bytes 209715200 # 单文件上限（字节，默认 200 MB）
--download-dir PATH        # 手机上传文件的电脑保存目录（默认 ~/Downloads/miinshare）
--poll-interval 1.0        # 电脑剪贴板轮询间隔（秒，默认 1.0）
--remember-token           # 启用固定配对令牌（默认关闭）
```

### Windows 防火墙放行说明
本程序**不会**自动修改防火墙。如同一 Wi-Fi 下手机连不上，请将电脑网络设为 **专用网络**，并在 Windows Defender 防火墙放行 `miinshare-v*.exe` / `python.exe` 或 TCP `8765` 端口：
```powershell
New-NetFirewallRule -DisplayName "miinshare-8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
```

### 目录结构
- `server.py`：本地 HTTP/SSE 服务端、令牌鉴权、UDP `45876` 发现广播、PWA 与 `/share`、流式文件接口
- `gui_app.py`：桌面二维码弹窗、100 条同步记录面板与系统托盘入口（`tkinter`）
- `tray_win.py`：零依赖 Windows 系统托盘模块（`ctypes` `Shell_NotifyIconW`）
- `clipboard_win.py`：Windows 剪贴板文本/截图/文件读写（`ctypes`）
- `qrcode_ansi.py`：纯 Python 标准库 QR Code 生成与终端渲染
- `index.html`：单文件竖屏中文移动端页面（含 PWA）
- `android/`：轻量安卓伴生 App 源码（Kotlin、ZXing 扫码、悬浮窗快捷球）
- `verify_prototype.py`：自动化验收脚本（仅使用合成测试文本）

### 开源协议
采用 **PolyForm Noncommercial License 1.0.0 + 集成功能免费开放例外条款**，详见 [LICENSE](LICENSE)：
- 个人与非商业用途可自由使用、修改、分发；
- **禁止套壳商用**：不得将本项目单独或换皮套壳用于商业售卖或变现；
- **商业项目集成条件**：若商业产品集成了本项目代码，必须将所集成的 `miinshare` 相关功能对所有用户**单独永久免费开放**（不得设付费墙、会员限制或变相收费），并保留原作者署名与仓库链接。
