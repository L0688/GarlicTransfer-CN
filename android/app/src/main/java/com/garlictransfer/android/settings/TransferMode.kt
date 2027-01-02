package com.garlictransfer.android.settings

import com.garlictransfer.android.R
import com.garlictransfer.android.root.Ports
import com.garlictransfer.android.root.RootHelper

enum class TransferMode(val label: Int, val hint: Int) {
    AUTO(R.string.mode_auto, R.string.mode_auto_hint),
    ROOTLESS(R.string.mode_rootless, R.string.mode_rootless_hint),
    ROOT(R.string.mode_root, R.string.mode_root_hint);

    fun listener(blocked: Boolean = this != ROOTLESS && Ports.lowPortsBlocked()): ListenerMode = when {
        this == ROOTLESS -> ListenerMode.HIGH
        !blocked -> ListenerMode.STANDARD
        this == ROOT -> ListenerMode.ROOT
        else -> ListenerMode.HIGH
    }

    companion object {
        fun parse(value: String?): TransferMode = entries.firstOrNull { it.name == value } ?: AUTO
    }
}

enum class ListenerMode(val label: Int) {
    STANDARD(R.string.mode_standard), HIGH(R.string.mode_rootless), ROOT(R.string.mode_root)
}

data class ListenerPorts(
    val command: Int,
    val data: Int,
    val discovery: Int,
    val advertisedCommand: Int? = null,
    val reply: Int? = null,
) {
    companion object {
        val STANDARD = ListenerPorts(Ports.COMMAND_PORT, Ports.DATA_PORT, Ports.DISCOVERY_PORT)
        val HIGH = ListenerPorts(11004, 11005, 11006)
        val REDIRECT = ListenerPorts(RootHelper.REDIRECT_COMMAND_PORT, RootHelper.REDIRECT_DATA_PORT,
            RootHelper.REDIRECT_DISCOVERY_PORT, Ports.COMMAND_PORT, RootHelper.REDIRECT_REPLY_PORT)
    }
}
