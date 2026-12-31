package com.miinshare.app

import android.app.Activity
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast

/** 透明 1px Activity：获取瞬间焦点读取手机剪贴板并发送到电脑，不打断当前 App。 */
class QuickSendActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val config = ConfigStore.load(this)
        if (config == null) {
            Toast.makeText(this, "请先打开 miinshare 完成配对", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()
        } else {
            null
        }

        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "手机剪贴板为空或非文本", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appCtx = applicationContext
        Thread {
            val result = MiinShareApi.sendText(config, text)
            runOnUiThread {
                when (result) {
                    is ApiResult.Success -> {
                        SyncState.updateSnapshot(result.data)
                        Toast.makeText(appCtx, "已发送到电脑剪贴板", Toast.LENGTH_SHORT).show()
                    }
                    is ApiResult.AuthError -> {
                        Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    }
                    is ApiResult.PinError -> {
                        Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    }
                    is ApiResult.Error -> {
                        Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
        finish()
    }
}
