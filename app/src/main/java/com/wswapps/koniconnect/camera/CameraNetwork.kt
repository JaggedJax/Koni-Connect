package com.wswapps.koniconnect.camera

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import androidx.annotation.RequiresApi
import com.wswapps.koniconnect.settings.AppLog
import java.net.Inet4Address
import java.net.InetSocketAddress
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/** Which access point to join. A blank [ssid] means "any Nikon_WU2_…" (Android shows its picker). */
data class WifiTarget(val ssid: String = "", val bssid: String? = null, val passphrase: String = "") {
    override fun toString() = "WifiTarget(ssid=$ssid, bssid=$bssid)"
}

/** SSID/BSSID as read from the joined network; null parts were redacted by Android. */
data class JoinedWifi(val ssid: String?, val bssid: String?)

/**
 * Locates or joins the camera's Wi-Fi [Network]. Only the PTP/IP sockets are bound to it
 * (via [Network.getSocketFactory]); the process default route is left alone.
 */
class CameraNetwork(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var heldCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var joined: JoinedWifi? = null
        private set

    /** The network last returned by [join] or [awaitJoined]; null after [release]. */
    @Volatile
    var current: Network? = null
        private set

    private interface Listener {
        fun onAvailable(network: Network) {}
        fun onUnavailable() {}
        fun onLost(network: Network) {}
        fun onLosing(network: Network, maxMsToLive: Int) {}
        fun onLinkProperties(network: Network, lp: LinkProperties) {}
        fun onCapabilities(network: Network, caps: NetworkCapabilities) {}
    }

    private open class Forward(val l: Listener) : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = l.onAvailable(network)
        override fun onUnavailable() = l.onUnavailable()
        override fun onLost(network: Network) = l.onLost(network)
        override fun onLosing(network: Network, maxMsToLive: Int) = l.onLosing(network, maxMsToLive)
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = l.onLinkProperties(network, lp)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = l.onCapabilities(network, caps)
    }

    /** Asks Android not to redact SSID/BSSID (still needs location permission to take effect). */
    @RequiresApi(Build.VERSION_CODES.S)
    private class ForwardWithLocation(val l: Listener) : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
        override fun onAvailable(network: Network) = l.onAvailable(network)
        override fun onUnavailable() = l.onUnavailable()
        override fun onLost(network: Network) = l.onLost(network)
        override fun onLosing(network: Network, maxMsToLive: Int) = l.onLosing(network, maxMsToLive)
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = l.onLinkProperties(network, lp)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = l.onCapabilities(network, caps)
    }

    @SuppressLint("NewApi")
    private fun callback(l: Listener): ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ForwardWithLocation(l) else Forward(l)

    private fun infoOf(caps: NetworkCapabilities): JoinedWifi? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val info = caps.transportInfo as? WifiInfo ?: return null
        val ssid = info.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        val bssid = info.bssid?.takeIf { it != "02:00:00:00:00:00" }
        return if (ssid != null || bssid != null) JoinedWifi(ssid, bssid) else null
    }

    private fun recordInfo(caps: NetworkCapabilities) {
        infoOf(caps)?.let { joined = it }
        noteSignal(caps)
    }

    /** Last signal strength (dBm) and when it was seen; shown if the link drops. */
    private class Signal(val dbm: Int, val at: Long)

    @Volatile
    private var lastSignal: Signal? = null

    private fun noteSignal(caps: NetworkCapabilities) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val info = caps.transportInfo as? WifiInfo ?: return
        info.rssi.takeIf { it > -127 }?.let { lastSignal = Signal(it, System.currentTimeMillis()) }
    }

    /** Signal at the last report, for the log. */
    fun signalSummary(): String =
        lastSignal?.let { "${it.dbm} dBm ${(System.currentTimeMillis() - it.at) / 1000} s ago" } ?: "unknown"

    /**
     * Manual flow: waits, with no time limit, for an already-joined Wi-Fi network on the camera subnet
     * that answers on the PTP/IP port. A network that fails the check (e.g. a home router on 192.168.1.x)
     * is skipped via [onRejected] and the wait continues. Cancel the calling coroutine to stop waiting.
     */
    suspend fun awaitJoined(onRejected: () -> Unit, onLost: () -> Unit): Network {
        release()
        joined = null
        lastSignal = null
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val candidates = Channel<Network>(Channel.UNLIMITED)
        val seen = java.util.Collections.synchronizedSet(HashSet<Network>())
        val accepted = java.util.concurrent.atomic.AtomicReference<Network?>()
        val cb = callback(object : Listener {
            override fun onLinkProperties(network: Network, lp: LinkProperties) {
                if (seen.add(network) && isCamera(network, lp)) {
                    AppLog.add("NetworkCallback: camera-like network $network")
                    candidates.trySend(network)
                }
            }

            override fun onCapabilities(network: Network, caps: NetworkCapabilities) {
                if (network == accepted.get()) recordInfo(caps)
            }

            override fun onLosing(network: Network, maxMsToLive: Int) {
                AppLog.add("NetworkCallback: onLosing $network in $maxMsToLive ms (Android is dropping it)")
            }

            override fun onLost(network: Network) {
                AppLog.add("NetworkCallback: onLost $network")
                seen.remove(network)
                if (network == accepted.get()) onLost()
            }
        })
        heldCallback = cb
        AppLog.add("Waiting for an already-joined camera network")
        try {
            cm.registerNetworkCallback(request, cb)
            for (candidate in candidates) {
                // A readable Nikon SSID is proof enough; only unverified networks get the port check.
                if (ssidOf(candidate)?.startsWith(CameraSubnet.SSID_PREFIX) == true || probe(candidate)) {
                    accepted.set(candidate)
                    cm.getNetworkCapabilities(candidate)?.let(::recordInfo)
                    current = candidate
                    return candidate
                }
                AppLog.add("Probe of $CAMERA_HOST:$PTP_IP_PORT failed on $candidate; ignoring it and waiting")
                onRejected()
            }
        } catch (e: Throwable) {
            release()
            throw e
        }
        throw IllegalStateException("unreachable")
    }

    /** In-app flow (API 29+): system shows a picker (or joins silently for an exact SSID); lasts until [release]. */
    @SuppressLint("NewApi") // guarded by the SDK_INT check below
    suspend fun join(target: WifiTarget, timeoutMs: Int = 30_000, onLost: () -> Unit): Network {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "In-app join needs Android 10+" }
        release()
        joined = null
        lastSignal = null
        val spec = WifiNetworkSpecifier.Builder().apply {
            if (target.ssid.isBlank()) {
                setSsidPattern(PatternMatcher(CameraSubnet.SSID_PREFIX, PatternMatcher.PATTERN_PREFIX))
            } else {
                setSsid(target.ssid)
                target.bssid?.let { b -> runCatching { MacAddress.fromString(b) }.getOrNull()?.let(::setBssid) }
            }
            if (target.passphrase.isNotEmpty()) setWpa2Passphrase(target.passphrase)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        AppLog.add("Requesting network: ssid='${target.ssid}' bssid=${target.bssid} (${if (target.ssid.isBlank()) "pattern" else "exact"})")
        return suspendCancellableCoroutine { cont ->
            val cb = callback(object : Listener {
                private var found: Network? = null

                override fun onAvailable(network: Network) {
                    AppLog.add("NetworkCallback: onAvailable $network")
                    found = network
                    current = network
                    if (cont.isActive) cont.resume(network)
                }

                override fun onCapabilities(network: Network, caps: NetworkCapabilities) {
                    if (network == found) recordInfo(caps)
                }

                override fun onUnavailable() {
                    AppLog.add("NetworkCallback: onUnavailable")
                    if (cont.isActive) cont.resumeWithException(CameraNetworkException(NetworkFailure.JoinFailed, "Could not join the camera's Wi-Fi"))
                }

                override fun onLosing(network: Network, maxMsToLive: Int) {
                    AppLog.add("NetworkCallback: onLosing $network in $maxMsToLive ms (Android is dropping it)")
                }

                override fun onLost(network: Network) {
                    AppLog.add("NetworkCallback: onLost $network")
                    if (network == found) onLost()
                }
            })
            heldCallback = cb
            cm.requestNetwork(request, cb, timeoutMs)
            cont.invokeOnCancellation { release() }
        }
    }

    /**
     * Reads the name of the network last joined, for when location permission arrived after joining: Android sends
     * a newly registered callback the network's current details, now without the name redacted. Null if it stays hidden.
     */
    @SuppressLint("NewApi")
    suspend fun readJoined(timeoutMs: Long = 2_000): JoinedWifi? {
        val net = current ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        var cb: ConnectivityManager.NetworkCallback? = null
        try {
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    cb = callback(object : Listener {
                        override fun onCapabilities(network: Network, caps: NetworkCapabilities) {
                            if (network != net) return
                            // This callback's own details: [joined] may still hold another network's.
                            val j = infoOf(caps) ?: return
                            joined = j
                            if (j.ssid != null && cont.isActive) cont.resume(j)
                        }
                    }).also { cm.registerNetworkCallback(request, it) }
                }
            }
        } finally {
            cb?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    fun release() {
        heldCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        heldCallback = null
        current = null
    }

    /** True if something on [network] accepts a TCP connection at the camera's PTP/IP address. */
    private suspend fun probe(network: Network): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            network.socketFactory.createSocket().use { it.connect(InetSocketAddress(CAMERA_HOST, PTP_IP_PORT), PROBE_TIMEOUT_MS) }
        }.isSuccess
    }

    private fun isCamera(network: Network, lp: LinkProperties): Boolean {
        val onSubnet = lp.linkAddresses.any { (it.address as? Inet4Address)?.address?.let(CameraSubnet::isCameraSubnet) == true } ||
            lp.routes.any { (it.gateway as? Inet4Address)?.address?.let(CameraSubnet::isCameraGateway) == true }
        if (!onSubnet) return false
        // SSID is redacted without location permission; only use it when readable.
        val ssid = ssidOf(network)
        return ssid == null || ssid.startsWith(CameraSubnet.SSID_PREFIX)
    }

    private fun ssidOf(network: Network): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val info = cm.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
        return info?.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }

    private companion object {
        const val CAMERA_HOST = "192.168.1.1"
        const val PTP_IP_PORT = 15740
        const val PROBE_TIMEOUT_MS = 1_500
    }
}
