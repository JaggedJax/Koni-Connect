package io.github.jaggedjax.nikonremote.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import io.github.jaggedjax.nikonremote.ptp.PtpIpClient
import io.github.jaggedjax.nikonremote.settings.AppLog
import io.github.jaggedjax.nikonremote.settings.AppPrefs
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
class CameraConnectionManager(private val context: Context, private val appPrefs: AppPrefs) {
    val prefs = CameraPrefs(context)
    private val network = CameraNetwork(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    private var job: Job? = null
    private var usbSession = false

    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Volatile
    var client: PtpIpClient? = null
        private set

    init {
        scope.launch { _state.collect { AppLog.add("State: $it") } }
    }

    /** Joins a camera Wi-Fi network and opens a PTP/IP session; [target] is ignored in [JoinMode.Manual]. */
    fun connect(mode: JoinMode, target: WifiTarget = WifiTarget()) {
        if (job?.isActive == true) return
        prefs.lastMethod = mode.name
        usbSession = false
        AppLog.add("Connecting via Wi-Fi ($mode)")
        job = scope.launch {
            try {
                val onLost = { fail(CameraNetworkException(NetworkFailure.WifiLost, "Camera Wi-Fi connection lost")) }
                val net = when (mode) {
                    JoinMode.InApp -> {
                        _state.value = ConnectionState.JoiningWifi
                        network.join(target, onLost = onLost)
                    }
                    JoinMode.Manual -> {
                        _state.value = ConnectionState.WaitingForWifi()
                        network.awaitJoined(onRejected = { _state.value = ConnectionState.WaitingForWifi(rejectedOther = true) }, onLost = onLost)
                    }
                }
                _state.value = ConnectionState.Connecting
                val c = PtpIpClient.connect(prefs.guid, Build.MODEL, socketFactory = net.socketFactory)
                saveCamera(c, mode, target)
                run(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                teardown(e)
            }
        }
    }

    /** Stores the camera so later connects can target it exactly and skip the system picker. */
    private fun saveCamera(c: PtpIpClient, mode: JoinMode, target: WifiTarget) {
        val serial = c.deviceInfo.serialNumber
        val prev = prefs.saved?.takeIf { it.serial == serial }
        val info = network.joined
        val ssid = target.ssid.ifBlank { info?.ssid ?: prev?.ssid.orEmpty() }
        val bssid = target.bssid ?: info?.bssid ?: prev?.bssid?.takeIf { ssid == prev.ssid }
        val pass = target.passphrase.ifEmpty { prev?.passphrase.orEmpty() }
        val firstSave = prefs.saved == null
        prefs.clearLegacy()
        prefs.saved = SavedCamera(serial, c.deviceInfo.model, ssid, bssid, pass, mode.name, System.currentTimeMillis())
        AppLog.add("Saved camera ${c.deviceInfo.model}: ssid='$ssid' bssid=$bssid")
        if (firstSave && !appPrefs.autoConnectIsSet) appPrefs.autoConnect = true
    }

    /**
     * Retries the last connection method; used by auto-connect on launch and auto-reconnect.
     * Returns false if nothing was started.
     */
    fun reconnect(): Boolean {
        if (job?.isActive == true) return false
        findUsbCamera()?.let { connectUsb(it); return true }
        if (prefs.lastMethod == METHOD_USB) return false
        connect(reconnectMode(), prefs.wifiTarget)
        return true
    }

    /** True if [reconnect] may show a system dialog (USB permission or Wi-Fi join prompt). */
    val reconnectMayPrompt: Boolean
        get() = findUsbCamera() != null || prefs.lastMethod == METHOD_USB ||
            (reconnectMode() == JoinMode.InApp && prefs.wifiTarget.ssid.isBlank())

    private fun reconnectMode(): JoinMode {
        val inApp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED)
        val preferred = runCatching { JoinMode.valueOf(prefs.lastMethod) }
            .getOrElse { if (prefs.wifiTarget.ssid.isBlank()) JoinMode.Manual else JoinMode.InApp }
        return if (preferred == JoinMode.InApp && inApp) JoinMode.InApp else JoinMode.Manual
    }

    fun connectUsb(device: UsbDevice) {
        if (job?.isActive == true) return
        prefs.lastMethod = METHOD_USB
        usbSession = true
        AppLog.add("Connecting via USB")
        job = scope.launch {
            _state.value = ConnectionState.Connecting
            try {
                val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
                if (!usb.awaitPermission(context, device)) throw SecurityException("USB permission denied")
                val transport = PtpUsbTransport(withContext(Dispatchers.IO) { AndroidUsbEndpoints.open(usb, device) })
                transport.startEventLoop()
                run(PtpIpClient.open(transport))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                teardown(e)
            }
        }
    }

    private suspend fun run(c: PtpIpClient) {
        client = c
        AppLog.add("Connected: ${c.deviceInfo.model}")
        _state.value = ConnectionState.Connected(c.deviceInfo.model, c.deviceInfo.serialNumber)
        val end = c.state.first { it !is PtpState.Connected }
        val cause = (end as? PtpState.Failed)?.cause
        teardown(if (usbSession && cause is java.io.IOException) UsbUnpluggedException(cause) else cause)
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

    private fun fail(cause: Throwable) {
        scope.launch { teardown(cause) }
    }

    private fun teardown(cause: Throwable?) {
        AppLog.add("Disconnected: ${cause ?: "by user or camera"}")
        val c = client
        client = null
        job?.cancel()
        network.release()
        _state.value = ConnectionState.Disconnected(cause)
        if (c != null) scope.launch { runCatching { c.disconnect() } }
    }

    private companion object {
        const val METHOD_USB = "usb"
    }
}
