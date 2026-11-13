package io.github.jaggedjax.nikonremote.ptp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PtpBufferTest {
    @Test
    fun integersAreLittleEndian() {
        val bytes = PtpWriter().u16(0x1234).u32(0xAABBCCDDL).toByteArray()
        assertContentEquals(byteArrayOf(0x34, 0x12, 0xDD.toByte(), 0xCC.toByte(), 0xBB.toByte(), 0xAA.toByte()), bytes)
        val r = PtpReader(bytes)
        assertEquals(0x1234, r.u16())
        assertEquals(0xAABBCCDDL, r.u32())
    }

    @Test
    fun ptpStringRoundTrip() {
        val bytes = PtpWriter().ptpString("DSC_0001.NEF").ptpString("").toByteArray()
        assertEquals(1 + 13 * 2 + 1, bytes.size)
        val r = PtpReader(bytes)
        assertEquals("DSC_0001.NEF", r.ptpString())
        assertEquals("", r.ptpString())
    }

    @Test
    fun truncatedDataThrowsPtpException() {
        kotlin.test.assertFailsWith<PtpException> { PtpReader(byteArrayOf(1)).u16() }
        kotlin.test.assertFailsWith<PtpException> { PtpReader(PtpWriter().u32(0xFFFFFFFFL).toByteArray()).u32Array() }
    }

    @Test
    fun u32ArrayRoundTrip() {
        val bytes = PtpWriter().u32(3).u32(1).u32(2).u32(0xFFFFFFFFL).toByteArray()
        assertContentEquals(longArrayOf(1, 2, 0xFFFFFFFFL), PtpReader(bytes).u32Array())
    }
}
