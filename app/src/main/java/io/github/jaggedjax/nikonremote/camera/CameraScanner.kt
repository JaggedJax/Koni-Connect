package io.github.jaggedjax.nikonremote.camera

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import androidx.core.location.LocationManagerCompat
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import io.github.jaggedjax.nikonremote.settings.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A Wi-Fi network seen in a scan. */
data class NearbyNetwork(val ssid: String, val bssid: String, val level: Int, val secured: Boolean, val isCamera: Boolean) {
    /** Signal strength from 0 (weak) to 3 (strong). */
    val bars: Int get() = WifiManager.calculateSignalLevel(level, 4)
}

/**
 * Lists nearby Wi-Fi networks. Needs ACCESS_FINE_LOCATION and location switched on. Android allows only
 * 4 scans per 2 minutes, so [start] asks for one scan and otherwise shows the latest cached results.
 */
class CameraScanner(private val context: Context) {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val _results = MutableStateFlow<List<NearbyNetwork>>(emptyList())
    private var receiver: BroadcastReceiver? = null
    private var savedSsid: String = ""

    val results: StateFlow<List<NearbyNetwork>> = _results.asStateFlow()

    val locationEnabled: Boolean
        get() = context.getSystemService(LocationManager::class.java)?.let { LocationManagerCompat.isLocationEnabled(it) } == true

    @SuppressLint("MissingPermission")
    fun start(savedSsid: String) {
        stop()
        this.savedSsid = savedSsid
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = publish()
        }
        receiver = r
        ContextCompat.registerReceiver(context, r, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        publish()
        @Suppress("DEPRECATION")
        val started = runCatching { wifi.startScan() }.getOrDefault(false)
        AppLog.add("Wi-Fi scan requested: started=$started")
    }

    fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
    }

    @SuppressLint("MissingPermission")
    private fun publish() {
        val raw = try {
            wifi.scanResults
        } catch (e: SecurityException) {
            AppLog.add("Scan results denied: $e")
            return
        }
        _results.value = raw.asSequence()
            .filter { it.ssidText().isNotBlank() }
            .groupBy { it.ssidText() }
            .map { (_, group) -> group.maxBy { it.level } }
            .map {
                val ssid = it.ssidText()
                NearbyNetwork(ssid, it.BSSID, it.level, secured(it), ssid.startsWith(CameraSubnet.SSID_PREFIX) || ssid == savedSsid)
            }
            .sortedByDescending { it.level }
            .toList()
    }

    private fun ScanResult.ssidText(): String =
        if (android.os.Build.VERSION.SDK_INT >= 33) wifiSsid?.toString()?.trim('"').orEmpty()
        else @Suppress("DEPRECATION") SSID.orEmpty()

    private fun secured(r: ScanResult) = listOf("WPA", "WEP", "SAE", "PSK", "EAP").any { r.capabilities.contains(it) }
}
