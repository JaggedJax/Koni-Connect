package io.github.jaggedjax.nikonremote.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.ptp.DevicePropDesc
import io.github.jaggedjax.nikonremote.ptp.PropForm
import io.github.jaggedjax.nikonremote.ptp.PropFormat
import io.github.jaggedjax.nikonremote.ptp.REMOTE_PROPS
import io.github.jaggedjax.nikonremote.remote.RemoteViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(onBack: () -> Unit, vm: RemoteViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    BackHandler(onBack = onBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.remote)) },
                actions = {
                    state.battery?.let { Text(PropFormat.format(io.github.jaggedjax.nikonremote.ptp.DevicePropCode.BATTERY_LEVEL, it)) }
                    TextButton(onClick = onBack) { Text(stringResource(R.string.gallery)) }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = vm::autofocus, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.autofocus))
                }
                Button(onClick = vm::capture, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shoot))
                }
            }
            if (state.focusFailed) {
                Text(stringResource(R.string.focus_failed), color = MaterialTheme.colorScheme.error)
            }
            state.message?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            state.lastShot?.let {
                Image(
                    it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                )
            }
            REMOTE_PROPS.mapNotNull { state.props[it] }.forEach { desc ->
                PropRow(desc, enabled = !state.busy) { vm.setProp(desc.code, it) }
            }
            if (state.props.isEmpty()) Text(stringResource(R.string.no_settings))
        }
    }
}

@Composable
private fun PropRow(desc: DevicePropDesc, enabled: Boolean, onPick: (Any) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val choices = (desc.form as? PropForm.Enumeration)?.values.orEmpty()
    val editable = desc.writable && choices.isNotEmpty() && enabled
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(PropFormat.name(desc.code), Modifier.weight(1f))
        OutlinedButton(onClick = { open = true }, enabled = editable) {
            Text(PropFormat.format(desc.code, desc.currentValue))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { v ->
                DropdownMenuItem(
                    text = { Text(PropFormat.format(desc.code, v)) },
                    onClick = { open = false; onPick(v) },
                )
            }
        }
    }
}
