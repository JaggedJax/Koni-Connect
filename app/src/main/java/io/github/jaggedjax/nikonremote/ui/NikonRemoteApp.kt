package io.github.jaggedjax.nikonremote.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.jaggedjax.nikonremote.NikonRemoteApplication
import io.github.jaggedjax.nikonremote.settings.AppPrefs
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.camera.ConnectionState

@Composable
fun NikonRemoteApp(manager: CameraConnectionManager, prefs: AppPrefs) {
    val state by manager.state.collectAsState()
    var remote by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var galleryRefresh by remember { mutableIntStateOf(0) }
    val downloads = (LocalContext.current.applicationContext as NikonRemoteApplication).downloadQueue.prefs
    val foreground by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = foreground.isAtLeast(Lifecycle.State.RESUMED)

    // Auto-connect once per process start. Retrying after a drop is the manager's job.
    LaunchedEffect(Unit) {
        if (prefs.autoConnect && !autoConnectTried && state is ConnectionState.Idle) {
            autoConnectTried = true
            manager.reconnect()
        }
    }
    // The session was closed after a grace period in the background: reconnect when the user returns.
    LaunchedEffect(state, resumed) {
        if (resumed && state is ConnectionState.Idle && manager.resumeOnForeground) manager.reconnect()
    }

    if (settings) {
        SettingsScreen(prefs, downloads, onBack = { settings = false })
        return
    }

    // Remember the last camera so the gallery can stay on screen when the link drops.
    var last by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(state) {
        when (val st = state) {
            is ConnectionState.Connected -> last = st.serial to st.model
            is ConnectionState.Reconnecting -> last = st.serial to st.model
            is ConnectionState.Idle -> last = null
            else -> Unit
        }
    }
    val nikon = LocalContext.current.applicationContext as NikonRemoteApplication
    val cached by produceState(false, last?.first) {
        val serial = last?.first
        value = serial != null && withContext(Dispatchers.IO) { nikon.catalog.load(serial).isNotEmpty() }
    }
    val online = state is ConnectionState.Connected
    val offlineShown = state is ConnectionState.Reconnecting || (state is ConnectionState.Disconnected && cached)
    // Remote only survives a reconnect, not a final disconnect.
    LaunchedEffect(state) { if (state is ConnectionState.Disconnected || state is ConnectionState.Idle) remote = false }

    val cam = when (val st = state) {
        is ConnectionState.Connected -> st.serial to st.model
        is ConnectionState.Reconnecting -> st.serial to st.model
        else -> last
    }
    if (cam != null && (online || offlineShown)) {
        if (remote) RemoteScreen(
            onBack = { remote = false; galleryRefresh++ }, keepScreenOn = prefs.keepScreenOnLive, online = online,
        ) else GalleryScreen(
            cam.first, cam.second, state, onDisconnect = manager::disconnect, onReconnect = { manager.reconnect() },
            onRemote = { remote = true }, onSettings = { settings = true }, refreshKey = galleryRefresh,
        )
        return
    }

    ConnectScreen(state, manager, onSettings = { settings = true })
}

private var autoConnectTried = false
