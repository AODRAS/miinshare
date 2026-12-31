package com.miinshare.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/** 系统分享菜单入口：支持发送文本、单张/多张图片、单个/多个文件到电脑。 */
class ShareToPcActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = ConfigStore.load(this)
        if (config == null) {
            Toast.makeText(this, "请先打开 miinshare 完成配对", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val uris = extractSharedUris(intent)
        val appCtx = applicationContext

        if (uris.isNotEmpty()) {
            Toast.makeText(appCtx, "正在发送 ${uris.size} 个文件到电脑…", Toast.LENGTH_SHORT).show()
            Thread {
                var ok = 0
                var lastErr = ""
                for (uri in uris) {
                    when (val res = MiinShareApi.uploadFile(appCtx, config, uri)) {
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
                        lastErr.ifEmpty { "发送文件失败" }
                    }
                    Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                }
            }.start()
            finish()
            return
        }

        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "未检测到可分享的文本或文件", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        Thread {
            val result = MiinShareApi.sendText(config, text)
            runOnUiThread {
                when (result) {
                    is ApiResult.Success -> {
                        SyncState.updateSnapshot(result.data)
                        Toast.makeText(appCtx, "已分享到电脑剪贴板", Toast.LENGTH_SHORT).show()
                    }
                    is ApiResult.AuthError -> Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    is ApiResult.PinError -> Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    is ApiResult.Error -> Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
        finish()
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        if (intent.action == Intent.ACTION_SEND) {
            val single: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            return listOfNotNull(single)
        }
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val multi: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            return multi ?: emptyList()
        }
        return emptyList()
    }
}
