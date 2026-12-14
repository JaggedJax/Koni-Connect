package com.wswapps.koniconnect.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.wswapps.koniconnect.MainActivity
import com.wswapps.koniconnect.KoniConnectApplication
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.download.DownloadState
import com.wswapps.koniconnect.settings.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Runs for as long as the app has a camera session, so the process is not frozen in the background.
 * Shows connection and download progress, and closes the session after a grace period in the
 * background with nothing to do.
 */
class CameraService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var graceJob: Job? = null
    private var model = ""
    private var holdingAwake = false
    private var refreshJob: Job? = null

    private val app get() = application as KoniConnectApplication

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> app.connectionManager.disconnect()
            ACTION_CANCEL_DOWNLOADS -> app.downloadQueue.cancelDownloads()
        }
        ensureChannel()
        val state = app.connectionManager.state.value
        (state as? ConnectionState.Connected)?.let { model = it.model }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, build(syncStatus(state, app.downloadQueue.state.value, app.downloadQueue.prefs.autoSyncOn), app.downloadQueue.state.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        if (watcher == null) watcher = scope.launch { watch() }
        return START_NOT_STICKY
    }

    private suspend fun watch() {
        val manager = app.connectionManager
        val queue = app.downloadQueue
        val notifications = getSystemService(NotificationManager::class.java)
        var last: Pair<SyncStatus, String>? = null
        var wasActive = false
        var hadSession = false
        combine(manager.state, queue.state, app.foreground, queue.prefs.autoDownloadFlow) { c, d, fg, on -> listOf(c, d, fg, on) }.collect { v ->
            val c = v[0] as ConnectionState
            val d = v[1] as DownloadState
            val fg = v[2] as Boolean
            val syncOn = v[3] as Boolean
            if (c is ConnectionState.Idle || c is ConnectionState.Disconnected) {
                // With sync on and the phone put away, say so when the camera drops for good; the ongoing one is going away.
                if (c is ConnectionState.Disconnected && hadSession && syncOn && !fg) notifyStopped()
                hadSession = false // once per drop; later emissions before the service stops must not alert again
                stopSelfAndNotification()
                return@collect
            }
            notifications.cancel(STOPPED_NOTIFICATION_ID)
            if (c is ConnectionState.Connected || c is ConnectionState.Reconnecting) hadSession = true
            (c as? ConnectionState.Connected)?.let { model = it.model }
            (c as? ConnectionState.Reconnecting)?.let { model = it.model }
            // Keep the CPU and Wi-Fi radio awake for the whole session; with the screen off they would otherwise
            // sleep, the keep-alive polling would stall and the camera would drop the session.
            setAwake(c is ConnectionState.Connected || c is ConnectionState.Reconnecting || c is ConnectionState.Connecting)
            if (wasActive && !d.active && d.completed + d.failed > 0) notifyDone(d)
            wasActive = d.active
            // Sync keeps the session open for as long as it is on, however long the phone is put away.
            updateGrace(c is ConnectionState.Connected && !fg && !d.active && d.queued == 0 && !syncOn)
            val status = syncStatus(c, d, syncOn)
            // The camera's name arrives after the first notification is built, and not every status carries it.
            val key = status to model
            if (key == last) return@collect
            last = key
            notifications.notify(NOTIFICATION_ID, build(status, d))
        }
    }

    /** Starts or cancels the countdown that closes an idle session while the app is in the background. */
    private fun updateGrace(idle: Boolean) {
        if (!idle) {
            graceJob?.cancel()
            graceJob = null
            return
        }
        val minutes = app.appPrefs.backgroundGraceMinutes
        if (graceJob != null || minutes <= 0) return
        graceJob = scope.launch {
            delay(minutes * 60_000L)
            if (app.downloadQueue.prefs.autoSyncOn) { // sync was switched on meanwhile
                graceJob = null
                return@launch
            }
            AppLog.add("Closing the session after $minutes min in the background")
            app.connectionManager.disconnect(forBackground = true)
        }
    }

    private fun setAwake(awake: Boolean) {
        if (awake == holdingAwake) return
        holdingAwake = awake
        refreshJob?.cancel()
        refreshJob = null
        if (awake) {
            app.keepAwake.acquire()
            // The wake lock times out after a few hours; renew it for as long as the session lasts.
            refreshJob = scope.launch {
                while (true) {
                    delay(60 * 60_000L)
                    app.keepAwake.refresh()
                }
            }
        } else {
            app.keepAwake.release()
        }
    }

    private fun stopSelfAndNotification() {
        setAwake(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The process may die next, so wait for CloseSession; the camera would otherwise keep the old session.
        app.connectionManager.disconnectBlocking()
        stopSelfAndNotification()
    }

    override fun onDestroy() {
        setAwake(false)
        scope.cancel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_LOW))
            // Audible, unlike the quiet ongoing status: this one has to reach someone with the phone in a pocket.
            manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, getString(R.string.service_alert_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(action: String, label: Int, code: Int) = NotificationCompat.Action(
        0, getString(label),
        PendingIntent.getService(
            this, code, Intent(this, CameraService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ),
    )

    private fun build(status: SyncStatus, d: DownloadState): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // Readable on the lock screen, and shown at once rather than after Android's 10 s deferral.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        when (status) {
            SyncStatus.Connecting -> b.setContentTitle(getString(R.string.state_connecting))
            is SyncStatus.Reconnecting -> {
                b.setContentTitle(getString(R.string.service_reconnecting, status.model))
                if (status.syncOn) b.setContentText(getString(R.string.service_sync_resumes))
            }
            is SyncStatus.Transferring -> {
                b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(getString(if (status.syncOn) R.string.service_syncing else R.string.service_downloading, status.index, status.total))
                    .setContentText(
                        if (status.file == null) getString(R.string.service_sync_preparing)
                        else if (d.total > 0) getString(R.string.service_sync_file, status.file, Formatter.formatShortFileSize(this, d.done), Formatter.formatShortFileSize(this, d.total))
                        else status.file,
                    )
                if (status.percent >= 0) b.setProgress(100, status.percent, false) else b.setProgress(0, 0, true)
                b.addAction(action(ACTION_CANCEL_DOWNLOADS, R.string.cancel_downloads, 2))
            }
            is SyncStatus.StorageFull -> b.setContentTitle(getString(R.string.service_sync_storage_title))
                .setContentText(resources.getQuantityString(R.plurals.service_sync_storage_text, status.waiting, status.waiting))
            is SyncStatus.Failed -> b.setContentTitle(getString(R.string.service_sync_failed_title, model))
                .setContentText(resources.getQuantityString(R.plurals.service_sync_failed_text, status.files, status.files))
            is SyncStatus.Paused -> b.setContentTitle(getString(R.string.service_sync_paused, model))
                .setContentText(resources.getQuantityString(R.plurals.service_sync_paused_text, status.waiting, status.waiting))
            is SyncStatus.Waiting -> b.setContentTitle(getString(R.string.service_sync_on, model))
                .setContentText(
                    if (status.synced > 0) {
                        resources.getQuantityString(
                            R.plurals.service_sync_waiting, status.synced, status.synced,
                            android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(status.lastAt)),
                        )
                    } else getString(R.string.service_sync_waiting_none),
                )
            SyncStatus.Connected -> b.setContentTitle(getString(R.string.service_connected, model))
                .setContentText(getString(R.string.service_idle_text))
        }
        b.addAction(action(ACTION_DISCONNECT, R.string.disconnect, 1))
        return b.build()
    }

    /** The camera went away while sync was on and the phone was put away: a normal, dismissible notification. */
    private fun notifyStopped() {
        val n = NotificationCompat.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.service_sync_stopped_title))
            .setContentText(getString(R.string.service_sync_stopped_text))
            .setContentIntent(open())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(STOPPED_NOTIFICATION_ID, n)
    }

    private fun notifyDone(s: DownloadState) {
        val text = if (s.failed > 0) resources.getQuantityString(R.plurals.download_done_failed, s.completed, s.completed, s.failed)
        else resources.getQuantityString(R.plurals.download_done, s.completed, s.completed)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        // Open shows the file saved last (the newest of the run).
        s.lastSaved?.takeIf { !it.startsWith("file:") }?.let { saved ->
            val uri = Uri.parse(saved)
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            b.addAction(
                0, getString(R.string.open),
                PendingIntent.getActivity(this, 3, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        }
        getSystemService(NotificationManager::class.java).notify(DONE_NOTIFICATION_ID, b.build())
    }

    private companion object {
        const val CHANNEL = "camera"
        const val ALERT_CHANNEL = "sync_alerts"
        const val NOTIFICATION_ID = 1
        const val DONE_NOTIFICATION_ID = 2
        const val STOPPED_NOTIFICATION_ID = 3
        const val ACTION_DISCONNECT = "com.wswapps.koniconnect.DISCONNECT"
        const val ACTION_CANCEL_DOWNLOADS = "com.wswapps.koniconnect.CANCEL_DOWNLOADS"
    }
}
