package io.github.jaggedjax.nikonremote.ptp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class ScriptedTransport(val handler: (PtpOperation) -> PtpResult) : PtpTransport {
    val ops = mutableListOf<PtpOperation>()
    override val events: Flow<PtpEvent> = emptyFlow()
    override val closedSignal = kotlinx.coroutines.CompletableDeferred<Throwable?>()
    override suspend fun transact(op: PtpOperation, transactionId: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult {
        ops += op
        return handler(op)
    }
    override fun close() = Unit
}

class NikonRemoteTest {
    @Test fun formatsValues() {
        assertEquals("f/5.6", PropFormat.format(DevicePropCode.F_NUMBER, 560L))
        assertEquals("f/4", PropFormat.format(DevicePropCode.F_NUMBER, 400L))
        assertEquals("1/250", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 40L))
        assertEquals("2.5 s", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 25_000L))
        assertEquals("Bulb", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 0xFFFFFFFFL))
        assertEquals("+0.7 EV", PropFormat.format(DevicePropCode.EXPOSURE_BIAS_COMPENSATION, 700L))
        assertEquals("-1 EV", PropFormat.format(DevicePropCode.EXPOSURE_BIAS_COMPENSATION, -1000L))
        assertEquals("ISO 400", PropFormat.format(DevicePropCode.EXPOSURE_INDEX, 400L))
        assertEquals("Daylight", PropFormat.format(DevicePropCode.WHITE_BALANCE, 4L))
    }

    @Test fun captureSendsInitiateCaptureThenWaits() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OK) }
        NikonCamera(PtpSession(t)).captureToCard()
        assertEquals(PtpOperation(OpCode.INITIATE_CAPTURE, listOf(0L, 0L)), t.ops[0])
        assertEquals(OpCode.NIKON_DEVICE_READY, t.ops[1].code)
    }

    @Test fun autofocusReportsFailure() = runTest {
        val ok = ScriptedTransport { PtpResult(ResponseCode.OK) }
        assertTrue(NikonCamera(PtpSession(ok)).autofocus())
        val bad = ScriptedTransport { PtpResult(ResponseCode.GENERAL_ERROR) }
        assertFalse(NikonCamera(PtpSession(bad)).autofocus())
    }

    @Test fun liveViewFrameStripsHeader() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte())
        val framed = byteArrayOf(9, 9, 9, 0) + jpeg + byteArrayOf(0, 0)
        assertTrue(jpeg.contentEquals(LiveViewFrame.jpeg(framed)))
        assertEquals(null, LiveViewFrame.jpeg(byteArrayOf(1, 2, 3, 4)))
    }

    @Test fun startLiveViewWaitsForReady() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OK) }
        NikonCamera(PtpSession(t)).startLiveView()
        assertEquals(listOf(OpCode.NIKON_START_LIVE_VIEW, OpCode.NIKON_DEVICE_READY), t.ops.map { it.code })
    }
}
