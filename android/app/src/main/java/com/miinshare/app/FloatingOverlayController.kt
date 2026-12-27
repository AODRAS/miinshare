package com.miinshare.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * 可拖动悬浮窗控制器：
 * - 收起态：迷你胶囊按钮，可自由拖动，不抢占输入焦点；
 * - 展开态：显示电脑最新剪贴板预览 + 「复制」一键写入手机剪贴板 + 「发电脑」秒传；
 * - 电脑端有新文本推送时自动短暂展开提示（6 秒后自动收起），无需切回主 App。
 */
class FloatingOverlayController(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var collapsedView: TextView? = null
    private var expandedView: LinearLayout? = null
    private var previewTextView: TextView? = null
    private var primaryActionBtn: TextView? = null
    private var hasUnreadPcClip = false
    private var pendingFileEntry: SharedFileEntry? = null
    private var isExpanded = false

    private val autoCollapseRunnable = Runnable {
        if (isExpanded) {
            setExpanded(false)
        }
    }

    fun isShowing(): Boolean = rootView != null

    fun show() {
        mainHandler.post {
            if (rootView != null) return@post
            if (!Settings.canDrawOverlays(context)) return@post

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(180)
            }

            val root = buildOverlayView(params)
            try {
                wm.addView(root, params)
                rootView = root
                layoutParams = params
                refreshPreview()
            } catch (_: Exception) {
                rootView = null
                layoutParams = null
            }
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(autoCollapseRunnable)
            val v = rootView ?: return@post
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
            rootView = null
            layoutParams = null
            collapsedView = null
            expandedView = null
            previewTextView = null
            primaryActionBtn = null
            pendingFileEntry = null
            isExpanded = false
        }
    }

    /** 电脑端有新剪贴板到达时调用：更新预览并自动展开 6 秒，方便用户直接点「复制」。 */
    fun onNewPcClipboard() {
        mainHandler.post {
            if (rootView == null) return@post
            pendingFileEntry = null
            hasUnreadPcClip = true
            refreshPreview()
            setExpanded(true)
            scheduleAutoCollapse(6000L)
        }
    }

    /** 电脑端有新文件或截图共享时调用：自动展开 6 秒提示「保存」。 */
    fun onNewPcFile(entry: SharedFileEntry) {
        mainHandler.post {
            if (rootView == null) return@post
            pendingFileEntry = entry
            hasUnreadPcClip = true
            refreshPreview()
            setExpanded(true)
            scheduleAutoCollapse(6000L)
        }
    }

    fun refreshPreview() {
        mainHandler.post {
            val file = pendingFileEntry
            if (file != null) {
                val tag = if (file.kind == "image") "[截图] " else "[文件] "
                val label = tag + file.name
                previewTextView?.text = if (label.length > 26) label.substring(0, 26) + "…" else label
                primaryActionBtn?.text = "保存"
                updateCollapsedStyle()
                return@post
            }
            val cur = SyncState.latestSnapshot?.current
            val preview = cur?.text?.replace("\n", " ")?.trim().orEmpty()
            previewTextView?.text = if (preview.isNotEmpty()) {
                if (preview.length > 26) preview.substring(0, 26) + "…" else preview
            } else {
                "电脑暂无文本"
            }
            primaryActionBtn?.text = "复制"
            updateCollapsedStyle()
        }
    }

    private fun updateCollapsedStyle() {
        val pill = collapsedView ?: return
        if (hasUnreadPcClip) {
            pill.text = if (pendingFileEntry != null) "● 保存" else "● 复制"
            pill.setTextColor(Color.WHITE)
            pill.background = roundedBg(Color.parseColor("#2563EB"), Color.WHITE, 20)
        } else {
            pill.text = "剪贴板"
            pill.setTextColor(Color.WHITE)
            pill.background = roundedBg(Color.parseColor("#CC1E293B"), Color.parseColor("#66FFFFFF"), 20)
        }
    }

    private fun setExpanded(expand: Boolean) {
        isExpanded = expand
        collapsedView?.visibility = if (expand) View.GONE else View.VISIBLE
        expandedView?.visibility = if (expand) View.VISIBLE else View.GONE
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (expand) {
            refreshPreview()
            scheduleAutoCollapse(8000L)
        }
    }

    private fun scheduleAutoCollapse(delayMs: Long) {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.postDelayed(autoCollapseRunnable, delayMs)
    }

    private fun buildOverlayView(params: WindowManager.LayoutParams): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // 收起态：迷你可拖动胶囊
        val pill = TextView(context).apply {
            text = "剪贴板"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dp(6).toFloat()
            background = roundedBg(Color.parseColor("#CC1E293B"), Color.parseColor("#66FFFFFF"), 20)
        }
        attachDragAndClick(pill, params) {
            setExpanded(true)
        }
        collapsedView = pill

        // 展开态：预览 + 一键复制 + 发电脑 + 收起
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(8).toFloat()
            setPadding(dp(10), dp(7), dp(8), dp(7))
            background = roundedBg(Color.parseColor("#F2FFFFFF"), Color.parseColor("#CBD5E1"), 16)
        }

        val preview = TextView(context).apply {
            text = "电脑暂无文本"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#1E293B"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(132)
            setPadding(0, 0, dp(8), 0)
        }
        attachDragAndClick(preview, params) {
            onPrimaryAction()
        }
        previewTextView = preview

        val copyBtn = TextView(context).apply {
            text = "复制"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg(Color.parseColor("#2563EB"), radiusDp = 10)
            setOnClickListener { onPrimaryAction() }
        }
        primaryActionBtn = copyBtn

        val sendBtn = TextView(context).apply {
            text = "发电脑"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#1E293B"))
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = roundedBg(Color.parseColor("#F1F5F9"), Color.parseColor("#CBD5E1"), 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            setOnClickListener {
                setExpanded(false)
                val intent = Intent(context, QuickSendActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                context.startActivity(intent)
            }
        }

        val closeBtn = TextView(context).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { setExpanded(false) }
        }

        bar.addView(preview)
        bar.addView(copyBtn)
        bar.addView(sendBtn)
        bar.addView(closeBtn)
        expandedView = bar

        root.addView(pill)
        root.addView(bar)
        return root
    }

    private fun onPrimaryAction() {
        val file = pendingFileEntry
        if (file != null) {
            pendingFileEntry = null
            hasUnreadPcClip = false
            setExpanded(false)
            val intent = Intent(context, QuickSaveFileActivity::class.java).apply {
                putExtra(QuickSaveFileActivity.EXTRA_FILE_ID, file.id)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            context.startActivity(intent)
            return
        }
        onCopyLatestFromPc()
    }

    private fun onCopyLatestFromPc() {
        val text = SyncState.latestSnapshot?.current?.text
        if (text.isNullOrEmpty()) {
            Toast.makeText(context, "电脑剪贴板暂无文本", Toast.LENGTH_SHORT).show()
            setExpanded(false)
            return
        }
        try {
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("miinshare", text))
            hasUnreadPcClip = false
            Toast.makeText(context, "已复制到手机剪贴板", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            // 极端 ROM 限制时退回透明 Activity 写入
            val intent = Intent(context, QuickCopyActivity::class.java).apply {
                putExtra(QuickCopyActivity.EXTRA_TEXT, text)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            context.startActivity(intent)
            hasUnreadPcClip = false
        }
        setExpanded(false)
    }

    private fun attachDragAndClick(
        target: View,
        params: WindowManager.LayoutParams,
        onClick: () -> Unit,
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val slop = dp(6)

        target.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) {
                        moved = true
                    }
                    if (moved && rootView != null) {
                        // Gravity.END 时向右移动减小 x，向左移动增大 x
                        params.x = (startX - dx).coerceAtLeast(0)
                        params.y = (startY + dy).coerceAtLeast(0)
                        try {
                            wm.updateViewLayout(rootView, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    private fun roundedBg(fillColor: Int, strokeColor: Int = 0, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(1), strokeColor)
        }
    }
}
