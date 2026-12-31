package com.miinshare.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.integration.android.IntentIntegrator
import com.journeyapps.barcodescanner.BarcodeEncoder
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var connectedDeviceView: TextView
    private lateinit var urlInput: EditText
    private lateinit var nearbyContainer: LinearLayout
    private lateinit var pcClipView: TextView
    private lateinit var pcMetaView: TextView
    private lateinit var copyPcBtn: Button
    private lateinit var manualInput: EditText
    private lateinit var floatingToggleBtn: Button
    private lateinit var floatingStatusView: TextView
    private lateinit var latestFileView: TextView
    private lateinit var saveFileBtn: Button
    private lateinit var tabTextBtn: Button
    private lateinit var tabFileBtn: Button
    private lateinit var recordsContainer: LinearLayout
    private lateinit var phoneHostBtn: Button
    private lateinit var phoneHostPinBtn: Button
    private lateinit var phoneHostInfoView: TextView
    private lateinit var phoneHostQrView: ImageView
    private lateinit var btPairBtn: Button

    private var activeTab: String = "text" // "text" | "files"
    private var lastRenderedVersion: Int = -1
    private var lastRenderedTab: String = ""
    private var confirmDialog: AlertDialog? = null
    private var shownConfirmKey: String? = null

    companion object {
        private const val REQ_PICK_FILES = 202
        private const val REQ_BT_CONNECT = 203
        private const val REPO_URL = "https://github.com/AODRAS/miinshare"
    }

    private val stateListener: () -> Unit = {
        runOnUiThread { renderState() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContentView(buildUi())

        LanDiscoveryListener.start(this)
        ConfigStore.load(this)?.let { cfg ->
            urlInput.setText(cfg.fullUrl)
            // 已在运行的同步服务直接同步展示；未运行时等待局域网发现弹窗确认或用户手动点击连接，防止误连公共电脑
            if (SyncState.status == SyncState.Status.CONNECTED) {
                refreshFromServer(cfg)
            }
        }
        renderState()
    }

    override fun onStart() {
        super.onStart()
        SyncState.isMainActivityForeground = true
        LanDiscoveryListener.start(this)
        SyncState.addListener(stateListener)
        renderState()
        maybeShowConfirmationDialog()
    }

    override fun onStop() {
        SyncState.isMainActivityForeground = false
        SyncState.removeListener(stateListener)
        super.onStop()
    }

    override fun onDestroy() {
        confirmDialog?.dismiss()
        confirmDialog = null
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun roundedBg(fillColor: Int, strokeColor: Int = 0, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(1), strokeColor)
        }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(Color.WHITE, Color.parseColor("#E2E8F0"), 14)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    private fun primaryBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 10)
        setOnClickListener { onClick() }
    }

    private fun secondaryBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#1E293B"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#CBD5E1"), 10)
        setOnClickListener { onClick() }
    }

    private fun smallBtn(label: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(10), 0, dp(10), 0)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        if (primary) {
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 8)
        } else {
            setTextColor(Color.parseColor("#334155"))
            background = roundedBg(Color.WHITE, Color.parseColor("#CBD5E1"), 8)
        }
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F4F6F9"))
            clipToPadding = false
        }
        val basePadH = dp(14)
        val basePadTop = dp(16)
        val basePadBottom = dp(28)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, basePadTop, basePadH, basePadBottom)
        }
        // 适配 Android 15 强制 Edge-to-Edge：不隐藏状态栏，精准叠加状态栏/挖孔屏/导航栏安全距离
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            root.setPadding(
                basePadH + bars.left,
                basePadTop + bars.top,
                basePadH + bars.right,
                basePadBottom + bars.bottom,
            )
            insets
        }

        // 顶部标题与状态
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.5.1"
        } catch (_: Exception) {
            "0.5.1"
        }
        header.addView(TextView(this).apply {
            text = "miinshare v$versionName"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusView = TextView(this).apply {
            text = "未配对"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.WHITE, Color.parseColor("#E2E8F0"), 20)
        }
        header.addView(statusView)
        root.addView(header)

        // 当前连接设备信息条（显式展示电脑主机名与型号，便于核对）
        connectedDeviceView = TextView(this).apply {
            text = "当前连接设备：未连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#475569"))
            background = roundedBg(Color.parseColor("#FFFFFF"), Color.parseColor("#CBD5E1"), 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(connectedDeviceView)

        // 可点击跳转的 GitHub 开源仓库链接
        root.addView(TextView(this).apply {
            text = "GitHub 开源仓库：github.com/AODRAS/miinshare"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#2563EB"))
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            setPadding(dp(2), 0, dp(2), dp(10))
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "无法打开浏览器，请手动访问 $REPO_URL", Toast.LENGTH_LONG).show()
                }
            }
        })

        // 卡片 1：扫码配对 & 局域网自动发现（手机端确认连接）
        val pairCard = card()
        pairCard.addView(TextView(this).apply {
            text = "1. 连接电脑（扫码 / 自动发现并确认）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
            setPadding(0, 0, 0, dp(6))
        })
        nearbyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        pairCard.addView(nearbyContainer)

        val scanAndBtRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        scanAndBtRow.addView(primaryBtn("扫码连接设备") { onStartQrScan() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1.2f).apply { marginEnd = dp(8) }
        })
        btPairBtn = secondaryBtn("蓝牙接收密钥(可选)") { onBluetoothPairClick() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        scanAndBtRow.addView(btPairBtn)
        pairCard.addView(scanAndBtRow)

        urlInput = EditText(this).apply {
            hint = "或手动粘贴电脑地址 http://192.168.x.x:8765/?token=..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#CBD5E1"), 10)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        pairCard.addView(urlInput)

        val pairBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pairBtns.addView(secondaryBtn("使用输入框地址连接") { onSaveAndConnect() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1.5f).apply { marginEnd = dp(8) }
        })
        pairBtns.addView(secondaryBtn("断开") { onDisconnect() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 0.7f)
        })
        pairCard.addView(pairBtns)
        root.addView(pairCard)

        // 卡片 1.2：手机作为主机（手机↔手机 / 多台设备自由组合）
        val hostCard = card()
        hostCard.addView(TextView(this).apply {
            text = "手机作为主机（手机↔手机 / 多台同步）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
        })
        phoneHostInfoView = TextView(this).apply {
            text = "开启后本机作为局域网主机，另一台手机扫码或电脑加入即可组成多设备同步房间。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(8))
        }
        hostCard.addView(phoneHostInfoView)
        phoneHostQrView = ImageView(this).apply {
            visibility = View.GONE
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        }
        hostCard.addView(phoneHostQrView)
        val hostBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        phoneHostBtn = secondaryBtn("开启本机共享房间（做主机）") { onTogglePhoneHost() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1.3f).apply { marginEnd = dp(8) }
        }
        phoneHostPinBtn = secondaryBtn("4位密码(关)") { onToggleOrRotatePhonePin() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 0.9f)
        }
        hostBtns.addView(phoneHostBtn)
        hostBtns.addView(phoneHostPinBtn)
        hostCard.addView(hostBtns)
        root.addView(hostCard)

        // 卡片 1.5：悬浮窗快捷球
        val floatCard = card()
        floatCard.addView(TextView(this).apply {
            text = "悬浮窗快捷球（推荐）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
        })
        floatingStatusView = TextView(this).apply {
            text = "开启后在任意 App 顶层显示迷你悬浮球：电脑一复制自动弹出「复制/保存」按钮，无需切回本应用。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(8))
        }
        floatCard.addView(floatingStatusView)
        floatingToggleBtn = primaryBtn("开启悬浮窗快捷球") { onToggleFloating() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            )
        }
        floatCard.addView(floatingToggleBtn)
        root.addView(floatCard)

        // 卡片 2：电脑当前剪贴板
        val pcCard = card()
        pcCard.addView(TextView(this).apply {
            text = "2. 电脑当前剪贴板"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
        })
        pcMetaView = TextView(this).apply {
            text = "等待同步"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(2), 0, dp(8))
        }
        pcCard.addView(pcMetaView)
        pcClipView = TextView(this).apply {
            text = "暂无剪贴板文本"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1E293B"))
            setTextIsSelectable(true)
            minLines = 2
            maxLines = 6
            background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#E2E8F0"), 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        pcCard.addView(pcClipView)
        val pcBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyPcBtn = primaryBtn("一键复制到手机") { onCopyPcToPhone() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1.5f).apply { marginEnd = dp(8) }
        }
        pcBtns.addView(copyPcBtn)
        pcBtns.addView(secondaryBtn("刷新") {
            ConfigStore.load(this)?.let { refreshFromServer(it) }
                ?: Toast.makeText(this, "请先配对电脑", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 0.7f)
        })
        pcCard.addView(pcBtns)
        root.addView(pcCard)

        // 卡片 3：发送到电脑 & 文件互传
        val sendCard = card()
        sendCard.addView(TextView(this).apply {
            text = "3. 发送文本 / 文件到电脑"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
            setPadding(0, 0, 0, dp(8))
        })
        val quickSendBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        quickSendBtns.addView(primaryBtn("发手机剪贴板") { onSendPhoneClipboard() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
        })
        quickSendBtns.addView(secondaryBtn("选文件/图片上传") { onPickFilesToUpload() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        })
        sendCard.addView(quickSendBtns)

        manualInput = EditText(this).apply {
            hint = "或在此输入文本手动发送到电脑…"
            minLines = 2
            maxLines = 4
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#CBD5E1"), 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        sendCard.addView(manualInput)
        sendCard.addView(secondaryBtn("发送输入框文本") {
            val txt = manualInput.text?.toString() ?: ""
            if (txt.isEmpty()) {
                Toast.makeText(this, "请先输入文本", Toast.LENGTH_SHORT).show()
            } else {
                sendTextAsync(txt, clearInput = true)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
        })

        latestFileView = TextView(this).apply {
            text = "电脑端暂无共享文件或截图"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(10), 0, dp(6))
        }
        sendCard.addView(latestFileView)
        saveFileBtn = secondaryBtn("保存电脑最新文件 / 截图") { onSaveLatestFile() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
        }
        sendCard.addView(saveFileBtn)
        root.addView(sendCard)

        // 卡片 4：同步与互传记录（最近 100 条）
        val histCard = card()
        histCard.addView(TextView(this).apply {
            text = "4. 同步与互传记录（最近 100 条 · 仅内存）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#18202C"))
            setPadding(0, 0, 0, dp(8))
        })
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        tabTextBtn = smallBtn("剪贴板记录 (0)", true) {
            activeTab = "text"
            renderRecords(force = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(8) }
        }
        tabFileBtn = smallBtn("文件/截图互传 (0)", false) {
            activeTab = "files"
            renderRecords(force = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
        }
        tabRow.addView(tabTextBtn)
        tabRow.addView(tabFileBtn)
        histCard.addView(tabRow)

        recordsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        histCard.addView(recordsContainer)
        root.addView(histCard)

        scroll.addView(root)
        return scroll
    }

    private fun onStartQrScan() {
        IntentIntegrator(this).apply {
            setCaptureActivity(PortraitCaptureActivity::class.java)
            setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            setPrompt("将电脑端 miinshare 二维码放入框内")
            setBeepEnabled(false)
            setOrientationLocked(true)
            initiateScan()
        }
    }

    private fun onSaveAndConnect() {
        val cfg = ConfigStore.parsePairingUrl(urlInput.text?.toString() ?: "")
        if (cfg == null) {
            Toast.makeText(this, "地址格式不正确，请扫码或粘贴含 ?token=... 的完整地址", Toast.LENGTH_LONG).show()
            return
        }
        applyNewPairing(cfg)
    }

    private fun showPinInputDialog(cfg: ServerConfig, reason: String) {
        val pinInput = EditText(this).apply {
            hint = "请输入主机屏幕上的 4 位数字密码"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("需要 4 位加入密码")
            .setMessage("$reason\n（连续输错 5 次将被拒绝连接，需主机换新密码）")
            .setView(pinInput)
            .setCancelable(false)
            .setPositiveButton("验证并连接") { dlg, _ ->
                val pin = pinInput.text?.toString()?.trim().orEmpty()
                dlg.dismiss()
                if (pin.length != 4) {
                    Toast.makeText(this, "请输入 4 位数字密码", Toast.LENGTH_SHORT).show()
                    showPinInputDialog(cfg, "密码必须为 4 位数字")
                    return@setPositiveButton
                }
                Thread {
                    val res = MiinShareApi.verifyPin(cfg, pin)
                    runOnUiThread {
                        when (res) {
                            is ApiResult.Success -> {
                                val updated = cfg.copy(joinPin = pin)
                                ConfigStore.save(this, updated)
                                SyncState.updateSnapshot(res.data)
                                ClipboardSyncService.start(this)
                                Toast.makeText(this, "密码验证通过，已连接", Toast.LENGTH_SHORT).show()
                            }
                            is ApiResult.PinError -> {
                                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                                if (!res.blocked) {
                                    showPinInputDialog(cfg, res.message)
                                }
                            }
                            is ApiResult.AuthError -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                            is ApiResult.Error -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyNewPairing(cfg: ServerConfig) {
        ConfigStore.save(this, cfg)
        urlInput.setText(cfg.fullUrl)
        ClipboardSyncService.start(this)
        refreshFromServer(cfg)
        Toast.makeText(this, "配对成功，已开启局域网实时同步", Toast.LENGTH_SHORT).show()
    }

    private fun onDisconnect() {
        ConfigStore.setFloatingEnabled(this, false)
        ClipboardSyncService.stop(this)
        ConfigStore.clear(this)
        SyncState.updateSnapshot(null)
        urlInput.setText("")
        Toast.makeText(this, "已断开并清除配对信息", Toast.LENGTH_SHORT).show()
        renderState()
    }

    private fun onToggleFloating() {
        val currentlyEnabled = ConfigStore.isFloatingEnabled(this)
        if (currentlyEnabled) {
            ConfigStore.setFloatingEnabled(this, false)
            if (ConfigStore.load(this) != null) {
                ClipboardSyncService.syncFloating(this)
            }
            Toast.makeText(this, "已关闭悬浮窗", Toast.LENGTH_SHORT).show()
            renderState()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予「显示在其他应用上层」悬浮窗权限", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
            return
        }

        if (ConfigStore.load(this) == null) {
            Toast.makeText(this, "请先配对电脑后再开启悬浮窗", Toast.LENGTH_SHORT).show()
            return
        }

        ConfigStore.setFloatingEnabled(this, true)
        ClipboardSyncService.syncFloating(this)
        Toast.makeText(this, "悬浮窗已开启，可自由拖动", Toast.LENGTH_SHORT).show()
        renderState()
    }

    private fun onSaveLatestFile() {
        val entry = SyncState.latestSnapshot?.latestFile
        if (entry == null) {
            Toast.makeText(this, "暂无可保存的文件或截图", Toast.LENGTH_SHORT).show()
            return
        }
        downloadFileAsync(entry)
    }

    private fun downloadFileAsync(entry: SharedFileEntry) {
        val cfg = ConfigStore.load(this)
        if (cfg == null) {
            Toast.makeText(this, "请先配对电脑", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在保存：${entry.name}…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        Thread {
            val res = MiinShareApi.downloadFileToDownloads(appCtx, cfg, entry)
            runOnUiThread {
                when (res) {
                    is ApiResult.Success -> Toast.makeText(this, "已保存到 ${res.data}", Toast.LENGTH_LONG).show()
                    is ApiResult.AuthError -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                    is ApiResult.PinError -> showPinInputDialog(cfg, res.message)
                    is ApiResult.Error -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun onPickFilesToUpload() {
        if (ConfigStore.load(this) == null) {
            Toast.makeText(this, "请先配对电脑", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, REQ_PICK_FILES)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val scanResult = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scanResult != null) {
            val contents = scanResult.contents
            if (!contents.isNullOrEmpty()) {
                val cfg = ConfigStore.parsePairingUrl(contents)
                if (cfg != null) {
                    applyNewPairing(cfg)
                } else {
                    Toast.makeText(this, "未识别到有效的 miinshare 配对二维码", Toast.LENGTH_LONG).show()
                }
            }
            return
        }

        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILES || resultCode != RESULT_OK || data == null) return
        val cfg = ConfigStore.load(this) ?: return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return

        Toast.makeText(this, "正在上传 ${uris.size} 个文件到电脑…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        Thread {
            var ok = 0
            var lastErr = ""
            for (uri in uris) {
                when (val res = MiinShareApi.uploadFile(appCtx, cfg, uri)) {
                    is ApiResult.Success -> ok++
                    is ApiResult.AuthError -> {
                        lastErr = res.message
                        break
                    }
                    is ApiResult.PinError -> {
                        lastErr = res.message
                        break
                    }
                    is ApiResult.Error -> lastErr = res.message
                }
            }
            runOnUiThread {
                val msg = if (ok > 0 && lastErr.isEmpty()) {
                    "已发送 $ok 个文件到电脑接收目录"
                } else if (ok > 0) {
                    "已发送 $ok 个文件，部分失败：$lastErr"
                } else {
                    lastErr.ifEmpty { "上传失败" }
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun copyTextToPhone(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("miinshare", text))
        Toast.makeText(this, "已复制到手机剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun onCopyPcToPhone() {
        val text = SyncState.latestSnapshot?.current?.text
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "暂无可复制的内容", Toast.LENGTH_SHORT).show()
            return
        }
        copyTextToPhone(text)
    }

    private fun onSendPhoneClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()
        } else {
            null
        }
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "手机剪贴板为空或非文本", Toast.LENGTH_SHORT).show()
            return
        }
        sendTextAsync(text, clearInput = false)
    }

    private fun onToggleOrRotatePhonePin() {
        if (!PhoneHostServer.isRunning) {
            Toast.makeText(this, "请先开启本机共享房间，再启用或更换 4 位加入密码", Toast.LENGTH_SHORT).show()
            return
        }
        val cur = PhoneHostServer.joinPin
        if (cur == null) {
            val np = PhoneHostServer.generatePin()
            PhoneHostServer.setJoinPin(np)
            Toast.makeText(this, "已启用 4 位加入密码：$np（错 5 次锁定该设备）", Toast.LENGTH_LONG).show()
            renderState()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("当前 4 位加入密码：$cur")
            .setMessage("错误达 5 次的设备会被拒绝连接，换新密码后自动解封。")
            .setPositiveButton("换新密码") { d, _ ->
                d.dismiss()
                val np = PhoneHostServer.generatePin()
                PhoneHostServer.setJoinPin(np)
                Toast.makeText(this, "已更换新密码：$np（已解封旧锁定设备）", Toast.LENGTH_LONG).show()
                renderState()
            }
            .setNeutralButton("关闭密码") { d, _ ->
                d.dismiss()
                PhoneHostServer.setJoinPin(null)
                Toast.makeText(this, "已关闭 4 位加入密码", Toast.LENGTH_SHORT).show()
                renderState()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun onTogglePhoneHost() {
        if (PhoneHostServer.isRunning) {
            BluetoothHandshake.stopHostHandshake()
            PhoneHostServer.stop()
            Toast.makeText(this, "已停止手机主机房间", Toast.LENGTH_SHORT).show()
            renderState()
            return
        }
        val (ok, msg) = PhoneHostServer.start(this)
        if (!ok) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        // 如已开启蓝牙且有权限，自动附带开启可选蓝牙安全握手
        if (hasBluetoothConnectPermission() && BluetoothHandshake.isAvailable(this)) {
            BluetoothHandshake.startHostHandshake(
                this,
                payloadProvider = {
                    JSONObject()
                        .put("app", "miinshare")
                        .put("url", PhoneHostServer.hostUrl)
                        .put(
                            "pc_info",
                            JSONObject()
                                .put("hostname", Build.MODEL ?: "Android")
                                .put("model", Build.MANUFACTURER ?: "")
                                .put("display_name", PhoneHostServer.deviceDisplayName),
                        )
                        .put("device_type", "android")
                },
                onDelivered = { dev ->
                    runOnUiThread {
                        Toast.makeText(this, "已通过蓝牙向 $dev 发送配对密钥", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        Toast.makeText(this, "手机共享房间已开启，其他手机扫码即可加入", Toast.LENGTH_SHORT).show()
        renderState()
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun onBluetoothPairClick() {
        if (!hasBluetoothConnectPermission()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT_CONNECT)
                Toast.makeText(this, "请授予蓝牙连接权限后再点一次「蓝牙接收密钥」", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (!BluetoothHandshake.isAvailable(this)) {
            Toast.makeText(this, "请先打开手机蓝牙（如对端电脑无蓝牙，请使用扫码连接）", Toast.LENGTH_LONG).show()
            return
        }
        val paired = BluetoothHandshake.listPairedDevices(this)
        if (paired.isEmpty()) {
            Toast.makeText(this, "未找到已配对的蓝牙设备，请先在系统蓝牙设置中配对", Toast.LENGTH_LONG).show()
            return
        }
        val labels = paired.map { dev ->
            val name = try { dev.name } catch (_: SecurityException) { null }
            "${name ?: dev.address} (${dev.address})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择已配对蓝牙设备获取密钥")
            .setItems(labels) { dlg, which ->
                dlg.dismiss()
                val dev = paired[which]
                Toast.makeText(this, "正在通过蓝牙安全握手获取端口与密钥…", Toast.LENGTH_SHORT).show()
                Thread {
                    val (ok, obj) = BluetoothHandshake.fetchPairingFromDevice(dev)
                    runOnUiThread {
                        if (!ok || obj == null) {
                            Toast.makeText(
                                this,
                                "蓝牙握手失败：请确认对端已开启「蓝牙安全握手」且距离较近",
                                Toast.LENGTH_LONG,
                            ).show()
                            return@runOnUiThread
                        }
                        val gotUrl = obj.optString("url", "")
                        val cfg = ConfigStore.parsePairingUrl(gotUrl)
                        if (cfg == null) {
                            Toast.makeText(this, "蓝牙返回的配对地址无效", Toast.LENGTH_LONG).show()
                            return@runOnUiThread
                        }
                        val info = obj.optJSONObject("pc_info")
                        val devName = info?.optString("display_name")?.takeIf { it.isNotEmpty() }
                            ?: try { dev.name } catch (_: SecurityException) { null }
                            ?: cfg.baseUrl
                        AlertDialog.Builder(this)
                            .setTitle("蓝牙安全握手成功，确认连接？")
                            .setMessage("对端设备：$devName\n局域网地址：${cfg.baseUrl}\n\n确认通过局域网连接到该设备？")
                            .setPositiveButton("确认连接") { d, _ ->
                                d.dismiss()
                                applyNewPairing(cfg)
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendTextAsync(text: String, clearInput: Boolean) {
        if (PhoneHostServer.isRunning) {
            PhoneHostServer.publishLocalText(text)
            if (clearInput) manualInput.setText("")
            Toast.makeText(this, "已广播到本机同步房间", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = ConfigStore.load(this)
        if (cfg == null) {
            Toast.makeText(this, "请先连接设备或开启本机主机", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val res = MiinShareApi.sendText(cfg, text)
            runOnUiThread {
                when (res) {
                    is ApiResult.Success -> {
                        SyncState.updateSnapshot(res.data)
                        if (clearInput) manualInput.setText("")
                        Toast.makeText(this, "已发送到电脑剪贴板", Toast.LENGTH_SHORT).show()
                    }
                    is ApiResult.AuthError -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                    is ApiResult.PinError -> showPinInputDialog(cfg, res.message)
                    is ApiResult.Error -> Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun refreshFromServer(cfg: ServerConfig) {
        Thread {
            val res = MiinShareApi.fetchState(cfg)
            runOnUiThread {
                when (res) {
                    is ApiResult.Success -> SyncState.updateSnapshot(res.data)
                    is ApiResult.AuthError -> SyncState.updateStatus(SyncState.Status.AUTH_ERROR)
                    is ApiResult.PinError -> {
                        ClipboardSyncService.stop(this)
                        if (res.blocked) {
                            Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                        } else {
                            showPinInputDialog(cfg, res.message)
                        }
                    }
                    is ApiResult.Error -> {}
                }
            }
        }.start()
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
        return "%.2f MB".format(bytes / (1024.0 * 1024.0))
    }

    private fun renderState() {
        val savedCfg = ConfigStore.load(this)
        if (savedCfg != null && urlInput.text.toString() != savedCfg.fullUrl && !urlInput.hasFocus()) {
            urlInput.setText(savedCfg.fullUrl)
        }

        val (label, color) = when (SyncState.status) {
            SyncState.Status.CONNECTED -> "● 已连接" to Color.parseColor("#16A34A")
            SyncState.Status.CONNECTING -> "● 连接中…" to Color.parseColor("#D97706")
            SyncState.Status.AUTH_ERROR -> "● 令牌失效" to Color.parseColor("#DC2626")
            SyncState.Status.STOPPED -> (if (savedCfg == null) "未配对" else "待确认连接") to Color.parseColor("#64748B")
        }
        statusView.text = label
        statusView.setTextColor(color)

        val pcInfo = SyncState.latestSnapshot?.pcInfo
        val peerCount = SyncState.latestSnapshot?.peerCount ?: 1
        if (PhoneHostServer.isRunning) {
            connectedDeviceView.text = "本机主机运行中：${PhoneHostServer.deviceDisplayName} · 房间在线 ${peerCount} 台"
            connectedDeviceView.setTextColor(Color.parseColor("#1D4ED8"))
            connectedDeviceView.background = roundedBg(Color.parseColor("#DBEAFE"), Color.parseColor("#93C5FD"), 10)
            phoneHostBtn.text = "停止本机共享房间"
            phoneHostBtn.background = roundedBg(Color.parseColor("#FEE2E2"), radiusDp = 10)
            phoneHostBtn.setTextColor(Color.parseColor("#B91C1C"))
            val curPin = PhoneHostServer.joinPin
            phoneHostPinBtn.text = if (curPin != null) "密码:$curPin" else "启用4位密码"
            phoneHostPinBtn.setTextColor(if (curPin != null) Color.parseColor("#DC2626") else Color.parseColor("#1E293B"))
            val pinLine = if (curPin != null) "\n4位加入密码：$curPin（错 5 次锁定，点右侧按钮换新密码）" else ""
            phoneHostInfoView.text = "地址：${PhoneHostServer.hostUrl}$pinLine\n其他手机扫码、或电脑点击「加入其他电脑/手机」输入此地址即可同步。"
            try {
                val bmp = BarcodeEncoder().encodeBitmap(PhoneHostServer.hostUrl, BarcodeFormat.QR_CODE, 480, 480)
                phoneHostQrView.setImageBitmap(bmp)
                phoneHostQrView.visibility = View.VISIBLE
            } catch (_: Exception) {
            }
        } else {
            phoneHostBtn.text = "开启本机共享房间（做主机）"
            phoneHostBtn.background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#CBD5E1"), 10)
            phoneHostBtn.setTextColor(Color.parseColor("#1E293B"))
            phoneHostPinBtn.text = "4位密码(关)"
            phoneHostPinBtn.setTextColor(Color.parseColor("#64748B"))
            phoneHostInfoView.text = "开启后本机作为局域网主机，另一台手机扫码或电脑加入即可组成多设备同步房间。"
            phoneHostQrView.visibility = View.GONE

            if (SyncState.status == SyncState.Status.CONNECTED) {
                val devLabel = pcInfo?.displayName?.takeIf { it.isNotEmpty() } ?: "已配对设备"
                val ep = SyncState.connectedEndpoint.removePrefix("http://").removePrefix("https://")
                connectedDeviceView.text = "当前连接设备：$devLabel" +
                    (if (ep.isNotEmpty()) " ($ep)" else "") +
                    " · 在线 ${peerCount} 台"
                connectedDeviceView.setTextColor(Color.parseColor("#166534"))
                connectedDeviceView.background = roundedBg(Color.parseColor("#DCFCE7"), Color.parseColor("#86EFAC"), 10)
            } else if (SyncState.status == SyncState.Status.CONNECTING) {
                val ep = SyncState.connectedEndpoint.removePrefix("http://").removePrefix("https://")
                connectedDeviceView.text = "正在连接设备：${pcInfo?.displayName ?: ep.ifEmpty { "设备" }}…"
                connectedDeviceView.setTextColor(Color.parseColor("#92400E"))
                connectedDeviceView.background = roundedBg(Color.parseColor("#FEF3C7"), Color.parseColor("#FCD34D"), 10)
            } else {
                connectedDeviceView.text = "当前连接设备：未连接（发现设备后将由本机弹窗确认）"
                connectedDeviceView.setTextColor(Color.parseColor("#475569"))
                connectedDeviceView.background = roundedBg(Color.WHITE, Color.parseColor("#CBD5E1"), 10)
            }
        }

        renderNearbyPcs(savedCfg)
        maybeShowConfirmationDialog()

        val cur = SyncState.latestSnapshot?.current
        if (cur != null && cur.text.isNotEmpty()) {
            pcClipView.text = cur.text
            val src = if (cur.source == "phone") "来自手机" else "来自电脑"
            pcMetaView.text = "$src · ${cur.timestamp} · ${formatSize(cur.sizeBytes.toLong())}"
            copyPcBtn.isEnabled = true
        } else {
            pcClipView.text = "暂无剪贴板文本"
            pcMetaView.text = "等待同步"
            copyPcBtn.isEnabled = false
        }

        val latestFile = SyncState.latestSnapshot?.latestFile
        if (latestFile != null) {
            val src = if (latestFile.source == "phone") "来自手机" else "来自电脑"
            val tag = if (latestFile.kind == "image") "图片" else "文件"
            latestFileView.text = "最新$tag（$src · ${latestFile.timestamp}）：${latestFile.name}（${formatSize(latestFile.sizeBytes)}）"
            saveFileBtn.isEnabled = true
        } else {
            latestFileView.text = "电脑端暂无共享文件或截图"
            saveFileBtn.isEnabled = false
        }

        val hasOverlayPerm = Settings.canDrawOverlays(this)
        val floatingOn = ConfigStore.isFloatingEnabled(this) && hasOverlayPerm
        if (floatingOn) {
            floatingToggleBtn.text = "关闭悬浮窗快捷球"
            floatingToggleBtn.background = roundedBg(Color.parseColor("#FEE2E2"), radiusDp = 10)
            floatingToggleBtn.setTextColor(Color.parseColor("#B91C1C"))
            floatingStatusView.text = "悬浮窗已开启：电脑复制新文本/文件时自动展开 6 秒提示「复制/保存」，可随时拖动。"
        } else if (!hasOverlayPerm) {
            floatingToggleBtn.text = "授权并开启悬浮窗快捷球"
            floatingToggleBtn.background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 10)
            floatingToggleBtn.setTextColor(Color.WHITE)
            floatingStatusView.text = "需授予一次「显示在其他应用上层」权限；开启后无需切回本 App，直接点悬浮窗复制或保存。"
        } else {
            floatingToggleBtn.text = "开启悬浮窗快捷球"
            floatingToggleBtn.background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 10)
            floatingToggleBtn.setTextColor(Color.WHITE)
            floatingStatusView.text = "已获悬浮窗权限，点击开启后即可在任意 App 顶层一键复制/保存/发送到电脑。"
        }

        renderRecords(force = false)
    }

    private fun renderRecords(force: Boolean) {
        val snap = SyncState.latestSnapshot
        val hist = snap?.history ?: emptyList()
        val files = snap?.files ?: emptyList()
        tabTextBtn.text = "剪贴板记录 (${hist.size})"
        tabFileBtn.text = "文件/截图 (${files.size})"

        if (activeTab == "text") {
            tabTextBtn.setTextColor(Color.WHITE)
            tabTextBtn.background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 8)
            tabFileBtn.setTextColor(Color.parseColor("#334155"))
            tabFileBtn.background = roundedBg(Color.parseColor("#F1F5F9"), Color.parseColor("#CBD5E1"), 8)
        } else {
            tabFileBtn.setTextColor(Color.WHITE)
            tabFileBtn.background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 8)
            tabTextBtn.setTextColor(Color.parseColor("#334155"))
            tabTextBtn.background = roundedBg(Color.parseColor("#F1F5F9"), Color.parseColor("#CBD5E1"), 8)
        }

        val ver = snap?.version ?: -1
        if (!force && ver == lastRenderedVersion && activeTab == lastRenderedTab) return
        lastRenderedVersion = ver
        lastRenderedTab = activeTab

        recordsContainer.removeAllViews()
        if (activeTab == "text") {
            if (hist.isEmpty()) {
                recordsContainer.addView(emptyHint("暂无剪贴板同步记录"))
                return
            }
            for (item in hist) {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#E2E8F0"), 10)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                }
                val src = if (item.source == "phone") "手机" else "电脑"
                box.addView(TextView(this).apply {
                    text = "[$src] ${item.timestamp} · ${formatSize(item.sizeBytes.toLong())}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor("#64748B"))
                })
                box.addView(TextView(this).apply {
                    text = item.text
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#1E293B"))
                    setPadding(0, dp(4), 0, dp(6))
                })
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(smallBtn("复制到手机", true) { copyTextToPhone(item.text) }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
                        .apply { marginEnd = dp(8) }
                })
                row.addView(smallBtn("发到电脑", false) { sendTextAsync(item.text, clearInput = false) }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
                })
                box.addView(row)
                recordsContainer.addView(box)
            }
        } else {
            if (files.isEmpty()) {
                recordsContainer.addView(emptyHint("暂无文件或截图互传记录"))
                return
            }
            for (f in files) {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#E2E8F0"), 10)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                }
                val src = if (f.source == "phone") "手机" else "电脑"
                val kind = if (f.kind == "image") "图片" else "文件"
                box.addView(TextView(this).apply {
                    text = "[$src·$kind] ${f.timestamp} · ${formatSize(f.sizeBytes)}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor("#64748B"))
                })
                box.addView(TextView(this).apply {
                    text = f.name
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#1E293B"))
                    setPadding(0, dp(4), 0, dp(6))
                })
                box.addView(smallBtn(if (f.kind == "image") "保存图片" else "下载文件", true) {
                    downloadFileAsync(f)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
                })
                recordsContainer.addView(box)
            }
        }
    }

    private fun renderNearbyPcs(savedCfg: ServerConfig?) {
        nearbyContainer.removeAllViews()
        val nearby = LanDiscoveryListener.getNearbyPcs()
        if (nearby.isEmpty()) {
            nearbyContainer.addView(TextView(this).apply {
                text = "局域网自动发现：等待电脑端启动服务（发现后将在此显示电脑名称/型号，并由手机确认连接）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#64748B"))
            })
            return
        }
        val savedFp = savedCfg?.let { LanDiscoveryListener.tokenFingerprint(it.token) }
        for (pc in nearby) {
            val matched = savedFp != null && savedFp == pc.tokenFp
            val isCurrent = SyncState.status == SyncState.Status.CONNECTED && SyncState.connectedEndpoint == pc.baseUrl
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(Color.parseColor("#F8FAFC"), Color.parseColor("#CBD5E1"), 10)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = pc.displayName
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#18202C"))
            })
            infoCol.addView(TextView(this).apply {
                val tag = when {
                    isCurrent -> "已连接"
                    matched -> "已配对 · 待确认"
                    else -> "新设备 · 需扫码配对"
                }
                text = "${pc.host}:${pc.port} · $tag"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (isCurrent) Color.parseColor("#16A34A") else Color.parseColor("#64748B"))
            })
            row.addView(infoCol)
            if (!isCurrent) {
                val btnLabel = if (matched) "确认连接" else "扫码"
                row.addView(smallBtn(btnLabel, matched) {
                    if (matched) {
                        LanDiscoveryListener.requestManualConfirmation(pc)
                        maybeShowConfirmationDialog()
                    } else {
                        onStartQrScan()
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
                })
            }
            nearbyContainer.addView(row)
        }
    }

    private fun maybeShowConfirmationDialog() {
        if (!SyncState.isMainActivityForeground || isFinishing) return
        val pc = SyncState.pendingConfirmation ?: return
        if (confirmDialog?.isShowing == true && shownConfirmKey == pc.identityKey) return

        confirmDialog?.dismiss()
        shownConfirmKey = pc.identityKey

        val modelLine = if (pc.model.isNotEmpty()) "\n设备型号：${pc.model}" else ""
        val msg = "电脑名称：${pc.hostname}$modelLine\n" +
            "局域网地址：${pc.host}:${pc.port}\n\n" +
            "安全提示：请核对电脑端窗口显示的「本机设备」名称，确认是您本人的电脑后再允许连接，防止误连公共电脑。"

        confirmDialog = AlertDialog.Builder(this)
            .setTitle("发现已配对电脑，是否连接？")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("确认连接") { dialog, _ ->
                dialog.dismiss()
                shownConfirmKey = null
                LanDiscoveryListener.confirmConnect(this, pc)
                ConfigStore.load(this)?.let { refreshFromServer(it) }
                Toast.makeText(this, "已确认连接：${pc.displayName}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("暂不连接") { dialog, _ ->
                dialog.dismiss()
                shownConfirmKey = null
                LanDiscoveryListener.dismissConfirmation(this, pc)
                Toast.makeText(this, "已暂不连接，可随时在附近设备列表手动连接", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(0, dp(14), 0, dp(14))
    }
}
