package io.github.jaggedjax.nikonremote.ptp

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * PTP/IP (CIPA DC-005) framing. Every packet: u32 length (incl. 8-byte header), u32 type, payload.
 */
object PtpIp {
    const val DEFAULT_PORT = 15740
    const val DEFAULT_CAMERA_HOST = "192.168.1.1"
    const val PROTOCOL_VERSION = 0x00010000L
    const val HEADER_SIZE = 8
    const val MAX_PACKET_SIZE = 64 * 1024 * 1024

    object Type {
        const val INIT_COMMAND_REQUEST = 1
        const val INIT_COMMAND_ACK = 2
        const val INIT_EVENT_REQUEST = 3
        const val INIT_EVENT_ACK = 4
        const val INIT_FAIL = 5
        const val OPERATION_REQUEST = 6
        const val OPERATION_RESPONSE = 7
        const val EVENT = 8
        const val START_DATA = 9
        const val DATA = 10
        const val CANCEL = 11
        const val END_DATA = 12
        const val PROBE_REQUEST = 13
        const val PROBE_RESPONSE = 14
    }

    /** Data-phase flag in OperationRequest. */
    object DataPhase {
        const val NONE_OR_IN = 1
        const val OUT = 2
    }
}

sealed class PtpIpPacket {
    abstract val type: Int
    protected abstract fun writePayload(w: PtpWriter)

    fun encode(): ByteArray {
        val payload = PtpWriter().also { writePayload(it) }.toByteArray()
        return PtpWriter(PtpIp.HEADER_SIZE + payload.size)
            .u32(PtpIp.HEADER_SIZE + payload.size)
            .u32(type)
            .bytes(payload)
            .toByteArray()
    }

    data class InitCommandRequest(val guid: ByteArray, val friendlyName: String) : PtpIpPacket() {
        init { require(guid.size == 16) { "GUID must be 16 bytes" } }
        override val type get() = PtpIp.Type.INIT_COMMAND_REQUEST
        override fun writePayload(w: PtpWriter) {
            w.bytes(guid).utf16z(friendlyName).u32(PtpIp.PROTOCOL_VERSION)
        }
        override fun equals(other: Any?) =
            other is InitCommandRequest && guid.contentEquals(other.guid) && friendlyName == other.friendlyName
        override fun hashCode() = 31 * guid.contentHashCode() + friendlyName.hashCode()
    }

    data class InitCommandAck(val connectionNumber: Long, val guid: ByteArray, val friendlyName: String) : PtpIpPacket() {
        override val type get() = PtpIp.Type.INIT_COMMAND_ACK
        override fun writePayload(w: PtpWriter) {
            w.u32(connectionNumber).bytes(guid).utf16z(friendlyName).u32(PtpIp.PROTOCOL_VERSION)
        }
        override fun equals(other: Any?) = other is InitCommandAck &&
            connectionNumber == other.connectionNumber && guid.contentEquals(other.guid) && friendlyName == other.friendlyName
        override fun hashCode() = connectionNumber.hashCode()
    }

    data class InitEventRequest(val connectionNumber: Long) : PtpIpPacket() {
        override val type get() = PtpIp.Type.INIT_EVENT_REQUEST
        override fun writePayload(w: PtpWriter) { w.u32(connectionNumber) }
    }

    data object InitEventAck : PtpIpPacket() {
        override val type get() = PtpIp.Type.INIT_EVENT_ACK
        override fun writePayload(w: PtpWriter) = Unit
    }

    data class InitFail(val reason: Long) : PtpIpPacket() {
        override val type get() = PtpIp.Type.INIT_FAIL
        override fun writePayload(w: PtpWriter) { w.u32(reason) }
    }

    data class OperationRequest(
        val opCode: Int,
        val transactionId: Long,
        val params: List<Long> = emptyList(),
        val dataPhase: Int = PtpIp.DataPhase.NONE_OR_IN,
    ) : PtpIpPacket() {
        init { require(params.size <= 5) }
        override val type get() = PtpIp.Type.OPERATION_REQUEST
        override fun writePayload(w: PtpWriter) {
            w.u32(dataPhase).u16(opCode).u32(transactionId)
            params.forEach { w.u32(it) }
        }
    }

    data class OperationResponse(val code: Int, val transactionId: Long, val params: List<Long>) : PtpIpPacket() {
        override val type get() = PtpIp.Type.OPERATION_RESPONSE
        override fun writePayload(w: PtpWriter) {
            w.u16(code).u32(transactionId)
            params.forEach { w.u32(it) }
        }
    }

    data class Event(val code: Int, val transactionId: Long, val params: List<Long>) : PtpIpPacket() {
        override val type get() = PtpIp.Type.EVENT
        override fun writePayload(w: PtpWriter) {
            w.u16(code).u32(transactionId)
            params.forEach { w.u32(it) }
        }
    }

    data class StartData(val transactionId: Long, val totalLength: Long) : PtpIpPacket() {
        override val type get() = PtpIp.Type.START_DATA
        override fun writePayload(w: PtpWriter) { w.u32(transactionId).u64(totalLength) }
    }

    class Data(val transactionId: Long, val payload: ByteArray, val isEnd: Boolean) : PtpIpPacket() {
        override val type get() = if (isEnd) PtpIp.Type.END_DATA else PtpIp.Type.DATA
        override fun writePayload(w: PtpWriter) { w.u32(transactionId).bytes(payload) }
    }

    data class Cancel(val transactionId: Long) : PtpIpPacket() {
        override val type get() = PtpIp.Type.CANCEL
        override fun writePayload(w: PtpWriter) { w.u32(transactionId) }
    }

    data object ProbeRequest : PtpIpPacket() {
        override val type get() = PtpIp.Type.PROBE_REQUEST
        override fun writePayload(w: PtpWriter) = Unit
    }

    data object ProbeResponse : PtpIpPacket() {
        override val type get() = PtpIp.Type.PROBE_RESPONSE
        override fun writePayload(w: PtpWriter) = Unit
    }

    /** A packet type this client does not know; the length prefix lets the reader skip it. */
    data class Unknown(override val type: Int) : PtpIpPacket() {
        override fun writePayload(w: PtpWriter) = Unit
    }

    companion object {
        fun decode(type: Int, payload: ByteArray): PtpIpPacket {
            val r = PtpReader(payload)
            fun params(): List<Long> = List(r.remaining / 4) { r.u32() }
            return when (type) {
                PtpIp.Type.INIT_COMMAND_REQUEST -> InitCommandRequest(r.bytes(16), r.utf16z())
                PtpIp.Type.INIT_COMMAND_ACK -> InitCommandAck(r.u32(), r.bytes(16), r.utf16z())
                PtpIp.Type.INIT_EVENT_REQUEST -> InitEventRequest(r.u32())
                PtpIp.Type.INIT_EVENT_ACK -> InitEventAck
                PtpIp.Type.INIT_FAIL -> InitFail(if (r.remaining >= 4) r.u32() else 0)
                PtpIp.Type.OPERATION_REQUEST -> {
                    val phase = r.u32().toInt()
                    OperationRequest(r.u16(), r.u32(), params(), phase)
                }
                PtpIp.Type.OPERATION_RESPONSE -> OperationResponse(r.u16(), r.u32(), params())
                PtpIp.Type.EVENT -> Event(r.u16(), r.u32(), params())
                PtpIp.Type.START_DATA -> StartData(r.u32(), r.u64())
                PtpIp.Type.DATA -> Data(r.u32(), r.rest(), isEnd = false)
                PtpIp.Type.END_DATA -> Data(r.u32(), r.rest(), isEnd = true)
                PtpIp.Type.CANCEL -> Cancel(r.u32())
                PtpIp.Type.PROBE_REQUEST -> ProbeRequest
                PtpIp.Type.PROBE_RESPONSE -> ProbeResponse
                else -> Unknown(type)
            }
        }

        /** Blocking read of the 8-byte header; validates the length. */
        fun readHeader(input: InputStream): PtpIpHeader {
            val r = PtpReader(input.readExactly(PtpIp.HEADER_SIZE))
            val length = r.u32()
            val type = r.u32().toInt()
            if (length < PtpIp.HEADER_SIZE || length > PtpIp.MAX_PACKET_SIZE) {
                throw PtpException("Bad PTP/IP packet length $length")
            }
            return PtpIpHeader(length.toInt(), type)
        }

        /** Blocking read of one packet. */
        fun read(input: InputStream): PtpIpPacket {
            val h = readHeader(input)
            return decode(h.type, input.readExactly(h.length - PtpIp.HEADER_SIZE))
        }

        fun write(output: OutputStream, packet: PtpIpPacket) {
            output.write(packet.encode())
            output.flush()
        }
    }
}

class PtpIpHeader(val length: Int, val type: Int)

internal fun InputStream.readExactly(n: Int): ByteArray {
    val buf = ByteArray(n)
    var off = 0
    while (off < n) {
        val read = read(buf, off, n - off)
        if (read < 0) throw EOFException("Stream closed after $off of $n bytes")
        off += read
    }
    return buf
}
