package com.wswapps.koniconnect.ptp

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

/** Keeps `YYYYMMDDThhmmss`, dropping any fraction or zone, so both listing paths build the same item key. */
internal fun normalizeDate(s: String): String = if (PtpDate.parse(s) != null) s.substring(0, 15) else s

/** Maps an object to a displayable kind, or null for folders and unsupported files. */
fun ObjectInfo.mediaKind(): MediaKind? = if (isFolder) null else mediaKindOf(format, filename)

internal fun mediaKindOf(format: Int, filename: String): MediaKind? {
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

    /** Like [item] for a handle reported by an event, taking the storage from the object itself. */
    suspend fun item(handle: Long): CardItem? = read(null, handle)

    /** Null for folders and file types the app does not show. */
    suspend fun item(storageId: Long, handle: Long): CardItem? = read(storageId, handle)

    private suspend fun read(storageId: Long?, handle: Long): CardItem? {
        val info = session.getObjectInfo(handle)
        val kind = info.mediaKind() ?: return null
        return CardItem(
            storageId ?: info.storageId, handle, info.filename, info.compressedSize, normalizeDate(info.captureDate),
            kind, info.imageWidth, info.imageHeight,
        )
    }

    /**
     * Lists every object with one GetObjectPropList transaction, or returns null if the camera cannot
     * (callers then fall back to [listHandles] + [item]). Items that are not photos or videos are dropped.
     */
    suspend fun listWithProps(): List<CardItem>? {
        fun reject(why: String): List<CardItem>? { PtpSession.logger?.invoke("GetObjectPropList rejected: $why"); return null }
        val data = try {
            session.getObjectPropList(0, 0, PropList.ALL, 0, PropList.DEPTH_ALL)
        } catch (e: PtpResponseException) {
            return reject("response 0x%04X".format(e.code))
        }
        val items = try {
            PropList.parse(data)
        } catch (e: PtpException) {
            return reject("unparseable (${data.size} bytes): ${e.message}")
        }
        val storages = session.getStorageIds().filter { it and 0xFFFF != 0L }
        val out = ArrayList<CardItem>()
        for (p in items) {
            val name = p.filename ?: return reject("object 0x%X has no filename".format(p.handle))
            // An empty date would change every key; let the per-object path supply it.
            val date = p.captureDate?.takeIf { it.isNotBlank() }?.let(::normalizeDate)
                ?: return reject("$name has no capture date (${items.size} objects)")
            val kind = mediaKindOf(p.format, name) ?: continue
            if (p.format == ObjectFormat.ASSOCIATION) continue
            out += CardItem(
                p.storageId ?: storages.firstOrNull() ?: return reject("$name has no storage"), p.handle, name,
                p.size ?: return reject("$name has no size"), date, kind, p.width ?: 0, p.height ?: 0,
            )
        }
        return out.asReversed()
    }

    private companion object {
        const val PARENT_ANY = 0L
        const val PARENT_ROOT = 0xFFFFFFFFL
    }
}
