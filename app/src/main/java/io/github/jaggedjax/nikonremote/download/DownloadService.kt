package io.github.jaggedjax.nikonremote.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.jaggedjax.nikonremote.MainActivity
import io.github.jaggedjax.nikonremote.NikonRemoteApplication
import io.github.jaggedjax.nikonremote.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the process alive and shows progress while [DownloadQueue] works. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val queue = (application as NikonRemoteApplication).downloadQueue
        ensureChannel()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, build(queue.state.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        watcher?.cancel()
        watcher = scope.launch {
            var last: List<Any?>? = null
            queue.state.collect { s ->
                if (!s.active) {
                    val any = s.completed + s.failed > 0
                    ServiceCompat.stopForeground(
                        this@DownloadService,
                        if (any) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    if (any) notifyDone(s)
                    stopSelf()
                } else {
                    val sig = listOf(s.current, s.completed, s.queued, if (s.total > 0) s.done * 100 / s.total else -1)
                    if (sig == last) return@collect
                    last = sig
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(s))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.download_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun build(s: DownloadState): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.downloading, s.current ?: ""))
            .setContentText(getString(R.string.download_progress, s.completed, s.completed + s.queued + 1))
            .setContentIntent(open())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (s.total > 0) b.setProgress(100, (s.done * 100 / s.total).toInt(), false) else b.setProgress(0, 0, true)
        return b.build()
    }

    private fun notifyDone(s: DownloadState) {
        val text = if (s.failed > 0) getString(R.string.download_done_failed, s.completed, s.failed)
        else getString(R.string.download_done, s.completed)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
    }

    private companion object {
        const val CHANNEL = "downloads"
        const val NOTIFICATION_ID = 1
    }
}
