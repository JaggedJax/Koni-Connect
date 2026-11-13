package io.github.jaggedjax.nikonremote.ptp

import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow

data class PtpOperation(val code: Int, val params: List<Long> = emptyList())

class PtpResult(val responseCode: Int, val params: List<Long> = emptyList(), val data: ByteArray? = null)

data class PtpEvent(val code: Int, val params: List<Long> = emptyList())

/** Receives data-in chunks as they arrive, so large downloads can stream to disk. */
fun interface DataSink {
    fun onData(chunk: ByteArray, offset: Long, total: Long)
}

/** Boundary implemented by both the Wi-Fi (PTP/IP) and USB transports. */
interface PtpTransport : Closeable {
    /**
     * Executes one transaction. [dataOut] is sent for OUT operations. If [sink] is given, data-in
     * is streamed to it and [PtpResult.data] is null.
     * The transport assigns the transaction ID via [transactionId].
     */
    suspend fun transact(
        op: PtpOperation,
        transactionId: Long,
        dataOut: ByteArray? = null,
        sink: DataSink? = null,
    ): PtpResult

    val events: Flow<PtpEvent>

    /** Completes when the transport closes; value is the cause, or null for a normal close. */
    val closedSignal: CompletableDeferred<Throwable?> get() = CompletableDeferred()
}
