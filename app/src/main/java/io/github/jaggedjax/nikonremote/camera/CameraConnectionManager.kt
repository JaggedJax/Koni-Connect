package io.github.jaggedjax.nikonremote.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import io.github.jaggedjax.nikonremote.ptp.PtpIpClient
import io.github.jaggedjax.nikonremote.settings.AppLog
import io.github.jaggedjax.nikonremote.ptp.PtpUsb
import io.github.jaggedjax.nikonremote.ptp.PtpUsbTransport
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
import kotlinx.coroutines.withContext
import io.github.jaggedjax.nikonremote.ptp.ConnectionState as PtpState

/** Single owner of the camera session. All camera calls go through [client]. */
class CameraConnectionManager(private val context: Context) {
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
        prefs.lastMethod = mode.name
        AppLog.add("Connecting via Wi-Fi ($mode)")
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
                run(PtpIpClient.connect(prefs.guid, Build.MODEL, socketFactory = net.socketFactory))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                teardown(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * Retries the last connection method; used by auto-connect on launch and auto-reconnect.
     * Returns false if nothing was started.
     */
    fun reconnect(): Boolean {
        if (job?.isActive == true) return false
        findUsbCamera()?.let { connectUsb(it); return true }
        if (prefs.lastMethod == METHOD_USB) return false
        connect(reconnectMode(), prefs.ssid, prefs.passphrase)
        return true
    }

    /** True if [reconnect] may show a system dialog (USB permission or Wi-Fi join prompt). */
    val reconnectMayPrompt: Boolean
        get() = findUsbCamera() != null || prefs.lastMethod == METHOD_USB || reconnectMode() == JoinMode.InApp

    private fun reconnectMode(): JoinMode {
        val inApp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED)
        val preferred = runCatching { JoinMode.valueOf(prefs.lastMethod) }
            .getOrElse { if (prefs.ssid.isNotBlank()) JoinMode.InApp else JoinMode.Manual }
        return if (preferred == JoinMode.InApp && inApp) JoinMode.InApp else JoinMode.Manual
    }

    fun connectUsb(device: UsbDevice) {
        if (job?.isActive == true) return
        prefs.lastMethod = METHOD_USB
        AppLog.add("Connecting via USB")
        job = scope.launch {
            _state.value = ConnectionState.Connecting
            try {
                val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
                if (!usb.awaitPermission(context, device)) throw IllegalStateException("USB permission denied")
                val transport = PtpUsbTransport(withContext(Dispatchers.IO) { AndroidUsbEndpoints.open(usb, device) })
                transport.startEventLoop()
                run(PtpIpClient.open(transport))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                teardown(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun run(c: PtpIpClient) {
        client = c
        AppLog.add("Connected: ${c.deviceInfo.model}")
        _state.value = ConnectionState.Connected(c.deviceInfo.model, c.deviceInfo.serialNumber)
        val end = c.state.first { it !is PtpState.Connected }
        teardown((end as? PtpState.Failed)?.cause?.message ?: "Disconnected")
    }

    /** First attached USB device that looks like a Nikon/PTP camera. */
    fun findUsbCamera(): UsbDevice? =
        (context.getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values.filter(AndroidUsbEndpoints::isCamera)
            .let { cams -> cams.firstOrNull { it.vendorId == PtpUsb.NIKON_VENDOR_ID } ?: cams.firstOrNull() }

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
        AppLog.add("Disconnected: $reason")
        val c = client
        client = null
        job?.cancel()
        network.release()
        _state.value = ConnectionState.Disconnected(reason)
        if (c != null) scope.launch { runCatching { c.disconnect() } }
    }

    private companion object {
        const val METHOD_USB = "usb"
    }
}
