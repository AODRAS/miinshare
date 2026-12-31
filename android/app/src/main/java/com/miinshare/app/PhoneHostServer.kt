package com.miinshare.app

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 安卓内置轻量主机服务（纯 Java 标准库 ServerSocket，零第三方依赖）：
 * 让手机也能作为“同步房间主机”，实现：
 * - 手机 ↔ 手机同步
 * - 手机 ↔ 多台手机 + 多台电脑自由组合同步
 * 协议与 Windows server.py 100% 兼容（/api/state、/api/clipboard、/api/events、/api/files、UDP 45876 广播）。
 */
object PhoneHostServer {
    private const val MAX_HISTORY = 100
    private const val MAX_FILES = 100
    private const val MAX_TEXT_BYTES = 1024 * 1024
    private const val MAX_FILE_BYTES = 200L * 1024 * 1024
    private const val DISCOVERY_UDP_PORT = 45876
    private const val PORT_RANGE_MIN = 20000
    private const val PORT_RANGE_MAX = 59999
    private const val MAX_PIN_FAILURES = 5
    private val RESERVED_PORTS = setOf(20000, 22222, 25565, 27015, 27017, 30000, 32400, 33060, 40000, 45876, 50000)

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var broadcastThread: Thread? = null

    @Volatile
    var hostIp: String = ""
        private set

    @Volatile
    var hostPort: Int = 0
        private set

    @Volatile
    var token: String = ""
        private set

    @Volatile
    var joinPin: String? = null
        private set

    private val pinFailures = HashMap<String, Int>()
    private val blockedIps = HashSet<String>()

    fun generatePin(): String = "%04d".format(SecureRandom().nextInt(10000))

    fun setJoinPin(pin: String?) {
        synchronized(lock) {
            joinPin = pin
            pinFailures.clear()
            blockedIps.clear()
        }
        SyncState.notifyDiscoveryChanged()
    }

    private fun checkPinAccess(clientIp: String, providedPin: String): Triple<Boolean, Int, String> {
        synchronized(lock) {
            val expected = joinPin ?: return Triple(true, 0, "")
            if (blockedIps.contains(clientIp)) {
                return Triple(false, 0, "加入密码错误次数超过上限，该设备已被拒绝连接，请主机更换新密码后重试")
            }
            if (providedPin.isNotEmpty() && providedPin == expected) {
                pinFailures.remove(clientIp)
                return Triple(true, MAX_PIN_FAILURES, "")
            }
            if (providedPin.isEmpty()) {
                val rem = (MAX_PIN_FAILURES - (pinFailures[clientIp] ?: 0)).coerceAtLeast(0)
                return Triple(false, rem, "主机已启用 4 位加入密码，请输入密码")
            }
            val fails = (pinFailures[clientIp] ?: 0) + 1
            pinFailures[clientIp] = fails
            if (fails >= MAX_PIN_FAILURES) {
                blockedIps.add(clientIp)
                return Triple(false, 0, "加入密码错误次数达到 5 次，该设备已被拒绝连接，请主机更换新密码后重试")
            }
            val rem = MAX_PIN_FAILURES - fails
            return Triple(false, rem, "加入密码错误，还可尝试 $rem 次")
        }
    }

    val hostUrl: String
        get() = if (hostIp.isNotEmpty() && hostPort > 0 && token.isNotEmpty()) {
            "http://$hostIp:$hostPort/?token=$token"
        } else {
            ""
        }

    val isRunning: Boolean
        get() = running.get()

    val deviceDisplayName: String
        get() {
            val manu = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            return if (manu.isNotEmpty() && !model.lowercase().startsWith(manu.lowercase())) {
                "$manu $model"
            } else {
                model.ifEmpty { "Android" }
            }
        }

    private val deviceId = randomUrlSafe(8)
    private val lock = Any()
    private val version = AtomicInteger(0)
    private val nextTextId = AtomicInteger(1)
    private val history = ArrayDeque<JSONObject>()
    private val files = ArrayDeque<JSONObject>()
    private val filePaths = HashMap<String, File>()
    private val sseClients = CopyOnWriteArraySet<SseClient>()

    private class SseClient(val socket: Socket, val out: BufferedOutputStream) {
        @Synchronized
        fun send(raw: ByteArray): Boolean {
            return try {
                out.write(raw)
                out.flush()
                true
            } catch (_: Exception) {
                close()
                false
            }
        }

        fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    fun start(context: Context, enableJoinPin: Boolean = false): Pair<Boolean, String> {
        if (running.get()) return Pair(true, hostUrl)
        val lanIp = detectLanIpv4() ?: return Pair(false, "未检测到局域网 Wi-Fi IP，请先连接 Wi-Fi")

        val rng = SecureRandom()
        var bound: ServerSocket? = null
        for (attempt in 0 until 50) {
            val candidate = PORT_RANGE_MIN + rng.nextInt(PORT_RANGE_MAX - PORT_RANGE_MIN + 1)
            if (RESERVED_PORTS.contains(candidate)) continue
            try {
                bound = ServerSocket(candidate, 32, InetAddress.getByName(lanIp))
                break
            } catch (_: Exception) {
            }
        }
        if (bound == null) {
            try {
                bound = ServerSocket(0, 32, InetAddress.getByName(lanIp))
            } catch (_: Exception) {
            }
        }
        if (bound == null) return Pair(false, "无法绑定局域网随机端口")

        serverSocket = bound
        hostIp = lanIp
        hostPort = bound.localPort
        token = randomUrlSafe(24)
        setJoinPin(if (enableJoinPin) generatePin() else null)
        running.set(true)

        val appCtx = context.applicationContext
        acceptThread = Thread {
            while (running.get()) {
                val client = try {
                    bound.accept()
                } catch (_: Exception) {
                    break
                }
                Thread { handleClient(appCtx, client) }.apply {
                    isDaemon = true
                    start()
                }
            }
        }.apply {
            name = "phone-host-accept"
            isDaemon = true
            start()
        }

        broadcastThread = Thread {
            broadcastLoop()
        }.apply {
            name = "phone-host-udp"
            isDaemon = true
            start()
        }

        SyncState.notifyDiscoveryChanged()
        return Pair(true, hostUrl)
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        for (c in sseClients) {
            c.close()
        }
        sseClients.clear()
        synchronized(lock) {
            history.clear()
            files.clear()
            filePaths.clear()
        }
        hostPort = 0
        SyncState.notifyDiscoveryChanged()
    }

    /** 手机主机自身发布一条文本，同步给房间内所有已连接设备。 */
    fun publishLocalText(text: String) {
        if (!running.get() || text.isEmpty()) return
        val norm = text.replace("\r\n", "\n").replace("\r", "\n")
        val sizeBytes = norm.toByteArray(Charsets.UTF_8).size
        if (sizeBytes > MAX_TEXT_BYTES) return
        addTextEntry(norm, "phone", deviceId, deviceDisplayName, sizeBytes)
    }

    private fun buildSnapshotJson(): JSONObject {
        synchronized(lock) {
            val histArr = JSONArray()
            for (item in history) histArr.put(item)
            val filesArr = JSONArray()
            for (item in files) filesArr.put(item)
            val pcInfo = JSONObject()
                .put("hostname", Build.MODEL ?: "Android")
                .put("model", Build.MANUFACTURER ?: "")
                .put("display_name", deviceDisplayName)
            return JSONObject()
                .put("version", version.get())
                .put("max_bytes", MAX_TEXT_BYTES)
                .put("max_file_bytes", MAX_FILE_BYTES)
                .put("paused", false)
                .put("pc_info", pcInfo)
                .put("host_device_id", deviceId)
                .put("peer_count", sseClients.size + 1)
                .put("current", history.firstOrNull() ?: JSONObject.NULL)
                .put("history", histArr)
                .put("files", filesArr)
                .put("latest_file", files.firstOrNull() ?: JSONObject.NULL)
        }
    }

    private fun addTextEntry(
        norm: String,
        source: String,
        senderId: String,
        senderName: String,
        sizeBytes: Int,
    ): JSONObject {
        val snap = synchronized(lock) {
            val cur = history.firstOrNull()
            if (cur == null || cur.optString("text") != norm) {
                val entry = JSONObject()
                    .put("id", nextTextId.getAndIncrement())
                    .put("text", norm)
                    .put("source", source)
                    .put("sender_id", senderId)
                    .put("sender_name", senderName)
                    .put("timestamp", nowTime())
                    .put("size_bytes", sizeBytes)
                history.addFirst(entry)
                while (history.size > MAX_HISTORY) history.removeLast()
                version.incrementAndGet()
            }
            buildSnapshotJson()
        }
        broadcastState(snap)
        SyncState.updateSnapshot(MiinShareApi.parseSnapshot(snap.toString()))
        return snap
    }

    private fun broadcastState(snap: JSONObject) {
        val raw = "event: state\ndata: ${snap}\n\n".toByteArray(Charsets.UTF_8)
        for (client in sseClients) {
            if (!client.send(raw)) {
                sseClients.remove(client)
            }
        }
    }

    private fun handleClient(context: Context, socket: Socket) {
        socket.soTimeout = 15000
        var keepOpenForSse = false
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val out = BufferedOutputStream(socket.getOutputStream())
            val reqLine = readAsciiLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
            val queryMap = parseQuery(query)

            val providedToken = headers["x-miinshare-token"] ?: queryMap["token"] ?: ""
            if (providedToken != token) {
                sendJson(out, 403, JSONObject().put("error", "无权访问：令牌无效 (403)"))
                return
            }

            val clientIp = socket.inetAddress?.hostAddress ?: "unknown"
            val providedPin = (headers["x-miinshare-pin"] ?: queryMap["pin"] ?: "").trim()

            if (method == "POST" && path == "/api/verify-pin") {
                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                var bodyPin = providedPin
                if (bodyPin.isEmpty() && contentLen in 1..1024) {
                    val b = readExact(input, contentLen)
                    if (b != null) {
                        try {
                            bodyPin = JSONObject(String(b, Charsets.UTF_8)).optString("pin", "").trim()
                        } catch (_: Exception) {
                        }
                    }
                }
                val (ok, rem, msg) = checkPinAccess(clientIp, bodyPin)
                if (!ok) {
                    val st = if (rem == 0 && msg.contains("拒绝连接")) 429 else 401
                    sendJson(out, st, JSONObject().put("ok", false).put("error", msg).put("remaining_attempts", rem))
                } else {
                    sendJson(out, 200, JSONObject().put("ok", true).put("state", buildSnapshotJson()))
                }
                return
            }

            if (path.startsWith("/api/")) {
                val (pinOk, rem, msg) = checkPinAccess(clientIp, providedPin)
                if (!pinOk) {
                    val st = if (rem == 0 && msg.contains("拒绝连接")) 429 else 401
                    sendJson(out, st, JSONObject().put("error", msg).put("pin_required", true).put("remaining_attempts", rem))
                    return
                }
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val html = """
                        <!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                        <title>miinshare 手机主机</title></head>
                        <body style="font-family:sans-serif;padding:20px;background:#f4f6f9;color:#18202c">
                        <h2>miinshare 手机主机（$deviceDisplayName）</h2>
                        <p>已连接局域网同步房间，推荐使用 miinshare 安卓 App 或 Windows 客户端扫码/加入以获得完整双向同步体验。</p>
                        </body></html>
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                    sendBytes(out, 200, "text/html; charset=utf-8", html)
                }

                method == "GET" && path == "/api/state" -> {
                    sendJson(out, 200, buildSnapshotJson())
                }

                method == "GET" && path == "/api/events" -> {
                    keepOpenForSse = true
                    socket.soTimeout = 0
                    val hdr = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream; charset=utf-8\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Connection: keep-alive\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                    out.write(hdr)
                    out.flush()
                    val sse = SseClient(socket, out)
                    sseClients.add(sse)
                    val snap = buildSnapshotJson()
                    broadcastState(snap)
                    try {
                        while (running.get() && !socket.isClosed) {
                            Thread.sleep(15000)
                            if (!sse.send(": keepalive\n\n".toByteArray(Charsets.UTF_8))) break
                        }
                    } catch (_: Exception) {
                    } finally {
                        sseClients.remove(sse)
                        sse.close()
                        broadcastState(buildSnapshotJson())
                    }
                }

                method == "POST" && path == "/api/clipboard" -> {
                    val contentLen = headers["content-length"]?.toIntOrNull() ?: -1
                    if (contentLen <= 0 || contentLen > MAX_TEXT_BYTES * 6 + 4096) {
                        sendJson(out, 413, JSONObject().put("error", "文本超过上限"))
                        return
                    }
                    val bodyBytes = readExact(input, contentLen) ?: return
                    val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))
                    val text = obj.optString("text", "")
                    val norm = text.replace("\r\n", "\n").replace("\r", "\n")
                    val sz = norm.toByteArray(Charsets.UTF_8).size
                    if (sz > MAX_TEXT_BYTES) {
                        sendJson(out, 413, JSONObject().put("error", "文本超过 1 MB 上限"))
                        return
                    }
                    val senderId = obj.optString("sender_id", headers["x-device-id"] ?: "remote")
                    val senderName = obj.optString("sender_name", "远端设备")
                    val source = obj.optString("source", "phone")
                    val snap = addTextEntry(norm, source, senderId, senderName, sz)
                    sendJson(out, 200, snap)
                }

                method == "POST" && path == "/api/files" -> {
                    val contentLen = headers["content-length"]?.toLongOrNull() ?: -1L
                    if (contentLen <= 0 || contentLen > MAX_FILE_BYTES) {
                        sendJson(out, 413, JSONObject().put("error", "文件大小超出上限 (200 MB)"))
                        return
                    }
                    val rawName = headers["x-file-name"] ?: "file_${System.currentTimeMillis()}.bin"
                    val safeName = sanitizeName(rawName)
                    val mime = headers["content-type"] ?: "application/octet-stream"
                    val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                    val dir = File(baseDir, "miinshare_host").apply { mkdirs() }
                    val target = uniqueFile(dir, safeName)
                    FileOutputStream(target).use { fos ->
                        var remaining = contentLen
                        val buf = ByteArray(65536)
                        while (remaining > 0) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    val fileId = randomUrlSafe(10)
                    val kind = if (mime.startsWith("image/")) "image" else "file"
                    val meta = JSONObject()
                        .put("id", fileId)
                        .put("name", target.name)
                        .put("size_bytes", target.length())
                        .put("mime", mime)
                        .put("kind", kind)
                        .put("source", "phone")
                        .put("timestamp", nowTime())
                    val snap = synchronized(lock) {
                        files.addFirst(meta)
                        filePaths[fileId] = target
                        while (files.size > MAX_FILES) {
                            val removed = files.removeLast()
                            filePaths.remove(removed.optString("id"))
                        }
                        version.incrementAndGet()
                        buildSnapshotJson()
                    }
                    broadcastState(snap)
                    SyncState.updateSnapshot(MiinShareApi.parseSnapshot(snap.toString()))
                    sendJson(
                        out,
                        200,
                        JSONObject()
                            .put("saved_name", target.name)
                            .put("size_bytes", target.length())
                            .put("state", snap),
                    )
                }

                method == "GET" && path.startsWith("/api/files/") -> {
                    val fileId = path.removePrefix("/api/files/").trim('/')
                    val file = synchronized(lock) { filePaths[fileId] }
                    if (file == null || !file.isFile) {
                        sendJson(out, 404, JSONObject().put("error", "文件不存在或已失效"))
                        return
                    }
                    val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
                    val hdr = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Content-Length: ${file.length()}\r\n" +
                            "Content-Disposition: attachment; filename*=UTF-8''$encoded\r\n" +
                            "Cache-Control: no-store\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                    out.write(hdr)
                    FileInputStream(file).use { fis ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    out.flush()
                }

                else -> sendJson(out, 404, JSONObject().put("error", "接口不存在"))
            }
        } catch (_: Exception) {
        } finally {
            if (!keepOpenForSse) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun broadcastLoop() {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply { broadcast = true }
            while (running.get()) {
                val beacon = JSONObject()
                    .put("app", "miinshare")
                    .put("v", 2)
                    .put("host", hostIp)
                    .put("port", hostPort)
                    .put("name", Build.MODEL ?: "Android")
                    .put("hostname", Build.MODEL ?: "Android")
                    .put("model", Build.MANUFACTURER ?: "")
                    .put("display_name", deviceDisplayName)
                    .put("device_type", "android")
                    .put("pin_required", joinPin != null)
                    .put("token_fp", LanDiscoveryListener.tokenFingerprint(token))
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                try {
                    val dst = InetAddress.getByName("255.255.255.255")
                    sock.send(DatagramPacket(beacon, beacon.size, dst, DISCOVERY_UDP_PORT))
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendJson(out: BufferedOutputStream, status: Int, obj: JSONObject) {
        sendBytes(out, status, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendBytes(out: BufferedOutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val hdr = (
            "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        out.write(hdr)
        out.write(body)
        out.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 16384) break
        }
        return baos.toString("UTF-8")
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) return null
            off += n
        }
        return buf
    }

    private fun parseQuery(query: String): Map<String, String> {
        val res = HashMap<String, String>()
        if (query.isEmpty()) return res
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                res[k] = v
            }
        }
        return res
    }

    private fun sanitizeName(raw: String): String {
        val decoded = try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
        val base = decoded.replace('\\', '/').substringAfterLast('/').trim()
        val clean = base.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trim(' ', '.')
        return clean.ifEmpty { "file_${System.currentTimeMillis()}.bin" }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val alt = File(dir, "$stem ($i)$ext")
            if (!alt.exists()) return alt
            i++
        }
    }

    private fun randomUrlSafe(len: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val rng = SecureRandom()
        return (1..len).map { chars[rng.nextInt(chars.length)] }.joinToString("")
    }

    private fun nowTime(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun detectLanIpv4(): String? {
        val candidates = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            candidates.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return candidates.firstOrNull { it.startsWith("192.168.") }
            ?: candidates.firstOrNull { it.startsWith("10.") }
            ?: candidates.firstOrNull()
    }
}
