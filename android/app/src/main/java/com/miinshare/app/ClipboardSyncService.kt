package com.miinshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

class ClipboardSyncService : Service() {
    companion object {
        private const val CHANNEL_STATUS = "miinshare_sync_status"
        private const val CHANNEL_CLIP = "miinshare_clip_push"
        private const val NOTIF_ID_STATUS = 1001
        private const val NOTIF_ID_CLIP = 1002
        private const val NOTIF_ID_FILE = 1003

        const val ACTION_START = "com.miinshare.app.ACTION_START"
        const val ACTION_STOP = "com.miinshare.app.ACTION_STOP"
        const val ACTION_SYNC_FLOATING = "com.miinshare.app.ACTION_SYNC_FLOATING"

        fun start(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun syncFloating(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).setAction(ACTION_SYNC_FLOATING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var lastNotifiedTextId: Int = -1
    private var lastNotifiedFileId: String? = null
    private var firstSnapshotSeen: Boolean = false
    private var floatingOverlay: FloatingOverlayController? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        floatingOverlay = FloatingOverlayController(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            floatingOverlay?.hide()
            stopSync()
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID_STATUS, buildStatusNotification("正在连接电脑剪贴板…"))
        LanDiscoveryListener.start(this)
        applyFloatingPreference()
        if (intent?.action != ACTION_SYNC_FLOATING || !running.get()) {
            startSyncLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        floatingOverlay?.hide()
        stopSync()
        super.onDestroy()
    }

    private fun applyFloatingPreference() {
        if (ConfigStore.isFloatingEnabled(this)) {
            floatingOverlay?.show()
        } else {
            floatingOverlay?.hide()
        }
    }

    private fun startSyncLoop() {
        stopSync()
        val config = ConfigStore.load(this)
        if (config == null) {
            SyncState.updateStatus(SyncState.Status.STOPPED)
            stopSelf()
            return
        }

        running.set(true)
        SyncState.updateStatus(SyncState.Status.CONNECTING)

        workerThread = Thread {
            var retryMs = 1500L
            while (running.get()) {
                val cfg = ConfigStore.load(this)
                if (cfg == null) {
                    SyncState.updateStatus(SyncState.Status.STOPPED)
                    break
                }
                SyncState.updateStatus(SyncState.Status.CONNECTING)
                updateStatusNotification("正在连接 ${cfg.baseUrl}…")

                val authFailed = MiinShareApi.streamEvents(
                    config = cfg,
                    shouldContinue = { running.get() },
                    onConnected = {
                        retryMs = 1500L
                        SyncState.updateStatus(SyncState.Status.CONNECTED, cfg.baseUrl)
                        updateStatusNotification("已连接电脑 · 电脑复制后将推送到通知栏")
                    },
                    onSnapshot = { snapshot ->
                        SyncState.updateSnapshot(snapshot)
                        snapshot.pcInfo?.let { info ->
                            updateStatusNotification("已连接 ${info.displayName} · 实时同步中")
                        }
                        floatingOverlay?.refreshPreview()
                        val isFirst = !firstSnapshotSeen
                        firstSnapshotSeen = true

                        val cur = snapshot.current
                        if (cur != null && cur.text.isNotEmpty() && cur.id != lastNotifiedTextId) {
                            lastNotifiedTextId = cur.id
                            val isSelf = (cur.senderId.isNotEmpty() && cur.senderId == MiinShareApi.localDeviceId) ||
                                cur.text == SyncState.lastSentByPhoneText
                            if (!isFirst && !isSelf) {
                                showClipboardNotification(cur)
                                floatingOverlay?.onNewPcClipboard()
                            }
                        }

                        val latestFile = snapshot.latestFile
                        if (latestFile != null && latestFile.id != lastNotifiedFileId) {
                            lastNotifiedFileId = latestFile.id
                            if (!isFirst && latestFile.source == "pc") {
                                showFileNotification(latestFile)
                                floatingOverlay?.onNewPcFile(latestFile)
                            }
                        }
                    },
                )

                if (authFailed) {
                    SyncState.updateStatus(SyncState.Status.AUTH_ERROR)
                    updateStatusNotification("令牌已失效，请打开 miinshare 重新配对")
                    running.set(false)
                    break
                }

                if (running.get()) {
                    try {
                        Thread.sleep(retryMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    retryMs = (retryMs * 2).coerceAtMost(10000L)
                }
            }
        }.apply {
            name = "miinshare-sse"
            isDaemon = true
            start()
        }
    }

    private fun stopSync() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        SyncState.updateStatus(SyncState.Status.STOPPED)
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "剪贴板同步状态",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持与电脑的局域网剪贴板实时连接"
            setShowBadge(false)
        }
        val clipChannel = NotificationChannel(
            CHANNEL_CLIP,
            "电脑剪贴板推送",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "电脑复制新文本时推送通知，点击一键复制到手机"
        }
        nm.createNotificationChannel(statusChannel)
        nm.createNotificationChannel(clipChannel)
    }

    private fun buildStatusNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val sendIntent = Intent(this, QuickSendActivity::class.java)
        val sendPi = PendingIntent.getActivity(
            this, 2, sendIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_tile_clipboard)
            .setContentTitle("miinshare 局域网剪贴板")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "发手机剪贴板到电脑", sendPi)
            .build()
    }

    private fun updateStatusNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID_STATUS, buildStatusNotification(text))
    }

    private fun showClipboardNotification(entry: ClipboardEntry) {
        val copyIntent = Intent(this, QuickCopyActivity::class.java).apply {
            putExtra(QuickCopyActivity.EXTRA_TEXT, entry.text)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val copyPi = PendingIntent.getActivity(
            this, 10, copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val preview = entry.text.replace("\n", " ").let {
            if (it.length > 90) it.substring(0, 90) + "…" else it
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_CLIP)
            .setSmallIcon(R.drawable.ic_tile_clipboard)
            .setContentTitle("电脑新剪贴板（点击一键复制）")
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setAutoCancel(true)
            .setContentIntent(copyPi)
            .addAction(0, "一键复制到手机", copyPi)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID_CLIP, notif)
    }

    private fun showFileNotification(entry: SharedFileEntry) {
        val saveIntent = Intent(this, QuickSaveFileActivity::class.java).apply {
            putExtra(QuickSaveFileActivity.EXTRA_FILE_ID, entry.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val savePi = PendingIntent.getActivity(
            this, 11, saveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val sizeKb = (entry.sizeBytes / 1024L).coerceAtLeast(1L)
        val kindLabel = if (entry.kind == "image") "电脑新截图/图片" else "电脑新文件"
        val notif = NotificationCompat.Builder(this, CHANNEL_CLIP)
            .setSmallIcon(R.drawable.ic_tile_clipboard)
            .setContentTitle("$kindLabel（点击保存到手机）")
            .setContentText("${entry.name} · ${sizeKb} KB")
            .setAutoCancel(true)
            .setContentIntent(savePi)
            .addAction(0, "一键保存到手机", savePi)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID_FILE, notif)
    }
}
