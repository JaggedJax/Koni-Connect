package io.github.jaggedjax.nikonremote.settings

import android.content.Context
import android.os.Build
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** In-memory log the user can copy from Settings; nothing leaves the device. */
object AppLog {
    private const val MAX = 300
    private val lines = ArrayDeque<String>()
    private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    @Synchronized
    fun add(message: String) {
        if (lines.size >= MAX) lines.removeFirst()
        lines.addLast("${LocalTime.now().format(fmt)} $message")
    }

    /** The log with an app/device header, for bug reports. */
    @Synchronized
    fun dump(context: Context): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val header = "Nikon Remote $version, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"
        return (listOf(header) + lines).joinToString("\n")
    }
}
