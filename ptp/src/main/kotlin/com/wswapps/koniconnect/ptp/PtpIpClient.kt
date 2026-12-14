package com.wswapps.koniconnect.ptp

import java.security.SecureRandom
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data object Connected : ConnectionState
    data class Failed(val cause: Throwable) : ConnectionState
}

/**
 * A live camera connection over any [PtpTransport]: session, keep-alive and merged event stream.
 * Create with [connect] (Wi-Fi) or [open] (any transport); no automatic reconnects.
 */
class PtpClient private constructor(
    private val transport: PtpTransport,
    val session: PtpSession,
    val deviceInfo: DeviceInfo,
    private val keepAliveMs: Long,
) {
    val camera = NikonCamera(session)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connected)
    private val _events = MutableSharedFlow<PtpEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    /** Camera-pushed events (event socket) merged with those found by polling CheckEvent. */
    val events: Flow<PtpEvent> = _events.asSharedFlow()

    private var keepAlive: Job? = null

    private fun start() {
        scope.launch { transport.events.collect { _events.tryEmit(it) } }
        scope.launch {
            val cause = transport.closedSignal.await()
            if (_state.value == ConnectionState.Connected) {
                _state.value = if (cause != null) ConnectionState.Failed(cause) else ConnectionState.Disconnected
            }
            scope.cancel()
        }
        keepAlive = scope.launch {
            val canPoll = OpCode.NIKON_CHECK_EVENT in deviceInfo.operationsSupported
            while (true) {
                delay(keepAliveMs)
                try {
                    if (canPoll) camera.checkEvents().forEach { _events.tryEmit(it) } else camera.deviceReady(retries = 1)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Protocol-level errors (busy, bad response) mean the camera is alive; only a closed transport ends polling.
                    if (transport.closedSignal.isCompleted) return@launch
                }
            }
        }
    }

    /** Drops the transport at once, without CloseSession; [state] then reports the failure. */
    fun abort() = transport.close()

    /** CloseSession, then close the event socket, then the command socket. */
    suspend fun disconnect() {
        if (_state.value != ConnectionState.Connected) return
        _state.value = ConnectionState.Disconnected
        keepAlive?.cancel()
        withContext(NonCancellable) { closeQuietly(session, transport) }
        scope.cancel()
    }

    companion object {
        const val DEFAULT_KEEP_ALIVE_MS = 5_000L

        /** Random 16-byte GUID; generate once and persist it. */
        fun newGuid(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }

        suspend fun connect(
            guid: ByteArray,
            friendlyName: String,
            host: String = PtpIp.DEFAULT_CAMERA_HOST,
            port: Int = PtpIp.DEFAULT_PORT,
            socketFactory: SocketFactory = SocketFactory.getDefault(),
            keepAliveMs: Long = DEFAULT_KEEP_ALIVE_MS,
            timeoutMs: Int = PtpIpTransport.DEFAULT_TIMEOUT_MS,
        ): PtpClient = open(PtpIpTransport.connect(guid, friendlyName, host, port, socketFactory, timeoutMs), keepAliveMs)

        /** Opens a session on an already-connected [transport]; closes it (and the session, if opened) on failure. */
        suspend fun open(transport: PtpTransport, keepAliveMs: Long = DEFAULT_KEEP_ALIVE_MS): PtpClient {
            val session = PtpSession(transport)
            var opened = false
            try {
                session.openSession()
                opened = true
                val info = session.getDeviceInfo()
                currentCoroutineContext().ensureActive()
                return PtpClient(transport, session, info, keepAliveMs).also { it.start() }
            } catch (e: Throwable) {
                // A session left open would make the camera refuse or confuse the next connection.
                if (opened && !transport.closedSignal.isCompleted) withContext(NonCancellable) { closeQuietly(session, transport) }
                transport.close()
                throw e
            }
        }

        /** CloseSession, then close [transport]. Blocking I/O can't be cancelled, so CloseSession is time-boxed in its own job. */
        private suspend fun closeQuietly(session: PtpSession, transport: PtpTransport) {
            val closing = CoroutineScope(Dispatchers.IO).launch { runCatching { session.closeSession() } }
            val closed = withTimeoutOrNull(2_000) { closing.join() } != null
            PtpSession.logger?.invoke(if (closed) "CloseSession finished" else "CloseSession not finished after 2 s; dropping the connection")
            transport.close()
        }
    }
}

typealias PtpIpClient = PtpClient
