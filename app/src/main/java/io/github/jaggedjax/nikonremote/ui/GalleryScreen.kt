package io.github.jaggedjax.nikonremote.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.github.jaggedjax.nikonremote.download.FileMode
import io.github.jaggedjax.nikonremote.download.MediaSaver
import kotlinx.coroutines.launch
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jaggedjax.nikonremote.R
import io.github.jaggedjax.nikonremote.camera.ConnectionState
import io.github.jaggedjax.nikonremote.camera.errorMessage
import io.github.jaggedjax.nikonremote.settings.AppLog
import io.github.jaggedjax.nikonremote.gallery.GalleryFilter
import io.github.jaggedjax.nikonremote.gallery.GalleryViewModel
import io.github.jaggedjax.nikonremote.gallery.Preview
import io.github.jaggedjax.nikonremote.gallery.filtered
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
private fun Banner(text: String, action: String?, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSecondaryContainer)
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

private sealed interface GridEntry {
    data class Header(val title: String) : GridEntry
    data class Photo(val item: CardItem, val index: Int) : GridEntry
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(serial: String, model: String, connection: ConnectionState, onDisconnect: () -> Unit, onReconnect: () -> Unit, onRemote: () -> Unit, onSettings: () -> Unit, refreshKey: Int, vm: GalleryViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    val online = connection is ConnectionState.Connected
    val downloaded by vm.queue.downloaded.collectAsState()
    val dl by vm.queue.state.collectAsState()
    val status by vm.status.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf<Int?>(null) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun ensureNotifications() {
        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    fun share(item: CardItem) {
        if (sharing) return
        sharing = true
        shareError = null
        scope.launch {
            try {
                val uri = vm.saveForShare(item)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = MediaSaver.mimeType(item)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, null))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.add("Share failed: ${item.filename}: $e")
                shareError = errorMessage(e)
            } finally {
                sharing = false
            }
        }
    }
    var filter by remember { mutableStateOf(GalleryFilter.ALL) }
    var previewIndex by remember { mutableStateOf<Int?>(null) }
    val selected = remember { mutableStateListOf<String>() }

    // Returning from Settings keeps the listing; [refreshKey] changes after Remote, which may add shots.
    LaunchedEffect(serial, refreshKey, online) { if (online) vm.ensureLoaded(refreshKey) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(serial, lifecycle, online) { if (online) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.pollStatus() } }

    val shown = remember(state.items, filter, downloaded) { state.items.filtered(filter, downloaded) }
    val dateFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    val entries = remember(shown) {
        buildList {
            var last: String? = null
            shown.forEachIndexed { i, item ->
                val day = item.captured?.toLocalDate()?.format(dateFormat) ?: ""
                if (day != last) { add(GridEntry.Header(day)); last = day }
                add(GridEntry.Photo(item, i))
            }
        }
    }

    BackHandler(enabled = previewIndex != null || selected.isNotEmpty()) {
        if (previewIndex != null) previewIndex = null else selected.clear()
    }

    previewIndex?.let { start ->
        PreviewPager(
            shown, start.coerceIn(0, (shown.size - 1).coerceAtLeast(0)), vm, downloaded, sharing, shareError,
            onDownload = { if (online) { ensureNotifications(); vm.download(listOf(it.key)) } },
            onShare = { if (online) share(it) },
        ) { previewIndex = null }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (selected.isEmpty()) model else stringResource(R.string.selected_count, selected.size),
                    )
                },
                actions = {
                    if (selected.isEmpty()) {
                        TextButton(onClick = { ensureNotifications(); vm.downloadNew() }, enabled = online && !state.loading) {
                            Text(stringResource(R.string.download_new))
                        }
                        TextButton(onClick = onRemote, enabled = online) { Text(stringResource(R.string.remote)) }
                        TextButton(onClick = onSettings) { Text(stringResource(R.string.settings)) }
                        TextButton(onClick = onDisconnect) { Text(stringResource(R.string.disconnect)) }
                    } else {
                        TextButton(onClick = { ensureNotifications(); vm.download(selected.toList()); selected.clear() }, enabled = online) {
                            Text(stringResource(R.string.download))
                        }
                        TextButton(onClick = { selected.clear() }) { Text(stringResource(R.string.clear_selection)) }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when (connection) {
                is ConnectionState.Reconnecting -> Banner(stringResource(R.string.banner_reconnecting_to, model), null, {})
                is ConnectionState.Disconnected -> Banner(stringResource(R.string.banner_disconnected, model), stringResource(R.string.reconnect), onReconnect)
                else -> Unit
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GalleryFilter.entries.forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(filterLabel(f)) })
                }
            }
            status.summary(context)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (dl.active) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        stringResource(R.string.downloading_n, dl.current ?: "", dl.completed + 1, dl.completed + dl.queued + 1),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (dl.total > 0) LinearProgressIndicator(progress = { dl.done.toFloat() / dl.total }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            dl.error?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            }
            if (state.loading && online) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.loading_card, state.loaded, state.total), style = MaterialTheme.typography.bodySmall)
                }
            }
            state.error?.takeIf { online }?.let {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = vm::load) { Text(stringResource(R.string.retry)) }
                }
            }
            if (!state.loading && state.error == null && shown.isEmpty()) {
                Text(stringResource(R.string.no_photos), modifier = Modifier.padding(24.dp))
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(110.dp),
                contentPadding = PaddingValues(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(
                    entries,
                    key = { if (it is GridEntry.Photo) it.item.key else (it as GridEntry.Header).title },
                    span = { if (it is GridEntry.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                ) { entry ->
                    when (entry) {
                        is GridEntry.Header -> Text(
                            entry.title,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                        )
                        is GridEntry.Photo -> Cell(
                            entry.item, vm, entry.item.key in selected, entry.item.key in downloaded,
                            onClick = {
                                if (selected.isNotEmpty()) toggle(selected, entry.item.key)
                                else if (entry.item.live) previewIndex = entry.index
                            },
                            onLongClick = { toggle(selected, entry.item.key) },
                        )
                    }
                }
            }
        }
    }
}

private fun toggle(list: MutableList<String>, key: String) { if (!list.remove(key)) list.add(key) }

@Composable
private fun filterLabel(f: GalleryFilter) = stringResource(
    when (f) {
        GalleryFilter.ALL -> R.string.filter_all
        GalleryFilter.JPEG -> R.string.filter_jpeg
        GalleryFilter.RAW -> R.string.filter_raw
        GalleryFilter.VIDEO -> R.string.filter_video
        GalleryFilter.NOT_DOWNLOADED -> R.string.filter_new
    },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Cell(item: CardItem, vm: GalleryViewModel, selected: Boolean, saved: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    // Leaving composition (scrolled away) cancels the load, which drops it from the camera queue.
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.key) {
        value = vm.thumbnail(item)?.asImageBitmap()
    }
    val kind = stringResource(
        when (item.kind) { MediaKind.JPEG -> R.string.filter_jpeg; MediaKind.RAW -> R.string.filter_raw; MediaKind.VIDEO -> R.string.filter_video },
    )
    val cellLabel = "${item.filename}, $kind"
    val state = listOfNotNull(
        if (selected) stringResource(R.string.a11y_selected) else null,
        if (saved) stringResource(R.string.a11y_downloaded) else null,
    ).joinToString(", ")
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(
                onClick = onClick, onLongClick = onLongClick,
                onLongClickLabel = stringResource(R.string.a11y_select),
            )
            // Replaces the badge/filename texts so TalkBack reads one label; must sit after the clickable.
            .clearAndSetSemantics {
                contentDescription = cellLabel
                if (state.isNotEmpty()) stateDescription = state
            },
    ) {
        bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Badge(
            when (item.kind) { MediaKind.JPEG -> "JPEG"; MediaKind.RAW -> "RAW"; MediaKind.VIDEO -> "VIDEO" },
            Modifier.align(Alignment.TopStart),
        )
        Text(
            item.filename,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 4.dp),
        )
        if (saved) {
            Text(
                "✓", color = Color.White, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).clip(RoundedCornerShape(50)).background(Color(0xCC2E7D32)).padding(horizontal = 6.dp),
            )
        }
        if (selected) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
            Text("✓", color = Color.White, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier.padding(4.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x99000000)).padding(horizontal = 4.dp),
    )
}

@Composable
private fun PreviewPager(
    items: List<CardItem>, start: Int, vm: GalleryViewModel, downloaded: Set<String>, sharing: Boolean, shareError: Int?,
    onDownload: (CardItem) -> Unit, onShare: (CardItem) -> Unit, onClose: () -> Unit,
) {
    if (items.isEmpty()) { onClose(); return }
    val pager = rememberPagerState(initialPage = start) { items.size }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 0) { page ->
            PreviewPage(items[page], vm)
        }
        val current = items[pager.currentPage.coerceIn(0, items.lastIndex)]
        Row(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(top = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onClose) { Text(stringResource(R.string.close), color = Color.White) }
            Box(Modifier.weight(1f))
            if (current.key in downloaded) {
                Text(stringResource(R.string.saved), color = Color.White, style = MaterialTheme.typography.labelLarge)
            } else {
                TextButton(onClick = { onDownload(current) }, enabled = current.live) {
                    Text(stringResource(R.string.download), color = Color.White)
                }
            }
            TextButton(onClick = { onShare(current) }, enabled = current.live && !sharing) {
                Text(stringResource(R.string.share), color = Color.White)
            }
        }
        shareError?.let {
            Text(stringResource(it), color = Color(0xFFFF8A80), modifier = Modifier.align(Alignment.TopStart).padding(top = 80.dp, start = 16.dp))
        }
    }
}

@Composable
private fun PreviewPage(item: CardItem, vm: GalleryViewModel) {
    val preview by produceState<Preview?>(null, item.key) { value = vm.preview(item) }
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, preview) {
        value = preview?.jpeg?.let { b ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
            }
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val img = image
            if (img != null) Image(img, item.filename, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else if (preview == null) CircularProgressIndicator()
            else Text(stringResource(R.string.no_preview), color = Color.White)
        }
        val e = preview?.exif
        val lines = listOfNotNull(
            item.filename + "  " + (item.captured?.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)) ?: ""),
            listOfNotNull(
                if (item.width > 0) "${item.width}×${item.height}" else null,
                "%.1f MB".format(item.size / 1_048_576.0),
            ).joinToString("  ·  "),
            e?.camera,
            e?.let { listOfNotNull(it.exposure, it.aperture, it.iso, it.focalLength).joinToString("  ·  ").ifBlank { null } },
        )
        Column(Modifier.fillMaxWidth().padding(16.dp).padding(bottom = 16.dp)) {
            lines.forEach { Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
