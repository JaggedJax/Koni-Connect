package io.github.jaggedjax.nikonremote.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.jaggedjax.nikonremote.NikonRemoteApplication
import io.github.jaggedjax.nikonremote.settings.AppPrefs
import kotlinx.coroutines.delay
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.camera.ConnectionState
import io.github.jaggedjax.nikonremote.camera.CameraNetworkException
import io.github.jaggedjax.nikonremote.camera.NetworkFailure
import io.github.jaggedjax.nikonremote.settings.AppLog

@Composable
fun NikonRemoteApp(manager: CameraConnectionManager, prefs: AppPrefs) {
    val state by manager.state.collectAsState()
    var remote by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var galleryRefresh by remember { mutableIntStateOf(0) }
    val downloads = (LocalContext.current.applicationContext as NikonRemoteApplication).downloadQueue.prefs
    val foreground by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = foreground.isAtLeast(Lifecycle.State.RESUMED)

    // Auto-connect once per process start; auto-reconnect retries only while foregrounded.
    LaunchedEffect(Unit) {
        if (prefs.autoConnect && !autoConnectTried && state is ConnectionState.Idle) {
            autoConnectTried = true
            manager.reconnect()
        }
    }
    // Backs off between attempts; methods that can show a system dialog give up after a few tries.
    var attempts by remember { mutableIntStateOf(0) }
    LaunchedEffect(state) { if (state is ConnectionState.Connected || state is ConnectionState.Idle) attempts = 0 }
    LaunchedEffect(state, resumed, attempts) {
        val lost = state as? ConnectionState.Disconnected ?: return@LaunchedEffect
        if (!resumed || !prefs.autoReconnect) return@LaunchedEffect
        // A network that failed the camera probe is never retried automatically.
        if ((lost.cause as? CameraNetworkException)?.failure == NetworkFailure.NotCameraNetwork) return@LaunchedEffect
        if (manager.reconnectMayPrompt && attempts >= MAX_PROMPTING_ATTEMPTS) return@LaunchedEffect
        delay((RECONNECT_DELAY_MS shl attempts.coerceAtMost(4)).coerceAtMost(MAX_RECONNECT_DELAY_MS))
        attempts++
        AppLog.add("Auto-reconnect attempt $attempts")
        manager.reconnect()
    }

    if (settings) {
        SettingsScreen(prefs, downloads, onBack = { settings = false })
        return
    }

    (state as? ConnectionState.Connected)?.let {
        if (remote) RemoteScreen(onBack = { remote = false; galleryRefresh++ }, keepScreenOn = prefs.keepScreenOnLive)
        else GalleryScreen(
            it.serial, it.model, onDisconnect = manager::disconnect, onRemote = { remote = true },
            onSettings = { settings = true }, refreshKey = galleryRefresh,
        )
        return
    }

    ConnectScreen(state, manager, onSettings = { settings = true })
}

private var autoConnectTried = false
private const val RECONNECT_DELAY_MS = 5_000L
private const val MAX_RECONNECT_DELAY_MS = 60_000L
private const val MAX_PROMPTING_ATTEMPTS = 3
