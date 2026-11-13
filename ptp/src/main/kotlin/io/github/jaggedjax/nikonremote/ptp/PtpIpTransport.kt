package io.github.jaggedjax.nikonremote.ptp

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** PTP/IP transport: a command/data socket plus an event socket. Create with [connect]. */
class PtpIpTransport private constructor(
    private val cmd: Socket,
    private val evt: Socket,
    val connectionNumber: Long,
) : PtpTransport {
    private val cmdIn: InputStream = cmd.getInputStream()
    private val cmdOut: OutputStream = cmd.getOutputStream()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<PtpEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile private var closed = false

    /** Completes when the transport closes; value is the cause, or null for a normal close. */
    val closedSignal = CompletableDeferred<Throwable?>()

    override val events: Flow<PtpEvent> = _events.asSharedFlow()

    private fun startEventLoop() {
        scope.launch {
            val out = evt.getOutputStream()
            val input = evt.getInputStream()
            try {
                while (true) {
                    when (val p = PtpIpPacket.read(input)) {
                        is PtpIpPacket.Event -> _events.tryEmit(PtpEvent(p.code, p.params))
                        PtpIpPacket.ProbeRequest -> PtpIpPacket.write(out, PtpIpPacket.ProbeResponse)
                        else -> Unit
                    }
                }
            } catch (e: Exception) {
                fail(e)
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
        try {
            blockingTransact(op, transactionId, dataOut, sink)
        } catch (e: Exception) {
            // A failure mid-transaction leaves the stream out of sync; the connection is unusable.
            fail(e)
            throw e
        }
    }

    private fun blockingTransact(op: PtpOperation, tid: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult {
        val phase = if (dataOut != null) PtpIp.DataPhase.OUT else PtpIp.DataPhase.NONE_OR_IN
        PtpIpPacket.write(cmdOut, PtpIpPacket.OperationRequest(op.code, tid, op.params, phase))

        if (dataOut != null) {
            PtpIpPacket.write(cmdOut, PtpIpPacket.StartData(tid, dataOut.size.toLong()))
            var off = 0
            do {
                val n = minOf(CHUNK_SIZE, dataOut.size - off)
                val last = off + n >= dataOut.size
                PtpIpPacket.write(cmdOut, PtpIpPacket.Data(tid, dataOut.copyOfRange(off, off + n), last))
                off += n
            } while (off < dataOut.size)
        }

        var total = 0L
        var received = 0L
        var buffer: ByteArrayOutputStream? = null
        var sawData = false
        while (true) {
            when (val p = PtpIpPacket.read(cmdIn)) {
                is PtpIpPacket.StartData -> {
                    checkTid(p.transactionId, tid)
                    sawData = true
                    total = p.totalLength
                    if (sink == null) buffer = ByteArrayOutputStream(total.coerceIn(0, MAX_PREALLOC).toInt())
                }
                is PtpIpPacket.Data -> {
                    checkTid(p.transactionId, tid)
                    sawData = true
                    if (p.payload.isNotEmpty()) {
                        if (sink != null) sink.onData(p.payload, received, total) else buffer?.write(p.payload)
                        received += p.payload.size
                    }
                }
                is PtpIpPacket.OperationResponse -> {
                    checkTid(p.transactionId, tid)
                    val data = if (sink == null && sawData) (buffer ?: ByteArrayOutputStream()).toByteArray() else null
                    return PtpResult(p.code, p.params, data)
                }
                PtpIpPacket.ProbeRequest -> PtpIpPacket.write(cmdOut, PtpIpPacket.ProbeResponse)
                else -> Unit
            }
        }
    }

    private fun checkTid(actual: Long, expected: Long) {
        if (actual != expected) throw PtpException("Transaction ID mismatch: expected $expected, got $actual")
    }

    private fun fail(cause: Throwable?) {
        if (closed) return
        closed = true
        closedSignal.complete(cause)
        closeSockets()
    }

    private fun closeSockets() {
        runCatching { evt.close() }
        runCatching { cmd.close() }
        scope.cancel()
    }

    override fun close() {
        if (closed) return
        closed = true
        closedSignal.complete(null)
        closeSockets()
    }

    companion object {
        private const val CHUNK_SIZE = 64 * 1024
        private const val MAX_PREALLOC = 16L * 1024 * 1024
        const val DEFAULT_TIMEOUT_MS = 10_000
        const val DEFAULT_COMMAND_TIMEOUT_MS = 60_000

        /**
         * Opens both sockets and performs the PTP/IP handshake (steps 1–3). [socketFactory] lets
         * Android route traffic over the camera's Wi-Fi `Network`.
         */
        suspend fun connect(
            guid: ByteArray,
            friendlyName: String,
            host: String = PtpIp.DEFAULT_CAMERA_HOST,
            port: Int = PtpIp.DEFAULT_PORT,
            socketFactory: SocketFactory = SocketFactory.getDefault(),
            timeoutMs: Int = DEFAULT_TIMEOUT_MS,
            commandTimeoutMs: Int = DEFAULT_COMMAND_TIMEOUT_MS,
        ): PtpIpTransport = withContext(Dispatchers.IO) {
            val addr = InetSocketAddress(host, port)
            fun open() = socketFactory.createSocket().apply {
                tcpNoDelay = true
                connect(addr, timeoutMs)
                soTimeout = timeoutMs
            }
            val cmd = open()
            var evt: Socket? = null
            try {
                PtpIpPacket.write(cmd.getOutputStream(), PtpIpPacket.InitCommandRequest(guid, friendlyName))
                val ack = when (val p = PtpIpPacket.read(cmd.getInputStream())) {
                    is PtpIpPacket.InitCommandAck -> p
                    is PtpIpPacket.InitFail -> throw PtpInitException(p.reason)
                    else -> throw PtpException("Unexpected reply to InitCommandRequest: ${p.type}")
                }
                evt = open()
                PtpIpPacket.write(evt.getOutputStream(), PtpIpPacket.InitEventRequest(ack.connectionNumber))
                when (val p = PtpIpPacket.read(evt.getInputStream())) {
                    PtpIpPacket.InitEventAck -> Unit
                    is PtpIpPacket.InitFail -> throw PtpInitException(p.reason)
                    else -> throw PtpException("Unexpected reply to InitEventRequest: ${p.type}")
                }
                evt.soTimeout = 0 // event socket blocks indefinitely
                cmd.soTimeout = commandTimeoutMs // camera operations may be slow
                PtpIpTransport(cmd, evt, ack.connectionNumber).also { it.startEventLoop() }
            } catch (e: Throwable) {
                runCatching { evt?.close() }
                runCatching { cmd.close() }
                throw e
            }
        }
    }
}
