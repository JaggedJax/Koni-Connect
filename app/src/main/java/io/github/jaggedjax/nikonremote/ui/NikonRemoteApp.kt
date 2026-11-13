package io.github.jaggedjax.nikonremote.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.jaggedjax.nikonremote.NikonRemoteApplication
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.settings.AppPrefs
import kotlinx.coroutines.delay
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.camera.ConnectionState
import io.github.jaggedjax.nikonremote.camera.JoinMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NikonRemoteApp(manager: CameraConnectionManager, prefs: AppPrefs) {
    val state by manager.state.collectAsState()
    var ssid by remember { mutableStateOf(manager.prefs.ssid) }
    var passphrase by remember { mutableStateOf(manager.prefs.passphrase) }
    var remote by remember { mutableStateOf(false) }
    var noUsb by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var galleryRefresh by remember { mutableIntStateOf(0) }
    val downloads = (LocalContext.current.applicationContext as NikonRemoteApplication).downloadQueue.prefs
    val foreground by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = foreground.isAtLeast(Lifecycle.State.RESUMED)
    val busy = state is ConnectionState.JoiningWifi || state is ConnectionState.Connecting
    val connected = state is ConnectionState.Connected
    val canJoin = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        manager.connect(JoinMode.InApp, ssid, passphrase)
    }
    fun joinInApp() {
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        else manager.connect(JoinMode.InApp, ssid, passphrase)
    }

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
        if (!resumed || !prefs.autoReconnect || state !is ConnectionState.Disconnected) return@LaunchedEffect
        if (manager.reconnectMayPrompt && attempts >= MAX_PROMPTING_ATTEMPTS) return@LaunchedEffect
        delay((RECONNECT_DELAY_MS shl attempts.coerceAtMost(4)).coerceAtMost(MAX_RECONNECT_DELAY_MS))
        attempts++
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = { TextButton(onClick = { settings = true }) { Text(stringResource(R.string.settings)) } },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(statusText(state), style = MaterialTheme.typography.headlineSmall)
            (state as? ConnectionState.Disconnected)?.reason?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            Text(stringResource(R.string.connect_instructions), style = MaterialTheme.typography.bodyMedium)

            if (!connected) {
                OutlinedButton(
                    onClick = { manager.findUsbCamera()?.let(manager::connectUsb) ?: run { noUsb = true } },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.connect_usb)) }
                if (noUsb) Text(stringResource(R.string.no_usb_camera), color = MaterialTheme.colorScheme.error)
                if (canJoin) {
                    OutlinedTextField(
                        value = ssid,
                        onValueChange = { ssid = it },
                        label = { Text(stringResource(R.string.ssid_label)) },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text(stringResource(R.string.passphrase_label)) },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = ::joinInApp, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.join_and_connect))
                    }
                }
                OutlinedButton(
                    onClick = { manager.connect(JoinMode.Manual, ssid, passphrase) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.connect_joined)) }
            }
            if (busy || connected) {
                OutlinedButton(onClick = manager::disconnect, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.disconnect))
                }
            }
        }
    }
}

@Composable
private fun statusText(state: ConnectionState): String = when (state) {
    ConnectionState.Idle -> stringResource(R.string.state_idle)
    ConnectionState.JoiningWifi -> stringResource(R.string.state_joining)
    ConnectionState.Connecting -> stringResource(R.string.state_connecting)
    is ConnectionState.Connected -> stringResource(R.string.state_connected, state.model, state.serial)
    is ConnectionState.Disconnected -> stringResource(R.string.state_disconnected)
}

private var autoConnectTried = false
private const val RECONNECT_DELAY_MS = 5_000L
private const val MAX_RECONNECT_DELAY_MS = 60_000L
private const val MAX_PROMPTING_ATTEMPTS = 3
