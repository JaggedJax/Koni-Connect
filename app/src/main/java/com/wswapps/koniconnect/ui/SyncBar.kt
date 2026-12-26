package com.wswapps.koniconnect.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wswapps.koniconnect.R
import com.wswapps.koniconnect.download.DownloadQueue
import com.wswapps.koniconnect.download.DownloadState
import com.wswapps.koniconnect.download.QueueRow
import com.wswapps.koniconnect.download.RowStatus

/** True when the queue has something to show. */
val DownloadState.showsSyncBar: Boolean get() = active || paused || failedFiles > 0

/** Bottom bar on every connected screen: current file, count, bytes, Cancel; tap for the queue sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncBar(queue: DownloadQueue, modifier: Modifier = Modifier) {
    val dl by queue.state.collectAsState()
    val held by queue.remoteActive.collectAsState()
    val rows by queue.rows.collectAsState()
    val context = LocalContext.current
    var sheet by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(dl.showsSyncBar) { if (!dl.showsSyncBar) sheet = false }
    if (!dl.showsSyncBar) return

    Surface(modifier.fillMaxWidth().clickable { sheet = true }, tonalElevation = 3.dp, color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                when {
                    dl.active && held -> Text(stringResource(R.string.sync_held), style = MaterialTheme.typography.bodyMedium)
                    dl.active -> {
                        if (dl.fromCamera > 0) Text(
                            pluralStringResource(R.plurals.sync_from_camera, dl.fromCamera, dl.fromCamera),
                            style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        )
                        Text(
                            stringResource(R.string.sync_file_progress, dl.current ?: "", dl.completed + 1, dl.completed + dl.queued + 1),
                            style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        )
                        Text(
                            stringResource(R.string.sync_bytes, Formatter.formatShortFileSize(context, dl.done), Formatter.formatShortFileSize(context, dl.total)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (dl.total > 0) LinearProgressIndicator(progress = { (dl.done.toFloat() / dl.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    dl.paused -> Text(
                        if (dl.error == R.string.err_storage_full) stringResource(R.string.sync_storage_full, dl.queued)
                        else stringResource(R.string.sync_paused, dl.queued),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    else -> Text(pluralStringResource(R.plurals.sync_failed, dl.failedFiles, dl.failedFiles), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            when {
                dl.active || dl.paused -> TextButton(onClick = queue::cancelDownloads) { Text(stringResource(R.string.cancel)) }
                else -> TextButton(onClick = { queue.retryFailed() }) { Text(stringResource(R.string.retry)) }
            }
        }
    }

    if (sheet) {
        ModalBottomSheet(onDismissRequest = { sheet = false }) {
            QueueSheet(rows, dl.done, dl.total, queue)
        }
    }
}

@Composable
private fun QueueSheet(rows: List<QueueRow>, done: Long, total: Long, queue: DownloadQueue) {
    val failed = rows.count { it.status == RowStatus.FAILED }
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
        Text(stringResource(R.string.queue_title), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (failed > 0) {
                TextButton(onClick = { queue.retryFailed() }) { Text(stringResource(R.string.queue_retry_failed, failed)) }
                TextButton(onClick = queue::clearFailed) { Text(stringResource(R.string.queue_clear)) }
            }
            if (rows.any { it.status != RowStatus.FAILED }) {
                TextButton(onClick = queue::cancelDownloads) { Text(stringResource(R.string.queue_cancel_all)) }
            }
        }
        if (rows.isEmpty()) Text(stringResource(R.string.queue_empty))
        LazyColumn {
            items(rows, key = { it.key }) { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.filename, maxLines = 1)
                        val detail = when (row.status) {
                            RowStatus.ACTIVE -> stringResource(R.string.queue_active) + if (total > 0) " · ${done * 100 / total}%" else ""
                            RowStatus.PENDING ->
                                stringResource(R.string.queue_waiting) + if (row.attempts > 0) " · " + stringResource(R.string.queue_attempt, row.attempts + 1) else ""
                            RowStatus.FAILED -> stringResource(R.string.queue_failed) + (row.error?.let { ": $it" } ?: "")
                        }
                        Text(
                            detail, style = MaterialTheme.typography.bodySmall,
                            color = if (row.status == RowStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    when (row.status) {
                        RowStatus.FAILED -> TextButton(onClick = { queue.retryFailed(row.key) }) { Text(stringResource(R.string.retry)) }
                        else -> TextButton(onClick = { queue.cancel(row.key) }) { Text(stringResource(R.string.cancel)) }
                    }
                }
            }
        }
    }
}
