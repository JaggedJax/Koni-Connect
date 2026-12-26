package com.wswapps.koniconnect.remote

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import com.wswapps.koniconnect.camera.errorMessage
import com.wswapps.koniconnect.settings.AppLog
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wswapps.koniconnect.KoniConnectApplication
import com.wswapps.koniconnect.ptp.DevicePropCode
import com.wswapps.koniconnect.ptp.DevicePropDesc
import com.wswapps.koniconnect.ptp.EventCode
import com.wswapps.koniconnect.ptp.OpCode
import com.wswapps.koniconnect.ptp.PtpIpClient
import com.wswapps.koniconnect.ptp.PtpResponseException
import com.wswapps.koniconnect.ptp.REMOTE_PROPS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RemoteState(
    val props: Map<Int, DevicePropDesc> = emptyMap(),
    val battery: Int? = null,
    val busy: Boolean = false,
    @StringRes val message: Int? = null,
    val focusFailed: Boolean = false,
    val lastShot: Bitmap? = null,
    val liveOn: Boolean = false,
    val frame: Bitmap? = null,
    val frameTick: Int = 0,
)

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteViewModel(app: Application) : AndroidViewModel(app) {
    private val manager = (app as KoniConnectApplication).connectionManager
    private val _state = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = _state.asStateFlow()

    private val client: PtpIpClient? get() = manager.client

    private val queue = (app as KoniConnectApplication).downloadQueue
    private val visible = MutableStateFlow(false)

    /** The action started by [run]; cancelled when the user leaves so it can't shoot or start live view afterwards. */
    private var action: Job? = null

    fun onScreenShown() { visible.value = true }

    /** [recreating] is a configuration change such as rotation: the screen comes straight back, so the action goes on. */
    fun onScreenHidden(recreating: Boolean) {
        visible.value = false
        val pending = if (recreating) null else action
        viewModelScope.launch {
            pending?.cancelAndJoin()
            stopLiveInternal()
        }
    }

    init {
        // Downloads wait while the user is shooting.
        viewModelScope.launch {
            // Held a moment longer so rotating the phone doesn't let a transfer or listing slip in.
            val shown = visible.transformLatest { if (!it) delay(HIDE_DELAY_MS); emit(it) }
            combine(shown, _state.map { it.liveOn }) { v, live -> v || live }.collect { queue.remoteActive.value = it }
        }
        viewModelScope.launch {
            // Re-bind to the current client so events survive a reconnect.
            manager.state.collectLatest {
                val c = client ?: return@collectLatest
                refreshAll()
                c.events.collect { ev ->
                    when (ev.code) {
                        EventCode.DEVICE_PROP_CHANGED -> ev.params.firstOrNull()?.toInt()?.let { refresh(it) }
                        EventCode.OBJECT_ADDED -> ev.params.firstOrNull()?.let { loadLastShot(c, it) }
                    }
                }
            }
        }
    }

    fun refreshAll() {
        viewModelScope.launch {
            (REMOTE_PROPS + DevicePropCode.BATTERY_LEVEL).forEach { refresh(it) }
        }
    }

    private suspend fun refresh(code: Int) {
        val c = client ?: return
        if (code !in REMOTE_PROPS && code != DevicePropCode.BATTERY_LEVEL) return
        if (code !in c.deviceInfo.propertiesSupported) return
        try {
            val desc = c.session.getPropDesc(code)
            _state.update {
                if (code == DevicePropCode.BATTERY_LEVEL) it.copy(battery = (desc.currentValue as? Number)?.toInt())
                else it.copy(props = it.props + (code to desc))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unsupported in the current mode; leave the control hidden.
        }
    }

    private suspend fun loadLastShot(c: PtpIpClient, handle: Long) {
        val bmp = try {
            withContext(Dispatchers.IO) {
                val bytes = c.session.getThumb(handle)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (bmp != null) _state.update { it.copy(lastShot = bmp) }
    }

    fun setProp(code: Int, value: Any) {
        val desc = _state.value.props[code] ?: return
        run {
            c().session.setPropValue(code, desc.dataType, value)
            c().camera.deviceReady()
            refresh(code)
        }
    }

    fun capture() = run {
        val camera = c().camera
        try {
            // In live view "busy" can be a refusal, so fall through to the pause below sooner.
            if (_state.value.liveOn) camera.captureToCard(busyWaitMs = 1_000) else camera.captureToCard()
        } catch (e: PtpResponseException) {
            // Only a refused shutter is tried again; any later failure means the picture was already taken.
            if (!_state.value.liveOn || e.opCode != OpCode.INITIATE_CAPTURE) throw e
            // Some bodies can't shoot during live view: pause it, shoot, resume.
            stopLiveInternal()
            try {
                camera.captureToCard()
            } finally {
                if (currentCoroutineContext().isActive) runCatching { startLiveInternal() }
            }
        }
    }

    private var liveJob: Job? = null
    private val buffers = arrayOfNulls<Bitmap>(3)
    private var bufIndex = 0

    fun startLive() {
        if (_state.value.liveOn) return
        run { startLiveInternal() }
    }

    fun stopLive() {
        viewModelScope.launch { stopLiveInternal() }
    }

    private suspend fun startLiveInternal() {
        val camera = c().camera
        try {
            camera.startLiveView()
        } catch (e: Exception) {
            // Also when cancelled: the camera may have started already.
            withContext(NonCancellable) { runCatching { camera.endLiveView() } }
            throw e
        }
        _state.update { it.copy(liveOn = true) }
        liveJob = viewModelScope.launch(Dispatchers.Default) {
            var failures = 0
            while (isActive) {
                try {
                    val jpeg = camera.getLiveViewFrame()
                    if (jpeg == null) { delay(50); continue }
                    decode(jpeg)?.let { bmp ->
                        _state.update { it.copy(frame = bmp, frameTick = it.frameTick + 1) }
                    }
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.add("Live view frame failed: $e")
                    if (++failures >= 5) {
                        liveJob = null
                        _state.update { it.copy(liveOn = false, frame = null, message = errorMessage(e)) }
                        runCatching { camera.endLiveView() }
                        break
                    }
                    delay(100)
                }
            }
        }
    }

    private suspend fun stopLiveInternal() {
        val job = liveJob
        liveJob = null
        if (job == null) {
            _state.update { it.copy(liveOn = false) }
            return
        }
        job.cancelAndJoin()
        _state.update { it.copy(liveOn = false, frame = null) }
        try {
            client?.camera?.endLiveView()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Camera may already have left live view.
        }
    }

    /** Decodes into one of three reusable bitmaps so a frame never overwrites one still being drawn. */
    private fun decode(jpeg: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val target = buffers[bufIndex]
        if (target != null) opts.inBitmap = target
        val bmp = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } catch (e: IllegalArgumentException) {
            opts.inBitmap = null
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } ?: return null
        buffers[bufIndex] = bmp
        bufIndex = (bufIndex + 1) % buffers.size
        return bmp
    }

    /** Touch to focus: [fx]/[fy] are fractions (0..1) of the displayed frame. */
    fun focusAt(fx: Float, fy: Float) {
        val frame = _state.value.frame ?: return
        run {
            val camera = c().camera
            camera.changeAfArea((fx * frame.width).toInt(), (fy * frame.height).toInt())
            if (!camera.autofocus()) _state.update { it.copy(focusFailed = true) }
        }
    }

    override fun onCleared() {
        queue.remoteActive.value = false
        liveJob?.cancel()
        val camera = client?.camera
        if (_state.value.liveOn && camera != null) {
            // Best effort and must outlive this ViewModel: the mirror stays up and drains the battery otherwise.
            kotlinx.coroutines.GlobalScope.launch { runCatching { camera.endLiveView() } }
        }
    }

    fun autofocus() {
        run { if (!c().camera.autofocus()) _state.update { it.copy(focusFailed = true) } }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, focusFailed = false) }

    private fun c() = client ?: throw IllegalStateException("Not connected")

    private fun run(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, message = null, focusFailed = false) }
        action = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("Remote action failed: $e")
                _state.update { it.copy(message = errorMessage(e)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        const val HIDE_DELAY_MS = 1_500L
    }
}
