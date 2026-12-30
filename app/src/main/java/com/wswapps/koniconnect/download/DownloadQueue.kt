package com.wswapps.koniconnect.download

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import androidx.annotation.StringRes
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.CameraConnectionManager
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.KeepAwake
import com.wswapps.koniconnect.camera.errorMessage
import com.wswapps.koniconnect.gallery.CatalogDb
import com.wswapps.koniconnect.gallery.QUEUE_FAILED
import com.wswapps.koniconnect.gallery.QUEUE_PENDING
import com.wswapps.koniconnect.gallery.QueueRecord
import com.wswapps.koniconnect.ptp.CardItem
import com.wswapps.koniconnect.ptp.ObjectDownloader
import com.wswapps.koniconnect.ptp.PtpPriority
import com.wswapps.koniconnect.ptp.PtpResponseException
import com.wswapps.koniconnect.settings.AppLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class DownloadState(
    val active: Boolean = false,
    val current: String? = null,
    val currentKey: String? = null,
    val done: Long = 0,
    val total: Long = 0,
    /** Files waiting, not counting the one in progress. */
    val queued: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
    val deleted: Int = 0,
    /** Files that gave up after their retries and are waiting for a manual retry. */
    val failedFiles: Int = 0,
    /** Bytes of the files still to come (including the current one). */
    val bytesPending: Long = 0,
    /** Files still to come (including the current one) that were selected on the camera. */
    val fromCamera: Int = 0,
    /** Files are waiting but nothing is transferring (camera away, or stopped on an error). */
    val paused: Boolean = false,
    /** URI of the file saved last, for the notification's Open action. */
    val lastSaved: String? = null,
    /** Files transferred since the app started (not reset between runs), and when the last one finished. */
    val savedTotal: Int = 0,
    val lastSavedAt: Long = 0,
    @StringRes val error: Int? = null,
)

enum class RowStatus { PENDING, ACTIVE, FAILED }

data class QueueRow(val key: String, val filename: String, val size: Long, val status: RowStatus, val attempts: Int, val error: String?)

private class StorageFullException : IOException("No space left on device")

/**
 * Sequential, persistent download queue; one PTP session means one transfer at a time.
 * Entries survive disconnects and restarts: they are stored in [CatalogDb] and matched to the camera's
 * current handles by key (name + size + date) after each card listing.
 */
class DownloadQueue(
    private val app: Application,
    private val manager: CameraConnectionManager,
    private val db: CatalogDb,
    val prefs: DownloadPrefs,
    private val keepAwake: KeepAwake,
) {
    /**
     * [fromBulk] tasks came from a bulk/selection download and may delete from the card afterwards; share and
     * preview downloads never do. [fromCamera] tasks were marked on the camera: the camera is told when they start
     * and finish, which clears the mark. A task with a [result] is awaited by someone and is not persisted or retried.
     */
    private class Task(
        val key: String,
        val filename: String,
        val size: Long,
        val fromBulk: Boolean,
        var fromCamera: Boolean = false,
        var attempts: Int = 0,
        var lastError: String? = null,
        var failed: Boolean = false,
        var result: CompletableDeferred<Uri>? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val saver = MediaSaver(app) { prefs.folder }
    private val tasks = ArrayList<Task>()
    private var worker: Job? = null
    private var serial: String? = null
    private var activeKey: String? = null
    private var stopped = false
    private val uris = HashMap<String, String>()

    // Per connection: camera-selected files the user cancelled, and saved ones whose mark End was sent for.
    private val declined = HashSet<String>()
    private val endSent = HashSet<String>()

    // Camera objects the queue can fetch right now, offered by the card listing.
    private val live = HashMap<String, CardItem>()
    private var liveClient: Any? = null
    private var listingCompleteFor: Any? = null
    private val liveVersion = MutableStateFlow(0)

    private val _state = MutableStateFlow(DownloadState())
    private val _rows = MutableStateFlow<List<QueueRow>>(emptyList())
    private val _downloaded = MutableStateFlow<Set<String>>(emptySet())

    val state: StateFlow<DownloadState> = _state.asStateFlow()

    /** Pending, active and failed files, in transfer order. */
    val rows: StateFlow<List<QueueRow>> = _rows.asStateFlow()

    /** Keys of items already saved for the attached camera. */
    val downloaded: StateFlow<Set<String>> = _downloaded.asStateFlow()

    /** Set while the Remote screen is visible; transfers and card listings pause at the next operation until it closes. */
    val remoteActive = MutableStateFlow(false)

    init {
        scope.launch {
            manager.state.collect {
                when (it) {
                    is ConnectionState.Idle, is ConnectionState.Disconnected -> pauseForDisconnect()
                    is ConnectionState.Connected -> resume()
                    else -> Unit
                }
            }
        }
    }

    suspend fun attach(serial: String) {
        if (this.serial == serial) return
        val (saved, records) = withContext(Dispatchers.IO) { prunePartials(); db.downloads(serial) to db.queue(serial) }
        this.serial = serial
        uris.clear(); uris.putAll(saved)
        _downloaded.value = saved.keys
        tasks.removeAll { it.result == null }
        for (r in records) {
            if (r.key in saved || tasks.any { t -> t.key == r.key }) continue
            tasks += Task(
                r.key, r.key.substringBefore('|'), r.key.substringAfter('|').substringBefore('|').toLongOrNull() ?: 0,
                r.fromBulk, r.fromCamera, r.attempts, r.lastError, r.state == QUEUE_FAILED,
            )
        }
        publish()
    }

    fun uriOf(key: String): Uri? = uris[key]?.let(Uri::parse)

    /** True if files are waiting for the camera. */
    fun hasPending() = tasks.any { !it.failed }

    /**
     * Tells the queue which objects are on the camera now. [complete] means [items] is the whole card, so a
     * queued file missing from it is gone and is marked failed rather than waited for.
     */
    fun offerListing(client: Any, items: List<CardItem>, complete: Boolean) {
        adopt(client)
        for (i in items) if (i.live) live[i.key] = i
        if (complete) listingCompleteFor = client
        liveVersion.update { it + 1 }
        resume()
    }

    private fun adopt(client: Any) {
        if (client !== liveClient) { live.clear(); liveClient = client; listingCompleteFor = null }
    }

    /** Queues [items] that are live on the card and not saved yet; [front] puts them ahead of the rest. */
    fun enqueue(items: List<CardItem>, front: Boolean = false, bulk: Boolean = true) {
        var changed = false
        var at = 0
        for (item in items) {
            if (!item.live || item.key in _downloaded.value) continue
            live[item.key] = item
            val existing = tasks.firstOrNull { it.key == item.key }
            if (existing != null) {
                if (existing.failed) { existing.failed = false; existing.attempts = 0; existing.lastError = null; persist(existing); changed = true }
                if (front) { tasks.remove(existing); tasks.add(at++, existing); changed = true }
                continue
            }
            val task = Task(item.key, item.filename, item.size, bulk)
            if (front) tasks.add(at++, task) else tasks += task
            persist(task)
            changed = true
        }
        if (!changed) return
        _state.update { it.copy(error = null) }
        publish()
        start()
    }

    /**
     * Queues pictures marked on the camera ahead of other files, whatever the file-type option, and never deletes
     * them afterwards. Files already queued (failed ones too) and ones cancelled on this connection are left alone,
     * so repeated checks change nothing. Ones already saved only get their mark cleared, once per connection.
     */
    fun enqueueFromCamera(client: Any, items: List<CardItem>) {
        adopt(client)
        var added = false
        // Behind any file someone is waiting on (preview, share).
        var at = tasks.indexOfFirst { it.result == null }.let { if (it < 0) tasks.size else it }
        for (item in items) {
            if (!item.live) continue
            live[item.key] = item
            if (item.key in _downloaded.value) {
                if (endSent.add(item.key)) scope.launch { notifyCamera(item, start = false) }
                continue
            }
            if (item.key in declined) continue
            val existing = tasks.firstOrNull { it.key == item.key }
            if (existing != null) {
                if (existing.fromCamera || existing.failed) continue
                existing.fromCamera = true
                if (existing.result == null) {
                    if (tasks.indexOf(existing) < at) at--
                    tasks.remove(existing); tasks.add(at++, existing)
                }
                persist(existing)
                added = true
                continue
            }
            val task = Task(item.key, item.filename, item.size, fromBulk = false, fromCamera = true)
            tasks.add(at++, task)
            persist(task)
            added = true
        }
        liveVersion.update { it + 1 }
        if (!added) return
        _state.update { it.copy(error = null) }
        publish()
        start()
    }

    /** Drops queued camera-selected files once the setting is off; files also queued from the phone stay. */
    private fun dropCameraSelected() {
        for (t in tasks.toList()) {
            if (!t.fromCamera || t.key == activeKey || t.result != null) continue
            if (t.fromBulk) { t.fromCamera = false; persist(t) } else remove(t)
        }
        publish()
    }

    /** Saves [item] (jumping the queue) and returns its URI; reuses an earlier save. */
    suspend fun ensureDownloaded(item: CardItem): Uri {
        uris[item.key]?.let { return Uri.parse(it) }
        val result = tasks.firstOrNull { it.key == item.key }?.result ?: CompletableDeferred<Uri>()
        live[item.key] = item
        val existing = tasks.firstOrNull { it.key == item.key }
        if (existing != null) {
            tasks.remove(existing); tasks.add(0, existing)
            existing.result = result; existing.failed = false
        } else {
            tasks.add(0, Task(item.key, item.filename, item.size, false, result = result))
        }
        _state.update { it.copy(error = null) }
        publish()
        start()
        return result.await()
    }

    /** Re-queues every failed file (or just [key]). */
    fun retryFailed(key: String? = null) {
        var any = false
        for (t in tasks) if (t.failed && (key == null || t.key == key)) {
            t.failed = false; t.attempts = 0; t.lastError = null; persist(t); any = true
        }
        if (!any) return
        _state.update { it.copy(error = null) }
        publish()
        start()
    }

    /** Forgets the failed files. */
    fun clearFailed() {
        tasks.filter { it.failed }.forEach { remove(it) }
        publish()
    }

    /** Drops one file from the queue; stops it mid-transfer if it is the current one. */
    fun cancel(key: String) {
        val t = tasks.firstOrNull { it.key == key } ?: return
        if (t.fromCamera) declined += key
        remove(t)
        t.result?.cancel()
        if (activeKey == key) worker?.cancel()
        publish()
        resume()
    }

    /** Drops everything waiting and stops the current file; used by the Cancel buttons. */
    fun cancelDownloads() {
        tasks.filter { !it.failed }.forEach { if (it.fromCamera) declined += it.key; remove(it); it.result?.cancel() }
        worker?.cancel()
        _state.update { it.copy(error = R.string.err_download_canceled) }
        publish()
    }

    private fun resume() { if (hasPending()) start() }

    private fun pauseForDisconnect() {
        worker?.cancel()
        live.clear(); liveClient = null; listingCompleteFor = null
        declined.clear(); endSent.clear()
        tasks.filter { it.result != null }.forEach { remove(it); it.result?.completeExceptionally(IllegalStateException("Camera disconnected")) }
        publish()
    }

    private fun start() {
        val prev = worker
        if (prev?.isActive == true) return
        worker = scope.launch {
            prev?.join() // a cancelled worker must finish before a new one starts
            stopped = false
            _state.update { it.copy(active = true, completed = 0, failed = 0) }
            try {
                keepAwake.hold {
                    while (!stopped) {
                        if (!awaitConnection()) break
                        awaitRemoteClosed()
                        val task = nextTask() ?: break
                        process(task)
                    }
                }
            } finally {
                flushSkipped()
                activeKey = null
                _state.update { it.copy(active = false, current = null, currentKey = null, done = 0, total = 0) }
                publish()
            }
        }
    }

    suspend fun awaitRemoteClosed() { remoteActive.first { !it } }

    /** Waits out a reconnect; false if the connection was given up. */
    private suspend fun awaitConnection(): Boolean =
        manager.state.first { it is ConnectionState.Connected || it is ConnectionState.Idle || it is ConnectionState.Disconnected } is ConnectionState.Connected

    /** The first waiting file the camera currently has; waits for the listing, then fails what is missing. Null = nothing to do. */
    private suspend fun nextTask(): Task? {
        while (true) {
            if (!prefs.cameraSelected && tasks.any { it.fromCamera }) dropCameraSelected()
            val waiting = tasks.filter { !it.failed }
            if (waiting.isEmpty()) return null
            waiting.firstOrNull { it.key in live }?.let { return it }
            val client = manager.client ?: return null
            if (listingCompleteFor === client) {
                waiting.forEach { fail(it, app.getString(R.string.err_not_on_card)) }
                return null
            }
            // Not listed yet: wait for the next listing page, or give up after a minute and stay paused.
            val seen = liveVersion.value
            withTimeoutOrNull(LISTING_WAIT_MS) {
                combine(liveVersion, manager.state) { v, s -> v != seen || s !is ConnectionState.Connected }.first { it }
            } ?: return null
            if (manager.state.value !is ConnectionState.Connected) return null
        }
    }

    /** True if [e] was caused by a link drop that the manager is recovering from. */
    private suspend fun droppedDuringReconnect(e: Exception): Boolean {
        if (e !is IOException || errorMessage(e) == R.string.err_storage_full) return false
        val st = withTimeoutOrNull(2_000) { manager.state.first { it !is ConnectionState.Connected } }
        return st is ConnectionState.Reconnecting
    }

    private var skippedSaved = 0

    private fun flushSkipped() {
        if (skippedSaved > 0) AppLog.add("Skipped $skippedSaved already-saved files")
        skippedSaved = 0
    }

    private suspend fun process(job: Task) {
        val item = live[job.key] ?: return
        uris[job.key]?.let {
            if (job.fromCamera) notifyCamera(item, start = false)
            complete(job, Uri.parse(it))
            return
        }
        activeKey = job.key
        _state.update { it.copy(current = item.filename, currentKey = item.key, done = 0, total = item.size) }
        publish()
        val client = manager.client
        try {
            if (client == null) throw IllegalStateException("Camera disconnected")
            val serial = client.deviceInfo.serialNumber
            attach(serial)
            if (item.size > 0) {
                val existing = withContext(Dispatchers.IO) { saver.findExisting(item) }
                if (existing != null) {
                    skippedSaved++
                    finishSaved(job, item, serial, existing, skipped = true)
                    return
                }
            }
            flushSkipped()
            AppLog.add("Download start: ${item.filename} (${item.size} bytes)")
            val priority = if (job.fromBulk || job.fromCamera) PtpPriority.DOWNLOAD else PtpPriority.THUMBNAIL
            val uri = withContext(Dispatchers.IO + priority) {
                // Handles change between sessions: confirm this one is still the same file.
                val info = try {
                    client.session.getObjectInfo(item.handle)
                } catch (e: PtpResponseException) {
                    null
                }
                if (info == null || info.filename != item.filename || info.compressedSize != item.size) return@withContext null
                if (job.fromCamera) notifyCamera(item, start = true)
                val part = partialFile(serial, item)
                // Bytes already on disk from an interrupted attempt are kept and continued.
                var have = if (part.exists()) part.length() else 0L
                if (have > item.size || item.size <= 0) { part.delete(); have = 0 }
                requireSpace(item, have)
                FileOutputStream(part, true).use { out ->
                    if (have < item.size || item.size <= 0) {
                        _state.update { it.copy(done = have, total = item.size) }
                        ObjectDownloader(client.session, chunked = !manager.isUsb, gate = ::awaitRemoteClosed).download(item.handle, item.size, out, have) { d, t ->
                            _state.update { it.copy(done = d, total = t) }
                        }
                    }
                }
                if (item.size > 0 && part.length() != item.size) {
                    part.delete()
                    throw IOException("Incomplete download of ${item.filename}")
                }
                val media = saver.open(item)
                try {
                    part.inputStream().use { it.copyTo(media.out) }
                    media.commit()
                } catch (e: Throwable) {
                    media.abort()
                    throw e
                }.also { part.delete() }
            }
            if (uri == null) { stale(job, client); return }
            AppLog.add("Download finished: ${item.filename} (${item.size} bytes)")
            finishSaved(job, item, serial, uri, skipped = false)
        } catch (e: CancellationException) {
            if (tasks.none { it === job }) job.result?.cancel()
            throw e
        } catch (e: Exception) {
            // A different client means the link dropped and came back while the transfer was paused.
            if (manager.client !== client || droppedDuringReconnect(e) || manager.state.value !is ConnectionState.Connected) {
                AppLog.add("Download paused by connection loss: ${item.filename}: $e")
                return
            }
            if (e is StorageFullException || errorMessage(e) == R.string.err_storage_full) {
                AppLog.add("Download stopped, phone storage full: ${item.filename}")
                _state.update { it.copy(error = R.string.err_storage_full) }
                stopped = true
                return
            }
            onFailure(job, item, e)
        } finally {
            if (activeKey == job.key) activeKey = null
        }
    }

    private suspend fun finishSaved(job: Task, item: CardItem, serial: String, uri: Uri, skipped: Boolean) {
        withContext(Dispatchers.IO) { db.markDownloaded(serial, item.key, uri.toString()) }
        val savedSize = if (skipped) -1L else withContext(Dispatchers.IO) { saver.sizeOf(uri) }
        uris[item.key] = uri.toString()
        _downloaded.update { it + item.key }
        _state.update {
            it.copy(
                completed = it.completed + 1, lastSaved = uri.toString(),
                savedTotal = it.savedTotal + if (skipped) 0 else 1,
                lastSavedAt = if (skipped) it.lastSavedAt else System.currentTimeMillis(),
            )
        }
        complete(job, uri)
        if (job.fromCamera) notifyCamera(item, start = false)
        if (prefs.deleteAfter && job.fromBulk && !job.fromCamera && !skipped) {
            if (savedSize == item.size) deleteFromCamera(item)
            else AppLog.add("Not deleting ${item.filename}: saved $savedSize bytes, camera has ${item.size}")
        }
    }

    /** One more failed attempt: retry after a delay, or give up after [MAX_ATTEMPTS]. */
    private suspend fun onFailure(job: Task, item: CardItem, e: Exception) {
        AppLog.add("Download failed: ${item.filename} (${_state.value.done} of ${item.size} bytes): $e")
        job.attempts++
        val message = app.getString(errorMessage(e))
        if (job.result == null && job.attempts < MAX_ATTEMPTS) {
            job.lastError = message
            persist(job)
            publish()
            delay(RETRY_DELAYS_MS[job.attempts - 1])
            return
        }
        fail(job, message)
        _state.update { it.copy(error = errorMessage(e)) }
        job.result?.completeExceptionally(e)
    }

    /** The handle no longer matches: forget it and wait for a fresh listing, unless that listing is already complete. */
    private fun stale(job: Task, client: Any) {
        live.remove(job.key)
        AppLog.add("Object ${job.filename} changed or moved on the camera")
        if (listingCompleteFor === client) {
            fail(job, app.getString(R.string.err_not_on_card))
            job.result?.completeExceptionally(IOException("Object ${job.filename} is no longer on the camera"))
        }
    }

    private fun fail(job: Task, message: String) {
        job.failed = true
        job.lastError = message
        persist(job)
        _state.update { it.copy(failed = it.failed + 1) }
        publish()
    }

    private fun complete(job: Task, uri: Uri) {
        remove(job)
        job.result?.complete(uri)
        publish()
    }

    private fun remove(job: Task) {
        tasks.remove(job)
        val s = serial ?: return
        dbScope.launch { db.removeQueued(s, job.key) }
    }

    private fun persist(job: Task) {
        val s = serial ?: return
        if (job.result != null) return
        val rec = QueueRecord(job.key, if (job.failed) QUEUE_FAILED else QUEUE_PENDING, job.attempts, job.lastError, job.fromBulk, job.fromCamera)
        dbScope.launch { db.saveQueued(s, rec) }
    }

    private fun publish() {
        val waiting = tasks.filter { !it.failed }
        val activeNow = activeKey?.takeIf { k -> tasks.any { it.key == k } }
        _rows.value = tasks.map {
            QueueRow(
                it.key, it.filename, it.size,
                when { it.failed -> RowStatus.FAILED; it.key == activeNow -> RowStatus.ACTIVE; else -> RowStatus.PENDING },
                it.attempts, it.lastError,
            )
        }
        _state.update {
            it.copy(
                queued = waiting.size - (if (activeNow != null) 1 else 0),
                failedFiles = tasks.count { t -> t.failed },
                bytesPending = waiting.sumOf { t -> t.size },
                fromCamera = waiting.count { t -> t.fromCamera },
                paused = worker?.isActive != true && waiting.isNotEmpty(),
            )
        }
    }

    /** Needs the rest of the file for the `.part` plus a full copy for MediaStore. */
    private fun requireSpace(item: CardItem, have: Long) {
        val need = (item.size - have) + item.size
        val free = minOf(
            StatFs(app.filesDir.path).availableBytes,
            runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE),
        )
        if (item.size > 0 && free < need) throw StorageFullException()
    }

    private fun partialFile(serial: String, item: CardItem): File {
        val dir = File(app.filesDir, "partial").apply { mkdirs() }
        return File(dir, (serial + "_" + item.key).replace(Regex("[^A-Za-z0-9._-]"), "_") + ".part")
    }

    /** Drops partial files for cards or photos that were never retried. */
    private fun prunePartials() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        File(app.filesDir, "partial").listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    /** Start (0x9409) or End (0x940A, clears the mark) for a camera-selected file; a failure never fails the download. */
    private suspend fun notifyCamera(item: CardItem, start: Boolean) {
        val camera = manager.client?.camera ?: return
        try {
            withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) {
                if (start) camera.notifyAcquisitionStart(item.handle) else camera.notifyAcquisitionEnd(item.handle)
            }
            if (!start) AppLog.add("Cleared camera selection: ${item.filename}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.add("Acquisition ${if (start) "start" else "end"} not accepted for ${item.filename}: $e")
        }
    }

    private suspend fun deleteFromCamera(item: CardItem) {
        val session = manager.client?.session ?: return
        try {
            withContext(Dispatchers.IO + PtpPriority.DOWNLOAD) { session.deleteObject(item.handle) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.add("Delete from camera failed: ${item.filename}: $e")
            return
        }
        _state.update { it.copy(deleted = it.deleted + 1) }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        val RETRY_DELAYS_MS = longArrayOf(1_000, 5_000, 15_000)
        const val LISTING_WAIT_MS = 60_000L
    }
}
