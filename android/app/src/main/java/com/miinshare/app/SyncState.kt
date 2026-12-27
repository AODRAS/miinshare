package com.miinshare.app

import java.util.concurrent.CopyOnWriteArraySet

/** 仅内存态的同步状态广播，进程退出自动清空。 */
object SyncState {
    enum class Status {
        STOPPED,
        CONNECTING,
        CONNECTED,
        AUTH_ERROR,
    }

    @Volatile
    var status: Status = Status.STOPPED
        private set

    @Volatile
    var latestSnapshot: ClipboardSnapshot? = null
        private set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun updateStatus(newStatus: Status) {
        status = newStatus
        notifyAllListeners()
    }

    fun updateSnapshot(snapshot: ClipboardSnapshot?) {
        latestSnapshot = snapshot
        notifyAllListeners()
    }

    fun notifyDiscoveryChanged() {
        notifyAllListeners()
    }

    private fun notifyAllListeners() {
        for (l in listeners) {
            try {
                l()
            } catch (_: Exception) {
            }
        }
    }
}
