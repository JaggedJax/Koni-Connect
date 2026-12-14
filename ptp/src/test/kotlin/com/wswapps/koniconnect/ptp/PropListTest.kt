package com.wswapps.koniconnect.ptp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PropListTest {
    private fun PtpWriter.elem(handle: Long, code: Int, type: Int, write: PtpWriter.() -> Unit) = apply {
        u32(handle); u16(code); u16(type); write()
    }

    @Test fun parsesElementsPerHandle() {
        val data = PtpWriter()
            .u32(5)
            .elem(7, 0xDC01, DataType.UINT32) { u32(0x10001L) }
            .elem(7, 0xDC04, DataType.UINT64) { u64(1234) }
            .elem(7, 0xDC07, DataType.STRING) { ptpString("DSC_0001.JPG") }
            .elem(7, 0xDC08, DataType.STRING) { ptpString("20240101T101500") }
            .elem(8, 0xDC07, DataType.STRING) { ptpString("DSC_0002.NEF") }
            .toByteArray()
        val items = PropList.parse(data)
        assertEquals(2, items.size)
        assertEquals(0x10001L, items[0].storageId)
        assertEquals(1234L, items[0].size)
        assertEquals("DSC_0001.JPG", items[0].filename)
        assertEquals("20240101T101500", items[0].captureDate)
        assertEquals("DSC_0002.NEF", items[1].filename)
    }

    @Test fun truncatedDataFails() {
        assertFailsWith<PtpException> { PropList.parse(PtpWriter().u32(2).u32(1).toByteArray()) }
    }

    @Test fun skips128BitAndArrayValues() {
        val data = PtpWriter()
            .u32(3)
            .elem(7, 0xDC41, DataType.UINT128) { bytes(ByteArray(16) { it.toByte() }) }
            .elem(7, 0xDC99, DataType.ARRAY or DataType.UINT16) { u32(2); u16(1); u16(2) }
            .elem(7, 0xDC07, DataType.STRING) { ptpString("DSC_0001.JPG") }
            .toByteArray()
        assertEquals("DSC_0001.JPG", PropList.parse(data).single().filename)
    }
}

class NormalizeDateTest {
    @Test fun dropsFractionAndZone() {
        assertEquals("20240101T101500", normalizeDate("20240101T101500.0+0100"))
        assertEquals("20240101T101500", normalizeDate("20240101T101500"))
        assertEquals("", normalizeDate(""))
    }
}
