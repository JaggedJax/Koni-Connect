package io.github.jaggedjax.nikonremote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.jaggedjax.nikonremote.R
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
    var remote by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var galleryRefresh by rememberSaveable { mutableIntStateOf(0) }
    var confirmDisconnect by rememberSaveable { mutableStateOf(false) }
    val queue = (LocalContext.current.applicationContext as NikonRemoteApplication).downloadQueue
    val downloads = queue.prefs
    val dl by queue.state.collectAsState()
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
        if (resumed && state is ConnectionState.Idle && manager.resumeOnForeground && !manager.reconnectMayPrompt) manager.reconnect()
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
        val barVisible = dl.showsSyncBar
        val waiting = dl.queued + (if (dl.active) 1 else 0)
        Column(Modifier.fillMaxSize()) {
            // With the bar showing it owns the navigation-bar inset, so the screen above must not pad for it again.
            Box(Modifier.weight(1f).then(if (barVisible) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)) {
                if (remote) RemoteScreen(
                    onBack = { remote = false; galleryRefresh++ }, keepScreenOn = prefs.keepScreenOnLive, online = online,
                ) else GalleryScreen(
                    cam.first, cam.second, state,
                    onDisconnect = { if (waiting > 0) confirmDisconnect = true else manager.disconnect() },
                    onReconnect = { manager.reconnect() },
                    onRemote = { remote = true }, onSettings = { settings = true }, refreshKey = galleryRefresh,
                )
            }
            if (barVisible) SyncBar(queue, Modifier.navigationBarsPadding())
        }
        if (confirmDisconnect) {
            AlertDialog(
                onDismissRequest = { confirmDisconnect = false },
                title = { Text(stringResource(R.string.disconnect_confirm_title)) },
                text = { Text(pluralStringResource(R.plurals.disconnect_confirm_body, waiting, waiting)) },
                confirmButton = { TextButton(onClick = { confirmDisconnect = false; manager.disconnect() }) { Text(stringResource(R.string.disconnect)) } },
                dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
        return
    }

    ConnectScreen(state, manager, onSettings = { settings = true })
}

private var autoConnectTried = false
