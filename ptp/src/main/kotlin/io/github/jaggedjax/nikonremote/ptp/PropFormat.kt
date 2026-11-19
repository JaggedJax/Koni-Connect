package io.github.jaggedjax.nikonremote.ptp

import java.util.Locale

/** Human-readable text for device property values (Nikon encodings; verify on the D5300). */
object PropFormat {
    private const val BULB = 0xFFFFFFFFL
    private const val TIME = 0xFFFFFFFEL

    fun name(code: Int) = when (code) {
        DevicePropCode.EXPOSURE_PROGRAM_MODE -> "Mode"
        DevicePropCode.F_NUMBER -> "Aperture"
        DevicePropCode.EXPOSURE_TIME -> "Shutter"
        DevicePropCode.EXPOSURE_INDEX -> "ISO"
        DevicePropCode.EXPOSURE_BIAS_COMPENSATION -> "Exposure comp."
        DevicePropCode.WHITE_BALANCE -> "White balance"
        DevicePropCode.FOCUS_MODE -> "Focus mode"
        DevicePropCode.BATTERY_LEVEL -> "Battery"
        else -> "0x%04X".format(code)
    }

    fun format(code: Int, value: Any): String {
        val n = (value as? Number)?.toLong() ?: return value.toString()
        return when (code) {
            DevicePropCode.F_NUMBER -> "f/" + trim(n / 100.0)
            DevicePropCode.EXPOSURE_TIME -> shutter(n)
            DevicePropCode.EXPOSURE_INDEX -> "ISO $n"
            DevicePropCode.EXPOSURE_BIAS_COMPENSATION -> bias(n)
            DevicePropCode.BATTERY_LEVEL -> "$n%"
            DevicePropCode.WHITE_BALANCE -> WHITE_BALANCE[n.toInt()] ?: hex(n)
            DevicePropCode.FOCUS_MODE -> FOCUS_MODE[n.toInt()] ?: hex(n)
            DevicePropCode.EXPOSURE_PROGRAM_MODE -> PROGRAM_MODE[n.toInt()] ?: hex(n)
            else -> n.toString()
        }
    }

    /** Exposure time is in 1/10000 s units; 0xFFFFFFFF is bulb, 0xFFFFFFFE is time. */
    fun shutter(units: Long): String {
        if (units == BULB) return "Bulb"
        if (units == TIME) return "Time"
        if (units <= 0) return "—"
        return exposure(units / 10_000.0)
    }

    /** Exposure time in seconds as cameras show it: 1/250, 1/2.5, 2.5 s. */
    fun exposure(seconds: Double): String {
        if (seconds <= 0) return "—"
        if (seconds >= 1) return trim(seconds) + " s"
        val d = 1 / seconds
        // 1/1.3, 1/1.6, 1/2.5 … would otherwise collapse onto whole numbers.
        return "1/" + if (d < 10) trim(d) else Math.round(d).toString()
    }

    fun bias(milliEv: Long): String {
        val ev = milliEv / 1000.0
        return (if (milliEv > 0) "+" else "") + trim(ev) + " EV"
    }

    private fun trim(d: Double): String {
        val s = String.format(Locale.US, "%.1f", d)
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }

    private fun hex(n: Long) = "0x%X".format(n)

    private val WHITE_BALANCE = mapOf(
        1 to "Manual", 2 to "Auto", 3 to "One-push", 4 to "Daylight", 5 to "Fluorescent", 6 to "Tungsten",
        7 to "Flash", 0x8010 to "Cloudy", 0x8011 to "Shade", 0x8012 to "Color temp.", 0x8013 to "Preset",
    )
    private val FOCUS_MODE = mapOf(1 to "Manual", 2 to "AF", 0x8010 to "AF-S", 0x8011 to "AF-C", 0x8012 to "AF-A", 0x8013 to "AF-F")
    private val PROGRAM_MODE = mapOf(
        1 to "M", 2 to "P", 3 to "A", 4 to "S", 0x8010 to "Auto", 0x8011 to "Portrait", 0x8012 to "Landscape",
        0x8013 to "Close-up", 0x8014 to "Sports", 0x8015 to "Night portrait", 0x8016 to "Night landscape",
    )
}
