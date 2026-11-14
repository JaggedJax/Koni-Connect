package io.github.jaggedjax.nikonremote.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
fun RemoteScreen(onBack: () -> Unit, keepScreenOn: Boolean, online: Boolean = true, vm: RemoteViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    BackHandler(onBack = onBack)

    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(state.liveOn, keepScreenOn) {
        val on = state.liveOn && keepScreenOn
        view.keepScreenOn = on
        onDispose { if (on) view.keepScreenOn = false }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) vm.stopLive() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.stopLive()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.remote)) },
                actions = {
                    state.battery?.let {
                        val label = stringResource(R.string.status_battery, it)
                        Text(PropFormat.format(io.github.jaggedjax.nikonremote.ptp.DevicePropCode.BATTERY_LEVEL, it), Modifier.semantics { contentDescription = label })
                    }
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
                OutlinedButton(onClick = vm::autofocus, enabled = online && !state.busy, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.autofocus))
                }
                Button(onClick = vm::capture, enabled = online && !state.busy, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shoot))
                }
            }
            OutlinedButton(
                onClick = { if (state.liveOn) vm.stopLive() else vm.startLive() },
                enabled = online && (state.liveOn || !state.busy),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (state.liveOn) R.string.live_view_stop else R.string.live_view_start)) }
            val frame = state.frame
            if (state.liveOn && frame != null) {
                @Suppress("UNUSED_VARIABLE") val tick = state.frameTick
                Image(
                    frame.asImageBitmap(),
                    contentDescription = stringResource(R.string.live_view),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(frame.width.toFloat() / frame.height)
                        .pointerInput(Unit) {
                            detectTapGestures { o -> vm.focusAt(o.x / size.width, o.y / size.height) }
                        },
                )
            }
            if (!online) {
                Text(stringResource(R.string.banner_reconnecting), color = MaterialTheme.colorScheme.error)
            }
            if (state.focusFailed) {
                Text(stringResource(R.string.focus_failed), color = MaterialTheme.colorScheme.error)
            }
            state.message?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error)
            }
            state.lastShot?.let {
                Image(
                    it.asImageBitmap(),
                    contentDescription = stringResource(R.string.last_shot),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                )
            }
            REMOTE_PROPS.mapNotNull { state.props[it] }.forEach { desc ->
                PropRow(desc, enabled = online && !state.busy) { vm.setProp(desc.code, it) }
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
