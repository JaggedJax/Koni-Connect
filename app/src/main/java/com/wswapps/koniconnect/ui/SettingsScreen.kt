package com.wswapps.koniconnect.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.wswapps.koniconnect.download.MediaSaver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.download.DownloadPrefs
import com.wswapps.koniconnect.download.FileMode
import com.wswapps.koniconnect.download.sanitizeFolder
import com.wswapps.koniconnect.settings.AppLog
import com.wswapps.koniconnect.settings.AppPrefs
import com.wswapps.koniconnect.settings.ThemeMode
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(app: AppPrefs, downloads: DownloadPrefs, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val theme by app.theme.collectAsState()
    var mode by remember { mutableStateOf(downloads.mode) }
    var delete by remember { mutableStateOf(downloads.deleteAfter) }
    var autoDownload by remember { mutableStateOf(downloads.autoDownload) }
    var cameraSelected by remember { mutableStateOf(downloads.cameraSelected) }
    var autoSince by remember { mutableStateOf(downloads.autoSince?.toString().orEmpty()) }
    var confirm by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf(downloads.folder) }
    var keepOn by remember { mutableStateOf(app.keepScreenOnLive) }
    var autoConnect by remember { mutableStateOf(app.autoConnect) }
    var autoReconnect by remember { mutableStateOf(app.autoReconnect) }
    var grace by remember { mutableStateOf(app.backgroundGraceMinutes) }
    var copied by remember { mutableStateOf(false) }
    var readAccess by remember { mutableStateOf(MediaSaver.hasReadAccess(context)) }
    // Saved at once, but a sync switched on here starts only when Settings is closed or the app is left.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) downloads.holdAutoStart(true)
            if (e == Lifecycle.Event.ON_STOP) downloads.holdAutoStart(false)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            downloads.holdAutoStart(false)
        }
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    // Sync runs with the phone put away, so its notification is the only sign of progress.
    fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            downloads.notificationsAsked = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val readPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        readAccess = MediaSaver.hasReadAccess(context)
        if (autoDownload) askNotifications()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                actions = { TextButton(onClick = onBack) { Text(stringResource(R.string.close)) } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Section(R.string.section_downloads)
            OutlinedTextField(
                value = folder,
                onValueChange = { folder = it; downloads.folder = it },
                label = { Text(stringResource(R.string.download_folder)) },
                supportingText = { Text(stringResource(R.string.download_folder_hint, sanitizeFolder(folder))) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(R.string.download_new_files), style = MaterialTheme.typography.titleSmall)
            FileMode.entries.forEach { m ->
                Choice(
                    selected = mode == m,
                    label = stringResource(
                        when (m) {
                            FileMode.BOTH -> R.string.mode_both
                            FileMode.JPEG_ONLY -> R.string.mode_jpeg
                            FileMode.RAW_ONLY -> R.string.mode_raw
                        },
                    ),
                ) { mode = m; downloads.mode = m }
            }
            SwitchRow(R.string.camera_selected, cameraSelected) { cameraSelected = it; downloads.cameraSelected = it }
            Text(stringResource(R.string.camera_selected_hint), style = MaterialTheme.typography.bodySmall)
            SwitchRow(R.string.auto_download, autoDownload) {
                autoDownload = it; downloads.autoDownload = it
                if (it) { if (!readAccess) readPermission.launch(MediaSaver.readPermissions()) else askNotifications() }
            }
            Text(stringResource(R.string.auto_download_hint), style = MaterialTheme.typography.bodySmall)
            if (MediaSaver.readPermissions().isNotEmpty()) {
                OutlinedButton(onClick = { readPermission.launch(MediaSaver.readPermissions()) }, enabled = !readAccess, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (readAccess) R.string.detect_saved_granted else R.string.detect_saved))
                }
                if (!readAccess) Text(stringResource(R.string.detect_saved_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (autoDownload) {
                val parsed = runCatching { LocalDate.parse(autoSince) }.getOrNull()
                OutlinedTextField(
                    value = autoSince,
                    onValueChange = {
                        autoSince = it
                        if (it.isBlank()) downloads.autoSince = null
                        else runCatching { LocalDate.parse(it) }.getOrNull()?.let { d -> downloads.autoSince = d }
                    },
                    label = { Text(stringResource(R.string.auto_download_since)) },
                    supportingText = { Text(stringResource(R.string.auto_download_since_hint)) },
                    isError = autoSince.isNotBlank() && parsed == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SwitchRow(R.string.delete_after, delete) { if (it) confirm = true else { delete = false; downloads.deleteAfter = false } }

            Section(R.string.section_appearance)
            ThemeMode.entries.forEach { t ->
                Choice(
                    selected = theme == t,
                    label = stringResource(
                        when (t) {
                            ThemeMode.SYSTEM -> R.string.theme_system
                            ThemeMode.LIGHT -> R.string.theme_light
                            ThemeMode.DARK -> R.string.theme_dark
                        },
                    ),
                ) { app.setTheme(t) }
            }
            SwitchRow(R.string.keep_screen_on, keepOn) { keepOn = it; app.keepScreenOnLive = it }

            Section(R.string.section_connection)
            SwitchRow(R.string.auto_connect, autoConnect) { autoConnect = it; app.autoConnect = it }
            SwitchRow(R.string.auto_reconnect, autoReconnect) { autoReconnect = it; app.autoReconnect = it }
            Text(stringResource(R.string.background_grace), Modifier.padding(top = 8.dp))
            listOf(0, 1, 5, 15, 30).forEach { m ->
                Choice(
                    grace == m,
                    if (m == 0) stringResource(R.string.grace_never) else stringResource(R.string.grace_minutes, m),
                ) { grace = m; app.backgroundGraceMinutes = m }
            }

            Section(R.string.section_support)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Koni Connect log", AppLog.dump(context)))
                        copied = true
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text(stringResource(if (copied) R.string.log_copied else R.string.copy_log)) }
                OutlinedButton(
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Koni Connect log")
                            putExtra(Intent.EXTRA_TEXT, AppLog.dump(context))
                        }
                        context.startActivity(Intent.createChooser(send, null))
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.share_log)) }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.delete_after)) },
            text = { Text(stringResource(R.string.delete_after_warning)) },
            confirmButton = {
                TextButton(onClick = { delete = true; downloads.deleteAfter = true; confirm = false }) {
                    Text(stringResource(R.string.enable))
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Section(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun Choice(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun SwitchRow(label: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}
