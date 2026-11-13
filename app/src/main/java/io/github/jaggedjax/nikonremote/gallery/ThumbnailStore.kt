package io.github.jaggedjax.nikonremote.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import io.github.jaggedjax.nikonremote.ptp.CardItem
import java.io.File

/** Memory + disk cache for camera thumbnails; [fetch] hits the camera on a miss. */
class ThumbnailStore(cacheDir: File, private val serial: String, private val fetch: suspend (CardItem) -> ByteArray) {
    private val dir = File(cacheDir, "thumbs/${sanitize(serial)}").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    suspend fun get(item: CardItem): Bitmap? {
        memory.get(item.key)?.let { return it }
        val file = File(dir, sanitize(item.key) + ".jpg")
        val bytes = if (file.exists()) {
            file.readBytes()
        } else {
            if (!item.live) return null
            val fetched = fetch(item)
            runCatching { file.writeBytes(fetched) }
            fetched
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: run { file.delete(); null }
        return bmp?.also { memory.put(item.key, it) }
    }

    private companion object {
        fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }
}
