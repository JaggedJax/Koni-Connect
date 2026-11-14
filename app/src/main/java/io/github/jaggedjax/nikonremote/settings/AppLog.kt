package io.github.jaggedjax.nikonremote.settings

import android.content.Context
import android.os.Build
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Log the user can copy or share from Settings. Kept on disk so it survives a crash; nothing leaves the device. */
object AppLog {
    private const val MAX_LINES = 300
    private const val MAX_BYTES = 256 * 1024L
    private const val DUMP_LINES = 2000
    private val lines = ArrayDeque<String>()
    private val fmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private var file: File? = null

    /** Opens the on-disk log and records uncaught exceptions before the process dies. */
    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val dir = File(context.filesDir, "log").apply { mkdirs() }
        file = File(dir, "app.log")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { add("CRASH in ${t.name}: ${e.stackTraceToString()}") }
            previous?.uncaughtException(t, e)
        }
    }

    @Synchronized
    fun add(message: String) {
        val line = "${LocalDateTime.now().format(fmt)} $message"
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(line)
        val f = file ?: return
        runCatching {
            if (f.length() > MAX_BYTES) {
                val old = File(f.parentFile, "app.log.1")
                old.delete()
                f.renameTo(old)
            }
            f.appendText(line + "\n")
        }
    }

    /** The log with an app/device header, for bug reports. */
    @Synchronized
    fun dump(context: Context): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val header = "Nikon Remote $version, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"
        val f = file
        val body = if (f == null) lines.toList() else runCatching {
            (File(f.parentFile, "app.log.1").takeIf { it.exists() }?.readLines().orEmpty() + f.readLines()).takeLast(DUMP_LINES)
        }.getOrDefault(lines.toList())
        return (listOf(header) + body).joinToString("\n")
    }
}
