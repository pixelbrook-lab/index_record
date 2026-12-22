package com.melonhu.indexrecord.ui.detail.history

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.nas.ArchiveVersion
import com.melonhu.indexrecord.nas.ArchivedPage
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.nas.NasVersionHistory
import com.melonhu.indexrecord.nas.VersionImage
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.reading.ShelfKey
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.ImageViewerDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import java.io.File
import java.util.UUID

@Composable
private fun status(state: String) = stringResource(when (state) {
    "visible" -> R.string.archive_visible
    "deleted" -> R.string.archive_deleted
    "unavailable" -> R.string.archive_hidden
    else -> R.string.archive_unknown
})

@Composable
internal fun ArchiveVersions(key: ShelfKey, onClose: () -> Unit) {
    val access by ReadingLibrary.access.collectAsState()
    val connected = access.archive == key.archive && access.supportsHistory
    var page by rememberSaveable(key.archive, key.identity.contentId) { mutableIntStateOf(0) }
    var selected by rememberSaveable(key.archive, key.identity.contentId) { mutableStateOf<Long?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var data by remember(connected, key, selected, page, retry) { mutableStateOf<ArchivedPage?>(null) }
    var error by remember(connected, key, selected, page, retry) { mutableIntStateOf(0) }
    LaunchedEffect(connected, key, selected, page, retry) {
        if (!connected) return@LaunchedEffect
        try {
            data = NasVersionHistory.get(key, page, selected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = if (e is NasHttpFailure && e.code == 404) R.string.archive_no_version else R.string.focus_failure
        }
    }
    val back = { if (selected != null) selected = null else onClose() }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = { DetailTopAppBar(stringResource(R.string.archive_history), back) }) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding)
            val result = data
            when {
                !connected -> Text(stringResource(R.string.archive_offline), modifier.padding(16.dp))
                error != 0 -> Column(modifier.padding(16.dp)) {
                    Text(stringResource(error))
                    TextButton(onClick = { retry++ }) { Text(stringResource(R.string.focus_retry)) }
                }
                result == null -> LinearProgressIndicator(Modifier.padding(padding).fillMaxWidth())
                selected == null -> VersionList(result, modifier, { page = it }, { selected = it })
                else -> VersionBody(key, result.items.single(), modifier)
            }
        }
    }
}

@Composable
private fun VersionList(
    data: ArchivedPage, modifier: Modifier, page: (Int) -> Unit, select: (Long) -> Unit
) {
    key(data.page) {
        LazyColumn(modifier) {
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(stringResource(R.string.archive_history_note), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!data.complete) Text(stringResource(R.string.archive_incomplete),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
                    if (data.status == "deleted" || data.status == "unavailable") {
                        Text(status(data.status), color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(top = 8.dp))
                        data.lastReadable?.let { version ->
                            TextButton(onClick = { select(version) }) { Text(stringResource(R.string.archive_previous)) }
                        }
                    }
                    if (data.items.isEmpty()) Text(stringResource(R.string.archive_no_version))
                }
            }
            items(data.items, key = { it.number }) { item ->
                val details = versionDetails(item)
                ListItem(
                    modifier = Modifier.clickable { select(item.number) },
                    overlineContent = { Text(displayTime(item.lastSeen) + " · " + status(item.status)) },
                    headlineContent = {
                        Text(item.title.ifBlank { item.body }.ifBlank { status(item.status) },
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    },
                    supportingContent = { Text(details, style = MaterialTheme.typography.bodySmall) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
            }
            if (data.total > NasVersionHistory.PAGE_SIZE || data.page > 0) item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                    TextButton(enabled = data.page > 0, onClick = { page(data.page - 1) }) {
                        Text(stringResource(R.string.focus_previous))
                    }
                    TextButton(enabled = (data.page + 1) * NasVersionHistory.PAGE_SIZE < data.total,
                        onClick = { page(data.page + 1) }) {
                        Text(stringResource(R.string.focus_next))
                    }
                }
            }
        }
    }
}

@Composable
private fun versionDetails(item: ArchiveVersion): String = buildList {
    item.floor?.let { add(stringResource(R.string.focus_floor, it)) }
    add(stringResource(R.string.archive_shots, item.times))
    if (item.imageCount > 0) add(stringResource(R.string.archive_images, item.storedCount, item.imageCount))
    if (item.references.isNotEmpty()) add(stringResource(R.string.archive_quoted, item.references.size))
}.joinToString(" · ")

@Composable
private fun VersionBody(key: ShelfKey, item: ArchiveVersion, modifier: Modifier) {
    var image by remember(item.number) { mutableStateOf<VersionImage?>(null) }
    image?.let { HistoryPicture(key, item.number, it) { image = null } }
    LazyColumn(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            if (item.title.isNotBlank()) Text(item.title, style = MaterialTheme.typography.titleLarge)
            Text(status(item.status) + " · " + displayTime(item.capturedAt), style = MaterialTheme.typography.labelLarge)
            Text(versionDetails(item), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (item.body.isNotBlank()) item {
            SelectionContainer { Text(item.body, style = MaterialTheme.typography.bodyLarge) }
        }
        if (item.references.isNotEmpty()) item {
            Text(stringResource(R.string.archive_quoted, item.references.size), style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(item.references.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            }
        }
        items(item.images, key = { it.position }) { photo ->
            val stored = photo.state == "stored"
            ListItem(
                modifier = Modifier.clickable(enabled = stored) { image = photo },
                leadingContent = { Icon(Icons.Outlined.Image, null) },
                headlineContent = { Text(stringResource(R.string.archive_picture, photo.position + 1)) },
                supportingContent = {
                    Text(stringResource(when (photo.state) {
                        "stored" -> R.string.archive_load_image
                        "missing" -> R.string.archive_missing
                        else -> R.string.archive_unverified
                    }), color = if (stored) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            )
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}

@Composable
private fun HistoryPicture(key: ShelfKey, version: Long, image: VersionImage, close: () -> Unit) {
    val context = LocalContext.current
    var uri by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, version, image, retry) {
        failed = false
        val file = File(context.cacheDir, "history-${UUID.randomUUID()}.image")
        try {
            NasVersionHistory.loadImage(key, version, image, file)
            uri = Uri.fromFile(file).toString()
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            file.delete()
        }
    }
    val ready = uri
    if (ready != null) ImageViewerDialog(listOf(ready), 0, close)
    else AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.archive_picture, image.position + 1)) },
        text = { if (failed) Text(stringResource(R.string.focus_failure)) else LinearProgressIndicator(Modifier.fillMaxWidth()) },
        confirmButton = { if (failed) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.focus_retry)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.ux_cancel)) } }
    )
}
