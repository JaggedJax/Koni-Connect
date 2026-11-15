package io.github.jaggedjax.nikonremote.ptp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawJpegPairsTest {
    private fun item(name: String, kind: MediaKind, date: String = "20260101T120000", storage: Long = 1) =
        CardItem(storage, 1, name, 100, date, kind, 0, 0)

    @Test
    fun pairsSameNameAndTime() {
        val jpg = item("DSC_0001.JPG", MediaKind.JPEG)
        val nef = item("DSC_0001.NEF", MediaKind.RAW, "20260101T120001")
        val pairs = rawJpegPairs(listOf(nef, jpg, item("DSC_0002.JPG", MediaKind.JPEG)))
        assertEquals(mapOf(jpg.key to nef), pairs)
    }

    @Test
    fun ignoresReusedNumberOnAnotherDayOrCard() {
        val jpg = item("DSC_0001.JPG", MediaKind.JPEG)
        assertTrue(rawJpegPairs(listOf(jpg, item("DSC_0001.NEF", MediaKind.RAW, "20260301T120000"))).isEmpty())
        assertTrue(rawJpegPairs(listOf(jpg, item("DSC_0001.NEF", MediaKind.RAW, storage = 2))).isEmpty())
    }

    @Test
    fun rawUsedOnce() {
        val a = item("DSC_0001.JPG", MediaKind.JPEG)
        val b = item("DSC_0001.jpg", MediaKind.JPEG, "20260101T120001")
        val nef = item("DSC_0001.NEF", MediaKind.RAW)
        assertEquals(1, rawJpegPairs(listOf(a, b, nef)).size)
    }
}
