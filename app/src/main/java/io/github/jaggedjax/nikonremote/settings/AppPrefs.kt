package io.github.jaggedjax.nikonremote.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
    private val _theme = MutableStateFlow(
        runCatching { ThemeMode.valueOf(prefs.getString(KEY_THEME, null) ?: "") }.getOrDefault(ThemeMode.SYSTEM),
    )

    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()

    fun setTheme(v: ThemeMode) {
        prefs.edit().putString(KEY_THEME, v.name).apply()
        _theme.value = v
    }

    var keepScreenOnLive: Boolean
        get() = prefs.getBoolean(KEY_KEEP_ON, true)
        set(v) = prefs.edit().putBoolean(KEY_KEEP_ON, v).apply()

    var autoConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_CONNECT, v).apply()

    /** False until the user (or the first saved camera) has chosen a value. */
    val autoConnectIsSet: Boolean get() = prefs.contains(KEY_AUTO_CONNECT)

    var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_RECONNECT, v).apply()

    /** Minutes in the background with nothing to do before the session is closed; 0 = never. */
    var backgroundGraceMinutes: Int
        get() = prefs.getInt(KEY_GRACE, 5)
        set(v) = prefs.edit().putInt(KEY_GRACE, v).apply()

    private companion object {
        const val KEY_GRACE = "background_grace_minutes"
        const val KEY_THEME = "theme"
        const val KEY_KEEP_ON = "keep_screen_on_live"
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val KEY_AUTO_RECONNECT = "auto_reconnect"
    }
}
