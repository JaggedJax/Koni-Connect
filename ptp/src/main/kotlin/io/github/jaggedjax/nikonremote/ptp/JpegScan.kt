package io.github.jaggedjax.nikonremote.ptp

/** Finds JPEG streams inside a larger buffer, e.g. the preview in a NEF's first megabytes. */
object JpegScan {

    /** Largest complete JPEG in [data], or null. Nested thumbnails inside a JPEG's segments are skipped. */
    fun largest(data: ByteArray): ByteArray? {
        var best: IntRange? = null
        var i = 0
        while (i < data.size - 3) {
            if (isSoi(data, i)) {
                val end = jpegEnd(data, i)
                if (end > 0) {
                    if (best == null || end - i > best.last - best.first + 1) best = i until end
                    i = end
                    continue
                }
            }
            i++
        }
        return best?.let { data.copyOfRange(it.first, it.last + 1) }
    }

    /** The JPEG starting at the first SOI in [data] if it is complete, else null (never a nested thumbnail). */
    fun outer(data: ByteArray): ByteArray? {
        val start = (0 until data.size - 3).firstOrNull { isSoi(data, it) } ?: return null
        val end = jpegEnd(data, start)
        return if (end > 0) data.copyOfRange(start, end) else null
    }

    private fun isSoi(d: ByteArray, i: Int) =
        d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()

    private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xFF

    /** Index just past the EOI of the JPEG starting at [start], or -1 if truncated or malformed. */
    private fun jpegEnd(d: ByteArray, start: Int): Int {
        var p = start + 2
        while (p + 4 <= d.size) {
            if (u8(d, p) != 0xFF) return -1
            val marker = u8(d, p + 1)
            when {
                marker == 0xFF -> p++
                marker == 0xD9 -> return p + 2
                marker in 0xD0..0xD8 || marker == 0x01 -> p += 2
                marker == 0xDA -> return scanEntropy(d, p + 2 + ((u8(d, p + 2) shl 8) or u8(d, p + 3)))
                else -> p += 2 + ((u8(d, p + 2) shl 8) or u8(d, p + 3))
            }
        }
        return -1
    }

    /** Skips entropy-coded data (and restart markers) to the EOI. */
    private fun scanEntropy(d: ByteArray, from: Int): Int {
        var p = from
        while (p + 1 < d.size) {
            if (u8(d, p) == 0xFF) {
                val m = u8(d, p + 1)
                if (m == 0xD9) return p + 2
                if (m != 0x00 && m !in 0xD0..0xD7) return -1
                p += 2
            } else {
                p++
            }
        }
        return -1
    }
}
