package io.github.jaggedjax.nikonremote.ptp

/** Splits a Nikon live-view response into its model-specific header and the JPEG that follows. */
object LiveViewFrame {

    /** JPEG bytes from the first SOI marker to the last EOI, or null if there is no JPEG. */
    fun jpeg(data: ByteArray): ByteArray? {
        val start = (0 until data.size - 2).firstOrNull {
            data[it] == 0xFF.toByte() && data[it + 1] == 0xD8.toByte() && data[it + 2] == 0xFF.toByte()
        } ?: return null
        var end = data.size
        while (end - 2 > start && !(data[end - 2] == 0xFF.toByte() && data[end - 1] == 0xD9.toByte())) end--
        return if (end - 2 > start) data.copyOfRange(start, end) else data.copyOfRange(start, data.size)
    }
}
