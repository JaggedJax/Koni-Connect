package io.github.jaggedjax.nikonremote.camera

import android.content.Context
import android.os.Build
import io.github.jaggedjax.nikonremote.ptp.PtpIpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.github.jaggedjax.nikonremote.ptp.ConnectionState as PtpState

/** Single owner of the camera session. All camera calls go through [client]. */
class CameraConnectionManager(context: Context) {
    val prefs = CameraPrefs(context)
    private val network = CameraNetwork(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    private var job: Job? = null

    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Volatile
    var client: PtpIpClient? = null
        private set

    fun connect(mode: JoinMode, ssid: String = "", passphrase: String = "") {
        if (job?.isActive == true) return
        prefs.ssid = ssid
        prefs.passphrase = passphrase
        job = scope.launch {
            _state.value = ConnectionState.JoiningWifi
            try {
                val onLost = { fail("Camera Wi-Fi connection lost") }
                val net = when (mode) {
                    JoinMode.InApp -> network.join(ssid.trim(), passphrase, onLost = onLost)
                    JoinMode.Manual -> network.awaitJoined(onLost = onLost)
                }
                _state.value = ConnectionState.Connecting
                val c = PtpIpClient.connect(prefs.guid, Build.MODEL, socketFactory = net.socketFactory)
                client = c
                _state.value = ConnectionState.Connected(c.deviceInfo.model, c.deviceInfo.serialNumber)
                val end = c.state.first { it !is PtpState.Connected }
                teardown((end as? PtpState.Failed)?.cause?.message ?: "Disconnected")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                teardown(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun disconnect() {
        val c = client
        job?.cancel()
        job = null
        client = null
        scope.launch {
            c?.disconnect()
            network.release()
            _state.value = ConnectionState.Idle
        }
    }

    private fun fail(reason: String) {
        scope.launch { teardown(reason) }
    }

    private fun teardown(reason: String?) {
        val c = client
        client = null
        job?.cancel()
        network.release()
        _state.value = ConnectionState.Disconnected(reason)
        if (c != null) scope.launch { runCatching { c.disconnect() } }
    }
}
