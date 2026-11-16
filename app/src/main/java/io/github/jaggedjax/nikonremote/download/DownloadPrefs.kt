package io.github.jaggedjax.nikonremote.download

import android.content.Context
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import java.time.LocalDate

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

    /** Queues new files of the chosen type on connect and whenever the camera reports one. Off by default. */
    var autoDownload: Boolean
        get() = prefs.getBoolean(KEY_AUTO, false)
        set(v) = prefs.edit().putBoolean(KEY_AUTO, v).apply()

    /** Downloads the pictures marked on the camera with "Select to send to smart device". On by default. */
    var cameraSelected: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_SELECTED, true)
        set(v) = prefs.edit().putBoolean(KEY_CAMERA_SELECTED, v).apply()

    /** Auto-download skips photos captured before this date. Null downloads everything. */
    var autoSince: LocalDate?
        get() = runCatching { LocalDate.parse(prefs.getString(KEY_AUTO_SINCE, null) ?: "") }.getOrNull()
        set(v) = prefs.edit().putString(KEY_AUTO_SINCE, v?.toString()).apply()

    /** True once the notification permission rationale has been shown. */
    var notificationsAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_ASKED, false)
        set(v) = prefs.edit().putBoolean(KEY_NOTIF_ASKED, v).apply()

    fun accepts(item: CardItem) = mode.accepts(item.kind)

    /** [accepts] plus the auto-download start date. Items with an unreadable date are kept. */
    fun acceptsAuto(item: CardItem): Boolean {
        val since = autoSince
        val taken = item.captured?.toLocalDate()
        return accepts(item) && (since == null || taken == null || !taken.isBefore(since))
    }

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_DELETE = "delete_after"
        const val KEY_FOLDER = "folder"
        const val KEY_AUTO = "auto_download"
        const val KEY_AUTO_SINCE = "auto_download_since"
        const val KEY_CAMERA_SELECTED = "camera_selected"
        const val KEY_NOTIF_ASKED = "notifications_asked"
    }
}

const val DEFAULT_FOLDER = "NikonRemote"

fun sanitizeFolder(raw: String?): String =
    raw.orEmpty().replace(Regex("[^A-Za-z0-9 _.-]"), "").trim().trim('.').ifEmpty { DEFAULT_FOLDER }
