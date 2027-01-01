package com.garlictransfer.android.root

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bound by libsu only. This is not an exported Android service. */
class SaveFileService : RootService() {
    override fun onBind(intent: Intent): IBinder = FileSystemManager.getService()
}

/** A single opt-in browser session. Paths never enter a shell command. */
internal class SaveRootConnection(private val disconnected: () -> Unit) : ServiceConnection, AutoCloseable {
    private val ready = CompletableDeferred<FileSystemManager?>()
    private var closed = false

    suspend fun connect(context: Context): FileSystemManager? {
        if (!withContext(Dispatchers.IO) { RootHelper.requestRoot() } || closed) return null
        RootService.bind(Intent(context, SaveFileService::class.java), this)
        return withTimeoutOrNull(12_000) { ready.await() }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed) RootService.unbind(this)
        else ready.complete(runCatching { FileSystemManager.getRemote(binder) }.getOrNull())
    }

    override fun onServiceDisconnected(name: ComponentName) {
        if (!ready.complete(null) && !closed) disconnected()
    }
    override fun onNullBinding(name: ComponentName) { ready.complete(null) }

    override fun close() {
        if (closed) return
        closed = true
        ready.complete(null)
        RootService.unbind(this)
    }
}
