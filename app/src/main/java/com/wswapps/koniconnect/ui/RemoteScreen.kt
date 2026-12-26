package com.wswapps.koniconnect.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import com.wswapps.koniconnect.ptp.DevicePropCode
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.ptp.DevicePropDesc
import com.wswapps.koniconnect.ptp.PropForm
import com.wswapps.koniconnect.ptp.PropFormat
import com.wswapps.koniconnect.ptp.REMOTE_PROPS
import com.wswapps.koniconnect.remote.RemoteViewModel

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

    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> vm.onScreenShown()
                Lifecycle.Event.ON_STOP -> vm.onScreenHidden(activity?.isChangingConfigurations == true)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.onScreenHidden(activity?.isChangingConfigurations == true)
        }
    }

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val controls = online && !state.busy

    @Composable
    fun Settings(modifier: Modifier) {
        Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = { if (state.liveOn) vm.stopLive() else vm.startLive() },
                enabled = online && (state.liveOn || !state.busy),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (state.liveOn) R.string.live_view_stop else R.string.live_view_start)) }
            if (!online) Text(stringResource(R.string.banner_reconnecting), color = MaterialTheme.colorScheme.error)
            if (state.focusFailed) Text(stringResource(R.string.focus_failed), color = MaterialTheme.colorScheme.error)
            state.message?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            state.lastShot?.let {
                Image(
                    it.asImageBitmap(),
                    contentDescription = stringResource(R.string.last_shot),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                )
            }
            REMOTE_PROPS.mapNotNull { state.props[it] }.forEach { desc ->
                PropRow(desc, enabled = controls) { vm.setProp(desc.code, it) }
            }
            if (state.props.isEmpty()) Text(stringResource(R.string.no_settings))
        }
    }

    @Composable
    fun Shutter(modifier: Modifier) {
        ShutterBar(controls, state.busy, onAutofocus = vm::autofocus, onShoot = vm::capture, modifier = modifier)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.remote)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.a11y_back_to_gallery)) }
                },
                actions = {
                    state.battery?.let {
                        val label = stringResource(R.string.status_battery, it)
                        Text(PropFormat.format(DevicePropCode.BATTERY_LEVEL, it), Modifier.padding(end = 16.dp).semantics { contentDescription = label })
                    }
                },
            )
        },
    ) { padding ->
        if (landscape) {
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (state.liveOn) LiveView(state.frame, state.frameTick, vm::focusAt, Modifier.weight(1f).fillMaxHeight())
                Column(Modifier.then(if (state.liveOn) Modifier.width(320.dp) else Modifier.weight(1f)).fillMaxHeight()) {
                    Settings(Modifier.weight(1f))
                    Shutter(Modifier.fillMaxWidth())
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (state.liveOn) LiveView(state.frame, state.frameTick, vm::focusAt, Modifier.fillMaxWidth())
                Settings(Modifier.weight(1f).fillMaxWidth())
                Shutter(Modifier.fillMaxWidth().navigationBarsPadding())
            }
        }
    }
}

/** The live frame, fitted to its box so touch fractions map to frame coordinates. */
@Composable
private fun LiveView(frame: Bitmap?, tick: Int, onFocus: (Float, Float) -> Unit, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (frame == null) {
            Box(Modifier.aspectRatio(4f / 3f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Box
        }
        @Suppress("UNUSED_VARIABLE") val unused = tick
        Image(
            frame.asImageBitmap(),
            contentDescription = stringResource(R.string.live_view),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .aspectRatio(frame.width.toFloat() / frame.height)
                .pointerInput(Unit) { detectTapGestures { o -> onFocus(o.x / size.width, o.y / size.height) } },
        )
    }
}

@Composable
private fun ShutterBar(enabled: Boolean, busy: Boolean, onAutofocus: () -> Unit, onShoot: () -> Unit, modifier: Modifier) {
    val haptic = LocalHapticFeedback.current
    val shootLabel = stringResource(R.string.shutter)
    val ring = MaterialTheme.colorScheme.primary
    val fill = if (enabled || busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    Row(modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            OutlinedButton(onClick = onAutofocus, enabled = enabled, modifier = Modifier.padding(start = 16.dp)) {
                Text(stringResource(R.string.autofocus))
            }
        }
        Box(
            Modifier
                .size(80.dp)
                .border(4.dp, if (enabled || busy) ring else ring.copy(alpha = 0.3f), CircleShape)
                .padding(8.dp)
                .clip(CircleShape)
                .background(fill)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = shootLabel) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onShoot()
                }
                .semantics { contentDescription = shootLabel },
            contentAlignment = Alignment.Center,
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(32.dp), color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 3.dp)
        }
        Box(Modifier.weight(1f))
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
