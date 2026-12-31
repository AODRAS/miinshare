package com.miinshare.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredPc(
    val host: String,
    val port: Int,
    val hostname: String,
    val model: String,
    val displayName: String,
    val tokenFp: String,
    val pinRequired: Boolean,
    val lastSeenMs: Long,
) {
    val baseUrl: String
        get() = "http://$host:$port"

    val identityKey: String
        get() = "$host:$port:$tokenFp"
}

/**
 * 局域网 UDP 发现监听器（端口 45876）：
 * - 电脑端每 2 秒广播不含明文令牌的发现信标（含 hostname/model/display_name/host/port/token_fp）；
 * - 发现与已保存令牌指纹匹配的电脑时，不静默直连，而是在手机端弹出确认窗（或通知引导确认），
 *   由用户核对电脑名称/型号后主动允许连接，防止误连公共电脑。
 */
object LanDiscoveryListener {
    private const val UDP_PORT = 45876
    private const val STALE_MS = 10_000L
    private const val CHANNEL_DISCOVERY = "miinshare_discovery_confirm"
    private const val NOTIF_ID_DISCOVERY = 1004

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private val discovered = ConcurrentHashMap<String, DiscoveredPc>()
    private val dismissedKeys = ConcurrentHashMap.newKeySet<String>()
    private val notifiedKeys = ConcurrentHashMap.newKeySet<String>()

    fun tokenFingerprint(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 12)
    }

    fun getNearbyPcs(): List<DiscoveredPc> {
        val now = System.currentTimeMillis()
        val list = mutableListOf<DiscoveredPc>()
        val it = discovered.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastSeenMs > STALE_MS) {
                it.remove()
            } else {
                list.add(entry.value)
            }
        }
        return list.sortedByDescending { it.lastSeenMs }
    }

    /** 用户在手机确认弹窗点击「确认连接」后真正建立同步连接。 */
    fun confirmConnect(context: Context, pc: DiscoveredPc) {
        val saved = ConfigStore.load(context) ?: return
        dismissedKeys.remove(pc.identityKey)
        notifiedKeys.remove(pc.identityKey)
        SyncState.setPendingConfirmation(null)
        cancelDiscoveryNotification(context)

        val updated = saved.copy(baseUrl = pc.baseUrl)
        ConfigStore.save(context, updated)
        ClipboardSyncService.start(context)
    }

    /** 用户点击「暂不连接」后本次会话内不再重复弹窗，仍可在附近列表手动触发。 */
    fun dismissConfirmation(context: Context, pc: DiscoveredPc) {
        dismissedKeys.add(pc.identityKey)
        notifiedKeys.remove(pc.identityKey)
        if (SyncState.pendingConfirmation?.identityKey == pc.identityKey) {
            SyncState.setPendingConfirmation(null)
        }
        cancelDiscoveryNotification(context)
    }

    fun requestManualConfirmation(pc: DiscoveredPc) {
        dismissedKeys.remove(pc.identityKey)
        SyncState.setPendingConfirmation(pc)
    }

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        thread = Thread {
            var multicastLock: WifiManager.MulticastLock? = null
            try {
                val wm = appCtx.getSystemService(WifiManager::class.java)
                multicastLock = wm?.createMulticastLock("miinshare-discovery")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
            }

            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 3000
                    bind(InetSocketAddress(UDP_PORT))
                }
                socket = sock
                val buf = ByteArray(2048)
                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        handleBeacon(appCtx, raw)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                socket = null
                try {
                    multicastLock?.release()
                } catch (_: Exception) {
                }
                running.set(false)
            }
        }.apply {
            name = "miinshare-udp-discovery"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        thread?.interrupt()
        thread = null
    }

    private fun handleBeacon(context: Context, raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        if (obj.optString("app") != "miinshare") return
        val host = obj.optString("host").trim()
        val port = obj.optInt("port", 0)
        val hostname = obj.optString("hostname", obj.optString("name", host)).trim().ifEmpty { host }
        val model = obj.optString("model", "").trim()
        val displayName = obj.optString("display_name", "").trim().ifEmpty {
            if (model.isNotEmpty()) "$hostname ($model)" else hostname
        }
        val tokenFp = obj.optString("token_fp", "").trim()
        val pinRequired = obj.optBoolean("pin_required", false)
        if (host.isEmpty() || port <= 0) return

        val pc = DiscoveredPc(
            host = host,
            port = port,
            hostname = hostname,
            model = model,
            displayName = displayName,
            tokenFp = tokenFp,
            pinRequired = pinRequired,
            lastSeenMs = System.currentTimeMillis(),
        )
        val key = "$host:$port"
        val prev = discovered[key]
        val changed = prev == null || prev.displayName != pc.displayName || prev.tokenFp != pc.tokenFp
        discovered[key] = pc

        val saved = ConfigStore.load(context)
        if (saved != null && tokenFp.isNotEmpty() && tokenFingerprint(saved.token) == tokenFp) {
            val alreadyConnectedToThis = SyncState.status == SyncState.Status.CONNECTED &&
                SyncState.connectedEndpoint == pc.baseUrl
            if (!alreadyConnectedToThis && !dismissedKeys.contains(pc.identityKey)) {
                val curPending = SyncState.pendingConfirmation
                if (curPending?.identityKey != pc.identityKey) {
                    SyncState.setPendingConfirmation(pc)
                }
                if (!SyncState.isMainActivityForeground && notifiedKeys.add(pc.identityKey)) {
                    showDiscoveryConfirmNotification(context, pc)
                }
            }
        }

        if (changed) {
            SyncState.notifyDiscoveryChanged()
        }
    }

    private fun showDiscoveryConfirmNotification(context: Context, pc: DiscoveredPc) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_DISCOVERY,
                "局域网设备连接确认",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "发现局域网内已配对电脑时提示您确认连接"
            }
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 30, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_DISCOVERY)
            .setSmallIcon(R.drawable.ic_tile_clipboard)
            .setContentTitle("发现电脑：${pc.displayName}")
            .setContentText("地址 ${pc.host}:${pc.port}，点击核对设备并确认连接")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIF_ID_DISCOVERY, notif)
    }

    private fun cancelDiscoveryNotification(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID_DISCOVERY)
        } catch (_: Exception) {
        }
    }
}
