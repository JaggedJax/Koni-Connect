package com.wswapps.koniconnect.camera

import androidx.annotation.StringRes
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.ptp.PtpInitException
import com.wswapps.koniconnect.ptp.PtpResponseException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class NetworkFailure { JoinFailed, WifiLost }

class CameraNetworkException(val failure: NetworkFailure, message: String) : Exception(message)

class UsbUnpluggedException(cause: Throwable?) : IOException("USB camera unplugged", cause)

/** Maps an exception to a user-facing string; the raw text goes to the log only. */
@StringRes
fun errorMessage(t: Throwable?): Int {
    var e = t
    while (e != null) {
        when (e) {
            is CameraNetworkException -> return when (e.failure) {
                NetworkFailure.JoinFailed -> R.string.err_wifi_join
                NetworkFailure.WifiLost -> R.string.err_wifi_lost
            }
            is UsbUnpluggedException -> return R.string.err_usb_unplugged
            is PtpResponseException -> if (e.code == DEVICE_BUSY) return R.string.err_camera_busy
            is PtpInitException -> return R.string.err_camera_refused
            is SocketException -> if (isNetworkBindBlocked(e)) return R.string.err_network_bind_blocked
            is ConnectException, is SocketTimeoutException, is NoRouteToHostException, is UnknownHostException ->
                return R.string.err_camera_unreachable
            is EOFException -> return R.string.err_camera_disconnected
            is SecurityException -> return R.string.err_permission
            is IOException -> if (e.message?.let { it.startsWith("USB write failed") || it.startsWith("USB read failed") || it.startsWith("Could not claim USB") } == true) {
                return R.string.err_usb_unresponsive
            } else if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space left", true) == true) {
                return R.string.err_storage_full
            }
        }
        e = e.cause?.takeIf { it !== e }
    }
    return R.string.err_generic
}

/** Android refused to bind the socket to the camera network, typically because a VPN or DNS app is active. */
fun isNetworkBindBlocked(e: Throwable): Boolean =
    e is SocketException && e.message?.contains("Binding socket to network") == true

private const val DEVICE_BUSY = 0x2019
