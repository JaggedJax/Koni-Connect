package com.wswapps.koniconnect.ptp

import java.io.Closeable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicIntegerArray

/** One PTP session over a [PtpTransport]. Operations are serialised; IDs are not reused within a session. */
open class PtpSession(private val transport: PtpTransport, private val sessionId: Long = 1) : Closeable {
    private val mutex = Mutex()
    private val waiting = AtomicIntegerArray(PtpPriority.LEVELS)
    private var nextTid = 0L

    val events: Flow<PtpEvent> get() = transport.events

    /** Runs one operation and returns the raw result without checking the response code. */
    suspend fun transactRaw(
        op: PtpOperation,
        dataOut: ByteArray? = null,
        sink: DataSink? = null,
    ): PtpResult {
        val level = PtpPriority.current()
        waiting.incrementAndGet(level)
        try {
            // Let a more urgent caller (preview over thumbnail over download chunk over listing) go first.
            while ((0 until level).any { waiting.get(it) > 0 }) delay(YIELD_MS)
            return mutex.withLock {
                // OpenSession uses tid 0; everything after it starts at 1.
                val tid = nextTid++
                transport.transact(op, tid, dataOut, sink)
            }
        } finally {
            waiting.decrementAndGet(level)
        }
    }

    /** Runs one operation, throwing [PtpResponseException] unless the response is OK. */
    suspend fun transact(
        op: PtpOperation,
        dataOut: ByteArray? = null,
        sink: DataSink? = null,
    ): PtpResult {
        var res = transactRaw(op, dataOut, sink)
        if (op.code in IDEMPOTENT_READS) {
            // Busy while writing to the card, focusing or shooting: back off 100 ms → 1 s for up to 10 s.
            var wait = BUSY_FIRST_DELAY_MS
            var waited = 0L
            while (res.responseCode == ResponseCode.DEVICE_BUSY && waited < BUSY_RETRY_MS) {
                delay(wait)
                waited += wait
                wait = (wait * 2).coerceAtMost(BUSY_MAX_DELAY_MS)
                res = transactRaw(op, dataOut, sink)
            }
        }
        if (res.responseCode != ResponseCode.OK) {
            if (res.responseCode != ResponseCode.NIKON_NO_TRANSFER_LIST) logger?.invoke("PTP op 0x%04X failed, response 0x%04X".format(op.code, res.responseCode))
            throw PtpResponseException(res.responseCode, op.code)
        }
        return res
    }

    suspend fun transact(code: Int, vararg params: Long) = transact(PtpOperation(code, params.toList()))

    /**
     * Opens the session. A camera that still holds one from an earlier connection answers "already open":
     * close that session and open a fresh one, since transaction IDs would otherwise be out of step with it.
     * If closing it fails at the transport level the connection is gone and that failure is thrown. A camera that
     * keeps saying "already open" (it holds the session for another host or ignores CloseSession) is used as it is.
     */
    suspend fun openSession() {
        var res = openOnce()
        if (res.responseCode == ResponseCode.SESSION_ALREADY_OPEN) {
            logger?.invoke("Camera still has a session open; closing it and opening a new one")
            val closed = transactRaw(PtpOperation(OpCode.CLOSE_SESSION))
            logger?.invoke("CloseSession of the stale session: response 0x%04X".format(closed.responseCode))
            delay(REOPEN_DELAY_MS)
            nextTid = 0
            res = openOnce()
            if (res.responseCode == ResponseCode.SESSION_ALREADY_OPEN) {
                logger?.invoke("Camera keeps its session open after CloseSession; using it as it is")
                return
            }
        }
        if (res.responseCode != ResponseCode.OK) {
            logger?.invoke("OpenSession failed, response 0x%04X".format(res.responseCode))
            throw PtpResponseException(res.responseCode, OpCode.OPEN_SESSION)
        }
    }

    /** One OpenSession; on "invalid transaction ID" the counter is moved ahead of the camera's and tried again. */
    private suspend fun openOnce(): PtpResult {
        var res = transactRaw(PtpOperation(OpCode.OPEN_SESSION, listOf(sessionId)))
        var bumps = 0
        while (res.responseCode == ResponseCode.INVALID_TRANSACTION_ID && bumps++ < MAX_TID_BUMPS) {
            logger?.invoke("OpenSession: invalid transaction ID; skipping ahead")
            nextTid += TID_BUMP
            res = transactRaw(PtpOperation(OpCode.OPEN_SESSION, listOf(sessionId)))
        }
        return res
    }

    suspend fun closeSession() { transact(OpCode.CLOSE_SESSION) }

    suspend fun getDeviceInfo(): DeviceInfo =
        DeviceInfo.parse(PtpReader(requireData(transact(OpCode.GET_DEVICE_INFO), OpCode.GET_DEVICE_INFO)))

    suspend fun getStorageIds(): LongArray =
        PtpReader(requireData(transact(OpCode.GET_STORAGE_IDS), OpCode.GET_STORAGE_IDS)).u32Array()

    suspend fun getStorageInfo(storageId: Long): StorageInfo =
        StorageInfo.parse(PtpReader(requireData(transact(OpCode.GET_STORAGE_INFO, storageId), OpCode.GET_STORAGE_INFO)))

    /** [format] 0 = all formats; [parent] 0 = all objects, 0xFFFFFFFF = root only. */
    suspend fun getObjectHandles(storageId: Long = 0xFFFFFFFFL, format: Int = 0, parent: Long = 0): LongArray =
        PtpReader(
            requireData(
                transact(OpCode.GET_OBJECT_HANDLES, storageId, format.toLong(), parent),
                OpCode.GET_OBJECT_HANDLES,
            ),
        ).u32Array()

    suspend fun getObjectInfo(handle: Long): ObjectInfo =
        ObjectInfo.parse(PtpReader(requireData(transact(OpCode.GET_OBJECT_INFO, handle), OpCode.GET_OBJECT_INFO)))

    suspend fun getThumb(handle: Long): ByteArray =
        requireData(transact(OpCode.GET_THUMB, handle), OpCode.GET_THUMB)

    /** Streams the object to [sink]. */
    suspend fun getObject(handle: Long, sink: DataSink) {
        transact(PtpOperation(OpCode.GET_OBJECT, listOf(handle)), sink = sink)
    }

    suspend fun getObject(handle: Long): ByteArray =
        requireData(transact(OpCode.GET_OBJECT, handle), OpCode.GET_OBJECT)

    suspend fun getPartialObject(handle: Long, offset: Long, length: Long): ByteArray =
        requireData(transact(OpCode.GET_PARTIAL_OBJECT, handle, offset, length), OpCode.GET_PARTIAL_OBJECT)

    /** All properties of the objects under [handle] in one transaction (MTP). */
    suspend fun getObjectPropList(handle: Long, format: Int, propCode: Long, group: Long, depth: Long): ByteArray =
        requireData(
            transact(OpCode.GET_OBJECT_PROP_LIST, handle, format.toLong(), propCode, group, depth),
            OpCode.GET_OBJECT_PROP_LIST,
        )

    suspend fun deleteObject(handle: Long) { transact(OpCode.DELETE_OBJECT, handle) }

    suspend fun getPropDesc(code: Int): DevicePropDesc =
        DevicePropDesc.parse(PtpReader(requireData(transact(OpCode.GET_DEVICE_PROP_DESC, code.toLong()), OpCode.GET_DEVICE_PROP_DESC)))

    suspend fun getPropValue(code: Int, dataType: Int): Any =
        PtpReader(requireData(transact(OpCode.GET_DEVICE_PROP_VALUE, code.toLong()), OpCode.GET_DEVICE_PROP_VALUE))
            .readValue(dataType)

    suspend fun setPropValue(code: Int, dataType: Int, value: Any) {
        val payload = PtpWriter().writeValue(dataType, value).toByteArray()
        transact(PtpOperation(OpCode.SET_DEVICE_PROP_VALUE, listOf(code.toLong())), dataOut = payload)
    }

    override fun close() = transport.close()

    companion object {
        private const val YIELD_MS = 15L
        private const val BUSY_FIRST_DELAY_MS = 100L
        private const val BUSY_MAX_DELAY_MS = 1_000L
        private const val BUSY_RETRY_MS = 10_000L
        private const val REOPEN_DELAY_MS = 100L
        private const val MAX_TID_BUMPS = 3
        private const val TID_BUMP = 10L

        /** Reads that are safe to repeat on DEVICE_BUSY. Capture, delete and set-property are never retried here. */
        private val IDEMPOTENT_READS = setOf(
            OpCode.GET_OBJECT_INFO, OpCode.GET_THUMB, OpCode.GET_PARTIAL_OBJECT, OpCode.NIKON_GET_PARTIAL_OBJECT_EX,
            OpCode.GET_STORAGE_IDS, OpCode.GET_STORAGE_INFO, OpCode.GET_OBJECT_HANDLES,
            OpCode.GET_DEVICE_PROP_DESC, OpCode.NIKON_GET_LARGE_THUMB, OpCode.GET_OBJECT_PROP_LIST,
            OpCode.NIKON_GET_TRANSFER_LIST,
        )

        /** Receives a one-line description of each failed operation; set by the app to feed its log. */
        @Volatile
        var logger: ((String) -> Unit)? = null
    }

    private fun requireData(res: PtpResult, op: Int): ByteArray =
        res.data ?: throw PtpException("Operation 0x%04X returned no data".format(op))
}
