package io.github.jaggedjax.nikonremote.camera

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/** Reference-counted CPU wake lock and Wi-Fi lock, held while a transfer or card listing runs. */
class KeepAwake(context: Context) {
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NikonRemote:work").apply { setReferenceCounted(false) }

    // LOW_LATENCY is only honoured with the screen on and the app in the foreground; HIGH_PERF (deprecated) still works in the background.
    @Suppress("DEPRECATION")
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(
        WifiManager.WIFI_MODE_FULL_HIGH_PERF,
        "NikonRemote:wifi",
    )?.apply { setReferenceCounted(false) }

    private var holders = 0

    @Synchronized
    fun acquire() {
        if (holders++ > 0) return
        wake.acquire(MAX_HOLD_MS)
        runCatching { wifi?.acquire() }
    }

    @Synchronized
    fun release() {
        if (holders == 0 || --holders > 0) return
        if (wake.isHeld) wake.release()
        runCatching { if (wifi?.isHeld == true) wifi.release() }
    }

    inline fun <T> hold(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private companion object {
        const val MAX_HOLD_MS = 4L * 60 * 60 * 1000
    }
}
