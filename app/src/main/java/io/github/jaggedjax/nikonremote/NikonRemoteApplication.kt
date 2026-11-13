package io.github.jaggedjax.nikonremote

import android.app.Application
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.download.DownloadPrefs
import io.github.jaggedjax.nikonremote.download.DownloadQueue
import io.github.jaggedjax.nikonremote.gallery.CatalogDb

class NikonRemoteApplication : Application() {
    lateinit var connectionManager: CameraConnectionManager
        private set
    lateinit var catalog: CatalogDb
        private set
    lateinit var downloadQueue: DownloadQueue
        private set

    override fun onCreate() {
        super.onCreate()
        connectionManager = CameraConnectionManager(this)
        catalog = CatalogDb(this)
        downloadQueue = DownloadQueue(this, connectionManager, catalog, DownloadPrefs(this))
    }
}
