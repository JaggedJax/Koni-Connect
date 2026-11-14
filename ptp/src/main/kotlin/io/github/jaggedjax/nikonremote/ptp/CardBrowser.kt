package io.github.jaggedjax.nikonremote.ptp

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class MediaKind { JPEG, RAW, VIDEO }

/** One photo or video on the card. [handle] is [NO_HANDLE] for rows restored from a cache. */
data class CardItem(
    val storageId: Long,
    val handle: Long,
    val filename: String,
    val size: Long,
    val captureDate: String,
    val kind: MediaKind,
    val width: Long,
    val height: Long,
) {
    /** Handles change between sessions, so identity is filename + size + date. */
    val key: String get() = "$filename|$size|$captureDate"
    val live: Boolean get() = handle != NO_HANDLE
    val captured: LocalDateTime? get() = PtpDate.parse(captureDate)

    companion object {
        const val NO_HANDLE = -1L
    }
}

object PtpDate {
    private val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    /** Parses `YYYYMMDDThhmmss[.s][Z|±hhmm]`, ignoring the fraction and zone (camera local time). */
    fun parse(s: String): LocalDateTime? =
        if (s.length < 15) null else runCatching { LocalDateTime.parse(s.substring(0, 15), formatter) }.getOrNull()
}

/** Maps an object to a displayable kind, or null for folders and unsupported files. */
fun ObjectInfo.mediaKind(): MediaKind? {
    if (isFolder) return null
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when {
        format == ObjectFormat.EXIF_JPEG || ext == "jpg" || ext == "jpeg" -> MediaKind.JPEG
        ext == "nef" || ext == "nrw" -> MediaKind.RAW
        format == ObjectFormat.MOV || ext == "mov" || ext == "mp4" -> MediaKind.VIDEO
        else -> null
    }
}

/** Enumerates the memory card over an open [PtpSession]. */
class CardBrowser(private val session: PtpSession) {

    /** All (storageId, handle) pairs, newest first assuming handles follow capture order. */
    suspend fun listHandles(): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        for (storage in session.getStorageIds()) {
            // Low 16 bits 0 = slot with no card mounted.
            if (storage and 0xFFFF == 0L) continue
            val handles = try {
                session.getObjectHandles(storage, 0, PARENT_ANY).toList()
            } catch (e: PtpResponseException) {
                walk(storage, PARENT_ROOT)
            }
            for (h in handles) out += storage to h
        }
        return out.asReversed()
    }

    /** Depth-first folder walk for cameras that reject a storage-wide listing. */
    private suspend fun walk(storage: Long, parent: Long): List<Long> {
        val out = ArrayList<Long>()
        for (h in session.getObjectHandles(storage, 0, parent)) {
            if (session.getObjectInfo(h).isFolder) out += walk(storage, h) else out += h
        }
        return out
    }

    /** Null for folders and file types the app does not show. */
    suspend fun item(storageId: Long, handle: Long): CardItem? {
        val info = session.getObjectInfo(handle)
        val kind = info.mediaKind() ?: return null
        return CardItem(
            storageId, handle, info.filename, info.compressedSize, info.captureDate,
            kind, info.imageWidth, info.imageHeight,
        )
    }

    private companion object {
        const val PARENT_ANY = 0L
        const val PARENT_ROOT = 0xFFFFFFFFL
    }
}
