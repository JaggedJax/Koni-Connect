package com.wswapps.koniconnect

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.KeepAwake
import com.wswapps.koniconnect.service.CameraService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.wswapps.koniconnect.camera.CameraConnectionManager
import com.wswapps.koniconnect.download.BackgroundSync
import com.wswapps.koniconnect.download.DownloadPrefs
import com.wswapps.koniconnect.download.DownloadQueue
import com.wswapps.koniconnect.gallery.CatalogDb
import com.wswapps.koniconnect.ptp.PtpSession
import com.wswapps.koniconnect.settings.AppLog
import com.wswapps.koniconnect.settings.AppPrefs

class KoniConnectApplication : Application() {
    lateinit var connectionManager: CameraConnectionManager
        private set
    lateinit var appPrefs: AppPrefs
        private set
    lateinit var catalog: CatalogDb
        private set
    lateinit var downloadQueue: DownloadQueue
        private set

    lateinit var keepAwake: KeepAwake
        private set

    lateinit var backgroundSync: BackgroundSync
        private set

    private val _foreground = MutableStateFlow(false)

    /** True while any activity of the app is started. */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        PtpSession.logger = AppLog::add
        appPrefs = AppPrefs(this)
        connectionManager = CameraConnectionManager(this, appPrefs)
        catalog = CatalogDb(this)
        keepAwake = KeepAwake(this)
        downloadQueue = DownloadQueue(this, connectionManager, catalog, DownloadPrefs(this), keepAwake)
        backgroundSync = BackgroundSync(connectionManager, downloadQueue, keepAwake)
        connectionManager.keepSessionAlive = { downloadQueue.prefs.autoDownload }

        var started = 0
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++; _foreground.value = true }
            override fun onActivityStopped(activity: Activity) { started--; _foreground.value = started > 0 }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        connectionManager.needsConnection = { _foreground.value || downloadQueue.state.value.let { it.active || it.queued > 0 } }

        // The service runs for as long as there is a session (or a reconnect in progress). Starting it from the
        // background can be refused on Android 12+, so the start is retried whenever the app returns to the foreground.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            combine(connectionManager.state, _foreground) { c, fg -> (c is ConnectionState.Connected || c is ConnectionState.Reconnecting || c is ConnectionState.Connecting) to fg }
                .collect { (active, _) ->
                    if (!active) return@collect
                    try {
                        ContextCompat.startForegroundService(this@KoniConnectApplication, Intent(this@KoniConnectApplication, CameraService::class.java))
                    } catch (e: Exception) {
                        AppLog.add("Could not start the camera service: $e")
                    }
                }
        }
    }
}
