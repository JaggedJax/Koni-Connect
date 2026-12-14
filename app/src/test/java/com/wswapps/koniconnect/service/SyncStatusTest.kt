package com.wswapps.koniconnect.service

import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.download.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncStatusTest {
    private val connected = ConnectionState.Connected("Z6", "123")

    @Test fun transferringShowsPositionAndPercent() {
        val d = DownloadState(active = true, current = "DSC_1.NEF", done = 25, total = 100, queued = 2, completed = 1)
        assertEquals(SyncStatus.Transferring(2, 4, "DSC_1.NEF", 25, syncOn = true), syncStatus(connected, d, syncOn = true))
    }

    @Test fun unknownSizeHasNoPercent() {
        val d = DownloadState(active = true, current = "a.jpg", total = 0)
        assertEquals(-1, (syncStatus(connected, d, syncOn = false) as SyncStatus.Transferring).percent)
    }

    @Test fun manualDownloadIsNotCalledSync() {
        val d = DownloadState(active = true, current = "a.jpg")
        assertEquals(false, (syncStatus(connected, d, syncOn = false) as SyncStatus.Transferring).syncOn)
    }

    @Test fun reconnectingWinsOverEverything() {
        val d = DownloadState(active = true, current = "a.jpg")
        assertEquals(SyncStatus.Reconnecting("Z6", true), syncStatus(ConnectionState.Reconnecting("Z6", "123", 2), d, syncOn = true))
    }

    @Test fun storageFullOnlyWhileFilesWait() {
        val full = DownloadState(error = R.string.err_storage_full, queued = 3, paused = true)
        assertEquals(SyncStatus.StorageFull(3), syncStatus(connected, full, syncOn = true))
        assertEquals(SyncStatus.Waiting(0, 0), syncStatus(connected, DownloadState(error = R.string.err_storage_full), syncOn = true))
    }

    @Test fun failedFilesAreReportedWhenIdle() {
        assertEquals(SyncStatus.Failed(2), syncStatus(connected, DownloadState(failedFiles = 2), syncOn = true))
    }

    @Test fun waitingFilesWithNoTransferArePaused() {
        assertEquals(SyncStatus.Paused(4), syncStatus(connected, DownloadState(paused = true, queued = 4), syncOn = true))
    }

    @Test fun problemsAreNotCalledSyncProblemsWhenSyncIsOff() {
        assertEquals(SyncStatus.Connected, syncStatus(connected, DownloadState(failedFiles = 2), syncOn = false))
        assertEquals(SyncStatus.Connected, syncStatus(connected, DownloadState(paused = true, queued = 4), syncOn = false))
        assertEquals(SyncStatus.Connected, syncStatus(connected, DownloadState(error = R.string.err_storage_full, queued = 3), syncOn = false))
    }

    @Test fun beforeTheSessionIsUpThereIsNoCameraName() {
        assertEquals(SyncStatus.Connecting, syncStatus(ConnectionState.Connecting, DownloadState(), syncOn = true))
        assertEquals(SyncStatus.Connecting, syncStatus(ConnectionState.JoiningWifi, DownloadState(), syncOn = false))
    }

    @Test fun idleWithSyncOnReportsTotals() {
        assertEquals(SyncStatus.Waiting(7, 1234L), syncStatus(connected, DownloadState(savedTotal = 7, lastSavedAt = 1234L), syncOn = true))
    }

    @Test fun idleWithSyncOffIsJustConnected() {
        assertEquals(SyncStatus.Connected, syncStatus(connected, DownloadState(), syncOn = false))
    }
}
