package io.github.jaggedjax.nikonremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.ptp.PtpIp
import io.github.jaggedjax.nikonremote.ui.theme.NikonRemoteTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NikonRemoteApp() {
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }
    ) { padding ->
        // Placeholder connect screen; see docs/IMPLEMENTATION_GUIDE.md Phase 4
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Not connected", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Enable Wi-Fi on the camera, join its network, then connect to " +
                    "${PtpIp.DEFAULT_CAMERA_HOST}:${PtpIp.DEFAULT_PORT}.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = { /* TODO Phase 4 */ }, enabled = false) { Text("Connect via Wi-Fi") }
            OutlinedButton(onClick = { /* TODO Phase 9 */ }, enabled = false) { Text("Connect via USB") }
        }
    }
}

@Preview
@Composable
private fun NikonRemoteAppPreview() {
    NikonRemoteTheme { NikonRemoteApp() }
}
