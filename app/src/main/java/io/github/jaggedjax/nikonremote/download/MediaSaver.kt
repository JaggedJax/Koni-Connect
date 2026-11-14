package io.github.jaggedjax.nikonremote.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import java.io.File
import java.io.OutputStream
import java.time.ZoneId

/** A file being written; call [commit] on success or [abort] on failure. */
class PendingMedia(val out: OutputStream, private val onCommit: () -> Uri, private val onAbort: () -> Unit) {
    fun commit(): Uri { out.close(); return onCommit() }
    fun abort() { runCatching { out.close() }; onAbort() }
}

/** Saves camera files into the shared Pictures/Movies folders, under the subfolder [folder] returns. */
class MediaSaver(private val context: Context, private val folder: () -> String = { DEFAULT_FOLDER }) {
    private val resolver = context.contentResolver

    fun open(item: CardItem): PendingMedia =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) openScoped(item) else openLegacy(item)

    private fun openScoped(item: CardItem): PendingMedia {
        val video = item.kind == MediaKind.VIDEO
        val collection = if (video) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(item))
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) "Movies/" else "Pictures/") + folder())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            dateTaken(item)?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        val uri = resolver.insert(collection, values) ?: error("Could not create media entry")
        val out = try {
            resolver.openOutputStream(uri) ?: error("Could not open $uri")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return PendingMedia(
            out,
            onCommit = {
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                uri
            },
            onAbort = { resolver.delete(uri, null, null) },
        )
    }

    @Suppress("DEPRECATION")
    private fun openLegacy(item: CardItem): PendingMedia {
        val video = item.kind == MediaKind.VIDEO
        val root = Environment.getExternalStoragePublicDirectory(if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES)
        val dir = File(root, folder()).apply { mkdirs() }
        var file = File(dir, item.filename)
        var n = 1
        while (file.exists()) {
            file = File(dir, item.filename.substringBeforeLast('.') + "_${n++}." + item.filename.substringAfterLast('.', ""))
        }
        val target = file
        return PendingMedia(
            target.outputStream(),
            onCommit = {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATA, target.absolutePath)
                    put(MediaStore.MediaColumns.DISPLAY_NAME, target.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType(item))
                    dateTaken(item)?.let { put("datetaken", it) }
                }
                val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                resolver.insert(collection, values) ?: Uri.fromFile(target)
            },
            onAbort = { target.delete() },
        )
    }

    /** Size in bytes of a saved entry, or -1 if it cannot be read. */
    fun sizeOf(uri: Uri): Long = runCatching {
        if (uri.scheme == "file") return@runCatching File(uri.path!!).length()
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private fun dateTaken(item: CardItem): Long? =
        item.captured?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()

    companion object {
        fun mimeType(item: CardItem): String = when (item.filename.substringAfterLast('.', "").lowercase()) {
            "nef", "nrw" -> "image/x-nikon-nef"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            else -> if (item.kind == MediaKind.VIDEO) "video/quicktime" else "image/jpeg"
        }
    }
}
