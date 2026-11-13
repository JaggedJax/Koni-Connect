package io.github.jaggedjax.nikonremote.camera

import android.content.Context
import io.github.jaggedjax.nikonremote.ptp.PtpIpClient

class CameraPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    /** Stable client GUID; some Nikon bodies remember it. */
    val guid: ByteArray
        get() {
            prefs.getString(KEY_GUID, null)?.let { hex ->
                if (hex.length == 32) return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
            val fresh = PtpIpClient.newGuid()
            prefs.edit().putString(KEY_GUID, fresh.joinToString("") { "%02x".format(it) }).apply()
            return fresh
        }

    var ssid: String
        get() = prefs.getString(KEY_SSID, "") ?: ""
        set(v) = prefs.edit().putString(KEY_SSID, v).apply()

    var passphrase: String
        get() = prefs.getString(KEY_PASS, "") ?: ""
        set(v) = prefs.edit().putString(KEY_PASS, v).apply()

    /** How the last connection was made: "usb", or a [JoinMode] name. Empty if never connected. */
    var lastMethod: String
        get() = prefs.getString(KEY_METHOD, "") ?: ""
        set(v) = prefs.edit().putString(KEY_METHOD, v).apply()

    private companion object {
        const val KEY_METHOD = "last_method"
        const val KEY_GUID = "guid"
        const val KEY_SSID = "ssid"
        const val KEY_PASS = "passphrase"
    }
}
