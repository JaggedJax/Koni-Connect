package io.github.jaggedjax.nikonremote.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

private const val ACTION = "io.github.jaggedjax.nikonremote.USB_PERMISSION"

/** Returns true if the user grants (or already granted) access to [device]. */
suspend fun UsbManager.awaitPermission(context: Context, device: UsbDevice): Boolean {
    if (hasPermission(device)) return true
    return suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val granted = intent.getParcelableExtraCompat<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (granted != null && granted.deviceName != device.deviceName) return
                runCatching { c.unregisterReceiver(this) }
                if (cont.isActive) cont.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        cont.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        // Must be mutable so the system can add the grant extras.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        requestPermission(
            device,
            PendingIntent.getBroadcast(context, 0, Intent(ACTION).setPackage(context.packageName), flags),
        )
    }
}

private inline fun <reified T : android.os.Parcelable> Intent.getParcelableExtraCompat(name: String): T? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, T::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(name)
