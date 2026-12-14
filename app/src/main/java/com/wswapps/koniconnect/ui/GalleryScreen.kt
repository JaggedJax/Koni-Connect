package com.wswapps.koniconnect.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import com.wswapps.koniconnect.download.DownloadState
import com.wswapps.koniconnect.download.QueueRow
import com.wswapps.koniconnect.download.RowStatus
import com.wswapps.koniconnect.gallery.decodeJpeg
import com.wswapps.koniconnect.gallery.ExifSummary
import kotlinx.coroutines.delay
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.wswapps.koniconnect.download.FileMode
import com.wswapps.koniconnect.download.MediaSaver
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.camera.ConnectionState
import com.wswapps.koniconnect.camera.errorMessage
import com.wswapps.koniconnect.settings.AppLog
import com.wswapps.koniconnect.gallery.GalleryFilter
import com.wswapps.koniconnect.gallery.GalleryViewModel
import com.wswapps.koniconnect.gallery.grouped
import com.wswapps.koniconnect.ptp.CardItem
import com.wswapps.koniconnect.ptp.MediaKind
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
private fun Banner(text: String, action: String?, onAction: () -> Unit, dismiss: String? = null, onDismiss: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSecondaryContainer)
        if (dismiss != null) TextButton(onClick = onDismiss) { Text(dismiss) }
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

private sealed interface GridEntry {
    data class Header(val title: String, val keys: List<String>) : GridEntry
    data class Photo(val item: CardItem, val index: Int) : GridEntry
}

private val SetSaver = listSaver<Set<String>, String>(save = { it.toList() }, restore = { it.toSet() })

private fun openSaved(context: android.content.Context, uri: Uri, item: CardItem) {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, MediaSaver.mimeType(item)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(view) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(serial: String, model: String, connection: ConnectionState, onDisconnect: () -> Unit, onReconnect: () -> Unit, onRemote: () -> Unit, onSettings: () -> Unit, refreshKey: Int, vm: GalleryViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    val online = connection is ConnectionState.Connected
    val downloaded by vm.queue.downloaded.collectAsState()
    val dl by vm.queue.state.collectAsState()
    val rows by vm.queue.rows.collectAsState()
    val status by vm.status.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val resources = androidx.compose.ui.platform.LocalResources.current
    fun say(res: Int) {
        snackbar.currentSnackbarData?.dismiss()
        scope.launch { snackbar.showSnackbar(resources.getString(res)) }
    }
    var sharing by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf<Int?>(null) }

    // Notifications are asked for once, with a rationale; saving on Android 8/9 needs the storage permission.
    var rationale by rememberSaveable { mutableStateOf(false) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun ensureNotifications() {
        if (Build.VERSION.SDK_INT < 33 || vm.queue.prefs.notificationsAsked) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        rationale = true
    }
    // Sync that was switched on before notifications mattered (an update) still needs the permission.
    LaunchedEffect(Unit) { if (vm.queue.prefs.autoDownload) ensureNotifications() }
    // Without location Android hides the camera network's name, so it can't be saved for exact reconnects. Asked once.
    var askWifiName by remember(connection) {
        mutableStateOf(
            online && vm.wifiNameUnknown && !vm.cameraPrefs.wifiNameAsked &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED,
        )
    }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        askWifiName = false
        vm.cameraPrefs.wifiNameAsked = true
        if (ok) scope.launch { say(if (vm.rememberWifiName()) R.string.wifi_name_saved else R.string.wifi_name_unavailable) }
        else say(R.string.wifi_name_denied)
    }
    var afterStorage by remember { mutableStateOf<(() -> Unit)?>(null) }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val action = afterStorage
        afterStorage = null
        if (ok) action?.invoke() else say(R.string.storage_permission_denied)
    }
    fun withStorage(action: () -> Unit) {
        val needed = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needed) { afterStorage = action; storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) } else action()
    }
    // Read access is optional: it only lets the queue see files from an earlier install and skip them.
    var afterRead by remember { mutableStateOf<(() -> Unit)?>(null) }
    val readPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val action = afterRead
        afterRead = null
        if (!MediaSaver.hasReadAccess(context)) say(R.string.read_permission_denied)
        action?.invoke()
    }
    fun withRead(action: () -> Unit) {
        if (MediaSaver.hasReadAccess(context)) action()
        else { afterRead = action; readPermission.launch(MediaSaver.readPermissions()) }
    }
    fun startDownload(action: () -> Unit) = withStorage { withRead { ensureNotifications(); action() } }
    if (rationale) {
        AlertDialog(
            onDismissRequest = { rationale = false; vm.queue.prefs.notificationsAsked = true },
            text = { Text(stringResource(R.string.notif_rationale)) },
            confirmButton = {
                TextButton(onClick = {
                    rationale = false
                    vm.queue.prefs.notificationsAsked = true
                    if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text(stringResource(R.string.ok)) }
            },
        )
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

    var filter by rememberSaveable { mutableStateOf(GalleryFilter.ALL) }
    var previewKey by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by rememberSaveable(stateSaver = SetSaver) { mutableStateOf(emptySet<String>()) }

    // Returning from Settings keeps the listing; [refreshKey] changes after Remote, which re-reads only if no event added its shots.
    LaunchedEffect(serial, refreshKey, online) { if (online) vm.ensureLoaded(refreshKey) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(serial, lifecycle, online) { if (online) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.pollStatus() } }
    // Keep the screen awake while reading the card so idle timeout doesn't interrupt the listing.
    val view = LocalView.current
    val readingCard = state.loading && online
    DisposableEffect(view, readingCard) {
        if (readingCard) view.keepScreenOn = true
        onDispose { if (readingCard) view.keepScreenOn = false }
    }

    val mode = vm.queue.prefs.mode
    val grid = remember(state.items, filter, downloaded, mode) { state.items.grouped(filter, downloaded) { vm.queue.prefs.accepts(it) } }
    val shown = grid.shown
    // Keys picked earlier can be hidden now (a RAW inside its pair, or a JPEG under the RAW filter).
    val picked = remember(selected, shown) { val visible = shown.mapTo(HashSet()) { it.key }; selected.filterTo(HashSet()) { it in visible } }
    // A RAW+JPEG cell stands for both files.
    fun withRaws(keys: Collection<String>): Set<String> = keys.toHashSet().also { all -> keys.forEach { k -> grid.raws[k]?.let { all += it.key } } }
    // Files already waiting in the queue are not "new"; failed ones are, so the button retries them.
    val queuedKeys = remember(rows) { rows.filter { it.status != RowStatus.FAILED }.mapTo(HashSet()) { it.key } }
    val fresh = remember(state.items, downloaded, queuedKeys) { vm.newItems(downloaded).filter { it.key !in queuedKeys } }
    val dateFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    val entries = remember(shown) {
        buildList {
            var last: String? = null
            shown.forEachIndexed { i, item ->
                val day = item.captured?.toLocalDate()?.format(dateFormat) ?: ""
                if (day != last) {
                    add(GridEntry.Header(day, shown.filter { (it.captured?.toLocalDate()?.format(dateFormat) ?: "") == day }.map { it.key }))
                    last = day
                }
                add(GridEntry.Photo(item, i))
            }
        }
    }

    BackHandler(enabled = previewKey != null || selected.isNotEmpty()) {
        if (previewKey != null) previewKey = null else selected = emptySet()
    }

    // The previewed photo can vanish from the list (deleted from the card); close once the listing has settled.
    val previewIndex = previewKey?.let { k -> shown.indexOfFirst { it.key == k } }
    LaunchedEffect(previewKey, previewIndex, state.loading) { if (previewKey != null && previewIndex == -1 && !state.loading) previewKey = null }
    if (previewKey != null && previewIndex != null && previewIndex >= 0) {
        PreviewPager(
            shown, grid.raws, previewIndex, vm, downloaded, rows, dl, online, sharing, shareError,
            onDownload = { item -> if (online) startDownload { vm.download(withRaws(listOf(item.key)), front = true) } },
            onCancel = vm.queue::cancel,
            onRetry = { vm.queue.retryFailed(it) },
            onOpen = { item, uri -> openSaved(context, uri, item) },
            onShare = { item -> if (online) withStorage { share(item) } },
            onCurrent = { previewKey = it },
        ) { previewKey = null }
        return
    }

    val showFab = online && selected.isEmpty() && !state.loading && state.error == null && fresh.isNotEmpty()
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (selected.isEmpty()) model else stringResource(R.string.selected_count, picked.size),
                    )
                },
                navigationIcon = {
                    if (selected.isNotEmpty()) {
                        IconButton(onClick = { selected = emptySet() }) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.a11y_close_selection))
                        }
                    }
                },
                actions = {
                    var menu by remember { mutableStateOf(false) }
                    if (selected.isEmpty()) {
                        IconButton(onClick = onRemote, enabled = online) {
                            Icon(painterResource(R.drawable.ic_camera), stringResource(R.string.remote))
                        }
                    } else {
                        IconButton(onClick = { startDownload { vm.download(withRaws(picked)); selected = emptySet() } }, enabled = online) {
                            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.download))
                        }
                    }
                    IconButton(onClick = { menu = true }) {
                        Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (selected.isEmpty()) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.settings)) }, onClick = { menu = false; onSettings() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.disconnect)) }, onClick = { menu = false; onDisconnect() })
                        } else {
                            DropdownMenuItem(text = { Text(stringResource(R.string.select_all)) }, onClick = { menu = false; selected = shown.mapTo(HashSet()) { it.key } })
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (showFab) {
                ExtendedFloatingActionButton(
                    onClick = { startDownload { vm.downloadNew() } },
                    icon = { Icon(painterResource(R.drawable.ic_download), null) },
                    text = { Text(stringResource(R.string.download_new_count, fresh.size, Formatter.formatShortFileSize(context, fresh.sumOf { it.size }))) },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when (connection) {
                is ConnectionState.Reconnecting -> Banner(stringResource(R.string.banner_reconnecting_to, model), null, {})
                is ConnectionState.Disconnected -> Banner(stringResource(R.string.banner_disconnected, model), stringResource(R.string.reconnect), onReconnect)
                else -> Unit
            }
            if (askWifiName) Banner(
                stringResource(R.string.wifi_name_banner), stringResource(R.string.wifi_name_allow),
                { locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION) },
                dismiss = stringResource(R.string.not_now),
                onDismiss = { askWifiName = false; vm.cameraPrefs.wifiNameAsked = true },
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GalleryFilter.entries.forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f; selected = emptySet() }, label = { Text(filterLabel(f)) })
                }
            }
            status.summary(context)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (online && !state.loading && state.error == null && state.items.isNotEmpty()) {
                if (fresh.isEmpty() && queuedKeys.isEmpty()) {
                    Text(stringResource(R.string.all_synced), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
            }
            if (dl.error != null && !dl.active) {
                Text(stringResource(dl.error!!), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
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
            PullToRefreshBox(isRefreshing = state.loading && online, onRefresh = { if (online) vm.load() }, modifier = Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = if (showFab) 88.dp else 4.dp),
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClickLabel = stringResource(R.string.select_day)) {
                                        selected = if (selected.containsAll(entry.keys)) selected - entry.keys.toSet() else selected + entry.keys
                                    }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                            )
                            is GridEntry.Photo -> Cell(
                                entry.item, vm, entry.item.key in selected,
                                grid.isSaved(entry.item, downloaded),
                                paired = entry.item.key in grid.raws, reading = state.loading && online,
                                onClick = {
                                    if (selected.isNotEmpty()) selected = if (entry.item.key in selected) selected - entry.item.key else selected + entry.item.key
                                    else if (entry.item.live) previewKey = entry.item.key
                                    else say(if (state.loading && online) R.string.still_reading else R.string.camera_not_connected)
                                },
                                onLongClick = { selected = if (entry.item.key in selected) selected - entry.item.key else selected + entry.item.key },
                            )
                        }
                    }
                }
            }
        }
    }
}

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
private fun Cell(item: CardItem, vm: GalleryViewModel, selected: Boolean, saved: Boolean, paired: Boolean, reading: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    // Leaving composition (scrolled away) cancels the load, which drops it from the camera queue.
    // Keyed on `live` so a cell reloads once the camera is back; one retry covers a transient miss.
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.key, item.live) {
        value = vm.thumbnail(item)?.asImageBitmap() ?: if (item.live) { delay(1_000); vm.thumbnail(item)?.asImageBitmap() } else null
    }
    val kind = stringResource(
        when (item.kind) { MediaKind.JPEG -> R.string.filter_jpeg; MediaKind.RAW -> R.string.filter_raw; MediaKind.VIDEO -> R.string.filter_video },
    )
    val badge = stringResource(
        when {
            paired -> R.string.badge_raw_jpeg
            item.kind == MediaKind.JPEG -> R.string.badge_jpeg
            item.kind == MediaKind.RAW -> R.string.badge_raw
            else -> R.string.badge_video
        },
    )
    val cellLabel = "${item.filename}, ${if (paired) badge else kind}"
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
        bitmap?.let { Image(it, null, Modifier.fillMaxSize().alpha(if (item.live) 1f else 0.5f), contentScale = ContentScale.Crop) }
        Badge(badge, Modifier.align(Alignment.TopStart))
        Text(
            item.filename,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 4.dp),
        )
        if (!item.live && reading) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), strokeWidth = 2.dp)
        }
        if (saved) {
            Icon(
                painterResource(R.drawable.ic_check), stringResource(R.string.a11y_downloaded), tint = Color.White,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).clip(CircleShape).background(Color(0xCC2E7D32)).padding(3.dp).size(14.dp),
            )
        }
        if (selected) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
            Icon(painterResource(R.drawable.ic_check), stringResource(R.string.a11y_selected), tint = Color.White, modifier = Modifier.align(Alignment.Center).size(40.dp))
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
    items: List<CardItem>, raws: Map<String, CardItem>, start: Int, vm: GalleryViewModel, downloaded: Set<String>, rows: List<QueueRow>, dl: DownloadState,
    online: Boolean, sharing: Boolean, shareError: Int?,
    onDownload: (CardItem) -> Unit, onCancel: (String) -> Unit, onRetry: (String) -> Unit,
    onOpen: (CardItem, Uri) -> Unit, onShare: (CardItem) -> Unit, onCurrent: (String) -> Unit, onClose: () -> Unit,
) {
    if (items.isEmpty()) { onClose(); return }
    val pager = rememberPagerState(initialPage = start.coerceIn(0, items.lastIndex)) { items.size }
    LaunchedEffect(pager) {
        androidx.compose.runtime.snapshotFlow { pager.currentPage }.collect { page -> items.getOrNull(page)?.let { onCurrent(it.key) } }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 0, key = { items.getOrNull(it)?.key ?: it }) { page ->
            val item = items.getOrNull(page) ?: return@HorizontalPager
            PreviewPage(item, vm, if (item.key in downloaded) vm.queue.uriOf(item.key) else null, onOpen)
        }
        val current = items[pager.currentPage.coerceIn(0, items.lastIndex)]
        // A RAW+JPEG pair is one unit: saved when both files are, with the row of whichever half is active or failed.
        val partner = raws[current.key]
        val keys = listOfNotNull(current.key, partner?.key)
        val savedUri = if (keys.all { it in downloaded }) vm.queue.uriOf(current.key) else null
        val pairRows = rows.filter { it.key in keys }
        val row = pairRows.firstOrNull { it.status == RowStatus.FAILED } ?: pairRows.firstOrNull()
        Column(
            Modifier.align(Alignment.TopStart).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
                .windowInsetsPadding(WindowInsets.statusBars),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose, colors = previewButtonColors()) { Text(stringResource(R.string.close)) }
                Box(Modifier.weight(1f))
                when {
                    savedUri != null -> {
                        Icon(painterResource(R.drawable.ic_check), null, tint = Color.White, modifier = Modifier.size(18.dp))
                        Text(stringResource(R.string.saved), color = Color.White, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 4.dp))
                        TextButton(onClick = { onOpen(current, savedUri) }, colors = previewButtonColors()) { Text(stringResource(R.string.open)) }
                    }
                    row?.status == RowStatus.FAILED -> TextButton(onClick = { keys.forEach(onRetry) }, colors = previewButtonColors()) { Text(stringResource(R.string.retry)) }
                    row != null -> {
                        if (dl.currentKey in keys && dl.total > 0) {
                            CircularProgressIndicator(progress = { (dl.done.toFloat() / dl.total).coerceIn(0f, 1f) }, modifier = Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            CircularProgressIndicator(Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
                        }
                        TextButton(onClick = { keys.forEach(onCancel) }, colors = previewButtonColors()) { Text(stringResource(R.string.cancel)) }
                    }
                    else -> TextButton(onClick = { onDownload(current) }, enabled = online && current.live && partner?.live != false, colors = previewButtonColors()) {
                        Text(stringResource(R.string.download))
                    }
                }
                TextButton(onClick = { onShare(current) }, enabled = online && current.live && !sharing, colors = previewButtonColors()) {
                    Text(stringResource(R.string.share))
                }
            }
            val note = when {
                row?.status == RowStatus.FAILED -> row.error ?: stringResource(R.string.queue_failed)
                savedUri == null && (!online || !current.live) -> stringResource(R.string.waiting_for_camera)
                else -> null
            }
            note?.let {
                Text(
                    it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    color = if (row?.status == RowStatus.FAILED) Color(0xFFFF8A80) else Color.White.copy(alpha = 0.8f),
                )
            }
            shareError?.let {
                Text(stringResource(it), color = Color(0xFFFF8A80), modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
        }
    }
}

/** White on the black preview, with a visibly dimmed disabled state. */
@Composable
private fun previewButtonColors() = ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color.White.copy(alpha = 0.38f))

private sealed interface PreviewUi {
    data object Loading : PreviewUi
    data object Offline : PreviewUi
    data object Failed : PreviewUi
    class Ready(val image: androidx.compose.ui.graphics.ImageBitmap, val exif: ExifSummary?) : PreviewUi
}

@Composable
private fun PreviewPage(item: CardItem, vm: GalleryViewModel, savedUri: Uri?, onOpen: (CardItem, Uri) -> Unit) {
    val context = LocalContext.current
    val maxDim = remember { context.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) } }
    var attempt by remember { mutableIntStateOf(0) }
    val ui by produceState<PreviewUi>(PreviewUi.Loading, item.key, item.live, attempt) {
        if (!item.live) { value = PreviewUi.Offline; return@produceState }
        value = PreviewUi.Loading
        if (item.kind == MediaKind.VIDEO) {
            value = vm.thumbnail(item)?.asImageBitmap()?.let { PreviewUi.Ready(it, null) } ?: PreviewUi.Failed
            return@produceState
        }
        val p = vm.preview(item)
        val bytes = p?.jpeg
        val bmp = if (p != null && bytes != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { decodeJpeg(bytes, maxDim, p.orientation) }
        } else null
        value = if (bmp != null) PreviewUi.Ready(bmp.asImageBitmap(), p?.exif) else PreviewUi.Failed
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        val s = (scale * zoom).coerceIn(1f, 6f)
        val maxX = box.width * (s - 1f) / 2f
        val maxY = box.height * (s - 1f) / 2f
        scale = s
        offset = if (s <= 1f) Offset.Zero else Offset((offset.x + pan.x).coerceIn(-maxX, maxX), (offset.y + pan.y).coerceIn(-maxY, maxY))
    }
    // Past the camera preview's resolution, use the saved full-size file when there is one.
    val zoomedIn = scale > 1.5f
    val full by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.key, savedUri, zoomedIn) {
        value = if (zoomedIn && savedUri != null && item.kind == MediaKind.JPEG) vm.decodeSaved(item, maxDim * 2)?.asImageBitmap() else null
    }

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.weight(1f).fillMaxWidth().onSizeChanged { box = it }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f })
                }
                .transformable(transform, canPan = { scale > 1f }),
            contentAlignment = Alignment.Center,
        ) {
            when (val u = ui) {
                is PreviewUi.Ready -> {
                    Image(
                        full ?: u.image, item.filename,
                        Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
                        contentScale = ContentScale.Fit,
                    )
                    if (item.kind == MediaKind.VIDEO) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                painterResource(R.drawable.ic_play), null, tint = Color.White,
                                modifier = Modifier.clip(CircleShape).background(Color(0x99000000)).padding(16.dp).size(32.dp),
                            )
                            if (savedUri != null) {
                                TextButton(onClick = { onOpen(item, savedUri) }, colors = previewButtonColors()) { Text(stringResource(R.string.play)) }
                            } else {
                                Text(stringResource(R.string.download_to_play), color = Color.White, modifier = Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                }
                PreviewUi.Loading -> CircularProgressIndicator()
                PreviewUi.Offline -> Text(stringResource(R.string.waiting_for_camera), color = Color.White)
                PreviewUi.Failed -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.no_preview), color = Color.White)
                    TextButton(onClick = { attempt++ }, colors = previewButtonColors()) { Text(stringResource(R.string.retry)) }
                }
            }
        }
        val e = (ui as? PreviewUi.Ready)?.exif
        val lines = listOfNotNull(
            item.filename + "  " + (item.captured?.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)) ?: ""),
            listOfNotNull(
                if (item.width > 0) "${item.width}×${item.height}" else null,
                Formatter.formatShortFileSize(context, item.size),
            ).joinToString("  ·  "),
            e?.camera,
            e?.let { listOfNotNull(it.exposure, it.aperture, it.iso, it.focalLength).joinToString("  ·  ").ifBlank { null } },
        )
        Column(Modifier.fillMaxWidth().padding(16.dp).padding(bottom = 16.dp)) {
            lines.forEach { Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
