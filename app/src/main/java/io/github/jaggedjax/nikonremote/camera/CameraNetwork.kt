package io.github.jaggedjax.nikonremote.camera

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import java.net.Inet4Address
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

class CameraNetworkException(message: String) : Exception(message)

/**
 * Locates or joins the camera's Wi-Fi [Network]. Only the PTP/IP sockets are bound to it
 * (via [Network.getSocketFactory]); the process default route is left alone.
 */
class CameraNetwork(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var heldCallback: ConnectivityManager.NetworkCallback? = null

    /** Manual flow: wait for an already-joined Wi-Fi network on the camera subnet. */
    suspend fun awaitJoined(timeoutMs: Long = 10_000, onLost: () -> Unit): Network {
        release()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    private var found: Network? = null

                    override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                        if (found == null && isCamera(network, lp)) {
                            found = network
                            if (cont.isActive) cont.resume(network)
                        }
                    }

                    override fun onLost(network: Network) {
                        if (network == found) onLost()
                    }
                }
                heldCallback = cb
                cm.registerNetworkCallback(request, cb)
                cont.invokeOnCancellation { release() }
            }
        } ?: run {
            release()
            throw CameraNetworkException("Camera Wi-Fi not found. Join the camera's network first.")
        }
    }

    /** In-app flow (API 29+): system shows a picker; connection lasts until [release]. */
    @SuppressLint("NewApi") // guarded by the SDK_INT check below
    suspend fun join(ssid: String, passphrase: String, timeoutMs: Int = 30_000, onLost: () -> Unit): Network {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "In-app join needs Android 10+" }
        release()
        val spec = WifiNetworkSpecifier.Builder().apply {
            if (ssid.isBlank()) {
                setSsidPattern(PatternMatcher(CameraSubnet.SSID_PREFIX, PatternMatcher.PATTERN_PREFIX))
            } else {
                setSsid(ssid)
            }
            if (passphrase.isNotEmpty()) setWpa2Passphrase(passphrase)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        return suspendCancellableCoroutine { cont ->
            val cb = object : ConnectivityManager.NetworkCallback() {
                private var found: Network? = null

                override fun onAvailable(network: Network) {
                    found = network
                    if (cont.isActive) cont.resume(network)
                }

                override fun onUnavailable() {
                    if (cont.isActive) cont.resumeWithException(CameraNetworkException("Could not join the camera's Wi-Fi."))
                }

                override fun onLost(network: Network) {
                    if (network == found) onLost()
                }
            }
            heldCallback = cb
            cm.requestNetwork(request, cb, timeoutMs)
            cont.invokeOnCancellation { release() }
        }
    }

    fun release() {
        heldCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        heldCallback = null
    }

    private fun isCamera(network: Network, lp: LinkProperties): Boolean {
        val onSubnet = lp.linkAddresses.any { (it.address as? Inet4Address)?.address?.let(CameraSubnet::isCameraSubnet) == true } ||
            lp.routes.any { (it.gateway as? Inet4Address)?.address?.let(CameraSubnet::isCameraGateway) == true }
        if (!onSubnet) return false
        // SSID is redacted without location permission; only use it when readable.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = cm.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
            val ssid = info?.ssid?.trim('"')
            if (ssid != null && ssid != "<unknown ssid>" && !ssid.startsWith(CameraSubnet.SSID_PREFIX)) return false
        }
        return true
    }
}
