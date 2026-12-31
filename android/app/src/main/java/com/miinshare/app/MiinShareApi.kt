package com.miinshare.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ClipboardEntry(
    val id: Int,
    val text: String,
    val source: String,
    val senderId: String,
    val senderName: String,
    val timestamp: String,
    val sizeBytes: Int,
)

data class SharedFileEntry(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mime: String,
    val kind: String,
    val source: String,
    val timestamp: String,
)

data class PcInfo(
    val hostname: String,
    val model: String,
    val displayName: String,
)

data class ClipboardSnapshot(
    val version: Int,
    val maxBytes: Int,
    val maxFileBytes: Long,
    val paused: Boolean,
    val peerCount: Int,
    val pcInfo: PcInfo?,
    val current: ClipboardEntry?,
    val history: List<ClipboardEntry>,
    val files: List<SharedFileEntry>,
    val latestFile: SharedFileEntry?,
)

sealed class ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>()
    data class AuthError(val message: String) : ApiResult<Nothing>()
    data class PinError(val message: String, val blocked: Boolean) : ApiResult<Nothing>()
    data class Error(val message: String) : ApiResult<Nothing>()
}

object MiinShareApi {
    private fun parseFileEntry(obj: JSONObject): SharedFileEntry {
        return SharedFileEntry(
            id = obj.optString("id", ""),
            name = obj.optString("name", "file.bin"),
            sizeBytes = obj.optLong("size_bytes", 0L),
            mime = obj.optString("mime", "application/octet-stream"),
            kind = obj.optString("kind", "file"),
            source = obj.optString("source", "pc"),
            timestamp = obj.optString("timestamp", ""),
        )
    }

    fun parseSnapshot(jsonStr: String): ClipboardSnapshot {
        val obj = JSONObject(jsonStr)
        val curObj = obj.optJSONObject("current")
        val entry = curObj?.let { parseClipEntry(it) }
        val histArr = obj.optJSONArray("history")
        val history = mutableListOf<ClipboardEntry>()
        if (histArr != null) {
            for (i in 0 until histArr.length()) {
                val item = histArr.optJSONObject(i) ?: continue
                history.add(parseClipEntry(item))
            }
        }
        val filesArr = obj.optJSONArray("files")
        val files = mutableListOf<SharedFileEntry>()
        if (filesArr != null) {
            for (i in 0 until filesArr.length()) {
                val item = filesArr.optJSONObject(i) ?: continue
                files.add(parseFileEntry(item))
            }
        }
        val latestFileObj = obj.optJSONObject("latest_file")
        val latestFile = latestFileObj?.let { parseFileEntry(it) } ?: files.firstOrNull()
        val pcObj = obj.optJSONObject("pc_info")
        val pcInfo = if (pcObj != null) {
            val hn = pcObj.optString("hostname", "")
            val md = pcObj.optString("model", "")
            val dn = pcObj.optString("display_name", hn)
            if (dn.isNotEmpty()) PcInfo(hn, md, dn) else null
        } else {
            null
        }
        return ClipboardSnapshot(
            version = obj.optInt("version", 0),
            maxBytes = obj.optInt("max_bytes", 1048576),
            maxFileBytes = obj.optLong("max_file_bytes", 209715200L),
            paused = obj.optBoolean("paused", false),
            peerCount = obj.optInt("peer_count", 1),
            pcInfo = pcInfo,
            current = entry,
            history = history,
            files = files,
            latestFile = latestFile,
        )
    }

    private fun parseClipEntry(obj: JSONObject): ClipboardEntry {
        return ClipboardEntry(
            id = obj.optInt("id", 0),
            text = obj.optString("text", ""),
            source = obj.optString("source", "pc"),
            senderId = obj.optString("sender_id", ""),
            senderName = obj.optString("sender_name", ""),
            timestamp = obj.optString("timestamp", ""),
            sizeBytes = obj.optInt("size_bytes", 0),
        )
    }

    fun fetchState(config: ServerConfig): ApiResult<ClipboardSnapshot> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("${config.baseUrl}/api/state").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("X-MiinShare-Token", config.token)
                if (config.joinPin.isNotEmpty()) setRequestProperty("X-MiinShare-Pin", config.joinPin)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when (code) {
                200 -> ApiResult.Success(parseSnapshot(body))
                401, 429 -> ApiResult.PinError(
                    extractError(body, "主机已启用 4 位加入密码，请输入密码"),
                    blocked = code == 429,
                )
                403 -> ApiResult.AuthError("访问令牌无效或电脑端已重启，请重新配对")
                else -> ApiResult.Error(extractError(body, "请求失败 (HTTP $code)"))
            }
        } catch (e: Exception) {
            ApiResult.Error("无法连接电脑：${e.message ?: "网络异常"}")
        } finally {
            conn?.disconnect()
        }
    }

    fun verifyPin(config: ServerConfig, pin: String): ApiResult<ClipboardSnapshot> {
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().put("pin", pin).toString().toByteArray(Charsets.UTF_8)
            conn = (URL("${config.baseUrl}/api/verify-pin").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-MiinShare-Token", config.token)
                setRequestProperty("X-MiinShare-Pin", pin)
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when (code) {
                200 -> {
                    val obj = JSONObject(body)
                    val st = obj.optJSONObject("state")?.toString() ?: body
                    ApiResult.Success(parseSnapshot(st))
                }
                401, 429 -> ApiResult.PinError(
                    extractError(body, "加入密码错误"),
                    blocked = code == 429,
                )
                403 -> ApiResult.AuthError("访问令牌无效或主机已重置")
                else -> ApiResult.Error(extractError(body, "验证失败 (HTTP $code)"))
            }
        } catch (e: Exception) {
            ApiResult.Error("无法连接主机：${e.message ?: "网络异常"}")
        } finally {
            conn?.disconnect()
        }
    }

    val localDeviceId: String = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12)

    fun sendText(config: ServerConfig, text: String): ApiResult<ClipboardSnapshot> {
        var conn: HttpURLConnection? = null
        return try {
            SyncState.lastSentByPhoneText = text.replace("\r\n", "\n").replace("\r", "\n")
            val payload = JSONObject()
                .put("text", text)
                .put("sender_id", localDeviceId)
                .put("sender_name", PhoneHostServer.deviceDisplayName)
                .put("source", "phone")
                .toString()
                .toByteArray(Charsets.UTF_8)
            conn = (URL("${config.baseUrl}/api/clipboard").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-MiinShare-Token", config.token)
                if (config.joinPin.isNotEmpty()) setRequestProperty("X-MiinShare-Pin", config.joinPin)
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when (code) {
                200 -> ApiResult.Success(parseSnapshot(body))
                403 -> ApiResult.AuthError("访问令牌无效或电脑端已重启，请重新配对")
                413 -> ApiResult.Error(extractError(body, "文本超过电脑端上限"))
                else -> ApiResult.Error(extractError(body, "发送失败 (HTTP $code)"))
            }
        } catch (e: Exception) {
            ApiResult.Error("无法连接电脑：${e.message ?: "网络异常"}")
        } finally {
            conn?.disconnect()
        }
    }

    fun uploadFile(context: Context, config: ServerConfig, uri: Uri): ApiResult<String> {
        val resolver = context.contentResolver
        var displayName = "file_${System.currentTimeMillis()}"
        var fileSize = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                    displayName = c.getString(nameIdx)
                }
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    fileSize = c.getLong(sizeIdx)
                }
            }
        }
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        if (fileSize <= 0L) {
            // 某些内容提供者不报 SIZE，则先走一次轻量计数或打开 FD 查大小
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0) fileSize = afd.length
            }
        }
        if (fileSize <= 0L) {
            // 最后兜底：读取字节计数（仅针对未知大小的小流）
            var counted = 0L
            val buf = ByteArray(16384)
            resolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    counted += n
                }
            }
            fileSize = counted
        }
        if (fileSize <= 0L) {
            return ApiResult.Error("无法读取文件或文件为空")
        }

        var conn: HttpURLConnection? = null
        return try {
            val encodedName = URLEncoder.encode(displayName, "UTF-8").replace("+", "%20")
            conn = (URL("${config.baseUrl}/api/files").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 60000
                setRequestProperty("Content-Type", mime)
                setRequestProperty("X-MiinShare-Token", config.token)
                if (config.joinPin.isNotEmpty()) setRequestProperty("X-MiinShare-Pin", config.joinPin)
                setRequestProperty("X-File-Name", encodedName)
                setFixedLengthStreamingMode(fileSize)
            }
            resolver.openInputStream(uri)?.use { input ->
                conn.outputStream.use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            } ?: return ApiResult.Error("无法打开所选文件")

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when (code) {
                200 -> {
                    val obj = JSONObject(body)
                    obj.optJSONObject("state")?.let {
                        SyncState.updateSnapshot(parseSnapshot(it.toString()))
                    }
                    ApiResult.Success(obj.optString("saved_name", displayName))
                }
                403 -> ApiResult.AuthError("访问令牌无效或电脑端已重启，请重新配对")
                413 -> ApiResult.Error(extractError(body, "文件超过电脑端上限"))
                else -> ApiResult.Error(extractError(body, "上传失败 (HTTP $code)"))
            }
        } catch (e: Exception) {
            ApiResult.Error("上传失败：${e.message ?: "网络异常"}")
        } finally {
            conn?.disconnect()
        }
    }

    /** 流式下载电脑共享的文件或截图到手机 Downloads/miinshare 目录（Android 10+ 无需存储权限）。 */
    fun downloadFileToDownloads(context: Context, config: ServerConfig, entry: SharedFileEntry): ApiResult<String> {
        var conn: HttpURLConnection? = null
        return try {
            val encodedId = URLEncoder.encode(entry.id, "UTF-8")
            conn = (URL("${config.baseUrl}/api/files/$encodedId").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 60000
                setRequestProperty("X-MiinShare-Token", config.token)
                if (config.joinPin.isNotEmpty()) setRequestProperty("X-MiinShare-Pin", config.joinPin)
            }
            val code = conn.responseCode
            if (code == 403) {
                return ApiResult.AuthError("访问令牌无效或电脑端已重启，请重新配对")
            }
            if (code != 200) {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                return ApiResult.Error(extractError(errBody, "下载失败 (HTTP $code)"))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, entry.name)
                    put(MediaStore.Downloads.MIME_TYPE, entry.mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/miinshare")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return ApiResult.Error("无法在系统下载目录创建文件")
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        conn.inputStream.use { input ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: return ApiResult.Error("无法写入下载文件")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                } catch (e: Exception) {
                    resolver.delete(itemUri, null, null)
                    throw e
                }
                ApiResult.Success("Downloads/miinshare/${entry.name}")
            } else {
                val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                val dir = File(baseDir, "miinshare").apply { mkdirs() }
                val target = File(dir, entry.name)
                FileOutputStream(target).use { out ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                ApiResult.Success(target.absolutePath)
            }
        } catch (e: Exception) {
            ApiResult.Error("下载失败：${e.message ?: "网络异常"}")
        } finally {
            conn?.disconnect()
        }
    }

    /** 阻塞读取 SSE 流，收到 state 事件回调 onSnapshot；返回是否因 403 终止。 */
    fun streamEvents(
        config: ServerConfig,
        shouldContinue: () -> Boolean,
        onConnected: () -> Unit,
        onSnapshot: (ClipboardSnapshot) -> Unit,
    ): Boolean {
        var conn: HttpURLConnection? = null
        try {
            val encodedToken = URLEncoder.encode(config.token, "UTF-8")
            val pinParam = if (config.joinPin.isNotEmpty()) "&pin=${URLEncoder.encode(config.joinPin, "UTF-8")}" else ""
            conn = (URL("${config.baseUrl}/api/events?token=$encodedToken$pinParam").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 35000
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code == 403 || code == 401 || code == 429) {
                return true
            }
            if (code != 200) {
                return false
            }
            onConnected()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (shouldContinue()) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data: ")) {
                        val jsonStr = line.substring(6).trim()
                        if (jsonStr.isNotEmpty()) {
                            try {
                                onSnapshot(parseSnapshot(jsonStr))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
            return false
        } catch (_: Exception) {
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractError(body: String, fallback: String): String {
        return try {
            val msg = JSONObject(body).optString("error", "")
            if (msg.isNotEmpty()) msg else fallback
        } catch (_: Exception) {
            fallback
        }
    }
}
