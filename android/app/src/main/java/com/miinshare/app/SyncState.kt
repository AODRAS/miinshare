package com.miinshare.app

import java.util.concurrent.CopyOnWriteArraySet

/** 仅内存态的同步状态与待确认连接设备，进程退出自动清空。 */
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

    @Volatile
    var connectedEndpoint: String = ""
        private set

    @Volatile
    var pendingConfirmation: DiscoveredPc? = null
        private set

    @Volatile
    var isMainActivityForeground: Boolean = false

    @Volatile
    var lastSentByPhoneText: String? = null

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun updateStatus(newStatus: Status, endpoint: String = connectedEndpoint) {
        status = newStatus
        connectedEndpoint = if (newStatus == Status.STOPPED) "" else endpoint
        notifyAllListeners()
    }

    fun updateSnapshot(snapshot: ClipboardSnapshot?) {
        latestSnapshot = snapshot
        notifyAllListeners()
    }

    fun setPendingConfirmation(pc: DiscoveredPc?) {
        pendingConfirmation = pc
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
