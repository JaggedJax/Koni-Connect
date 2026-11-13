package io.github.jaggedjax.nikonremote.gallery

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.jaggedjax.nikonremote.NikonRemoteApplication
import io.github.jaggedjax.nikonremote.ptp.CardBrowser
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import io.github.jaggedjax.nikonremote.ptp.PtpIpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class GalleryFilter { ALL, JPEG, RAW, VIDEO }

data class GalleryState(
    val items: List<CardItem> = emptyList(),
    val loading: Boolean = false,
    val loaded: Int = 0,
    val total: Int = 0,
    val error: String? = null,
)

class GalleryViewModel(app: Application) : AndroidViewModel(app) {
    private val manager = (app as NikonRemoteApplication).connectionManager
    private val db = CatalogDb(app)
    private val _state = MutableStateFlow(GalleryState())
    private var job: Job? = null
    private var client: PtpIpClient? = null
    private var thumbs: ThumbnailStore? = null
    private var previews: PreviewLoader? = null

    val state: StateFlow<GalleryState> = _state.asStateFlow()

    /** (Re)loads the card listing for the current connection. */
    fun load() {
        val c = manager.client ?: return
        job?.cancel()
        client = c
        val serial = c.deviceInfo.serialNumber
        thumbs = ThumbnailStore(getApplication<Application>().cacheDir, serial) { c.session.getThumb(it.handle) }
        previews = PreviewLoader(c.camera, c.session) { it in c.deviceInfo.operationsSupported }
        job = viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { db.load(serial) }
            _state.value = GalleryState(items = sorted(cached), loading = true)
            try {
                val browser = CardBrowser(c.session)
                val handles = browser.listHandles()
                _state.update { it.copy(total = handles.size) }
                val live = LinkedHashMap<String, CardItem>()
                for ((i, pair) in handles.withIndex()) {
                    val item = browser.item(pair.first, pair.second)
                    if (item != null) live[item.key] = item
                    if (i % PAGE == PAGE - 1 || i == handles.lastIndex) publish(cached, live, i + 1, handles.size)
                }
                val finalList = sorted(live.values)
                _state.value = GalleryState(items = finalList, total = handles.size, loaded = handles.size)
                withContext(Dispatchers.IO) { db.replace(serial, finalList) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun publish(cached: List<CardItem>, live: Map<String, CardItem>, done: Int, total: Int) {
        val stale = cached.filter { it.key !in live }
        _state.update { it.copy(items = sorted(live.values + stale), loaded = done, total = total) }
    }

    private fun sorted(items: Collection<CardItem>) =
        items.sortedWith(compareByDescending<CardItem> { it.captured }.thenByDescending { it.filename })

    suspend fun thumbnail(item: CardItem): Bitmap? = try {
        withContext(Dispatchers.IO) { thumbs?.get(item) }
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

    override fun onCleared() {
        job?.cancel()
        db.close()
    }

    private companion object {
        const val PAGE = 24
    }
}

fun List<CardItem>.filtered(f: GalleryFilter) = when (f) {
    GalleryFilter.ALL -> this
    GalleryFilter.JPEG -> filter { it.kind == MediaKind.JPEG }
    GalleryFilter.RAW -> filter { it.kind == MediaKind.RAW }
    GalleryFilter.VIDEO -> filter { it.kind == MediaKind.VIDEO }
}
