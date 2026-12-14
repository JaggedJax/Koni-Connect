package com.wswapps.koniconnect.service

import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.download.DownloadState

/** What the ongoing notification reports about the camera session and photo sync. */
sealed interface SyncStatus {
    data class Reconnecting(val model: String, val syncOn: Boolean) : SyncStatus

    /** [file] is null while the queue is waiting for the card listing. */
    data class Transferring(val index: Int, val total: Int, val file: String?, val percent: Int) : SyncStatus

    data class StorageFull(val waiting: Int) : SyncStatus
    data class Failed(val files: Int) : SyncStatus

    /** Photos are waiting but nothing is transferring. */
    data class Paused(val waiting: Int) : SyncStatus

    /** Sync is on and everything is up to date. */
    data class Waiting(val synced: Int, val lastAt: Long) : SyncStatus

    /** Connected with sync off. */
    data object Connected : SyncStatus
}

fun syncStatus(c: ConnectionState, d: DownloadState, syncOn: Boolean): SyncStatus = when {
    c is ConnectionState.Reconnecting -> SyncStatus.Reconnecting(c.model, syncOn)
    d.active -> SyncStatus.Transferring(
        d.completed + 1, d.completed + d.queued + 1, d.current, if (d.total > 0) (d.done * 100 / d.total).toInt() else -1,
    )
    d.error == R.string.err_storage_full && d.queued > 0 -> SyncStatus.StorageFull(d.queued)
    d.failedFiles > 0 -> SyncStatus.Failed(d.failedFiles)
    d.paused -> SyncStatus.Paused(d.queued)
    syncOn -> SyncStatus.Waiting(d.savedTotal, d.lastSavedAt)
    else -> SyncStatus.Connected
}
