package io.github.jaggedjax.nikonremote.camera

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import io.github.jaggedjax.nikonremote.ptp.PtpUsb
import io.github.jaggedjax.nikonremote.ptp.UsbEndpoints
import java.io.IOException

/** [UsbEndpoints] over a claimed still-image interface. Create with [open]. */
class AndroidUsbEndpoints private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    private val intrIn: UsbEndpoint?,
) : UsbEndpoints {
    @Volatile private var closed = false

    override val maxPacketSize: Int = bulkIn.maxPacketSize

    override fun bulkWrite(data: ByteArray, timeoutMs: Int) {
        var off = 0
        while (off < data.size) {
            val chunk = data.copyOfRange(off, minOf(data.size, off + MAX_WRITE))
            val n = conn.bulkTransfer(bulkOut, chunk, chunk.size, timeoutMs)
            if (n < 0) throw IOException("USB write failed")
            off += n
        }
    }

    override fun bulkRead(buf: ByteArray, timeoutMs: Int): Int {
        val n = conn.bulkTransfer(bulkIn, buf, buf.size, timeoutMs)
        if (n < 0) throw IOException(if (closed) "USB closed" else "USB read failed or timed out")
        return n
    }

    override fun interruptRead(buf: ByteArray, timeoutMs: Int): Int {
        val ep = intrIn ?: run { Thread.sleep(timeoutMs.toLong()); return -1 }
        val start = System.nanoTime()
        val n = conn.bulkTransfer(ep, buf, buf.size, timeoutMs)
        if (closed) throw IOException("USB closed")
        // -1 is both timeout and error; an early return means the device is gone.
        if (n < 0 && (System.nanoTime() - start) / 1_000_000 < timeoutMs / 2) throw IOException("USB interrupt read failed")
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }

    companion object {
        private const val MAX_WRITE = 16 * 1024

        fun isCamera(d: UsbDevice) =
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == PtpUsb.CLASS_STILL_IMAGE }

        /** Opens [device] (permission must already be granted) and claims its PTP interface. */
        fun open(manager: UsbManager, device: UsbDevice): AndroidUsbEndpoints {
            val iface = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == PtpUsb.CLASS_STILL_IMAGE }
                ?: throw IOException("No PTP interface on USB device")
            val eps = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
            val bulkIn = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
            val bulkOut = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            val intr = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_INT && it.direction == UsbConstants.USB_DIR_IN }
            if (bulkIn == null || bulkOut == null) throw IOException("USB interface is missing bulk endpoints")
            val conn = manager.openDevice(device) ?: throw IOException("Could not open USB device")
            if (!conn.claimInterface(iface, true)) {
                conn.close()
                throw IOException("Could not claim USB interface")
            }
            return AndroidUsbEndpoints(conn, iface, bulkIn, bulkOut, intr)
        }
    }
}
