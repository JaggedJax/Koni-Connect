package com.wswapps.koniconnect.gallery

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wswapps.koniconnect.KoniConnectApplication
import com.wswapps.koniconnect.R
import androidx.annotation.StringRes
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.errorMessage
import com.wswapps.koniconnect.settings.AppLog
import com.wswapps.koniconnect.ptp.DevicePropCode
import com.wswapps.koniconnect.ptp.CardBrowser
import com.wswapps.koniconnect.ptp.CardItem
import com.wswapps.koniconnect.ptp.MediaKind
import com.wswapps.koniconnect.ptp.EventCode
import com.wswapps.koniconnect.ptp.OpCode
import com.wswapps.koniconnect.ptp.PtpEvent
import com.wswapps.koniconnect.ptp.PtpIpClient
import com.wswapps.koniconnect.ptp.PtpPriority
import com.wswapps.koniconnect.ptp.PtpResponseException
import com.wswapps.koniconnect.ptp.rawJpegPairs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class GalleryFilter { ALL, JPEG, RAW, VIDEO, NOT_DOWNLOADED }

data class GalleryState(
    val items: List<CardItem> = emptyList(),
    val loading: Boolean = false,
    val loaded: Int = 0,
    val total: Int = 0,
    @StringRes val error: Int? = null,
)

data class CameraStatus(val battery: Int? = null, val freeBytes: Long? = null, val freeImages: Long? = null) {
    fun summary(context: android.content.Context): String? {
        val parts = listOfNotNull(
            battery?.let { context.getString(R.string.status_battery, it) },
            freeBytes?.let {
                val space = android.text.format.Formatter.formatFileSize(context, it)
                if (freeImages != null) context.getString(R.string.status_card_images, space, freeImages)
                else context.getString(R.string.status_card, space)
            },
        )
        return parts.joinToString("  ·  ").ifEmpty { null }
    }
}

class GalleryViewModel(app: Application) : AndroidViewModel(app) {
    private val nikon = app as KoniConnectApplication
    private val manager = nikon.connectionManager
    private val db = nikon.catalog
    val queue = nikon.downloadQueue
    val cameraPrefs get() = manager.prefs
    val wifiNameUnknown get() = manager.wifiNameUnknown

    suspend fun rememberWifiName() = manager.rememberWifiName()
    private val _state = MutableStateFlow(GalleryState())
    private val _status = MutableStateFlow(CameraStatus())
    private var statusClient: PtpIpClient? = null
    private var loadedGeneration = -1
    private var job: Job? = null
    private var client: PtpIpClient? = null
    private var thumbs: ThumbnailStore? = null
    private var thumbsSerial: String? = null
    private var previews: PreviewLoader? = null

    /** Set when the card changed while a listing was running, or an event updated the list in place. */
    private var eventsDuringLoad = false
    private var eventsApplied = false
    private var refusalLoggedFor: PtpIpClient? = null

    // Camera-selected handles last seen on [selectionClient], and what each resolved to (null = not a photo).
    private var selectionClient: PtpIpClient? = null
    private var selectionHandles: List<Long>? = null
    private val selectionItems = HashMap<Long, CardItem?>()
    private var selectionBusy = false

    init {
        // While this exists it follows the card itself; otherwise BackgroundSync does.
        nikon.backgroundSync.galleryOpened()
        // Keep the queue and auto-download moving without the gallery on screen, and follow card events.
        viewModelScope.launch {
            manager.state.collectLatest { st ->
                val c = manager.client
                if (st !is ConnectionState.Connected || c == null) return@collectLatest
                queue.attach(c.deviceInfo.serialNumber)
                if (c !== client) {
                    if (queue.hasPending() || queue.prefs.autoSyncOn) load()
                    else viewModelScope.launch { fetchCameraSelected(c) }
                }
                c.events.collect { handleEvent(c, it) }
            }
        }
        // Switching auto-download on after connecting queues what is already new on the card.
        viewModelScope.launch {
            queue.prefs.autoDownloadFlow.drop(1).collect { on ->
                val c = manager.client
                if (on && c != null && !_state.value.loading) {
                    queue.enqueue(newItems(auto = true))
                    // Only a listing of this session that worked covers the card; otherwise background sync lists it.
                    if (c === client && _state.value.error == null) nikon.backgroundSync.markCaughtUp(c)
                }
            }
        }
        // Reload once a delete-after-download run finishes so removed files leave the grid.
        viewModelScope.launch {
            var reloaded = queue.state.value.deleted
            queue.state.collect { s ->
                if (!s.active && s.deleted != reloaded) {
                    reloaded = s.deleted
                    load()
                }
            }
        }
    }

    val state: StateFlow<GalleryState> = _state.asStateFlow()
    val status: StateFlow<CameraStatus> = _status.asStateFlow()

    /** Refreshes battery and card space until cancelled or the connection changes. Run while the gallery is visible. */
    suspend fun pollStatus() {
        val c = manager.client ?: return
        if (statusClient !== c) { statusClient = c; _status.value = CameraStatus() }
        while (manager.client === c) {
            try {
                _status.value = readStatus(c)
                // Marks made while connected may raise no event (verify), so look again here.
                if (!_state.value.loading) fetchCameraSelected(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Informational only; keep the last known values.
            }
            delay(STATUS_INTERVAL_MS)
        }
    }

    private suspend fun readStatus(c: PtpIpClient): CameraStatus {
        val battery = if (DevicePropCode.BATTERY_LEVEL in c.deviceInfo.propertiesSupported) {
            runCatching { (c.session.getPropDesc(DevicePropCode.BATTERY_LEVEL).currentValue as? Number)?.toInt() }.getOrNull()
        } else null
        // Low 16 bits of 0 mean an empty slot; 0xFFFFFFFF / -1 mean the camera doesn't report the value.
        val infos = c.session.getStorageIds().filter { it and 0xFFFF != 0L }
            .mapNotNull { id -> runCatching { c.session.getStorageInfo(id) }.getOrNull() }
        val bytes = infos.map { it.freeSpace }.filter { it >= 0 }
        val images = infos.map { it.freeImages }.filter { it != 0xFFFFFFFFL }
        return CameraStatus(
            battery,
            bytes.takeIf { it.isNotEmpty() }?.sum(),
            images.takeIf { it.isNotEmpty() && it.size == infos.size }?.sum(),
        )
    }

    /** Loads the listing unless it is already loaded for this connection and [generation]. */
    fun ensureLoaded(generation: Int) {
        // A return from Remote only re-reads the card if no event already added the new shots.
        val reload = manager.client !== client || _state.value.error != null || (generation != loadedGeneration && !eventsApplied)
        loadedGeneration = generation
        if (reload) load()
    }

    /** (Re)loads the card listing for the current connection. */
    fun load() {
        val c = manager.client ?: return
        job?.cancel()
        client = c
        val serial = c.deviceInfo.serialNumber
        if (thumbsSerial != serial) {
            thumbsSerial = serial
            thumbs = ThumbnailStore(
                getApplication<Application>().cacheDir, serial,
                fetch = { (manager.client ?: throw IllegalStateException("Camera disconnected")).session.getThumb(it.handle) },
                fetchOrientation = { item ->
                    runCatching {
                        val head = (manager.client ?: throw IllegalStateException("Camera disconnected")).session
                            .getPartialObject(item.handle, 0, minOf(128 * 1024L, item.size))
                        android.media.ExifInterface(head.inputStream())
                            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
                    }.getOrNull()
                },
            )
        }
        previews = PreviewLoader(c.camera, c.session) { it in c.deviceInfo.operationsSupported }
        eventsApplied = false
        eventsDuringLoad = false
        job = viewModelScope.launch {
            // Listing the card can hold the camera for many seconds.
            queue.awaitRemoteClosed()
            nikon.keepAwake.hold {
                queue.attach(serial)
                val cached = withContext(Dispatchers.IO) { db.load(serial) }
                _state.value = GalleryState(items = sorted(cached), loading = true)
                try {
                    fetchCameraSelected(c)
                    withContext(PtpPriority.LISTING) { list(c, serial, cached) }
                    if (queue.prefs.autoSyncOn) {
                        queue.enqueue(newItems(auto = true))
                        nikon.backgroundSync.markCaughtUp(c)
                    }
                    if (eventsDuringLoad) { eventsDuringLoad = false; load() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.add("Card listing failed: $e")
                    _state.update { it.copy(loading = false, error = errorMessage(e)) }
                }
            }
        }
    }

    /**
     * Queues the pictures marked on the camera ("Select to send to smart device") ahead of everything else.
     * Only a changed set of marks is resolved and handed to the queue.
     */
    private suspend fun fetchCameraSelected(c: PtpIpClient) {
        if (!queue.prefs.cameraSelected) { selectionHandles = null; return }
        if (manager.client !== c || selectionBusy) return
        selectionBusy = true
        try {
            if (selectionClient !== c) { selectionClient = c; selectionHandles = null; selectionItems.clear() }
            val handles = withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) { c.camera.getTransferList() }
            c.camera.transferListRefused?.let { code ->
                if (refusalLoggedFor !== c) {
                    refusalLoggedFor = c
                    AppLog.add(
                        "GetTransferList refused: 0x%04X (listed as supported: %s)"
                            .format(code, OpCode.NIKON_GET_TRANSFER_LIST in c.deviceInfo.operationsSupported),
                    )
                }
            }
            if (handles == selectionHandles) return
            if (handles.isEmpty()) { selectionHandles = handles; return }
            val browser = CardBrowser(c.session)
            for (h in handles) {
                if (h in selectionItems) continue
                selectionItems[h] = try {
                    withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) { browser.item(h) }
                } catch (e: PtpResponseException) {
                    AppLog.add("Skipping camera-selected object 0x${h.toString(16)}: $e")
                    null
                }
            }
            val items = handles.mapNotNull { selectionItems[it] }
            AppLog.add("Camera has ${handles.size} selected for sending, ${items.size} usable")
            queue.enqueueFromCamera(c, items)
            selectionHandles = handles
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.add("Checking camera-selected photos failed: $e")
        } finally {
            selectionBusy = false
        }
    }

    private suspend fun list(c: PtpIpClient, serial: String, cached: List<CardItem>) {
        val browser = CardBrowser(c.session)
        // One transaction for the whole card where the camera supports it; otherwise page through the objects.
        if (OpCode.GET_OBJECT_PROP_LIST in c.deviceInfo.operationsSupported) {
            val all = try {
                browser.listWithProps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("GetObjectPropList failed: $e")
                null
            }
            if (all != null) {
                val list = sorted(all)
                _state.value = GalleryState(items = list, total = list.size, loaded = list.size)
                queue.offerListing(c, list, true)
                withContext(Dispatchers.IO) { db.replace(serial, list) }
                return
            }
            AppLog.add("GetObjectPropList not usable, listing object by object")
        }
        queue.awaitRemoteClosed()
        val handles = browser.listHandles()
        _state.update { it.copy(total = handles.size) }
        val live = LinkedHashMap<String, CardItem>()
        val page = ArrayList<CardItem>()
        var skipped = 0
        for ((i, pair) in handles.withIndex()) {
            queue.awaitRemoteClosed()
            // A refused object (still busy after retries, bad handle) is skipped; a dead link aborts the listing.
            val item = try {
                browser.item(pair.first, pair.second)
            } catch (e: PtpResponseException) {
                skipped++
                AppLog.add("Skipping object 0x${pair.second.toString(16)}: $e")
                null
            }
            // Of identical copies (dual-slot backup), keep the lowest storage so the handle is stable across listings.
            if (item != null && live[item.key].let { it == null || item.storageId < it.storageId }) { live[item.key] = item; page += item }
            if (i % PAGE == PAGE - 1 || i == handles.lastIndex) {
                publish(cached, live, i + 1, handles.size)
                val batch = page.toList()
                page.clear()
                if (batch.isNotEmpty()) {
                    queue.offerListing(c, batch, false)
                    withContext(Dispatchers.IO) { db.merge(serial, batch) }
                }
            }
        }
        val finalList = sorted(live.values)
        _state.value = GalleryState(items = finalList, total = handles.size, loaded = handles.size)
        // A queued file missing from a complete listing is gone; skipped objects may still be on the card.
        queue.offerListing(c, emptyList(), skipped == 0)
        // Only prune the cache when every object was read.
        if (skipped == 0) withContext(Dispatchers.IO) { db.replace(serial, finalList) }
    }

    private suspend fun handleEvent(c: PtpIpClient, ev: PtpEvent) {
        if (client !== c) return
        try {
            when (ev.code) {
                EventCode.OBJECT_ADDED -> ev.params.firstOrNull()?.let { addObject(c, it) }
                EventCode.OBJECT_REMOVED -> ev.params.firstOrNull()?.let { removeObject(c, it) }
                EventCode.STORE_ADDED, EventCode.STORE_REMOVED -> load()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.add("Card event 0x${ev.code.toString(16)} not applied: $e")
        }
    }

    private suspend fun addObject(c: PtpIpClient, handle: Long) {
        if (_state.value.loading) { eventsDuringLoad = true; return }
        val item = withContext(PtpPriority.INTERACTIVE) { CardBrowser(c.session).item(handle) } ?: return
        _state.update { s -> s.copy(items = sorted(s.items.filter { it.key != item.key } + item)) }
        eventsApplied = true
        queue.offerListing(c, listOf(item), false)
        withContext(Dispatchers.IO) { db.merge(c.deviceInfo.serialNumber, listOf(item)) }
        if (queue.prefs.autoSyncOn && queue.prefs.acceptsAuto(item) && item.key !in queue.downloaded.value) queue.enqueue(listOf(item))
    }

    private suspend fun removeObject(c: PtpIpClient, handle: Long) {
        if (_state.value.loading) { eventsDuringLoad = true; return }
        val gone = _state.value.items.firstOrNull { it.live && it.handle == handle } ?: return
        _state.update { s -> s.copy(items = s.items.filter { it !== gone }) }
        eventsApplied = true
        withContext(Dispatchers.IO) { db.remove(c.deviceInfo.serialNumber, gone) }
    }

    private fun publish(cached: List<CardItem>, live: Map<String, CardItem>, done: Int, total: Int) {
        val stale = cached.filter { it.key !in live }
        _state.update { it.copy(items = sorted(live.values + stale), loaded = done, total = total) }
    }

    /**
     * Newest first, one entry per key: a backup copy in the second card slot has the same key and would crash the grid.
     * The copy kept is the live one on the lowest storage, so it does not change between listings.
     */
    private fun sorted(items: Collection<CardItem>) =
        items.sortedWith(compareBy<CardItem>({ !it.live }, { it.storageId })).distinctBy { it.key }.sortedWith(compareByDescending<CardItem> { it.captured }.thenByDescending { it.filename })

    suspend fun thumbnail(item: CardItem): Bitmap? = try {
        withContext(Dispatchers.IO + PtpPriority.THUMBNAIL) { thumbs?.get(item) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    suspend fun preview(item: CardItem): Preview? = try {
        if (item.live) previews?.load(item) else null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Queues the selected items. [front] is for a single file the user is waiting on (preview). */
    fun download(keys: Collection<String>, front: Boolean = false) {
        val chosen = _state.value.items.filter { it.key in keys }
        queue.enqueue(chosen, front = front, bulk = !front)
    }

    /** Live items not saved yet that match the file-type option. */
    fun newItems(saved: Set<String> = queue.downloaded.value, auto: Boolean = false): List<CardItem> =
        _state.value.items.filter {
            it.live && it.key !in saved && (if (auto) queue.prefs.acceptsAuto(it) else queue.prefs.accepts(it))
        }

    fun downloadNew() = queue.enqueue(newItems())

    /** Decodes the saved copy of an item to at most [maxDim] pixels, for zooming past the camera preview. */
    suspend fun decodeSaved(item: CardItem, maxDim: Int): Bitmap? {
        val uri = queue.uriOf(item.key) ?: return null
        return withContext(Dispatchers.IO) { decodeBitmap(getApplication<Application>().contentResolver, uri, maxDim) }
    }

    suspend fun saveForShare(item: CardItem) = queue.ensureDownloaded(item)

    override fun onCleared() {
        job?.cancel()
        nikon.backgroundSync.galleryClosed()
    }

    private companion object {
        const val PAGE = 24
        const val STATUS_INTERVAL_MS = 30_000L
    }
}

fun List<CardItem>.filtered(f: GalleryFilter, downloaded: Set<String> = emptySet()) = when (f) {
    GalleryFilter.NOT_DOWNLOADED -> filter { it.key !in downloaded }
    GalleryFilter.ALL -> this
    GalleryFilter.JPEG -> filter { it.kind == MediaKind.JPEG }
    GalleryFilter.RAW -> filter { it.kind == MediaKind.RAW }
    GalleryFilter.VIDEO -> filter { it.kind == MediaKind.VIDEO }
}

/**
 * What the grid shows: [shown] items, and for each JPEG that stands for a RAW+JPEG pair its hidden RAW ([raws]).
 * [accepts] is the download file-type option, which decides what "saved" means for a pair.
 */
class GridItems(val shown: List<CardItem>, val raws: Map<String, CardItem>, private val accepts: (CardItem) -> Boolean = { true }) {
    /** A pair is saved once every half the file-type option picks up is; other items when they are. */
    fun isSaved(item: CardItem, downloaded: Set<String>): Boolean {
        val raw = raws[item.key] ?: return item.key in downloaded
        return listOf(item, raw).filter(accepts).all { it.key in downloaded }
    }
}

/** Like [filtered], but under All and New a RAW+JPEG pair is one entry. */
fun List<CardItem>.grouped(f: GalleryFilter, downloaded: Set<String> = emptySet(), accepts: (CardItem) -> Boolean = { true }): GridItems {
    if (f != GalleryFilter.ALL && f != GalleryFilter.NOT_DOWNLOADED) return GridItems(filtered(f, downloaded), emptyMap(), accepts)
    val pairs = rawJpegPairs(this)
    val hidden = pairs.values.mapTo(HashSet()) { it.key }
    val entries = filter { it.key !in hidden }
    val grid = GridItems(entries, pairs, accepts)
    return if (f == GalleryFilter.ALL) grid else GridItems(entries.filter { !grid.isSaved(it, downloaded) }, pairs, accepts)
}
