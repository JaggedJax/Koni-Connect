package io.github.jaggedjax.nikonremote.gallery

import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupedTest {
    private fun item(name: String, kind: MediaKind) = CardItem(1, 1, name, 100, "20260101T120000", kind, 0, 0)

    private val jpg1 = item("DSC_0001.JPG", MediaKind.JPEG)
    private val nef1 = item("DSC_0001.NEF", MediaKind.RAW)
    private val jpg2 = item("DSC_0002.JPG", MediaKind.JPEG)
    private val items = listOf(jpg1, nef1, jpg2)

    @Test
    fun allShowsPairOnce() {
        val grid = items.grouped(GalleryFilter.ALL)
        assertEquals(listOf(jpg1, jpg2), grid.shown)
        assertEquals(nef1, grid.raws[jpg1.key])
    }

    @Test
    fun singleTypeFiltersDoNotGroup() {
        assertEquals(listOf(nef1), items.grouped(GalleryFilter.RAW).shown)
        assertEquals(listOf(jpg1, jpg2), items.grouped(GalleryFilter.JPEG).shown)
        assertTrue(items.grouped(GalleryFilter.RAW).raws.isEmpty())
    }

    @Test
    fun newKeepsPairUntilBothHalvesSaved() {
        assertEquals(listOf(jpg1, jpg2), items.grouped(GalleryFilter.NOT_DOWNLOADED, setOf(jpg1.key)).shown)
        assertEquals(listOf(jpg2), items.grouped(GalleryFilter.NOT_DOWNLOADED, setOf(jpg1.key, nef1.key)).shown)
    }

    @Test
    fun fileTypeOptionDecidesWhenPairIsSaved() {
        val jpegOnly = { i: CardItem -> i.kind == MediaKind.JPEG }
        val grid = items.grouped(GalleryFilter.NOT_DOWNLOADED, setOf(jpg1.key), jpegOnly)
        assertEquals(listOf(jpg2), grid.shown)
        assertTrue(grid.isSaved(jpg1, setOf(jpg1.key)))
        val rawOnly = { i: CardItem -> i.kind == MediaKind.RAW }
        assertFalse(items.grouped(GalleryFilter.ALL, emptySet(), rawOnly).isSaved(jpg1, setOf(jpg1.key)))
        assertTrue(items.grouped(GalleryFilter.ALL, emptySet(), rawOnly).isSaved(jpg1, setOf(nef1.key)))
    }
}
