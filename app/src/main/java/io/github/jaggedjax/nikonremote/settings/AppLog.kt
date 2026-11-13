package io.github.jaggedjax.nikonremote.settings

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

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
