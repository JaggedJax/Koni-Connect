package io.github.jaggedjax.nikonremote.ptp

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CardBrowserTest {
    private fun info(name: String, format: Int) = ObjectInfo(
        1, format, 0, 100, 0, 0, 0, 0, 6000, 4000, 24, 0, 0, 0, 1, name, "20240102T030405", "", "",
    )

    @Test fun classify() {
        assertEquals(MediaKind.JPEG, info("DSC_1.JPG", ObjectFormat.EXIF_JPEG).mediaKind())
        assertEquals(MediaKind.RAW, info("DSC_1.NEF", ObjectFormat.UNDEFINED).mediaKind())
        assertEquals(MediaKind.VIDEO, info("DSC_2.MOV", ObjectFormat.MOV).mediaKind())
        assertNull(info("100D5300", ObjectFormat.ASSOCIATION).mediaKind())
        assertNull(info("NIKON001.DSC", ObjectFormat.UNDEFINED).mediaKind())
    }

    @Test fun dates() {
        assertEquals(LocalDateTime.of(2024, 1, 2, 3, 4, 5), PtpDate.parse("20240102T030405"))
        assertEquals(LocalDateTime.of(2024, 1, 2, 3, 4, 5), PtpDate.parse("20240102T030405.0+0100"))
        assertNull(PtpDate.parse(""))
        assertNull(PtpDate.parse("garbage-garbage-"))
    }

    private fun jpeg(payload: Int, withThumb: ByteArray? = null): ByteArray {
        val app1 = withThumb ?: ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((app1.size + 2) shr 8).toByte(), (app1.size + 2).toByte()))
        out.write(app1)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2))
        repeat(payload) { out.write(if (it % 7 == 0) 0x11 else 0x22) }
        out.write(byteArrayOf(0xFF.toByte(), 0x00, 0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    @Test fun picksLargestAndSkipsNested() {
        val small = jpeg(10)
        val big = jpeg(500, withThumb = small)
        val buf = ByteArray(20) + small + ByteArray(5) + big + ByteArray(8)
        assertContentEquals(big, JpegScan.largest(buf))
    }

    @Test fun truncatedIsIgnored() {
        val j = jpeg(100)
        assertNull(JpegScan.largest(j.copyOf(j.size - 10)))
        assertNotNull(JpegScan.largest(j))
    }

    @Test fun outerIgnoresNestedThumbnailWhenTruncated() {
        val j = jpeg(500, withThumb = jpeg(10))
        assertNull(JpegScan.outer(j.copyOf(j.size - 10)))
        assertContentEquals(j, JpegScan.outer(ByteArray(3) + j))
    }
}
