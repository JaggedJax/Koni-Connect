package com.wswapps.koniconnect.camera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Network
import android.os.Build
import androidx.core.content.ContextCompat
import com.wswapps.koniconnect.ptp.PtpIpClient
import com.wswapps.koniconnect.ptp.PtpIpTransport
import com.wswapps.koniconnect.ptp.PtpInitException
import com.wswapps.koniconnect.settings.AppLog
import com.wswapps.koniconnect.settings.AppPrefs
import com.wswapps.koniconnect.ptp.PtpUsb
import com.wswapps.koniconnect.ptp.PtpUsbTransport
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.wswapps.koniconnect.ptp.ConnectionState as PtpState

/** Single owner of the camera session. All camera calls go through [client]. */
class CameraConnectionManager(private val context: Context, private val appPrefs: AppPrefs) {
    val prefs = CameraPrefs(context)
    private val network = CameraNetwork(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    private var job: Job? = null
    private var usbSession = false

    /** Written by the connect coroutine, read by the attach/detach receiver on the main thread. */
    @Volatile
    private var usbDeviceName: String? = null
    @Volatile
    private var usbModel: Pair<Int, Int>? = null

    /** Set when the cable was pulled, so the end of the session is reported as such. */
    @Volatile
    private var usbDetached = false

    private val _usbEpoch = MutableStateFlow(0)

    /** Changes whenever a USB device is plugged in or removed, so the UI can look for the camera again. */
    val usbEpoch: StateFlow<Int> = _usbEpoch.asStateFlow()

    /** True while the session runs over a USB cable rather than Wi-Fi. */
    val isUsb: Boolean get() = usbSession

    /** False after the Wi-Fi network was lost; true while the network is up and only the session may have failed. */
    @Volatile
    private var netUp = false

    /** Set when the connection was closed for being in the background; the UI reconnects on return. */
    @Volatile
    var resumeOnForeground = false
        private set

    /** Whether something still needs the camera (app on screen, queued downloads). Gives up retrying when false for a while. */
    @Volatile
    var needsConnection: () -> Boolean = { true }

    /** True while photo sync is on: reconnecting then never gives up, however long the phone sits in the background. */
    @Volatile
    var keepSessionAlive: () -> Boolean = { false }

    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Volatile
    var client: PtpIpClient? = null
        private set

    init {
        scope.launch { _state.collect { AppLog.add("State: $it") } }
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    _usbEpoch.value += 1
                    if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                        onUsbDetached(intent.getParcelableExtraCompat<UsbDevice>(UsbManager.EXTRA_DEVICE))
                    }
                }
            },
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * The cable was pulled: end an open session at once instead of waiting for a transfer to fail, which also
     * releases the interface. While still connecting nothing is cancelled or flagged; the camera may be
     * re-enumerating after a reset, and the retry loop looks it up again.
     */
    private fun onUsbDetached(device: UsbDevice?) {
        if (!usbSession || job?.isActive != true) return
        if (device != null && device.deviceName != usbDeviceName) return
        val c = client
        AppLog.add(if (c != null) "USB camera detached" else "USB camera detached while connecting; the retry looks for it again")
        if (c == null) return
        usbDetached = true
        scope.launch(Dispatchers.IO) { runCatching { c.abort() } }
    }

    /** Joins a camera Wi-Fi network and opens a PTP/IP session; [target] is ignored in [JoinMode.Manual]. */
    fun connect(mode: JoinMode, target: WifiTarget = WifiTarget()) {
        if (job?.isActive == true) return
        prefs.lastMethod = mode.name
        usbSession = false
        resumeOnForeground = false
        AppLog.add("Connecting via Wi-Fi ($mode)")
        // Some cameras ignore Wi-Fi PTP/IP while a USB cable is connected; note it for the log.
        if (findUsbCamera() != null) AppLog.add("A USB camera is still attached; the camera may ignore Wi-Fi until the cable is removed")
        job = scope.launch {
            var joinedOk = false
            try {
                val net = joinNetwork(mode, target, quiet = false)
                joinedOk = true
                _state.value = ConnectionState.Connecting
                var c = connectWithRetry(net)
                saveCamera(c, mode, target)
                while (true) {
                    val cause = serve(c)
                    c = recover(mode, target, c.deviceInfo.model, c.deviceInfo.serialNumber, cause) ?: return@launch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (joinedOk) learnTarget(mode, target)
                else if (e is CameraNetworkException && target.ssid.isNotBlank() && prefs.saved == null) prefs.learnedTarget = null
                teardown(e)
            }
        }
    }

    /** Keeps the network name seen during a failed first connect, so the retry joins that network silently. */
    private fun learnTarget(mode: JoinMode, target: WifiTarget) {
        if (mode != JoinMode.InApp || target.ssid.isNotBlank() || prefs.saved != null) return
        val j = network.joined ?: return
        val ssid = j.ssid?.takeIf { it.startsWith(CameraSubnet.SSID_PREFIX) } ?: return
        prefs.learnedTarget = WifiTarget(ssid, j.bssid)
        AppLog.add("Kept camera Wi-Fi name for the retry: ssid='$ssid'")
    }

    private fun onNetworkLost() {
        AppLog.add("Camera Wi-Fi lost; ${powerSummary()}, signal ${network.signalSummary()}")
        netUp = false
        client?.let { c -> scope.launch(Dispatchers.IO) { runCatching { c.abort() } } }
    }

    /** Device power state, to tell Android-side teardown (Doze, standby) from the camera going quiet. */
    private fun powerSummary(): String {
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val um = context.getSystemService(android.app.usage.UsageStatsManager::class.java)
        val bucket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) um?.appStandbyBucket else null
        return "screen=${pm?.isInteractive} idle=${pm?.isDeviceIdleMode} saver=${pm?.isPowerSaveMode} bucket=$bucket"
    }

    /** Joins (or waits for) the camera network. [quiet] keeps the current state, used while reconnecting. */
    private suspend fun joinNetwork(mode: JoinMode, target: WifiTarget, quiet: Boolean, timeoutMs: Int = 30_000): Network {
        val net = when (mode) {
            JoinMode.InApp -> {
                if (!quiet) _state.value = ConnectionState.JoiningWifi
                network.join(target, timeoutMs, onLost = ::onNetworkLost)
            }
            JoinMode.Manual -> {
                if (!quiet) _state.value = ConnectionState.WaitingForWifi()
                network.awaitJoined(
                    onRejected = { if (!quiet) _state.value = ConnectionState.WaitingForWifi(rejectedOther = true) },
                    onLost = ::onNetworkLost,
                )
            }
        }
        netUp = true
        return net
    }

    private fun isOffNetwork(e: Throwable) = e is java.net.SocketException && e.message?.contains("ENONET") == true

    private suspend fun connectOnce(net: Network, timeoutMs: Int = PtpIpTransport.DEFAULT_TIMEOUT_MS): PtpIpClient =
        PtpIpClient.connect(prefs.guid, Build.MODEL, socketFactory = net.socketFactory, timeoutMs = timeoutMs)

    /**
     * A camera still holding the previous session gets up to 10 s. A camera that doesn't answer at all (its Wi-Fi
     * is up but PTP/IP isn't listening yet, as after a dropped session) is probed about every second for up to
     * [CAMERA_READY_WAIT_MS] while the link stays up, rather than giving up and dropping the network. Also used
     * after rejoining. [quiet] keeps the Reconnecting state on screen.
     */
    private suspend fun connectWithRetry(net: Network, quiet: Boolean = false): PtpIpClient {
        val start = System.currentTimeMillis()
        var attempt = 0
        // Short timeout only while nothing answers the TCP connect; a camera that answered gets the full time.
        var probing = false
        while (true) {
            try {
                return connectOnce(net, if (probing) PROBE_TIMEOUT_MS else PtpIpTransport.DEFAULT_TIMEOUT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt++
                if (attempt <= 3 || attempt % 10 == 0) AppLog.add("Handshake attempt $attempt failed: $e")
                if (isNetworkBindBlocked(e) || isOffNetwork(e)) throw e
                if (e is PtpInitException) {
                    probing = false
                    if (System.currentTimeMillis() - start >= PREVIOUS_SESSION_WAIT_MS) throw e
                    if (!quiet) _state.value = ConnectionState.FinishingPrevious
                    delay(1_000)
                } else {
                    val silent = e is java.net.SocketTimeoutException || e is java.net.ConnectException
                    if (!silent || !netUp || System.currentTimeMillis() - start >= CAMERA_READY_WAIT_MS) throw e
                    probing = true
                    delay(1_000)
                }
            }
        }
    }

    /** Publishes [ConnectionState.Connected] and waits until the session ends; returns the cause, if any. */
    private suspend fun serve(c: PtpIpClient): Throwable? {
        client = c
        AppLog.add("Connected: ${c.deviceInfo.model}")
        _state.value = ConnectionState.Connected(c.deviceInfo.model, c.deviceInfo.serialNumber)
        val end = c.state.first { it !is PtpState.Connected }
        val cause = (end as? PtpState.Failed)?.cause
        AppLog.add("Session ended: ${cause ?: "closed"}")
        // NonCancellable so the abort always runs; a cancelled caller (e.g. a USB takeover) must not go on to recover().
        runCatching { withContext(Dispatchers.IO + NonCancellable) { c.abort() } }
        currentCoroutineContext().ensureActive()
        client = null
        return if (usbSession && (usbDetached || cause is java.io.IOException)) UsbUnpluggedException(cause) else cause
    }

    /**
     * Level 1: network still up, redo only the handshake (now, 1, 2, 4, 8 s).
     * Level 2: rejoin the network with exponential backoff (2 s up to 30 s) while something needs the
     * camera, and for ~2 minutes after that. Returns the new client, or null after tearing down.
     */
    private suspend fun recover(mode: JoinMode, target: WifiTarget, model: String, serial: String, cause: Throwable?): PtpIpClient? {
        if (usbSession || !appPrefs.autoReconnect) {
            teardown(cause)
            return null
        }
        var attempt = 0
        var net = network.current
        if (netUp && net != null) {
            for (wait in SESSION_RETRY_DELAYS_MS) {
                if (!netUp) break
                _state.value = ConnectionState.Reconnecting(model, serial, ++attempt)
                delay(wait)
                try {
                    return connectOnce(net).also { AppLog.add("Session-level reconnect succeeded (attempt $attempt)") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.add("Session reconnect attempt $attempt failed: $e")
                    // The phone is off the camera network already: handshakes can't work, so rejoin it now.
                    if (isOffNetwork(e)) {
                        netUp = false
                        break
                    }
                }
            }
        }
        var backoff = NETWORK_BACKOFF_MIN_MS
        var networkAttempts = 0
        var lastNeeded = System.currentTimeMillis()
        while (true) {
            if (needsConnection()) lastNeeded = System.currentTimeMillis()
            // The camera's network name may have been saved during the session (location granted); use it at once.
            val t = prefs.saved?.takeIf { it.serial == serial && it.ssid.isNotBlank() }?.target ?: target
            val exact = t.ssid.isNotBlank()
            val mayPrompt = mode == JoinMode.InApp && !exact
            // Read each pass so a settings change applies at once. Grace "never" retries forever; with sync on the
            // window is at least SYNC_GIVE_UP_AFTER_MS, so a camera switched off for the day still ends the session.
            val grace = appPrefs.backgroundGraceMinutes
            val floor = if (keepSessionAlive()) SYNC_GIVE_UP_AFTER_MS else GIVE_UP_AFTER_MS
            val giveUpAfter = if (grace <= 0) Long.MAX_VALUE else maxOf(floor, grace * 60_000L)
            if (System.currentTimeMillis() - lastNeeded > giveUpAfter || (mayPrompt && networkAttempts >= MAX_PROMPTING_ATTEMPTS)) {
                AppLog.add("Giving up reconnecting")
                teardown(CameraNetworkException(NetworkFailure.JoinFailed, "Camera Wi-Fi not found after reconnecting").initCause(cause))
                return null
            }
            networkAttempts++
            _state.value = ConnectionState.Reconnecting(model, serial, ++attempt)
            AppLog.add("Network-level reconnect attempt $attempt")
            // An exact request joins silently the moment Android's scans find the camera, so keep one open for
            // longer rather than cancelling and re-sending it every 30 s with gaps in between.
            val attemptMs = if (mode == JoinMode.InApp && exact) EXACT_ATTEMPT_MS else NETWORK_ATTEMPT_MS
            val started = System.currentTimeMillis()
            net = try {
                withTimeoutOrNull(attemptMs) { joinNetwork(mode, t, quiet = true, timeoutMs = attemptMs.toInt()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("Rejoin failed: $e")
                null
            }
            if (net == null) AppLog.add("Camera network not found within ${(System.currentTimeMillis() - started) / 1000} s")
            if (net != null) {
                try {
                    return connectWithRetry(net, quiet = true).also { AppLog.add("Network-level reconnect succeeded (attempt $attempt)") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.add("Handshake after rejoin failed: $e")
                }
            }
            // The long exact request already waited; just a short pause before the next one. One that failed at
            // once (Wi-Fi off, request refused) takes the normal backoff so it doesn't spin.
            val waited = System.currentTimeMillis() - started
            if (exact && net == null && waited >= attemptMs / 2) {
                delay(NETWORK_BACKOFF_MIN_MS)
                continue
            }
            delay(backoff)
            val idleMs = System.currentTimeMillis() - lastNeeded
            backoff = (backoff * 2).coerceAtMost(if (idleMs > LONG_BACKOFF_AFTER_MS) NETWORK_BACKOFF_LONG_MS else NETWORK_BACKOFF_MAX_MS)
        }
    }

    /**
     * A Wi-Fi session whose network name Android hid (no location permission when joining). The saved camera then
     * has no SSID, so connects and auto-reconnects can only ask for any camera network, often through the picker.
     */
    val wifiNameUnknown: Boolean
        get() = !usbSession && _state.value is ConnectionState.Connected && prefs.saved?.let { it.ssid.isBlank() && it.serial == client?.deviceInfo?.serialNumber } == true

    /** Saves the current camera network's name once Android shares it; false if it is still hidden. */
    suspend fun rememberWifiName(): Boolean {
        val j = network.readJoined()
        val s = prefs.saved
        val ssid = j?.ssid
        if (ssid == null || s == null || !ssid.startsWith(CameraSubnet.SSID_PREFIX)) {
            AppLog.add("Camera Wi-Fi name still hidden: ${j ?: "no details"}")
            return false
        }
        prefs.saved = s.copy(ssid = ssid, bssid = j.bssid ?: s.bssid)
        AppLog.add("Remembered camera Wi-Fi: ssid='$ssid' bssid=${j.bssid}")
        return true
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
        if (job?.isActive == true) {
            // Never replace a live session, and ignore a repeat trigger (button, attach intent, auto-connect) for the
            // device already being connected. Anything else is stale, a Wi-Fi attempt or a USB session whose cable was
            // pulled (its teardown is still running): a cable beats it.
            val connected = _state.value is ConnectionState.Connected
            // Still connecting: the retry loop already looks up a camera that re-enumerated after a reset.
            if (usbSession && !connected && (usbDeviceName == device.deviceName || usbModel == device.vendorId to device.productId)) return
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val gone = usbSession && (usbDetached || usb.deviceList[usbDeviceName] == null)
            if (connected && !gone) return
            AppLog.add("USB camera attached; replacing the current attempt")
            job?.cancel()
            client?.let { c -> scope.launch(Dispatchers.IO) { runCatching { c.abort() } } }
            client = null
            network.release()
            netUp = false
        }
        prefs.lastMethod = METHOD_USB
        usbSession = true
        usbDeviceName = device.deviceName
        usbModel = device.vendorId to device.productId
        usbDetached = false
        resumeOnForeground = false
        AppLog.add("Connecting via USB")
        job = scope.launch {
            _state.value = ConnectionState.Connecting
            try {
                val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
                val c = openUsbWithRetry(usb, device)
                teardown(serve(c))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A replaced attempt must not tear down its successor.
                currentCoroutineContext().ensureActive()
                teardown(e)
            }
        }
    }

    /**
     * Up to three attempts, each starting from a fresh look at the device list (a re-plugged or reset camera has a
     * new device name): plain open, open after a PTP Device Reset, plain open again once the camera has settled.
     */
    private suspend fun openUsbWithRetry(usb: UsbManager, first: UsbDevice): PtpIpClient {
        var device = first
        var last: Exception? = null
        for ((i, prep) in USB_ATTEMPTS.withIndex()) {
            if (i > 0) delay(USB_RETRY_DELAY_MS * i)
            usbDetached = false
            device = awaitUsbCamera(usb, device, if (i > 0) USB_REAPPEAR_MS else 0L) ?: throw UsbUnpluggedException(last)
            usbDeviceName = device.deviceName
            usbModel = device.vendorId to device.productId
            try {
                val granted = withTimeoutOrNull(USB_PERMISSION_TIMEOUT_MS) { usb.awaitPermission(context, device) }
                if (granted != true) throw SecurityException(if (granted == null) "USB permission request timed out" else "USB permission denied")
                if (i == 0) delay(USB_SETTLE_MS)
                return openUsb(usb, device, prep)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                last = e
                AppLog.add("USB attempt ${i + 1}/${USB_ATTEMPTS.size} failed (prep=$prep): $e")
                currentCoroutineContext().ensureActive()
            }
        }
        throw last ?: IOException("USB connection failed")
    }

    /** [previous] again if it is still there, else the same model under a new name (after a reset); never another camera. */
    private suspend fun awaitUsbCamera(usb: UsbManager, previous: UsbDevice, waitMs: Long): UsbDevice? {
        val deadline = System.currentTimeMillis() + waitMs
        fun same(d: UsbDevice) = d.vendorId == previous.vendorId && d.productId == previous.productId && AndroidUsbEndpoints.isCamera(d)
        while (true) {
            usb.deviceList[previous.deviceName]?.takeIf { same(it) }?.let { return it }
            usb.deviceList.values.firstOrNull { same(it) }?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            delay(250)
        }
    }

    private suspend fun openUsb(usb: UsbManager, device: UsbDevice, prep: UsbPrep): PtpIpClient {
        var endpoints: AndroidUsbEndpoints? = null
        val transport = try {
            PtpUsbTransport(withContext(Dispatchers.IO + NonCancellable) { AndroidUsbEndpoints.open(usb, device, prep).also { endpoints = it } })
        } catch (e: CancellationException) {
            endpoints?.close()
            throw e
        }
        // Handshake reads are bounded, but a cancelled attempt should also let go of the camera promptly.
        val parent = currentCoroutineContext().job
        val watchdog = scope.launch(Dispatchers.IO) {
            var waited = 0L
            while (parent.isActive && waited < USB_OPEN_TIMEOUT_MS) {
                delay(200)
                waited += 200
            }
            transport.close()
        }
        try {
            // Events only once the session is open: nothing else touches the camera during the handshake.
            return PtpIpClient.open(transport).also { transport.startEventLoop() }
        } finally {
            watchdog.cancel()
        }
    }

    /** A USB camera: the one most like [prefer] if given, else a Nikon, else any still-image device. */
    fun findUsbCamera(prefer: UsbDevice? = null): UsbDevice? =
        (context.getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values.filter(AndroidUsbEndpoints::isCamera)
            .let { cams ->
                cams.firstOrNull { prefer != null && it.vendorId == prefer.vendorId && it.productId == prefer.productId }
                    ?: cams.firstOrNull { it.vendorId == PtpUsb.NIKON_VENDOR_ID }
                    ?: cams.firstOrNull()
            }

    /** Closes the session on request; goes to Idle and never retries. [forBackground] lets the UI reconnect on return. */
    fun disconnect(forBackground: Boolean = false) {
        resumeOnForeground = forBackground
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

    /** Like [disconnect] but waits (up to ~2 s) for CloseSession, for use when the process may die next. */
    fun disconnectBlocking() {
        resumeOnForeground = false
        val c = client
        job?.cancel()
        job = null
        client = null
        if (c != null) kotlinx.coroutines.runBlocking(Dispatchers.IO) { runCatching { c.disconnect() } }
        network.release()
        _state.value = ConnectionState.Idle
    }

    private fun teardown(cause: Throwable?) {
        AppLog.add("Disconnected: ${cause ?: "by user or camera"}")
        val c = client
        client = null
        job?.cancel()
        network.release()
        netUp = false
        _state.value = ConnectionState.Disconnected(cause)
        if (c != null) scope.launch { runCatching { c.disconnect() } }
    }

    private companion object {
        const val METHOD_USB = "usb"
        const val CAMERA_READY_WAIT_MS = 90_000L
        const val PROBE_TIMEOUT_MS = 3_000
        const val PREVIOUS_SESSION_WAIT_MS = 10_000L
        val SESSION_RETRY_DELAYS_MS = listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L)
        const val NETWORK_BACKOFF_MIN_MS = 2_000L
        const val NETWORK_BACKOFF_MAX_MS = 30_000L
        const val NETWORK_ATTEMPT_MS = 30_000L
        const val EXACT_ATTEMPT_MS = 120_000L
        const val GIVE_UP_AFTER_MS = 2 * 60_000L
        const val SYNC_GIVE_UP_AFTER_MS = 3 * 60 * 60_000L
        const val LONG_BACKOFF_AFTER_MS = 10 * 60_000L
        const val NETWORK_BACKOFF_LONG_MS = 120_000L
        const val MAX_PROMPTING_ATTEMPTS = 1

        /** Per USB attempt: a plain open first, then with stalls cleared after a PTP Device Reset, then cleared only. */
        val USB_ATTEMPTS = listOf(UsbPrep.NONE, UsbPrep.RESET, UsbPrep.CLEAR)
        const val USB_SETTLE_MS = 300L
        const val USB_RETRY_DELAY_MS = 1_000L
        const val USB_REAPPEAR_MS = 5_000L
        const val USB_PERMISSION_TIMEOUT_MS = 60_000L
        const val USB_OPEN_TIMEOUT_MS = 30_000L
    }
}
