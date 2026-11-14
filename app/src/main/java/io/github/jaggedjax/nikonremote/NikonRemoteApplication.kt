package io.github.jaggedjax.nikonremote

import android.app.Application
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.download.DownloadPrefs
import io.github.jaggedjax.nikonremote.download.DownloadQueue
import io.github.jaggedjax.nikonremote.gallery.CatalogDb
import io.github.jaggedjax.nikonremote.ptp.PtpSession
import io.github.jaggedjax.nikonremote.settings.AppLog
import io.github.jaggedjax.nikonremote.settings.AppPrefs

class NikonRemoteApplication : Application() {
    lateinit var connectionManager: CameraConnectionManager
        private set
    lateinit var appPrefs: AppPrefs
        private set
    lateinit var catalog: CatalogDb
        private set
    lateinit var downloadQueue: DownloadQueue
        private set

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        PtpSession.logger = AppLog::add
        appPrefs = AppPrefs(this)
        connectionManager = CameraConnectionManager(this, appPrefs)
        catalog = CatalogDb(this)
        downloadQueue = DownloadQueue(this, connectionManager, catalog, DownloadPrefs(this))
    }
}
