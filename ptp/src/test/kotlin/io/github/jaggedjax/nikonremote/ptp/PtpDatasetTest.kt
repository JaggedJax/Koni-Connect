package io.github.jaggedjax.nikonremote.ptp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PtpDatasetTest {
    private fun u16s(w: PtpWriter, vararg v: Int) { w.u32(v.size); v.forEach { w.u16(it) } }

    @Test fun deviceInfo() {
        val w = PtpWriter().u16(100).u32(0xAL).u16(100).ptpString("Nikon")
        w.u16(0)
        u16s(w, OpCode.GET_DEVICE_INFO, OpCode.NIKON_DEVICE_READY)
        u16s(w, EventCode.OBJECT_ADDED)
        u16s(w, DevicePropCode.BATTERY_LEVEL)
        u16s(w); u16s(w, ObjectFormat.EXIF_JPEG)
        w.ptpString("Nikon Corporation").ptpString("D5300").ptpString("V1.0").ptpString("123")
        val info = DeviceInfo.parse(PtpReader(w.toByteArray()))
        assertEquals("D5300", info.model)
        assertEquals("123", info.serialNumber)
        assertTrue(info.supports(OpCode.NIKON_DEVICE_READY))
        assertEquals(setOf(ObjectFormat.EXIF_JPEG), info.imageFormats)
    }

    @Test fun storageInfo() {
        val w = PtpWriter().u16(4).u16(2).u16(0).u64(32_000_000_000).u64(1_000_000).u32(500)
            .ptpString("SD").ptpString("")
        val s = StorageInfo.parse(PtpReader(w.toByteArray()))
        assertEquals(32_000_000_000, s.maxCapacity)
        assertEquals(500, s.freeImages)
        assertEquals("SD", s.description)
    }

    @Test fun objectInfo() {
        val w = PtpWriter().u32(0x10001L).u16(ObjectFormat.EXIF_JPEG).u16(0).u32(6_000_000)
            .u16(ObjectFormat.EXIF_JPEG).u32(8000).u32(160).u32(120).u32(6000).u32(4000).u32(24)
            .u32(0).u16(0).u32(0).u32(42)
            .ptpString("DSC_0001.JPG").ptpString("20240102T030405").ptpString("").ptpString("")
        val o = ObjectInfo.parse(PtpReader(w.toByteArray()))
        assertEquals("DSC_0001.JPG", o.filename)
        assertEquals(6000, o.imageWidth)
        assertEquals("20240102T030405", o.captureDate)
        assertEquals(42, o.sequenceNumber)
    }

    @Test fun propDescEnum() {
        val w = PtpWriter().u16(DevicePropCode.EXPOSURE_INDEX).u16(DataType.UINT16).u8(1)
            .u16(100).u16(200).u8(2).u16(3).u16(100).u16(200).u16(400)
        val d = DevicePropDesc.parse(PtpReader(w.toByteArray()))
        assertTrue(d.writable)
        assertEquals(200L, d.currentValue)
        assertEquals(listOf<Any>(100L, 200L, 400L), assertIs<PropForm.Enumeration>(d.form).values)
    }

    @Test fun propDescRangeSigned() {
        val w = PtpWriter().u16(DevicePropCode.EXPOSURE_BIAS_COMPENSATION).u16(DataType.INT16).u8(1)
            .u16(0).u16(0xFFFF).u8(1).u16(0xFD00).u16(0x0300).u16(333)
        val d = DevicePropDesc.parse(PtpReader(w.toByteArray()))
        assertEquals(-1L, d.currentValue)
        assertEquals(-768L, assertIs<PropForm.Range>(d.form).min)
    }

    @Test fun valueRoundTrip() {
        val w = PtpWriter().writeValue(DataType.INT16, -5L).writeValue(DataType.STRING, "hi")
        val r = PtpReader(w.toByteArray())
        assertEquals(-5L, r.readValue(DataType.INT16))
        assertEquals("hi", r.readValue(DataType.STRING))
    }
}
