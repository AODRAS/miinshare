package com.miinshare.app

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** 点击通知栏或悬浮窗「保存」时后台流式下载电脑共享的文件/截图到手机下载目录。 */
class QuickSaveFileActivity : Activity() {
    companion object {
        const val EXTRA_FILE_ID = "extra_file_id"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = ConfigStore.load(this)
        if (config == null) {
            Toast.makeText(this, "请先打开 miinshare 完成配对", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val targetId = intent?.getStringExtra(EXTRA_FILE_ID)
        val snap = SyncState.latestSnapshot
        val entry = if (!targetId.isNullOrEmpty()) {
            snap?.files?.firstOrNull { it.id == targetId } ?: snap?.latestFile
        } else {
            snap?.latestFile
        }

        if (entry == null) {
            Toast.makeText(this, "电脑端暂无可保存的文件或截图", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appCtx = applicationContext
        Toast.makeText(appCtx, "正在保存：${entry.name}…", Toast.LENGTH_SHORT).show()
        Thread {
            val res = MiinShareApi.downloadFileToDownloads(appCtx, config, entry)
            runOnUiThread {
                when (res) {
                    is ApiResult.Success -> Toast.makeText(appCtx, "已保存到 ${res.data}", Toast.LENGTH_LONG).show()
                    is ApiResult.AuthError -> Toast.makeText(appCtx, res.message, Toast.LENGTH_LONG).show()
                    is ApiResult.PinError -> Toast.makeText(appCtx, res.message, Toast.LENGTH_LONG).show()
                    is ApiResult.Error -> Toast.makeText(appCtx, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
        finish()
    }
}
