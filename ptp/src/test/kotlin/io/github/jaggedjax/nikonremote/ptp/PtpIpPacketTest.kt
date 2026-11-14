package io.github.jaggedjax.nikonremote.ptp

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PtpIpPacketTest {
    private fun roundTrip(p: PtpIpPacket): PtpIpPacket = PtpIpPacket.read(ByteArrayInputStream(p.encode()))

    @Test
    fun operationRequestLayout() {
        val p = PtpIpPacket.OperationRequest(OpCode.OPEN_SESSION, transactionId = 0, params = listOf(1))
        val bytes = p.encode()
        // len(4) type(4) phase(4) op(2) tid(4) param(4)
        assertEquals(22, bytes.size)
        assertContentEquals(
            byteArrayOf(22, 0, 0, 0, 6, 0, 0, 0, 1, 0, 0, 0, 0x02, 0x10, 0, 0, 0, 0, 1, 0, 0, 0),
            bytes,
        )
        assertEquals(p, roundTrip(p))
    }

    @Test
    fun initCommandRequestRoundTrip() {
        val guid = ByteArray(16) { it.toByte() }
        val p = PtpIpPacket.InitCommandRequest(guid, "Android")
        assertEquals(8 + 16 + 8 * 2 + 4, p.encode().size)
        assertEquals(p, roundTrip(p))
    }

    @Test
    fun responseAndEventRoundTrip() {
        listOf(
            PtpIpPacket.OperationResponse(ResponseCode.OK, 5, listOf(0x10001)),
            PtpIpPacket.Event(EventCode.OBJECT_ADDED, 0xFFFFFFFFL, listOf(42)),
            PtpIpPacket.StartData(7, 25_000_000L),
            PtpIpPacket.InitEventRequest(1),
            PtpIpPacket.InitEventAck,
            PtpIpPacket.ProbeRequest,
        ).forEach { assertEquals(it, roundTrip(it)) }
    }

    @Test
    fun dataPacketsKeepPayload() {
        val payload = byteArrayOf(1, 2, 3)
        val d = roundTrip(PtpIpPacket.Data(9, payload, isEnd = true)) as PtpIpPacket.Data
        assertEquals(PtpIp.Type.END_DATA, d.type)
        assertEquals(9, d.transactionId)
        assertContentEquals(payload, d.payload)
    }

    @Test
    fun unknownTypeIsSkippedAndStreamStaysInSync() {
        val unknown = byteArrayOf(12, 0, 0, 0, 99, 0, 0, 0, 1, 2, 3, 4)
        val next = PtpIpPacket.ProbeRequest.encode()
        val input = ByteArrayInputStream(unknown + next)
        assertEquals(PtpIpPacket.Unknown(99), PtpIpPacket.read(input))
        assertEquals(PtpIpPacket.ProbeRequest, PtpIpPacket.read(input))
    }
}
