package com.wswapps.koniconnect.ptp

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

class NikonCameraRemoteTest {
    @Test fun formatsValues() {
        assertEquals("f/5.6", PropFormat.format(DevicePropCode.F_NUMBER, 560L))
        assertEquals("f/4", PropFormat.format(DevicePropCode.F_NUMBER, 400L))
        assertEquals("1/250", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 40L))
        assertEquals("1/1.3", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 7692L))
        assertEquals("1/2.5", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 4000L))
        assertEquals("1/3", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 3333L))
        assertEquals("1/6", PropFormat.format(DevicePropCode.EXPOSURE_TIME, 1667L))
        assertEquals("1/2.5", PropFormat.exposure(0.4))
        assertEquals("1/8000", PropFormat.exposure(1.0 / 8000))
        assertEquals("30 s", PropFormat.exposure(30.0))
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

    @Test fun remoteActionsRetryWhileBusy() = runTest {
        val actions = listOf<suspend (NikonCamera) -> Unit>({ it.captureToCard() }, { it.startLiveView() }, { assertTrue(it.autofocus()) })
        for (action in actions) {
            var n = 0
            val t = ScriptedTransport { PtpResult(if (++n < 4) ResponseCode.DEVICE_BUSY else ResponseCode.OK) }
            action(NikonCamera(PtpSession(t)))
            assertEquals(4, t.ops.count { it == t.ops[0] })
        }
    }

    @Test fun captureGivesUpWhenStillBusy() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.DEVICE_BUSY) }
        val e = assertFailsWith<PtpResponseException> { NikonCamera(PtpSession(t)).captureToCard(busyWaitMs = 1_000) }
        assertEquals(ResponseCode.DEVICE_BUSY, e.code)
        assertEquals(6, t.ops.size)
    }

    @Test fun cancelledCaptureStopsRetrying() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.DEVICE_BUSY) }
        val job = launch { NikonCamera(PtpSession(t)).captureToCard() }
        testScheduler.advanceTimeBy(500)
        job.cancelAndJoin()
        val sent = t.ops.size
        testScheduler.advanceTimeBy(10_000)
        assertEquals(sent, t.ops.size)
    }

    /** RemoteViewModel shoots again only after a refused InitiateCapture, so a long exposure must not look like one. */
    @Test fun longExposureTimeoutIsNotARefusal() = runTest {
        val t = ScriptedTransport { PtpResult(if (it.code == OpCode.INITIATE_CAPTURE) ResponseCode.OK else ResponseCode.DEVICE_BUSY) }
        val e = assertFailsWith<PtpException> { NikonCamera(PtpSession(t)).captureToCard() }
        assertFalse(e is PtpResponseException)
        assertEquals(1, t.ops.count { it.code == OpCode.INITIATE_CAPTURE })
    }

    @Test fun captureIsNotRepeatedOnOtherErrors() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.GENERAL_ERROR) }
        assertFailsWith<PtpResponseException> { NikonCamera(PtpSession(t)).captureToCard() }
        assertEquals(1, t.ops.size)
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

    private fun handles(vararg h: Long): ByteArray {
        val w = PtpWriter().u32(h.size.toLong())
        h.forEach { w.u32(it) }
        return w.toByteArray()
    }

    @Test fun transferListReturnsHandles() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OK, data = handles(0x10L, 0x2AL, 0xFFFF0001L)) }
        assertEquals(listOf(0x10L, 0x2AL, 0xFFFF0001L), NikonCamera(PtpSession(t)).getTransferList())
        assertEquals(OpCode.NIKON_GET_TRANSFER_LIST, t.ops.single().code)
    }

    @Test fun transferListEmpty() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OK, data = handles()) }
        assertEquals(emptyList(), NikonCamera(PtpSession(t)).getTransferList())
    }

    @Test fun noTransferListIsNotARefusal() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.NIKON_NO_TRANSFER_LIST) }
        val cam = NikonCamera(PtpSession(t))
        assertEquals(emptyList(), cam.getTransferList())
        assertEquals(emptyList(), cam.getTransferList())
        assertEquals(null, cam.transferListRefused)
        assertEquals(2, t.ops.size)
    }

    @Test fun unsupportedTransferListIsRemembered() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OPERATION_NOT_SUPPORTED) }
        val cam = NikonCamera(PtpSession(t))
        assertEquals(emptyList(), cam.getTransferList())
        assertEquals(emptyList(), cam.getTransferList())
        assertEquals(ResponseCode.OPERATION_NOT_SUPPORTED, cam.transferListRefused)
        assertEquals(1, t.ops.size)
    }

    @Test fun acquisitionNotifications() = runTest {
        val t = ScriptedTransport { PtpResult(ResponseCode.OK) }
        val cam = NikonCamera(PtpSession(t))
        cam.notifyAcquisitionStart(7)
        cam.notifyAcquisitionEnd(7)
        assertEquals(
            listOf(
                PtpOperation(OpCode.NIKON_NOTIFY_FILE_ACQUISITION_START, listOf(7L)),
                PtpOperation(OpCode.NIKON_NOTIFY_FILE_ACQUISITION_END, listOf(7L)),
            ),
            t.ops,
        )
    }
}
