package com.wswapps.koniconnect.ptp

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Scripted USB device: replies to each command written to bulk-OUT with queued packets. */
private class FakeUsb(private val reply: (PtpUsb.Container, ByteArray?) -> List<ByteArray>) : UsbEndpoints {
    override val maxPacketSize = 512
    val written = mutableListOf<ByteArray>()
    val readTimeouts = mutableListOf<Int>()
    val writeTimeouts = mutableListOf<Int>()
    val writeStarts = mutableListOf<Boolean>()
    val readStarts = mutableListOf<Boolean>()
    @Volatile var interrupt: () -> Int = { Thread.sleep(20); -1 }
    @Volatile var onClearInterruptHalt: () -> Unit = {}
    val interruptHaltsCleared = java.util.concurrent.atomic.AtomicInteger()
    private val inQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile var closed = false

    override fun bulkWrite(data: ByteArray, timeoutMs: Int, startOfTransaction: Boolean) {
        if (closed) throw IOException("closed")
        writeStarts += startOfTransaction
        written += data
        writeTimeouts += timeoutMs
        val r = PtpReader(data)
        r.u32(); val type = r.u16(); val code = r.u16(); val tid = r.u32()
        if (type == PtpUsb.Type.COMMAND) {
            reply(PtpUsb.Container(type, code, tid, r.rest()), null).forEach { p ->
                if (p.isEmpty()) inQueue.add(p) else p.toList().chunked(8192).forEach { inQueue.add(it.toByteArray()) }
            }
        }
    }

    override fun bulkRead(buf: ByteArray, timeoutMs: Int, containerStart: Boolean): Int {
        readTimeouts += timeoutMs
        readStarts += containerStart
        val p = inQueue.poll(minOf(timeoutMs, 200).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS) ?: throw IOException("timeout")
        p.copyInto(buf)
        return p.size
    }

    override fun interruptRead(buf: ByteArray, timeoutMs: Int): Int {
        if (closed) throw IOException("detached")
        return interrupt()
    }

    override fun clearInterruptHalt() {
        interruptHaltsCleared.incrementAndGet()
        onClearInterruptHalt()
    }

    override fun close() { closed = true }
}

class PtpUsbTransportTest {
    private fun ok(tid: Long) = PtpUsb.encode(PtpUsb.Type.RESPONSE, ResponseCode.OK, tid)

    @Test fun commandFramingIsLittleEndian() {
        val b = PtpUsb.encodeCommand(PtpOperation(0x1002, listOf(1)), 5)
        assertContentEquals(
            byteArrayOf(16, 0, 0, 0, 1, 0, 0x02, 0x10, 5, 0, 0, 0, 1, 0, 0, 0),
            b,
        )
    }

    @Test fun simpleOperationReturnsResponseParams() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(PtpUsb.encode(PtpUsb.Type.RESPONSE, ResponseCode.OK, c.transactionId, byteArrayOf(9, 0, 0, 0))) }
        val t = PtpUsbTransport(usb)
        val res = t.transact(PtpOperation(OpCode.OPEN_SESSION, listOf(1)), 0)
        assertEquals(ResponseCode.OK, res.responseCode)
        assertEquals(listOf(9L), res.params)
        assertEquals(null, res.data)
    }

    @Test fun dataInSpansMultipleReadsAndReassembles() = runBlocking {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        val usb = FakeUsb { c, _ ->
            val full = PtpUsb.encode(PtpUsb.Type.DATA, c.code, c.transactionId, payload)
            full.toList().chunked(4096).map { it.toByteArray() } + ok(c.transactionId)
        }
        val res = PtpUsbTransport(usb).transact(PtpOperation(OpCode.GET_OBJECT, listOf(1)), 3)
        assertContentEquals(payload, res.data)
    }

    @Test fun dataInStreamsToSink() = runBlocking {
        val payload = ByteArray(70_000) { it.toByte() }
        val usb = FakeUsb { c, _ -> listOf(PtpUsb.encode(PtpUsb.Type.DATA, c.code, c.transactionId, payload), ok(c.transactionId)) }
        val out = java.io.ByteArrayOutputStream()
        var lastTotal = 0L
        val res = PtpUsbTransport(usb).transact(PtpOperation(OpCode.GET_OBJECT, listOf(1)), 1, sink = { chunk, _, total ->
            out.write(chunk); lastTotal = total
        })
        assertEquals(null, res.data)
        assertEquals(payload.size.toLong(), lastTotal)
        assertContentEquals(payload, out.toByteArray())
    }

    @Test fun zeroLengthPacketAfterDataIsSkipped() = runBlocking {
        val payload = ByteArray(500) // container = 512 bytes = one full packet
        val usb = FakeUsb { c, _ -> listOf(PtpUsb.encode(PtpUsb.Type.DATA, c.code, c.transactionId, payload), ByteArray(0), ok(c.transactionId)) }
        val res = PtpUsbTransport(usb).transact(PtpOperation(OpCode.GET_OBJECT, listOf(1)), 1)
        assertEquals(ResponseCode.OK, res.responseCode)
        assertEquals(500, res.data!!.size)
    }

    @Test fun dataOutSendsHeaderWithFullLength() = runBlocking {
        val payload = ByteArray(150_000) { it.toByte() }
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        PtpUsbTransport(usb).transact(PtpOperation(OpCode.SET_DEVICE_PROP_VALUE, listOf(0x5001)), 2, dataOut = payload)
        val first = usb.written[1]
        val r = PtpReader(first)
        assertEquals(PtpUsb.HEADER_SIZE + payload.size.toLong(), r.u32())
        assertEquals(PtpUsb.Type.DATA, r.u16())
        assertContentEquals(payload, (usb.written.drop(1).reduce { a, b -> a + b }).copyOfRange(PtpUsb.HEADER_SIZE, PtpUsb.HEADER_SIZE + payload.size))
    }

    @Test fun transactionIdMismatchClosesTransport() = runBlocking {
        val usb = FakeUsb { _, _ -> listOf(ok(99)) }
        val t = PtpUsbTransport(usb)
        assertFailsWith<PtpException> { t.transact(PtpOperation(OpCode.OPEN_SESSION), 1) }
        assertTrue(t.closedSignal.isCompleted)
        assertTrue(usb.closed)
    }

    @Test fun readFailureClosesTransportWithCause() = runBlocking {
        val usb = FakeUsb { _, _ -> emptyList() }
        val t = PtpUsbTransport(usb)
        assertFailsWith<IOException> { t.transact(PtpOperation(OpCode.OPEN_SESSION), 0) }
        assertTrue(t.closedSignal.await() is IOException)
    }

    @Test fun endlessEmptyPacketsInDataPhaseFail() = runBlocking {
        val hdr = PtpUsb.encode(PtpUsb.Type.DATA, OpCode.GET_DEVICE_INFO, 3, ByteArray(10)).copyOf(PtpUsb.HEADER_SIZE)
        PtpWriter(4).u32(PtpUsb.HEADER_SIZE + 10).toByteArray().copyInto(hdr)
        val usb = FakeUsb { _, _ -> listOf(hdr) + List(20) { ByteArray(0) } }
        val t = PtpUsbTransport(usb)
        assertFailsWith<IOException> { t.transact(PtpOperation(OpCode.GET_DEVICE_INFO), 3) }
        assertTrue(t.closedSignal.isCompleted)
    }

    @Test fun handshakeOperationsUseTheShortTimeout() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        val t = PtpUsbTransport(usb, handshakeTimeoutMs = 1_234)
        t.transact(PtpOperation(OpCode.OPEN_SESSION, listOf(1)), 0)
        t.transact(PtpOperation(OpCode.DELETE_OBJECT, listOf(1)), 1)
        assertEquals(listOf(1_234, PtpUsbTransport.READ_TIMEOUT_MS), usb.readTimeouts.distinct())
        assertEquals(listOf(1_234, PtpUsbTransport.TIMEOUT_MS), usb.writeTimeouts.distinct())
    }

    @Test fun transientInterruptErrorsDoNotCloseTheSession() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        var errors = 0
        usb.interrupt = { if (errors++ < 3) throw IOException("stall") else { Thread.sleep(20); -1 } }
        val t = PtpUsbTransport(usb)
        t.startEventLoop()
        Thread.sleep(1_500)
        assertTrue(errors > 3)
        assertTrue(!t.closedSignal.isCompleted)
        assertEquals(ResponseCode.OK, t.transact(PtpOperation(OpCode.DELETE_OBJECT, listOf(1)), 1).responseCode)
        t.close()
    }

    @Test fun persistentInterruptErrorsCloseTheTransport() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        usb.interrupt = { throw IOException("gone") }
        val t = PtpUsbTransport(usb)
        t.startEventLoop()
        assertTrue(t.closedSignal.await() is IOException)
        repeat(50) { if (!usb.closed) Thread.sleep(20) }
        assertTrue(usb.closed)
    }

    @Test fun stalledInterruptPipeIsClearedAndTheSessionSurvives() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        val stalled = java.util.concurrent.atomic.AtomicBoolean(true)
        usb.interrupt = { if (stalled.get()) throw IOException("stalled") else { Thread.sleep(20); -1 } }
        usb.onClearInterruptHalt = { stalled.set(false) }
        val t = PtpUsbTransport(usb)
        t.startEventLoop()
        Thread.sleep(1_500)
        assertTrue(usb.interruptHaltsCleared.get() >= 1)
        assertTrue(!t.closedSignal.isCompleted)
        assertEquals(ResponseCode.OK, t.transact(PtpOperation(OpCode.DELETE_OBJECT, listOf(1)), 1).responseCode)
        t.close()
    }

    @Test fun onlyTheCommandWriteMayResetAStalledEndpoint() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(ok(c.transactionId)) }
        PtpUsbTransport(usb).transact(PtpOperation(OpCode.SET_DEVICE_PROP_VALUE, listOf(0x5001)), 2, dataOut = ByteArray(150_000))
        assertEquals(true, usb.writeStarts.first())
        assertTrue(usb.writeStarts.drop(1).isNotEmpty() && usb.writeStarts.drop(1).none { it })
    }

    @Test fun onlyReadsWaitingForANewContainerAreMarkedAsSuch() = runBlocking {
        val usb = FakeUsb { c, _ -> listOf(PtpUsb.encode(PtpUsb.Type.DATA, c.code, c.transactionId, ByteArray(20_000)), ok(c.transactionId)) }
        PtpUsbTransport(usb).transact(PtpOperation(OpCode.GET_OBJECT, listOf(1)), 3)
        // Data header, two body packets, response header.
        assertEquals(listOf(true, false, false, true), usb.readStarts)
    }
}
