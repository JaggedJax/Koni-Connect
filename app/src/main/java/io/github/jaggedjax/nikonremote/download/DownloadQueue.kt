package io.github.jaggedjax.nikonremote.download

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.camera.errorMessage
import io.github.jaggedjax.nikonremote.settings.AppLog
import java.io.File
import java.io.FileOutputStream
import io.github.jaggedjax.nikonremote.camera.KeepAwake
import io.github.jaggedjax.nikonremote.camera.CameraConnectionManager
import io.github.jaggedjax.nikonremote.camera.ConnectionState
import io.github.jaggedjax.nikonremote.gallery.CatalogDb
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.ObjectDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DownloadState(
    val active: Boolean = false,
    val current: String? = null,
    val done: Long = 0,
    val total: Long = 0,
    val queued: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
    val deleted: Int = 0,
    @StringRes val error: Int? = null,
)

/** Sequential download queue; one PTP session means one transfer at a time. */
class DownloadQueue(
    private val app: Application,
    private val manager: CameraConnectionManager,
    private val db: CatalogDb,
    val prefs: DownloadPrefs,
    private val keepAwake: KeepAwake,
) {
    /** [fromQueue] jobs came from a bulk/selection download; others (share, preview) never delete from the card. */
    private class Task(val item: CardItem, val result: CompletableDeferred<Uri>? = null, val fromQueue: Boolean = false) {
        /** Set when the task was interrupted by a reconnect; its handle is re-checked before the next try. */
        var resumed = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val saver = MediaSaver(app) { prefs.folder }
    private val pending = ArrayDeque<Task>()
    private var worker: Job? = null
    private var serial: String? = null
    private val uris = HashMap<String, String>()
    private val _state = MutableStateFlow(DownloadState())
    private val _downloaded = MutableStateFlow<Set<String>>(emptySet())

    val state: StateFlow<DownloadState> = _state.asStateFlow()

    /** Keys of items already saved for the attached camera. */
    val downloaded: StateFlow<Set<String>> = _downloaded.asStateFlow()

    init {
        scope.launch {
            // A reconnect in progress only pauses the queue; the queue is dropped once the connection is given up.
            manager.state.collect { if (it is ConnectionState.Idle || it is ConnectionState.Disconnected) cancelAll(R.string.err_camera_disconnected) }
        }
    }

    suspend fun attach(serial: String) {
        if (this.serial == serial) return
        val saved = withContext(Dispatchers.IO) { prunePartials(); db.downloads(serial) }
        this.serial = serial
        uris.clear(); uris.putAll(saved)
        _downloaded.value = saved.keys
    }

    /** Queues [items] that are live on the card and not saved yet. */
    fun enqueue(items: List<CardItem>) {
        val queued = pending.mapTo(HashSet()) { it.item.key }
        val fresh = items.filter { it.live && it.key !in _downloaded.value && queued.add(it.key) }
        if (fresh.isEmpty()) return
        fresh.forEach { pending.addLast(Task(it, fromQueue = true)) }
        _state.update { it.copy(queued = pending.size, error = null) }
        start()
    }

    /** Saves [item] (jumping the queue) and returns its URI; reuses an earlier save. */
    suspend fun ensureDownloaded(item: CardItem): Uri {
        uris[item.key]?.let { return Uri.parse(it) }
        val result = CompletableDeferred<Uri>()
        pending.addFirst(Task(item, result))
        _state.update { it.copy(queued = pending.size, error = null) }
        start()
        return result.await()
    }

    private fun start() {
        val prev = worker
        if (prev?.isActive == true) return
        worker = scope.launch {
            prev?.join() // a cancelled worker must finish before a new one starts
            _state.update { it.copy(active = true, completed = 0, failed = 0) }
            try {
                keepAwake.hold {
                    while (pending.isNotEmpty()) {
                        if (!awaitConnection()) break
                        process(pending.removeFirst())
                    }
                }
            } finally {
                _state.update { it.copy(active = false, current = null, queued = 0, done = 0, total = 0) }
            }
        }
    }

    /** Waits out a reconnect; false if the connection was given up. */
    private suspend fun awaitConnection(): Boolean =
        manager.state.first { it is ConnectionState.Connected || it is ConnectionState.Idle || it is ConnectionState.Disconnected } is ConnectionState.Connected

    /** True if [e] was caused by a link drop that the manager is recovering from. */
    private suspend fun droppedDuringReconnect(e: Exception): Boolean {
        if (e !is java.io.IOException || errorMessage(e) == R.string.err_storage_full) return false
        val st = withTimeoutOrNull(2_000) { manager.state.first { it !is ConnectionState.Connected } }
        return st is ConnectionState.Reconnecting
    }

    private suspend fun process(job: Task) {
        val item = job.item
        uris[item.key]?.let { job.result?.complete(Uri.parse(it)); return }
        _state.update { it.copy(current = item.filename, done = 0, total = item.size, queued = pending.size) }
        AppLog.add("Download start: ${item.filename} (${item.size} bytes)")
        try {
            val client = manager.client ?: throw IllegalStateException("Camera disconnected")
            val serial = client.deviceInfo.serialNumber
            if (job.resumed) {
                val info = client.session.getObjectInfo(item.handle)
                if (info.filename != item.filename || info.compressedSize != item.size) {
                    throw java.io.IOException("Object ${item.filename} changed after reconnect")
                }
                job.resumed = false
            }
            attach(serial)
            val part = partialFile(serial, item)
            val uri = withContext(Dispatchers.IO) {
                // Bytes already on disk from an interrupted attempt are kept and continued.
                var have = if (part.exists()) part.length() else 0L
                if (have > item.size || item.size <= 0) { part.delete(); have = 0 }
                FileOutputStream(part, true).use { out ->
                    if (have < item.size || item.size <= 0) {
                        _state.update { it.copy(done = have, total = item.size) }
                        ObjectDownloader(client.session).download(item.handle, item.size, out, have) { d, t ->
                            _state.update { it.copy(done = d, total = t) }
                        }
                    }
                }
                if (item.size > 0 && part.length() != item.size) {
                    part.delete()
                    throw java.io.IOException("Incomplete download of ${item.filename}")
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
            AppLog.add("Download finished: ${item.filename} (${item.size} bytes)")
            withContext(Dispatchers.IO) { db.markDownloaded(serial, item.key, uri.toString()) }
            uris[item.key] = uri.toString()
            _downloaded.update { it + item.key }
            _state.update { it.copy(completed = it.completed + 1) }
            job.result?.complete(uri)
            if (prefs.deleteAfter && job.fromQueue) deleteFromCamera(item)
        } catch (e: CancellationException) {
            job.result?.cancel()
            throw e
        } catch (e: Exception) {
            if (droppedDuringReconnect(e)) {
                AppLog.add("Download paused by reconnect: ${item.filename}: $e")
                job.resumed = true
                pending.addFirst(job)
                _state.update { it.copy(queued = pending.size) }
                return
            }
            AppLog.add("Download failed: ${item.filename} (${_state.value.done} of ${item.size} bytes): $e")
            _state.update { it.copy(failed = it.failed + 1, error = errorMessage(e)) }
            job.result?.completeExceptionally(e)
        }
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

    private suspend fun deleteFromCamera(item: CardItem) {
        val ok = runCatching { manager.client?.session?.deleteObject(item.handle) }.isSuccess
        if (ok) _state.update { it.copy(deleted = it.deleted + 1) }
    }

    /** Drops everything that is queued and stops the current file; used by the notification's Cancel action. */
    fun cancelDownloads() = cancelAll(R.string.err_download_canceled)

    private fun cancelAll(@StringRes reason: Int) {
        worker?.cancel()
        pending.forEach { it.result?.completeExceptionally(IllegalStateException("Camera disconnected")) }
        val n = pending.size
        pending.clear()
        if (n > 0 || _state.value.active) _state.update { it.copy(failed = it.failed + n, error = reason, queued = 0) }
    }
}
