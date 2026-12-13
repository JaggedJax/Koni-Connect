package com.wswapps.koniconnect.camera

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import com.wswapps.koniconnect.ptp.PtpUsb
import com.wswapps.koniconnect.ptp.UsbEndpoints
import com.wswapps.koniconnect.settings.AppLog
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** [UsbEndpoints] over a claimed still-image interface. Create with [open]. */
class AndroidUsbEndpoints private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    private val intrIn: UsbEndpoint?,
) : UsbEndpoints {
    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicInteger()

    override val maxPacketSize: Int = bulkIn.maxPacketSize

    /** Counts transfers in progress so [close] never frees the connection under one. */
    private inline fun <T> transfer(block: () -> T): T {
        inFlight.incrementAndGet()
        try {
            if (closed.get()) throw IOException("USB closed")
            return block()
        } finally {
            inFlight.decrementAndGet()
        }
    }

    override fun bulkWrite(data: ByteArray, timeoutMs: Int) {
        var off = 0
        while (off < data.size) {
            val chunk = data.copyOfRange(off, minOf(data.size, off + MAX_WRITE))
            val n = transfer { conn.bulkTransfer(bulkOut, chunk, chunk.size, timeoutMs) }
            if (n < 0) throw IOException("USB write failed ($off/${data.size} bytes sent)")
            off += n
        }
    }

    override fun bulkRead(buf: ByteArray, timeoutMs: Int): Int {
        val n = transfer { conn.bulkTransfer(bulkIn, buf, buf.size, timeoutMs) }
        if (n < 0) throw IOException(if (closed.get()) "USB closed" else "USB read failed or timed out")
        return n
    }

    override fun interruptRead(buf: ByteArray, timeoutMs: Int): Int {
        val ep = intrIn ?: run { Thread.sleep(timeoutMs.toLong()); return -1 }
        val start = System.nanoTime()
        val n = transfer { conn.bulkTransfer(ep, buf, buf.size, timeoutMs) }
        if (closed.get()) throw IOException("USB closed")
        // -1 is both timeout and error; an early return means the pipe is stalled or the device is gone.
        if (n < 0 && (System.nanoTime() - start) / 1_000_000 < timeoutMs / 2) throw IOException("USB interrupt read failed")
        return n
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // A blocked interrupt read returns within its poll time; give it that long before the connection goes.
        // Never wait on the main thread.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val deadline = System.nanoTime() + IDLE_WAIT_MS * 1_000_000
            while (inFlight.get() > 0 && System.nanoTime() < deadline) {
                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
            }
        }
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }

    companion object {
        private const val MAX_WRITE = 16 * 1024
        private const val REQ_CLASS_OUT = 0x21
        private const val REQ_CLASS_IN = 0xA1
        private const val REQ_ENDPOINT_OUT = 0x02
        private const val PTP_DEVICE_RESET = 0x66
        private const val PTP_GET_DEVICE_STATUS = 0x67
        private const val CLEAR_FEATURE = 0x01
        private const val ENDPOINT_HALT = 0
        private const val CONTROL_TIMEOUT_MS = 1_000
        private const val RESET_WAIT_MS = 2_000L
        private const val DRAIN_TIMEOUT_MS = 100
        private const val MAX_DRAIN_READS = 64
        private const val IDLE_WAIT_MS = 1_200L

        fun isCamera(d: UsbDevice) =
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == PtpUsb.CLASS_STILL_IMAGE }

        /** The camera went away (re-enumerated) while it was being reset; the caller should look it up again. */
        private class DeviceGoneException : IOException("USB device disappeared after reset")

        /** Opens [device] (permission must already be granted) and claims its PTP interface. */
        fun open(manager: UsbManager, device: UsbDevice, reset: Boolean = false): AndroidUsbEndpoints {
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
            AppLog.add("USB: interface ${iface.id}, in=0x%02X out=0x%02X intr=%s maxPacket=%d, reset=%s".format(bulkIn.address, bulkOut.address, intr?.address?.let { "0x%02X".format(it) }, bulkIn.maxPacketSize, reset))
            try {
                recover(manager, device, conn, iface, listOfNotNull(bulkIn, bulkOut, intr), bulkIn, reset)
            } catch (e: DeviceGoneException) {
                runCatching { conn.close() }
                throw e
            } catch (e: Exception) {
                AppLog.add("USB recovery failed: $e")
            }
            return AndroidUsbEndpoints(conn, iface, bulkIn, bulkOut, intr)
        }

        /**
         * Clears leftovers of an earlier session: stalled pipes on every endpoint and stale responses on bulk-IN.
         * [reset] first sends the PTP Device Reset, after which the camera may re-enumerate under a new device name.
         */
        private fun recover(
            manager: UsbManager, device: UsbDevice, conn: UsbDeviceConnection, iface: UsbInterface,
            endpoints: List<UsbEndpoint>, bulkIn: UsbEndpoint, reset: Boolean,
        ) {
            if (reset) {
                conn.controlTransfer(REQ_CLASS_OUT, PTP_DEVICE_RESET, 0, iface.id, null, 0, CONTROL_TIMEOUT_MS)
                val status = ByteArray(4)
                var lastStatus = 0
                val deadline = System.nanoTime() + RESET_WAIT_MS * 1_000_000
                while (System.nanoTime() < deadline) {
                    val n = conn.controlTransfer(REQ_CLASS_IN, PTP_GET_DEVICE_STATUS, 0, iface.id, status, status.size, CONTROL_TIMEOUT_MS)
                    lastStatus = n
                    if (n >= 4 && (status[2].toInt() and 0xFF) == 0x01 && status[3].toInt() == 0x20) break // 0x2001 OK
                    Thread.sleep(100)
                }
                AppLog.add("USB: device reset sent, status read=$lastStatus")
                if (lastStatus < 0 && manager.deviceList[device.deviceName] == null) throw DeviceGoneException()
            }
            for (ep in endpoints) conn.controlTransfer(REQ_ENDPOINT_OUT, CLEAR_FEATURE, ENDPOINT_HALT, ep.address, null, 0, CONTROL_TIMEOUT_MS)
            val buf = ByteArray(maxOf(bulkIn.maxPacketSize, 512))
            var drained = 0
            repeat(MAX_DRAIN_READS) {
                val n = conn.bulkTransfer(bulkIn, buf, buf.size, DRAIN_TIMEOUT_MS)
                if (n < 0) { if (drained > 0) AppLog.add("USB: drained $drained stale bytes"); return }
                drained += n
            }
            AppLog.add("USB: still receiving stale data after $drained bytes")
        }
    }
}
