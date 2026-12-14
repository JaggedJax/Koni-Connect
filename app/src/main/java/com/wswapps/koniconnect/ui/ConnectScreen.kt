package com.wswapps.koniconnect.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.CameraConnectionManager
import com.wswapps.koniconnect.camera.CameraScanner
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.JoinMode
import com.wswapps.koniconnect.camera.NearbyNetwork
import com.wswapps.koniconnect.camera.WifiTarget
import com.wswapps.koniconnect.camera.errorMessage
import com.wswapps.koniconnect.camera.troubleshootingTips

/** Connect screen: one saved-camera button, a system-picker button, an optional nearby list, and an Advanced section. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(state: ConnectionState, manager: CameraConnectionManager, onSettings: () -> Unit) {
    val context = LocalContext.current
    val saved = remember(state) { manager.prefs.saved }
    val busy = state is ConnectionState.JoiningWifi || state is ConnectionState.Connecting || state is ConnectionState.WaitingForWifi ||
        state is ConnectionState.FinishingPrevious || state is ConnectionState.Reconnecting
    val canJoin = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    var usbChecks by remember { mutableStateOf(0) }
    val usbEpoch by manager.usbEpoch.collectAsState()
    val usbFailed = remember(state) { manager.isUsb }
    val usbCamera = remember(state, usbChecks, usbEpoch) { manager.findUsbCamera() }

    var advanced by rememberSaveable { mutableStateOf(false) }
    var ssid by rememberSaveable { mutableStateOf(saved?.ssid ?: manager.prefs.legacyTarget?.ssid.orEmpty()) }
    var passphrase by rememberSaveable { mutableStateOf(saved?.passphrase ?: manager.prefs.legacyTarget?.passphrase.orEmpty()) }
    var helpOpen by rememberSaveable { mutableStateOf(false) }
    var scanOn by rememberSaveable { mutableStateOf(false) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var joinDenied by remember { mutableStateOf(false) }
    var locationDenied by remember { mutableStateOf(false) }
    var pendingJoin by remember { mutableStateOf<WifiTarget?>(null) }
    var askPassphrase by remember { mutableStateOf<NearbyNetwork?>(null) }

    val nearbyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingJoin
        pendingJoin = null
        if (granted && target != null) {
            joinDenied = false
            manager.connect(JoinMode.InApp, target)
        } else {
            joinDenied = true
        }
    }
    fun joinInApp(target: WifiTarget) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingJoin = target
            nearbyPermission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            joinDenied = false
            manager.connect(JoinMode.InApp, target)
        }
    }

    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanOn = granted
        locationDenied = !granted
    }
    val scanner = remember { CameraScanner(context) }
    val networks by scanner.results.collectAsState()
    DisposableEffect(scanOn) {
        if (scanOn) scanner.start(saved?.ssid.orEmpty())
        onDispose { scanner.stop() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = { TextButton(onClick = onSettings) { Text(stringResource(R.string.settings)) } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp, vertical = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (busy) {
                Text(stateText(state), style = MaterialTheme.typography.headlineSmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state is ConnectionState.WaitingForWifi) {
                    if (state.rejectedOther) Text(stringResource(R.string.err_not_camera_network), color = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.wait_hint), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { openWifiSettings(context) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.open_wifi_settings))
                    }
                }
                OutlinedButton(onClick = manager::disconnect, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.cancel))
                }
                return@Column
            }

            (state as? ConnectionState.Disconnected)?.cause?.let { cause ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(errorMessage(cause)), color = MaterialTheme.colorScheme.error)
                    val tips = troubleshootingTips(cause, usbFailed)
                    if (tips.isNotEmpty()) {
                        Text(stringResource(R.string.tips_title), style = MaterialTheme.typography.titleSmall)
                        tips.forEach { Text("• " + stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }

            if (saved != null) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(saved.model, style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.last_connected, relativeTime(saved.lastConnected)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            onClick = { if (canJoin) joinInApp(saved.target) else manager.connect(JoinMode.Manual) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.connect)) }
                    }
                }
            }

            if (usbCamera != null) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.usb_detected), style = MaterialTheme.typography.titleMedium)
                        Button(onClick = { manager.connectUsb(usbCamera) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.connect_usb))
                        }
                    }
                }
            }

            if (usbCamera == null) {
                var usbMissing by remember { mutableStateOf(false) }
                TextButton(onClick = { usbChecks++; usbMissing = true }) { Text(stringResource(R.string.connect_usb)) }
                if (usbMissing) Text(stringResource(R.string.no_usb_camera), color = MaterialTheme.colorScheme.error)
            }

            if (canJoin) {
                if (saved == null) {
                    Button(onClick = { joinInApp(WifiTarget()) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.find_camera))
                    }
                } else {
                    OutlinedButton(onClick = { joinInApp(WifiTarget()) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.find_camera))
                    }
                }
                if (joinDenied) {
                    Text(stringResource(R.string.join_denied), color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = { manager.connect(JoinMode.Manual) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.connect_joined))
                    }
                }

                if (!scanOn) {
                    TextButton(onClick = { locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION) }) {
                        Text(stringResource(R.string.show_nearby))
                    }
                    Text(stringResource(R.string.nearby_why), style = MaterialTheme.typography.bodySmall)
                    if (locationDenied) Text(stringResource(R.string.nearby_denied), color = MaterialTheme.colorScheme.error)
                } else {
                    Text(stringResource(R.string.nearby_title), style = MaterialTheme.typography.titleMedium)
                    if (!scanner.locationEnabled) {
                        Text(stringResource(R.string.location_off), color = MaterialTheme.colorScheme.error)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.show_all_networks), Modifier.weight(1f))
                        Switch(checked = showAll, onCheckedChange = { showAll = it })
                    }
                    val shown = networks.filter { showAll || it.isCamera }
                    if (shown.isEmpty()) Text(stringResource(R.string.nearby_empty), style = MaterialTheme.typography.bodySmall)
                    shown.forEach { net ->
                        NetworkRow(net) {
                            val known = saved?.takeIf { it.ssid == net.ssid }?.passphrase.orEmpty()
                            if (net.secured && known.isEmpty()) askPassphrase = net
                            else joinInApp(WifiTarget(net.ssid, net.bssid, known))
                        }
                    }
                }
            } else {
                OutlinedButton(onClick = { manager.connect(JoinMode.Manual) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.connect_joined))
                }
            }

            // Advanced only holds in-app join options, which need Android 10+.
            if (canJoin) {
                TextButton(onClick = { advanced = !advanced }) {
                    Text(stringResource(if (advanced) R.string.advanced_hide else R.string.advanced))
                }
                if (advanced) {
                    OutlinedTextField(
                        value = ssid, onValueChange = { ssid = it },
                        label = { Text(stringResource(R.string.ssid_label)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = passphrase, onValueChange = { passphrase = it },
                        label = { Text(stringResource(R.string.passphrase_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { joinInApp(WifiTarget(ssid.trim(), saved?.takeIf { it.ssid == ssid.trim() }?.bssid, passphrase)) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.join_and_connect)) }
                    OutlinedButton(onClick = { manager.connect(JoinMode.Manual) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.connect_joined))
                    }
                }
            }

            if (saved == null || helpOpen) {
                Text(stringResource(R.string.help_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.help_1), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.help_2), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.help_3), style = MaterialTheme.typography.bodyMedium)
            }
            if (saved != null) {
                TextButton(onClick = { helpOpen = !helpOpen }) { Text(stringResource(R.string.camera_setup_help)) }
            }
        }
    }

    askPassphrase?.let { net ->
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askPassphrase = null },
            title = { Text(net.ssid) },
            text = {
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it },
                    label = { Text(stringResource(R.string.passphrase_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            },
            confirmButton = {
                TextButton(onClick = { askPassphrase = null; joinInApp(WifiTarget(net.ssid, net.bssid, pass)) }) {
                    Text(stringResource(R.string.connect))
                }
            },
            dismissButton = { TextButton(onClick = { askPassphrase = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun NetworkRow(net: NearbyNetwork, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(net.ssid, Modifier.weight(1f))
        Text(
            (if (net.secured) "🔒 " else "") + SIGNAL[net.bars.coerceIn(0, 3)],
            Modifier.padding(start = 8.dp),
        )
    }
}

private val SIGNAL = listOf("▂", "▂▄", "▂▄▆", "▂▄▆█")

@Composable
private fun stateText(state: ConnectionState): String = when (state) {
    ConnectionState.JoiningWifi -> stringResource(R.string.state_joining)
    is ConnectionState.WaitingForWifi -> stringResource(R.string.state_waiting)
    ConnectionState.Connecting -> stringResource(R.string.state_connecting)
    ConnectionState.FinishingPrevious -> stringResource(R.string.state_finishing_previous)
    is ConnectionState.Reconnecting -> stringResource(R.string.state_reconnecting, state.model)
    else -> ""
}

private fun relativeTime(time: Long): String =
    DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

private fun openWifiSettings(context: Context) {
    val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
    runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
