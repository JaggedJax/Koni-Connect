package io.github.jaggedjax.nikonremote.download

import android.content.Context
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind

/** Which files "Download all new" picks up. */
enum class FileMode(val accepts: (MediaKind) -> Boolean) {
    BOTH({ true }),
    JPEG_ONLY({ it == MediaKind.JPEG }),
    RAW_ONLY({ it == MediaKind.RAW }),
}

class DownloadPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("download", Context.MODE_PRIVATE)

    var mode: FileMode
        get() = runCatching { FileMode.valueOf(prefs.getString(KEY_MODE, null) ?: "") }.getOrDefault(FileMode.BOTH)
        set(v) = prefs.edit().putString(KEY_MODE, v.name).apply()

    /** Deletes the card copy after a verified save. Off by default. */
    var deleteAfter: Boolean
        get() = prefs.getBoolean(KEY_DELETE, false)
        set(v) = prefs.edit().putBoolean(KEY_DELETE, v).apply()

    /** Subfolder under Pictures/ and Movies/ that downloads go into. */
    var folder: String
        get() = sanitizeFolder(prefs.getString(KEY_FOLDER, null))
        set(v) = prefs.edit().putString(KEY_FOLDER, sanitizeFolder(v)).apply()

    fun accepts(item: CardItem) = mode.accepts(item.kind)

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_DELETE = "delete_after"
        const val KEY_FOLDER = "folder"
    }
}

const val DEFAULT_FOLDER = "NikonRemote"

fun sanitizeFolder(raw: String?): String =
    raw.orEmpty().replace(Regex("[^A-Za-z0-9 _.-]"), "").trim().trim('.').ifEmpty { DEFAULT_FOLDER }
