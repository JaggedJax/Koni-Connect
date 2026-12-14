package com.wswapps.koniconnect.camera

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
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
    private val released = AtomicBoolean(false)

    override val maxPacketSize: Int = bulkIn.maxPacketSize

    /** Counts transfers in progress; the connection is only released once the last one has returned. */
    private inline fun <T> transfer(block: () -> T): T {
        inFlight.incrementAndGet()
        try {
            if (closed.get()) throw IOException("USB closed")
            return block()
        } finally {
            if (inFlight.decrementAndGet() == 0 && closed.get()) release()
        }
    }

    override fun bulkWrite(data: ByteArray, timeoutMs: Int, startOfTransaction: Boolean) {
        var off = 0
        while (off < data.size) {
            val chunk = data.copyOfRange(off, minOf(data.size, off + MAX_WRITE))
            val started = System.nanoTime()
            var n = transfer { conn.bulkTransfer(bulkOut, chunk, chunk.size, timeoutMs) }
            var ms = (System.nanoTime() - started) / 1_000_000
            if (n < 0 && !closed.get()) {
                AppLog.add("USB: bulk write failed after $ms ms ($off/${data.size} bytes sent)")
                // A fast failure before anything of the transaction was sent is a stalled or out-of-step endpoint: reset it and try once more.
                if (startOfTransaction && off == 0 && ms < timeoutMs / 2) {
                    unstall(bulkOut, resetInterface = true)
                    val again = System.nanoTime()
                    n = transfer { conn.bulkTransfer(bulkOut, chunk, chunk.size, timeoutMs) }
                    ms = (System.nanoTime() - again) / 1_000_000
                    AppLog.add("USB: write retry ${if (n < 0) "failed" else "worked"} after $ms ms")
                }
            }
            if (n < 0) throw IOException("USB write failed ($off/${data.size} bytes sent, $ms ms)")
            off += n
        }
    }

    override fun clearInterruptHalt() {
        // No SET_INTERFACE here: it would also reset the bulk endpoints in the middle of a transaction.
        intrIn?.let { unstall(it, resetInterface = false) }
    }

    /**
     * Clears [ep]'s halt on the camera; with [resetInterface] also resets the phone's side of every endpoint,
     * which is only safe when no transaction is running. Counted as in flight so [close] waits for it.
     */
    private fun unstall(ep: UsbEndpoint, resetInterface: Boolean) {
        try {
            val r = transfer { conn.controlTransfer(REQ_ENDPOINT_OUT, CLEAR_FEATURE, ENDPOINT_HALT, ep.address, null, 0, CONTROL_TIMEOUT_MS) }
            val set = if (resetInterface) transfer { conn.setInterface(iface) } else null
            AppLog.add("USB: clear-halt 0x%02X -> %d%s".format(ep.address, r, if (set != null) ", set-interface -> $set" else ""))
        } catch (e: IOException) {
            // Closed meanwhile; the caller's next transfer reports it.
        }
    }

    /**
     * A blocked transfer can't be cancelled. While waiting for a new container (a busy or hung camera), the wait
     * is cut into slices so [close] takes effect at the next one. Each slice asks for one packet, which arrives
     * whole or not at all, so a slice that times out loses nothing. Reads inside a container use the full buffer
     * and timeout, since a timeout partway through a multi-packet read would drop what it had received.
     */
    override fun bulkRead(buf: ByteArray, timeoutMs: Int, containerStart: Boolean): Int {
        if (!containerStart) {
            val n = transfer { conn.bulkTransfer(bulkIn, buf, buf.size, timeoutMs) }
            if (n < 0) throw IOException(if (closed.get()) "USB closed" else "USB read failed or timed out")
            return n
        }
        val len = minOf(buf.size, maxPacketSize)
        var left = if (timeoutMs <= 0) Int.MAX_VALUE else timeoutMs
        while (true) {
            val slice = minOf(left, READ_SLICE_MS)
            val started = System.nanoTime()
            val n = transfer { conn.bulkTransfer(bulkIn, buf, len, slice) }
            if (n >= 0) return n
            if (closed.get()) throw IOException("USB closed")
            val ms = (System.nanoTime() - started) / 1_000_000
            left -= slice
            if (left <= 0 || ms < slice / 2) throw IOException("USB read failed or timed out")
        }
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

    /** Marks the endpoints closed. A blocked write or mid-container read is not interrupted; the last transfer to return releases. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (inFlight.get() == 0) release()
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }

    companion object {
        private const val MAX_WRITE = 16 * 1024
        private const val READ_SLICE_MS = 3_000
        private const val CLAIM_WAIT_MS = 5_000L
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
            AppLog.add(
                "USB: %s %s vid=%04X pid=%04X, %d interface(s), PTP interface %d has %d endpoint(s)"
                    .format(device.manufacturerName ?: "?", device.productName ?: "?", device.vendorId, device.productId, device.interfaceCount, iface.id, iface.endpointCount),
            )
            val conn = manager.openDevice(device) ?: throw IOException("Could not open USB device")
            // The previous session may still be letting go of the interface.
            val claimDeadline = System.nanoTime() + CLAIM_WAIT_MS * 1_000_000
            while (!conn.claimInterface(iface, true)) {
                if (System.nanoTime() >= claimDeadline) {
                    conn.close()
                    throw IOException("Could not claim USB interface")
                }
                Thread.sleep(250)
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

        private const val STATUS_OK = 0x2001

        private fun statusText(status: Int) = if (status < 0) "n/a (control pipe silent)" else "0x%04X".format(status)

        /** PTP class GetDeviceStatus: the status code, or -1 if the control pipe did not answer. */
        private fun deviceStatus(conn: UsbDeviceConnection, iface: UsbInterface): Int {
            val b = ByteArray(4)
            val n = conn.controlTransfer(REQ_CLASS_IN, PTP_GET_DEVICE_STATUS, 0, iface.id, b, b.size, CONTROL_TIMEOUT_MS)
            return if (n >= 4) (b[2].toInt() and 0xFF) or ((b[3].toInt() and 0xFF) shl 8) else -1
        }

        /**
         * Clears leftovers of an earlier session: stalled pipes on every endpoint and stale responses on bulk-IN.
         * [reset] first sends the PTP Device Reset, after which the camera may re-enumerate under a new device name.
         */
        private fun recover(
            manager: UsbManager, device: UsbDevice, conn: UsbDeviceConnection, iface: UsbInterface,
            endpoints: List<UsbEndpoint>, bulkIn: UsbEndpoint, reset: Boolean,
        ) {
            AppLog.add("USB: device status before recovery ${statusText(deviceStatus(conn, iface))}")
            if (reset) {
                conn.controlTransfer(REQ_CLASS_OUT, PTP_DEVICE_RESET, 0, iface.id, null, 0, CONTROL_TIMEOUT_MS)
                var status = -1
                val deadline = System.nanoTime() + RESET_WAIT_MS * 1_000_000
                while (System.nanoTime() < deadline) {
                    status = deviceStatus(conn, iface)
                    if (status == STATUS_OK) break
                    Thread.sleep(100)
                }
                AppLog.add("USB: device reset sent, status ${statusText(status)}")
                if (status < 0 && manager.deviceList[device.deviceName] == null) throw DeviceGoneException()
            }
            val cleared = endpoints.map { ep ->
                "0x%02X=%d".format(ep.address, conn.controlTransfer(REQ_ENDPOINT_OUT, CLEAR_FEATURE, ENDPOINT_HALT, ep.address, null, 0, CONTROL_TIMEOUT_MS))
            }
            // Clearing a halt over the control pipe only resets the camera's side; this resets the phone's side too.
            AppLog.add("USB: clear-halt ${cleared.joinToString(" ")}, set-interface -> ${conn.setInterface(iface)}")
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
