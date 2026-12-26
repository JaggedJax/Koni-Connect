package com.wswapps.koniconnect.download

import com.wswapps.koniconnect.camera.CameraConnectionManager
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.KeepAwake
import com.wswapps.koniconnect.ptp.CardBrowser
import com.wswapps.koniconnect.ptp.CardItem
import com.wswapps.koniconnect.ptp.EventCode
import com.wswapps.koniconnect.ptp.OpCode
import com.wswapps.koniconnect.ptp.PtpEvent
import com.wswapps.koniconnect.ptp.PtpIpClient
import com.wswapps.koniconnect.ptp.PtpPriority
import com.wswapps.koniconnect.ptp.PtpResponseException
import com.wswapps.koniconnect.settings.AppLog
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps sync following the camera when no gallery screen exists (the app was closed with Back, or Android
 * destroyed its activity while the service kept the session open). With the gallery open its view model does
 * this itself, so this stands down.
 *
 * It queues the new photos found at connect, photos the camera reports as it takes them, and pictures marked on
 * the camera, all through the same [DownloadQueue].
 */
class BackgroundSync(
    private val manager: CameraConnectionManager,
    private val queue: DownloadQueue,
    private val keepAwake: KeepAwake,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val galleries = MutableStateFlow(0)
    private var caughtUp = WeakReference<PtpIpClient>(null)

    fun galleryOpened() = galleries.update { it + 1 }

    fun galleryClosed() = galleries.update { maxOf(0, it - 1) }

    /** The gallery listed [c] and queued what is new, so closing it must not make the card be listed again. */
    fun markCaughtUp(c: PtpIpClient) {
        caughtUp = WeakReference(c)
    }

    init {
        // Photos taken while auto-download was off still need queuing when it comes back on, so each time
        // it goes off the card counts as not caught up.
        scope.launch { queue.prefs.autoDownloadFlow.collect { on -> if (!on) caughtUp = WeakReference(null) } }
        scope.launch {
            combine(manager.state, galleries) { s, g -> if (s is ConnectionState.Connected && g == 0) manager.client else null }
                .distinctUntilChanged()
                .collectLatest { c ->
                    if (c == null) return@collectLatest
                    // Events carry no replay, so listen from the start: a photo taken during the handover, or
                    // while the card is listed, would otherwise wait for the next connection.
                    val added = Channel<PtpEvent>(Channel.UNLIMITED)
                    coroutineScope {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            c.events.collect { if (it.code == EventCode.OBJECT_ADDED && queue.prefs.autoSyncOn) added.trySend(it) }
                        }
                        // With the app on screen the gallery's view model appears within moments and takes over.
                        delay(HANDOVER_MS)
                        follow(c, added)
                    }
                }
        }
    }

    /** Runs until the session changes; a failure (database, I/O) is logged and sync starts over for the same camera. */
    private suspend fun follow(c: PtpIpClient, added: Channel<PtpEvent>) {
        while (manager.client === c) {
            try {
                queue.attach(c.deviceInfo.serialNumber)
                coroutineScope {
                    // Camera-marked pictures follow their own setting, as in the gallery.
                    launch { pollCameraSelected(c) }
                    // Outside the switch below, so toggling it can't cancel a photo's lookup half way.
                    launch { for (ev in added) onEvent(c, ev) }
                    // New pictures and the catch-up listing only while auto-download is on, including when it is
                    // switched on after connecting.
                    queue.prefs.autoDownloadFlow.collectLatest { on ->
                        if (!on) return@collectLatest
                        catchUp(c)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("Background sync failed, restarting shortly: $e")
                delay(FOLLOW_RETRY_MS)
            }
        }
    }

    /** Lists the whole card once per connection and queues what is new; a failed listing is tried again. */
    private suspend fun catchUp(c: PtpIpClient) {
        while (caughtUp.get() !== c) {
            try {
                queue.awaitRemoteClosed()
                keepAwake.hold {
                    val (items, complete) = withContext(PtpPriority.LISTING) { listCard(c) }
                    queue.offerListing(c, items, complete)
                    val saved = queue.downloaded.value
                    queue.enqueue(items.filter { it.live && it.key !in saved && queue.prefs.acceptsAuto(it) })
                    // A listing that skipped refused objects is looked at again, so those photos aren't missed.
                    if (complete) caughtUp = WeakReference(c) else AppLog.add("Background card listing incomplete, trying again shortly")
                }
                if (caughtUp.get() !== c) delay(CATCH_UP_RETRY_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("Background card listing failed, trying again shortly: $e")
                delay(CATCH_UP_RETRY_MS)
            }
        }
    }

    /** The card's items, newest first, and whether every object was read. */
    private suspend fun listCard(c: PtpIpClient): Pair<List<CardItem>, Boolean> {
        val browser = CardBrowser(c.session)
        if (OpCode.GET_OBJECT_PROP_LIST in c.deviceInfo.operationsSupported) {
            val all = try {
                browser.listWithProps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("GetObjectPropList failed: $e")
                null
            }
            if (all != null) return newestFirst(all) to true
        }
        val live = LinkedHashMap<String, CardItem>()
        var skipped = 0
        queue.awaitRemoteClosed()
        for ((storage, handle) in browser.listHandles()) {
            queue.awaitRemoteClosed()
            val item = try {
                browser.item(storage, handle)
            } catch (e: PtpResponseException) {
                skipped++
                null
            }
            // Of identical copies (dual-slot backup), keep the lowest storage so the handle is stable.
            if (item != null && live[item.key].let { it == null || item.storageId < it.storageId }) live[item.key] = item
        }
        return newestFirst(live.values) to (skipped == 0)
    }

    private fun newestFirst(items: Collection<CardItem>) =
        items.sortedWith(compareBy<CardItem>({ !it.live }, { it.storageId })).distinctBy { it.key }
            .sortedWith(compareByDescending<CardItem> { it.captured }.thenByDescending { it.filename })

    private suspend fun onEvent(c: PtpIpClient, ev: PtpEvent) {
        if (ev.code != EventCode.OBJECT_ADDED) return
        val handle = ev.params.firstOrNull() ?: return
        try {
            val item = withContext(PtpPriority.INTERACTIVE) { CardBrowser(c.session).item(handle) } ?: return
            queue.offerListing(c, listOf(item), false)
            if (queue.prefs.autoSyncOn && queue.prefs.acceptsAuto(item) && item.key !in queue.downloaded.value) queue.enqueue(listOf(item))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.add("Card event 0x${ev.code.toString(16)} not applied: $e")
        }
    }

    /** Pictures marked "Select to send to smart device" raise no event, so look for marks now and then. */
    private suspend fun pollCameraSelected(c: PtpIpClient) {
        val resolved = HashMap<Long, CardItem>()
        val notPhotos = HashSet<Long>()
        var last: List<Long>? = null
        while (manager.client === c) {
            if (queue.prefs.cameraSelected) {
                try {
                    val handles = withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) { c.camera.getTransferList() }
                    if (handles != last) {
                        var unresolved = false
                        if (handles.isNotEmpty()) {
                            val browser = CardBrowser(c.session)
                            for (h in handles) {
                                if (h in resolved || h in notPhotos) continue
                                try {
                                    val item = withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) { browser.item(h) }
                                    if (item != null) resolved[h] = item else notPhotos += h
                                } catch (e: PtpResponseException) {
                                    // Busy or refused for now: not cached, and the next poll looks again.
                                    unresolved = true
                                }
                            }
                            queue.enqueueFromCamera(c, handles.mapNotNull { resolved[it] })
                        }
                        if (!unresolved) last = handles
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.add("Checking camera-selected photos failed: $e")
                }
            }
            delay(SELECTED_POLL_MS)
        }
    }

    private companion object {
        const val SELECTED_POLL_MS = 15_000L
        const val HANDOVER_MS = 1_500L
        const val CATCH_UP_RETRY_MS = 30_000L
        const val FOLLOW_RETRY_MS = 5_000L
    }
}
