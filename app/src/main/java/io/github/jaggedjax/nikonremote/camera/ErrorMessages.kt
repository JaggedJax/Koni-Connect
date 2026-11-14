package io.github.jaggedjax.nikonremote.camera

import androidx.annotation.StringRes
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.ptp.PtpInitException
import io.github.jaggedjax.nikonremote.ptp.PtpResponseException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class NetworkFailure { JoinFailed, WifiLost, CameraWifiNotFound, NotCameraNetwork }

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
                NetworkFailure.CameraWifiNotFound -> R.string.err_wifi_not_found
                NetworkFailure.NotCameraNetwork -> R.string.err_not_camera_network
            }
            is UsbUnpluggedException -> return R.string.err_usb_unplugged
            is PtpResponseException -> if (e.code == DEVICE_BUSY) return R.string.err_camera_busy
            is PtpInitException -> return R.string.err_camera_refused
            is ConnectException, is SocketTimeoutException, is NoRouteToHostException, is UnknownHostException ->
                return R.string.err_camera_unreachable
            is SecurityException -> return R.string.err_permission
            is IOException -> if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space left", true) == true) {
                return R.string.err_storage_full
            }
        }
        e = e.cause?.takeIf { it !== e }
    }
    return R.string.err_generic
}

private const val DEVICE_BUSY = 0x2019
