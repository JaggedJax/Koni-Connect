package io.github.jaggedjax.nikonremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.jaggedjax.nikonremote.ui.NikonRemoteApp
import io.github.jaggedjax.nikonremote.ui.theme.NikonRemoteTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NikonRemoteTheme {
                NikonRemoteApp((application as NikonRemoteApplication).connectionManager)
            }
        }
    }
}
