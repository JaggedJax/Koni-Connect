package com.wswapps.koniconnect.camera

import android.content.Context
import com.wswapps.koniconnect.ptp.PtpIpClient
import org.json.JSONObject

/** A camera that connected successfully before; [ssid]/[bssid] may be blank if Android hid them. */
data class SavedCamera(
    val serial: String,
    val model: String,
    val ssid: String,
    val bssid: String?,
    val passphrase: String,
    val transport: String,
    val lastConnected: Long,
) {
    val target get() = WifiTarget(ssid, bssid, passphrase)
}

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

    var saved: SavedCamera?
        get() = prefs.getString(KEY_SAVED, null)?.let { json ->
            runCatching {
                val o = JSONObject(json)
                SavedCamera(
                    o.getString("serial"), o.getString("model"), o.optString("ssid"),
                    o.optString("bssid").ifBlank { null }, o.optString("passphrase"),
                    o.optString("transport"), o.optLong("last"),
                )
            }.getOrNull()
        }
        set(v) {
            val json = v?.let {
                JSONObject()
                    .put("serial", it.serial).put("model", it.model).put("ssid", it.ssid)
                    .put("bssid", it.bssid ?: "").put("passphrase", it.passphrase)
                    .put("transport", it.transport).put("last", it.lastConnected)
                    .toString()
            }
            prefs.edit().putString(KEY_SAVED, json).apply()
        }

    /** SSID/passphrase saved by earlier versions; used until the first successful connect creates a [SavedCamera]. */
    val legacyTarget: WifiTarget?
        get() = prefs.getString("ssid", "")?.takeIf { it.isNotBlank() }?.let { WifiTarget(it, null, prefs.getString("passphrase", "") ?: "") }

    fun clearLegacy() = prefs.edit().remove("ssid").remove("passphrase").remove(KEY_LEARNED_SSID).remove(KEY_LEARNED_BSSID).apply()

    /** Network name seen while a first connect failed; lets the retry join silently instead of showing the picker. */
    var learnedTarget: WifiTarget?
        get() = prefs.getString(KEY_LEARNED_SSID, null)?.takeIf { it.isNotBlank() }
            ?.let { WifiTarget(it, prefs.getString(KEY_LEARNED_BSSID, null)?.takeIf { b -> b.isNotBlank() }) }
        set(v) = prefs.edit().putString(KEY_LEARNED_SSID, v?.ssid).putString(KEY_LEARNED_BSSID, v?.bssid).apply()

    /** Where to connect next: the saved camera, else a name learned from a failed attempt, else the pre-upgrade values, else the pattern. */
    val wifiTarget: WifiTarget get() = saved?.target ?: learnedTarget ?: legacyTarget ?: WifiTarget()

    /** True once the user was asked for location so the camera's Wi-Fi name can be saved. */
    var wifiNameAsked: Boolean
        get() = prefs.getBoolean(KEY_WIFI_NAME_ASKED, false)
        set(v) = prefs.edit().putBoolean(KEY_WIFI_NAME_ASKED, v).apply()

    /** How the last connection was made: "usb", or a [JoinMode] name. Empty if never connected. */
    var lastMethod: String
        get() = prefs.getString(KEY_METHOD, "") ?: ""
        set(v) = prefs.edit().putString(KEY_METHOD, v).apply()

    private companion object {
        const val KEY_METHOD = "last_method"
        const val KEY_GUID = "guid"
        const val KEY_SAVED = "saved_camera"
        const val KEY_LEARNED_SSID = "learned_ssid"
        const val KEY_LEARNED_BSSID = "learned_bssid"
        const val KEY_WIFI_NAME_ASKED = "wifi_name_asked"
    }
}
