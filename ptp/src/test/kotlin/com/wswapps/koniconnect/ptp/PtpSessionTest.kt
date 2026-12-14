package com.wswapps.koniconnect.ptp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class FakeTransport(val handler: (PtpOperation) -> PtpResult) : PtpTransport {
    val tids = mutableListOf<Long>()
    var sent: ByteArray? = null
    override val events: Flow<PtpEvent> = emptyFlow()
    override val closedSignal = kotlinx.coroutines.CompletableDeferred<Throwable?>()
    override suspend fun transact(op: PtpOperation, transactionId: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult {
        tids += transactionId
        sent = dataOut
        return handler(op)
    }
    override fun close() = Unit
}

class PtpSessionTest {
    @Test fun transactionIdsIncrease() = runTest {
        val t = FakeTransport { PtpResult(ResponseCode.OK) }
        val s = PtpSession(t)
        s.openSession(); s.deleteObject(1); s.deleteObject(2)
        assertEquals(listOf(0L, 1L, 2L), t.tids)
    }

    @Test fun errorThrows() = runTest {
        val t = FakeTransport { PtpResult(ResponseCode.INVALID_OBJECT_HANDLE) }
        val e = assertFailsWith<PtpResponseException> { PtpSession(t).deleteObject(9) }
        assertEquals(ResponseCode.INVALID_OBJECT_HANDLE, e.code)
    }

    @Test fun sessionStillOpenAfterClosingItFails() = runTest {
        val e = assertFailsWith<PtpResponseException> { PtpSession(FakeTransport { PtpResult(ResponseCode.SESSION_ALREADY_OPEN) }).openSession() }
        assertEquals(ResponseCode.SESSION_ALREADY_OPEN, e.code)
    }

    @Test fun failedCloseOfStaleSessionIsThrown() = runTest {
        val t = FakeTransport { op ->
            if (op.code == OpCode.CLOSE_SESSION) throw java.io.IOException("USB closed") else PtpResult(ResponseCode.SESSION_ALREADY_OPEN)
        }
        assertFailsWith<java.io.IOException> { PtpSession(t).openSession() }
        assertEquals(listOf(0L, 1L), t.tids)
    }

    @Test fun staleSessionIsClosedAndReopenedWithFreshIds() = runTest {
        val ops = mutableListOf<Int>()
        var open = true
        val t = FakeTransport { op ->
            ops += op.code
            when {
                op.code == OpCode.CLOSE_SESSION -> { open = false; PtpResult(ResponseCode.OK) }
                op.code == OpCode.OPEN_SESSION && open -> PtpResult(ResponseCode.SESSION_ALREADY_OPEN)
                else -> PtpResult(ResponseCode.OK)
            }
        }
        val s = PtpSession(t)
        s.openSession()
        s.deleteObject(1)
        assertEquals(listOf(OpCode.OPEN_SESSION, OpCode.CLOSE_SESSION, OpCode.OPEN_SESSION, OpCode.DELETE_OBJECT), ops)
        assertEquals(listOf(0L, 1L, 0L, 1L), t.tids)
    }

    @Test fun invalidTransactionIdOnOpenSkipsAhead() = runTest {
        var n = 0
        val t = FakeTransport { PtpResult(if (++n < 3) ResponseCode.INVALID_TRANSACTION_ID else ResponseCode.OK) }
        val s = PtpSession(t)
        s.openSession()
        s.deleteObject(1)
        assertEquals(listOf(0L, 11L, 22L, 23L), t.tids)
    }

    @Test fun openSessionFailureThrows() = runTest {
        val e = assertFailsWith<PtpResponseException> { PtpSession(FakeTransport { PtpResult(ResponseCode.GENERAL_ERROR) }).openSession() }
        assertEquals(ResponseCode.GENERAL_ERROR, e.code)
    }

    @Test fun objectHandles() = runTest {
        val data = PtpWriter().u32(2).u32(10).u32(11).toByteArray()
        val s = PtpSession(FakeTransport { PtpResult(ResponseCode.OK, data = data) })
        assertEquals(listOf(10L, 11L), s.getObjectHandles().toList())
    }

    @Test fun setPropSendsValue() = runTest {
        val t = FakeTransport { PtpResult(ResponseCode.OK) }
        PtpSession(t).setPropValue(DevicePropCode.EXPOSURE_INDEX, DataType.UINT16, 400L)
        assertEquals(listOf<Byte>(0x90.toByte(), 0x01), t.sent!!.toList())
    }

    @Test fun deviceReadyRetriesWhileBusy() = runTest {
        var n = 0
        val t = FakeTransport {
            PtpResult(if (++n < 3) ResponseCode.DEVICE_BUSY else ResponseCode.OK)
        }
        NikonCamera(PtpSession(t)).deviceReady(delayMs = 1)
        assertEquals(3, n)
    }

    @Test fun idempotentReadRetriesWhileBusy() = runTest {
        var n = 0
        val data = PtpWriter().u32(1).u32(10).toByteArray()
        val t = FakeTransport {
            if (++n < 4) PtpResult(ResponseCode.DEVICE_BUSY) else PtpResult(ResponseCode.OK, data = data)
        }
        assertEquals(listOf(10L), PtpSession(t).getObjectHandles().toList())
        assertEquals(4, n)
    }

    @Test fun busyReadGivesUpAfterTenSeconds() = runTest {
        var n = 0
        val t = FakeTransport { n++; PtpResult(ResponseCode.DEVICE_BUSY) }
        val e = assertFailsWith<PtpResponseException> { PtpSession(t).getObjectHandles() }
        assertEquals(ResponseCode.DEVICE_BUSY, e.code)
        assert(n in 10..30) { "attempts: $n" }
    }

    @Test fun deleteIsNeverRetried() = runTest {
        var n = 0
        val t = FakeTransport { n++; PtpResult(ResponseCode.DEVICE_BUSY) }
        assertFailsWith<PtpResponseException> { PtpSession(t).deleteObject(1) }
        assertEquals(1, n)
    }

    @Test fun checkEventsParses() = runTest {
        val data = PtpWriter().u16(1).u16(EventCode.NIKON_OBJECT_ADDED_IN_SDRAM).u32(0x1234).toByteArray()
        val ev = NikonCamera(PtpSession(FakeTransport { PtpResult(ResponseCode.OK, data = data) })).checkEvents()
        assertEquals(listOf(PtpEvent(EventCode.NIKON_OBJECT_ADDED_IN_SDRAM, listOf(0x1234L))), ev)
    }
}
