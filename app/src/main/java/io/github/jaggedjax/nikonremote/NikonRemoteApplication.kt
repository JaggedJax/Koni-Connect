package io.github.jaggedjax.nikonremote

import android.app.Application
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager

class NikonRemoteApplication : Application() {
    lateinit var connectionManager: CameraConnectionManager
        private set

    override fun onCreate() {
        super.onCreate()
        connectionManager = CameraConnectionManager(this)
    }
}
