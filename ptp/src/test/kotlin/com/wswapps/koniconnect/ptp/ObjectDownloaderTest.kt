package com.wswapps.koniconnect.ptp

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class FileTransport(val file: ByteArray) : PtpTransport {
    var partialCalls = 0
    override val events: Flow<PtpEvent> = emptyFlow()
    override val closedSignal = kotlinx.coroutines.CompletableDeferred<Throwable?>()
    override suspend fun transact(op: PtpOperation, transactionId: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult =
        when (op.code) {
            OpCode.GET_OBJECT -> {
                file.toList().chunked(100).fold(0L) { off, c -> sink!!.onData(c.toByteArray(), off, file.size.toLong()); off + c.size }
                PtpResult(ResponseCode.OK)
            }
            OpCode.GET_PARTIAL_OBJECT -> {
                partialCalls++
                val off = op.params[1].toInt()
                val len = minOf(op.params[2].toInt(), file.size - off)
                PtpResult(ResponseCode.OK, data = file.copyOfRange(off, off + len))
            }
            else -> PtpResult(ResponseCode.OK)
        }
    override fun close() = Unit
}

class ObjectDownloaderTest {
    private val file = ByteArray(1000) { it.toByte() }

    @Test fun streamsSmallFiles() = runTest {
        val out = ByteArrayOutputStream()
        val last = LongArray(1)
        val n = ObjectDownloader(PtpSession(FileTransport(file))).download(1, 1000, out, onProgress = { d, _ -> last[0] = d })
        assertEquals(1000, n)
        assertEquals(1000, last[0])
        assertContentEquals(file, out.toByteArray())
    }

    @Test fun usesRangesForLargeFiles() = runTest {
        val t = FileTransport(file)
        val out = ByteArrayOutputStream()
        ObjectDownloader(PtpSession(t), streamLimit = 10, rangeSize = 300).download(1, 1000, out)
        assertEquals(4, t.partialCalls)
        assertContentEquals(file, out.toByteArray())
    }

    @Test fun resumesFromOffset() = runTest {
        val t = FileTransport(file)
        val out = ByteArrayOutputStream()
        val n = ObjectDownloader(PtpSession(t)).download(1, 1000, out, startOffset = 400)
        assertEquals(1000, n)
        assertEquals(1, t.partialCalls)
        assertContentEquals(file.copyOfRange(400, 1000), out.toByteArray())
    }

    @Test fun resumeNeedsKnownSize() = runTest {
        val dl = ObjectDownloader(PtpSession(FileTransport(ByteArray(10))))
        assertFailsWith<IllegalArgumentException> { dl.download(1, 0, ByteArrayOutputStream(), startOffset = 5) }
    }

    @Test fun gatePausesBetweenRanges() = runTest {
        val t = FileTransport(file)
        val out = ByteArrayOutputStream()
        val open = MutableStateFlow(true)
        val job = launch {
            ObjectDownloader(PtpSession(t), rangeSize = 300, chunked = true, gate = { open.first { it } })
                .download(1, 1000, out, onProgress = { d, _ -> if (d == 600L) open.value = false })
        }
        testScheduler.advanceUntilIdle()
        assertEquals(2, t.partialCalls)
        open.value = true
        job.join()
        assertEquals(4, t.partialCalls)
        assertContentEquals(file, out.toByteArray())
    }

    @Test fun chunkedUsesRangesForSmallFiles() = runTest {
        val t = FileTransport(file)
        val out = ByteArrayOutputStream()
        ObjectDownloader(PtpSession(t), rangeSize = 300, chunked = true).download(1, 1000, out)
        assertEquals(4, t.partialCalls)
        assertContentEquals(file, out.toByteArray())
    }
}
