package com.miinshare.app

import android.content.Context
import android.net.wifi.WifiManager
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
    val name: String,
    val tokenFp: String,
    val lastSeenMs: Long,
) {
    val baseUrl: String
        get() = "http://$host:$port"
}

/**
 * 局域网 UDP 发现监听器（端口 45876）：
 * - 电脑端每 2 秒广播不含明文令牌的信标（仅含 host/port/name/token_fp）；
 * - 若 token_fp 与本机已保存的配对令牌指纹一致，自动更新电脑 IP/端口并触发自动连接；
 * - 同时维护附近在线电脑列表，供主界面展示。
 */
object LanDiscoveryListener {
    private const val UDP_PORT = 45876
    private const val STALE_MS = 10_000L

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private val discovered = ConcurrentHashMap<String, DiscoveredPc>()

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
        val name = obj.optString("name", host).trim()
        val tokenFp = obj.optString("token_fp", "").trim()
        if (host.isEmpty() || port <= 0) return

        val pc = DiscoveredPc(
            host = host,
            port = port,
            name = name,
            tokenFp = tokenFp,
            lastSeenMs = System.currentTimeMillis(),
        )
        val key = "$host:$port"
        val isNew = !discovered.containsKey(key)
        discovered[key] = pc

        // 若本机已保存配对令牌且指纹匹配，自动更新最新 IP/端口并自动拉起连接！
        val saved = ConfigStore.load(context)
        if (saved != null && tokenFp.isNotEmpty() && tokenFingerprint(saved.token) == tokenFp) {
            val newBaseUrl = pc.baseUrl
            val endpointChanged = saved.baseUrl != newBaseUrl
            if (endpointChanged) {
                ConfigStore.save(context, saved.copy(baseUrl = newBaseUrl))
            }
            if (endpointChanged || SyncState.status != SyncState.Status.CONNECTED) {
                ClipboardSyncService.start(context)
            }
        }

        if (isNew) {
            SyncState.notifyDiscoveryChanged()
        }
    }
}
