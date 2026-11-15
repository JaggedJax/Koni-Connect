package io.github.jaggedjax.nikonremote.ptp

import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Capture times of a RAW+JPEG pair can differ by a second. */
private const val PAIR_TOLERANCE_SECONDS = 2L

private fun CardItem.baseName() = filename.substringBeforeLast('.').lowercase()

/**
 * Pairs each JPEG with the RAW file the camera wrote beside it (same storage, base name and capture time),
 * returned as JPEG key -> RAW item. A RAW is used for at most one JPEG.
 */
fun rawJpegPairs(items: Collection<CardItem>): Map<String, CardItem> {
    val raws = items.filter { it.kind == MediaKind.RAW }.groupBy { it.storageId to it.baseName() }
    if (raws.isEmpty()) return emptyMap()
    val used = HashSet<String>()
    val out = HashMap<String, CardItem>()
    for (jpeg in items) {
        if (jpeg.kind != MediaKind.JPEG) continue
        val raw = raws[jpeg.storageId to jpeg.baseName()]
            ?.firstOrNull { it.key !in used && sameShot(jpeg, it) } ?: continue
        used += raw.key
        out[jpeg.key] = raw
    }
    return out
}

private fun sameShot(a: CardItem, b: CardItem): Boolean {
    val ta = a.captured
    val tb = b.captured
    return if (ta != null && tb != null) abs(ChronoUnit.SECONDS.between(ta, tb)) <= PAIR_TOLERANCE_SECONDS
    else a.captureDate == b.captureDate
}
