package com.miinshare.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast

/** 点击通知栏「一键复制到手机」时静默写入手机剪贴板并立即关闭。 */
class QuickCopyActivity : Activity() {
    companion object {
        const val EXTRA_TEXT = "extra_text"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.getStringExtra(EXTRA_TEXT)
            ?: SyncState.latestSnapshot?.current?.text
        if (!text.isNullOrEmpty()) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("miinshare", text))
            Toast.makeText(this, "已复制到手机剪贴板", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "暂无可复制的内容", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
