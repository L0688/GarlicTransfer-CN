package com.garlictransfer.android.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.garlictransfer.android.MainActivity
import com.garlictransfer.android.R
import com.garlictransfer.android.db.AndroidSqlDbFactory
import com.garlictransfer.android.root.PortLease
import com.garlictransfer.android.root.PortMode
import com.garlictransfer.android.root.Ports
import com.garlictransfer.android.root.RootHelper
import com.garlictransfer.android.session.TransferLocks
import com.garlictransfer.android.settings.AppSettings
import com.garlictransfer.core.UploadConfig
import com.garlictransfer.core.localsaves.UploadSnapshot
import com.garlictransfer.core.oracle.HtosDeriver
import com.garlictransfer.core.source.UploadServer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground host for the emulated "source console". Revalidates the confirmed
 * snapshot, binds the Data Transfer ports via UploadServer, and reports through
 * UploadController. Stops itself on a terminal state or on ACTION_STOP.
 */
class UploadService : Service() {

    companion object {
        const val ACTION_STOP = "com.garlictransfer.android.upload.STOP"
        private const val EXTRA_TICKET = "prepared"
        private const val CHANNEL_ID = "transfers"
        private const val NOTIFICATION_ID = 1007
        const val PORT_HOLDER = "upload"

        // Closing the server and the ports outlives the service: Android can
        // destroy it before the work is done.
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun startIntent(context: Context, ticket: String): Intent =
            Intent(context, UploadService::class.java).putExtra(EXTRA_TICKET, ticket)

        fun stopIntent(context: Context): Intent = Intent(context, UploadService::class.java).setAction(ACTION_STOP)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // One clean-up for each start, whoever asks first (Stop, the end, Android).
    private val stopping = AtomicBoolean(true)
    @Volatile
    private var lastStartId = 0
    private var hosting: Job? = null
    private var activeSnapshot: UploadSnapshot? = null
    private val locks by lazy { TransferLocks(this, "upload", broadcasts = true) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent == null || intent.action == ACTION_STOP) {
            if (!stopHosting()) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        startForegroundNotification()
        locks.acquire()
        stopping.set(false)
        hosting?.cancel()
        val prepared = UploadController.take(intent.getStringExtra(EXTRA_TICKET).orEmpty())
        if (prepared == null) {
            UploadController.setState(UploadState.Error(getString(R.string.library_issue_changed)))
            stopHosting()
            return START_NOT_STICKY
        }
        synchronized(this) { activeSnapshot = prepared.snapshot }
        hosting = scope.launch {
            launch { host(prepared) }
            UploadController.state.collect { state ->
                if (state is UploadState.Done || state is UploadState.Error) {
                    delay(400)
                    stopHosting()
                }
            }
        }
        // A killed upload cannot go on by itself: the PS5 starts over.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopHosting()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopHosting()
        super.onTaskRemoved(rootIntent)
    }

    private fun host(prepared: UploadController.Prepared) {
        try {
            UploadController.setState(UploadState.Preparing)
            val settings = AppSettings.load(this)
            val snapshot = prepared.snapshot
            snapshot.verify(AndroidSqlDbFactory, prepared.user.id, snapshot.entryIds)
            if (stopping.get()) return
            UploadController.appendLog(getString(R.string.upload_metadata_ready, snapshot.entryIds.size, prepared.user.name))
            // Older kernels: root redirects 1004-1006 to high ports (RootHelper.openPorts).
            val redirect = UploadController.portMode == PortMode.REDIRECT
            val config = UploadConfig(
                metadataPath = snapshot.metadata.absolutePath,
                assetsPath = snapshot.assets.absolutePath,
                manifestPath = snapshot.manifest.absolutePath,
                commandPort = if (redirect) RootHelper.REDIRECT_COMMAND_PORT else Ports.COMMAND_PORT,
                dataPort = if (redirect) RootHelper.REDIRECT_DATA_PORT else Ports.DATA_PORT,
                discoveryPort = if (redirect) RootHelper.REDIRECT_DISCOVERY_PORT else Ports.DISCOVERY_PORT,
                // Redirected by iptables: the PS5 still connects to 1004.
                advertisedCommandPort = if (redirect) Ports.COMMAND_PORT else null,
                replyPort = if (redirect) RootHelper.REDIRECT_REPLY_PORT else null,
                oracleHost = settings.oracleHost,
                oraclePort = settings.oraclePort,
                systemVersion = settings.systemVersion,
                useLocalPsk = false,
                advertiseGlobalIpv6 = settings.uploadGlobalIpv6,
            )
            val deriver = if (settings.useRemoteOracle && settings.serverUrl.isNotBlank()) {
                HtosDeriver(settings.serverUrl, settings.workerKey, onLog = UploadController::appendLog)
            } else {
                null
            }
            val newServer = UploadServer(config, AndroidSqlDbFactory, UploadController.listener(this), deriver)
            synchronized(this) {
                if (stopping.get()) return
                UploadController.attach(newServer)
            }
            newServer.start()
            // Stopped while it was starting: nothing may stay open.
            if (stopping.get()) UploadController.stopServer()
        } catch (failure: Exception) {
            if (stopping.get()) return
            UploadController.appendLog(getString(R.string.log_error, failure.message ?: failure.javaClass.simpleName))
            UploadController.setState(UploadState.Error(failure.message ?: getString(R.string.upload_server_failed)))
        }
    }

    /** False when nothing was left to stop. */
    private fun stopHosting(): Boolean {
        if (!stopping.compareAndSet(false, true)) return false
        val app = applicationContext
        val snapshot = synchronized(this) { activeSnapshot.also { activeSnapshot = null } }
        cleanup.launch {
            UploadController.stopServer()
            snapshot?.close()
            UploadController.takePortMode()?.let { mode -> PortLease.close(app, mode) }
            locks.release()
            ServiceCompat.stopForeground(this@UploadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            // Not when a new upload was started meanwhile.
            stopSelfResult(lastStartId)
            UploadController.stopped()
            // Last: only now can another transfer open the ports.
            PortLease.free(PORT_HOLDER)
        }
        return true
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val intent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(getString(R.string.notification_hosting))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }
}
