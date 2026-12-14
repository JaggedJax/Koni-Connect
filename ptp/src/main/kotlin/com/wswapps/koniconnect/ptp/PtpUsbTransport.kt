package com.wswapps.koniconnect.ptp

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Raw USB endpoint access, implemented on Android by `UsbDeviceConnection`. */
interface UsbEndpoints : java.io.Closeable {
    /** Max packet size of the bulk-IN endpoint. */
    val maxPacketSize: Int

    /**
     * Writes all of [data] to bulk-OUT; throws [IOException] on failure. [startOfTransaction] is true for the
     * command container only: nothing of the transaction is on the wire yet, so a stalled endpoint may be reset
     * and the write tried again. Data containers fail instead, as a reset would desync a running transaction.
     */
    fun bulkWrite(data: ByteArray, timeoutMs: Int, startOfTransaction: Boolean = true)

    /**
     * Reads up to [buf].size bytes from bulk-IN; returns the count, or throws [IOException] on error/timeout.
     * [containerStart] is true while waiting for the first bytes of a container, when nothing is mid-transfer.
     */
    fun bulkRead(buf: ByteArray, timeoutMs: Int, containerStart: Boolean = false): Int

    /** Blocks up to [timeoutMs] for an interrupt-IN packet; returns bytes read or -1 on timeout, throws on error/detach. */
    fun interruptRead(buf: ByteArray, timeoutMs: Int): Int

    /** Clears a stall on the interrupt-IN endpoint, without disturbing transfers on the other endpoints. */
    fun clearInterruptHalt() {}
}

/** PTP over a USB cable. Same PTP operations as PTP/IP, wrapped in bulk containers. */
class PtpUsbTransport(
    private val io: UsbEndpoints,
    private val handshakeTimeoutMs: Int = HANDSHAKE_TIMEOUT_MS,
) : PtpTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<PtpEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val readBuf = ByteArray(maxOf(io.maxPacketSize, 512) * 32)
    private var pending = ByteArray(0) // bytes read past the end of the previous container

    @Volatile private var closed = false

    override val closedSignal = CompletableDeferred<Throwable?>()
    override val events: Flow<PtpEvent> = _events.asSharedFlow()

    /**
     * Polls the interrupt endpoint for events. A stalled or glitching interrupt pipe must not end a session
     * whose bulk pipe works (keep-alive polling notices that): each error clears the halt, and only errors that
     * keep coming back despite that (a camera that is gone) close the transport.
     */
    fun startEventLoop() {
        scope.launch {
            val buf = ByteArray(maxOf(io.maxPacketSize, 64))
            var errors = 0
            var logged = 0
            while (!closed) {
                try {
                    val n = io.interruptRead(buf, EVENT_POLL_MS)
                    errors = 0
                    if (n > 0 && logged++ < MAX_LOGGED_EVENTS) {
                        PtpSession.logger?.invoke("USB event packet ($n bytes): " + buf.take(minOf(n, 24)).joinToString(" ") { "%02X".format(it) })
                    }
                    if (n < PtpUsb.HEADER_SIZE) continue
                    val c = parseContainer(buf.copyOf(n))
                    if (c.type == PtpUsb.Type.EVENT) _events.tryEmit(PtpEvent(c.code, PtpUsb.params(c.payload)))
                } catch (e: Exception) {
                    if (closed) return@launch
                    // A stalled pipe fails at once on every poll until it is un-stalled.
                    runCatching { io.clearInterruptHalt() }
                    if (++errors >= MAX_EVENT_ERRORS) {
                        PtpSession.logger?.invoke("USB event endpoint failed $errors times: $e")
                        fail(e)
                        return@launch
                    }
                    delay(EVENT_ERROR_BACKOFF_MS)
                }
            }
        }
    }

    override suspend fun transact(
        op: PtpOperation,
        transactionId: Long,
        dataOut: ByteArray?,
        sink: DataSink?,
    ): PtpResult = withContext(Dispatchers.IO + NonCancellable) {
        if (closed) throw IOException("Transport closed")
        val started = System.nanoTime()
        try {
            blockingTransact(op, transactionId, dataOut, sink).also { remember(op, transactionId, started, "0x%04X".format(it.responseCode)) }
        } catch (e: Throwable) {
            remember(op, transactionId, started, e.toString())
            // A failure mid-transaction leaves the pipe out of sync; OutOfMemoryError included.
            if (!closed) PtpSession.logger?.invoke("USB op 0x%04X (tid %d) failed: %s".format(op.code, transactionId, e))
            fail(e)
            throw e
        }
    }

    private fun blockingTransact(op: PtpOperation, tid: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult {
        // Session setup and teardown answer at once; a silent camera there is stuck, not busy.
        val handshake = op.code in HANDSHAKE_OPS
        val timeout = if (handshake) handshakeTimeoutMs else READ_TIMEOUT_MS
        io.bulkWrite(PtpUsb.encodeCommand(op, tid), if (handshake) handshakeTimeoutMs else TIMEOUT_MS)
        if (dataOut != null) sendData(op.code, tid, dataOut)

        var data: ByteArrayOutputStream? = null
        var sawData = false
        while (true) {
            val head = readExact(PtpUsb.HEADER_SIZE, timeout, containerStart = true)
            val r = PtpReader(head)
            val length = r.u32()
            val type = r.u16()
            val code = r.u16()
            val rtid = r.u32()
            if (length < PtpUsb.HEADER_SIZE || length > MAX_CONTAINER) throw PtpException("Bad USB container length $length")
            if (rtid != tid) throw PtpException("Transaction ID mismatch: expected $tid, got $rtid")
            val bodyLen = length - PtpUsb.HEADER_SIZE
            when (type) {
                PtpUsb.Type.DATA -> {
                    sawData = true
                    if (sink == null) data = ByteArrayOutputStream(bodyLen.coerceIn(0, MAX_PREALLOC).toInt())
                    var received = 0L
                    var empty = 0
                    while (received < bodyLen) {
                        val chunk = readSome(minOf(bodyLen - received, CHUNK).toInt(), timeout)
                        if (chunk.isEmpty()) {
                            if (++empty > MAX_EMPTY_READS) throw IOException("Unexpected empty USB reads")
                            continue
                        }
                        if (sink != null) sink.onData(chunk, received, bodyLen) else data?.write(chunk)
                        received += chunk.size
                    }
                }
                PtpUsb.Type.RESPONSE -> {
                    val payload = readExact(bodyLen.toInt(), timeout)
                    val bytes = if (sink == null && sawData) (data ?: ByteArrayOutputStream()).toByteArray() else null
                    return PtpResult(code, PtpUsb.params(payload), bytes)
                }
                else -> readExact(bodyLen.toInt(), timeout) // skip stray events/commands
            }
        }
    }

    private fun sendData(code: Int, tid: Long, payload: ByteArray) {
        val total = PtpUsb.HEADER_SIZE + payload.size
        val first = minOf(total, CHUNK.toInt())
        val buf = PtpUsb.encode(PtpUsb.Type.DATA, code, tid, payload.copyOfRange(0, first - PtpUsb.HEADER_SIZE))
        // Header carries the full length even when the payload spans several bulk writes.
        PtpWriter(4).u32(total).toByteArray().copyInto(buf)
        io.bulkWrite(buf, TIMEOUT_MS, startOfTransaction = false)
        var off = first - PtpUsb.HEADER_SIZE
        while (off < payload.size) {
            val n = minOf(CHUNK.toInt(), payload.size - off)
            io.bulkWrite(payload.copyOfRange(off, off + n), TIMEOUT_MS, startOfTransaction = false)
            off += n
        }
    }

    /** Returns 1..max bytes, reading from USB only when no leftover is buffered. */
    private fun readSome(max: Int, timeoutMs: Int, containerStart: Boolean = false): ByteArray {
        if (pending.isEmpty()) {
            val n = io.bulkRead(readBuf, timeoutMs, containerStart)
            if (n < 0) throw IOException("USB read failed")
            pending = readBuf.copyOf(n)
            if (n == 0) return pending // zero-length packet terminating a transfer
        }
        val n = minOf(max, pending.size)
        val out = pending.copyOfRange(0, n)
        pending = pending.copyOfRange(n, pending.size)
        return out
    }

    private fun readExact(n: Int, timeoutMs: Int, containerStart: Boolean = false): ByteArray {
        val out = ByteArray(n)
        var got = 0
        var zeroReads = 0
        while (got < n) {
            val chunk = readSome(n - got, timeoutMs, containerStart && got == 0)
            if (chunk.isEmpty()) {
                if (++zeroReads > MAX_EMPTY_READS) throw IOException("Unexpected empty USB reads")
                continue
            }
            chunk.copyInto(out, got)
            got += chunk.size
        }
        return out
    }

    private fun parseContainer(b: ByteArray): PtpUsb.Container {
        val r = PtpReader(b)
        r.u32()
        val type = r.u16()
        val code = r.u16()
        val tid = r.u32()
        return PtpUsb.Container(type, code, tid, r.rest())
    }

    private fun fail(cause: Throwable?) {
        if (closed) return
        closed = true
        closedSignal.complete(cause)
        shutdown()
    }

    private val recent = ArrayDeque<String>()
    private var opCount = 0

    /** Keeps the last few operations, so the log shows what the camera was doing when a session ended. */
    private fun remember(op: PtpOperation, tid: Long, started: Long, result: String) = synchronized(recent) {
        opCount++
        if (recent.size == RECENT_OPS) recent.removeFirst()
        recent.addLast("0x%04X/%d %s %dms".format(op.code, tid, result, (System.nanoTime() - started) / 1_000_000))
    }

    private fun shutdown() {
        synchronized(recent) {
            if (opCount > 0) PtpSession.logger?.invoke("USB session closed after $opCount ops; last: ${recent.joinToString(", ")}")
        }
        scope.cancel()
        runCatching { io.close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        closedSignal.complete(null)
        shutdown()
    }

    companion object {
        private const val CHUNK = 64L * 1024
        private const val MAX_PREALLOC = 16L * 1024 * 1024
        private const val MAX_CONTAINER = 0x7FFFFFFFL
        const val TIMEOUT_MS = 10_000
        /** Responses can lag (long exposures, AF), so reads wait longer than writes. */
        const val READ_TIMEOUT_MS = 60_000
        private const val MAX_EMPTY_READS = 8
        private const val EVENT_POLL_MS = 1_000
        private const val MAX_EVENT_ERRORS = 5
        private const val MAX_LOGGED_EVENTS = 5
        private const val RECENT_OPS = 12
        private const val EVENT_ERROR_BACKOFF_MS = 250L
        const val HANDSHAKE_TIMEOUT_MS = 5_000
        private val HANDSHAKE_OPS = setOf(OpCode.OPEN_SESSION, OpCode.CLOSE_SESSION, OpCode.GET_DEVICE_INFO)
    }
}
