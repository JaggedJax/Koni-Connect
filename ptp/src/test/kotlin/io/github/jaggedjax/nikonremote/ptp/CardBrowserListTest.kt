package io.github.jaggedjax.nikonremote.ptp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Fake card: storage 0x00010001 with DCIM(1) > 100D5300(2) > DSC_1.JPG(3), DSC_2.NEF(4). */
private class CardTransport(val rejectParentZero: Boolean) : PtpTransport {
    val handleCalls = mutableListOf<List<Long>>()
    override val events: Flow<PtpEvent> = emptyFlow()
    override val closedSignal = CompletableDeferred<Throwable?>()
    private val children = mapOf(ROOT to listOf(1L), 1L to listOf(2L), 2L to listOf(3L, 4L))

    override suspend fun transact(op: PtpOperation, transactionId: Long, dataOut: ByteArray?, sink: DataSink?): PtpResult =
        when (op.code) {
            OpCode.GET_STORAGE_IDS -> ok(PtpWriter().u32(2).u32(0x00010001L).u32(0x00020000L))
            OpCode.GET_OBJECT_HANDLES -> {
                handleCalls += op.params
                val parent = op.params[2]
                when {
                    parent == 0L && rejectParentZero -> PtpResult(ResponseCode.PARAMETER_NOT_SUPPORTED)
                    parent == 0L -> handles(listOf(1L, 2L, 3L, 4L))
                    else -> handles(children[parent].orEmpty())
                }
            }
            OpCode.GET_OBJECT_INFO -> ok(info(op.params[0]))
            else -> PtpResult(ResponseCode.OK)
        }

    private fun handles(h: List<Long>) = ok(PtpWriter().u32(h.size).apply { h.forEach { u32(it) } })
    private fun ok(w: PtpWriter) = PtpResult(ResponseCode.OK, data = w.toByteArray())

    private fun info(h: Long): PtpWriter {
        val (name, fmt) = when (h) {
            1L -> "DCIM" to ObjectFormat.ASSOCIATION
            2L -> "100D5300" to ObjectFormat.ASSOCIATION
            3L -> "DSC_1.JPG" to ObjectFormat.EXIF_JPEG
            else -> "DSC_2.NEF" to ObjectFormat.UNDEFINED
        }
        return PtpWriter().u32(0x00010001L).u16(fmt).u16(0).u32(100).u16(0).u32(0).u32(0).u32(0)
            .u32(0).u32(0).u32(0).u32(0).u16(0).u32(0).u32(0)
            .ptpString(name).ptpString("20240102T030405").ptpString("").ptpString("")
    }

    override fun close() = Unit

    companion object { const val ROOT = 0xFFFFFFFFL }
}

class CardBrowserListTest {
    @Test fun listsWholeStorage() = runTest {
        val t = CardTransport(rejectParentZero = false)
        val b = CardBrowser(PtpSession(t))
        val handles = b.listHandles()
        assertEquals(listOf(4L, 3L, 2L, 1L), handles.map { it.second })
        assertEquals(listOf(listOf(0x00010001L, 0L, 0L)), t.handleCalls)
        assertEquals(listOf("DSC_2.NEF", "DSC_1.JPG"), handles.mapNotNull { b.item(it.first, it.second)?.filename })
    }

    @Test fun walksFoldersWhenParentZeroRejected() = runTest {
        val b = CardBrowser(PtpSession(CardTransport(rejectParentZero = true)))
        assertEquals(listOf(4L, 3L), b.listHandles().map { it.second })
    }
}
