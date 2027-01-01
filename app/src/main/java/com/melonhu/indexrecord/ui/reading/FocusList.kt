package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.*
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import kotlinx.coroutines.CancellationException

@Composable
internal fun FocusList(
    access: ShelfAccess, selected: FocusSection, open: (RecordIdentity) -> Unit
) {
    var muted by rememberSaveable(selected) { mutableStateOf(false) }
    val section = if (muted) FocusSection.MUTED else selected
    val revision by FocusLibrary.revision.collectAsState()
    val serverRevision by FocusLibrary.serverRevision.collectAsState()
    var rows by remember(section) { mutableStateOf<List<FocusTopic>?>(null) }
    var localError by remember(section) { mutableStateOf(false) }
    var updating by remember(section) { mutableStateOf(false) }
    var unavailable by remember(section) { mutableStateOf(false) }
    var refresh by remember(section) { mutableIntStateOf(0) }
    var changes by remember(section) { mutableStateOf<FocusTopic?>(null) }

    LaunchedEffect(section, revision, refresh) {
        try {
            rows = FocusLibrary.list(access.archive, section)
            localError = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            localError = true
        }
    }
    LaunchedEffect(access.supportsActivity, section, refresh, serverRevision) {
        unavailable = false
        updating = access.supportsActivity
        if (access.supportsActivity) {
            unavailable = !FocusLibrary.refresh(access, section)
            updating = false
        }
    }
    val topics = rows.orEmpty()
    changes?.let { row ->
        ChangesDialog(row, access, onClose = { changes = null }, onOpen = {
            changes = null
            open(it)
        })
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selected == FocusSection.REPEATED) {
                    FilterChip(selected = muted, onClick = { muted = !muted },
                        label = { Text(stringResource(R.string.focus_muted)) })
                }
                if (section == FocusSection.FOLLOWED && access.branches) {
                    BranchShelf(access, open)
                }
                if (!access.supportsActivity || unavailable) {
                    Text(stringResource(if (unavailable) R.string.focus_refresh_failed else R.string.focus_local),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                } else Spacer(Modifier.weight(1f))
                IconButton(onClick = { refresh++ }, enabled = !updating) {
                    Icon(Icons.Outlined.Refresh, stringResource(R.string.focus_refresh))
                }
            }
            if (updating || (rows == null && !localError)) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (section == FocusSection.REPEATED) SmallNote(R.string.focus_rule)
            if (localError) SmallNote(R.string.focus_failure)
            if (rows != null && topics.isEmpty() && !updating && !localError) {
                SmallNote(when (section) {
                    FocusSection.FOLLOWED -> R.string.focus_empty
                    FocusSection.REPEATED -> R.string.focus_repeat_empty
                    FocusSection.MUTED -> R.string.focus_mute_empty
                })
            }
        }
        items(topics, key = { it.ref.key.toString() }) { item ->
            FocusRow(item, access, open, changes = { changes = item })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
        }
    }
}

@Composable
private fun SmallNote(resource: Int) {
    Text(stringResource(resource), Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun FocusRow(
    item: FocusTopic, access: ShelfAccess, open: (RecordIdentity) -> Unit, changes: () -> Unit
) {
    val ref = item.ref
    var menu by remember { mutableStateOf(false) }
    val sessions = stringResource(R.string.focus_times, item.days, item.sessions)
    val info = buildList {
        add(PlatformCatalog.displayName(ref.platform))
        if (item.sessions > 0) add(sessions)
        if (item.lastOpened > 0) add(displayTime(item.lastOpened))
        if (!item.stored) add(stringResource(R.string.focus_missing))
        if (item.dirty && access.supportsActivity) add(stringResource(R.string.focus_waiting))
    }.joinToString(" · ")
    Row(Modifier.fillMaxWidth().clickable { open(ref.target) }.padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(ref.title.ifBlank { ref.topicId }, style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 5.dp))
            when (item.state) {
                FocusState.FOLLOWED -> {
                    if (access.supportsActivity && !item.dirty && item.newCount + item.lateCount > 0) {
                        Text(stringResource(R.string.focus_new_counts, item.newCount, item.lateCount),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                    TextButton(onClick = changes, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text(stringResource(R.string.focus_new))
                    }
                }
                FocusState.DEFAULT -> TextButton(onClick = { FocusLibrary.change(ref, FocusState.FOLLOWED) },
                    contentPadding = PaddingValues(horizontal = 0.dp)) { Text(stringResource(R.string.focus_add)) }
                FocusState.MUTED -> TextButton(onClick = { FocusLibrary.change(ref, FocusState.DEFAULT) },
                    contentPadding = PaddingValues(horizontal = 0.dp)) { Text(stringResource(R.string.focus_unmute)) }
            }
        }
        if (item.state != FocusState.MUTED) Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Outlined.MoreVert, stringResource(R.string.focus_options))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (item.state == FocusState.FOLLOWED) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.focus_remove)) }, onClick = {
                        menu = false
                        FocusLibrary.change(ref, FocusState.DEFAULT)
                    })
                } else {
                    DropdownMenuItem(text = { Text(stringResource(R.string.focus_mute)) }, onClick = {
                        menu = false
                        FocusLibrary.change(ref, FocusState.MUTED)
                    })
                }
            }
        }
    }
}

@Composable
private fun ChangesDialog(
    focus: FocusTopic, access: ShelfAccess, onClose: () -> Unit, onOpen: (RecordIdentity) -> Unit
) {
    var page by rememberSaveable(focus.ref.topicId) { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var data by remember(page, tick) { mutableStateOf<ChangePage?>(null) }
    var failed by remember(page, tick) { mutableStateOf(false) }
    LaunchedEffect(page, tick, access.supportsActivity) {
        failed = false
        data = null
        try {
            data = FocusLibrary.changes(FocusLibrary.local(focus.ref.key) ?: focus, page)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    if (access.archive != focus.ref.key.archive) return
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = { DetailTopAppBar(stringResource(R.string.focus_new), onClose, actions = {
            IconButton(onClick = { tick++ }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.focus_refresh)) }
        }) }) { padding ->
            KeyedChanges(data, page, failed, focus, Modifier.padding(padding),
                onPage = { page = it }, onRetry = { tick++ }, onOpen = onOpen)
        }
    }
}

@Composable
private fun KeyedChanges(
    data: ChangePage?, page: Int, failed: Boolean, focus: FocusTopic, modifier: Modifier,
    onPage: (Int) -> Unit, onRetry: () -> Unit, onOpen: (RecordIdentity) -> Unit
) {
    key(page) {
        LazyColumn(modifier.fillMaxSize()) {
            item {
                Text(focus.ref.title.ifBlank { focus.ref.topicId }, Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                SmallNote(R.string.focus_unread)
                if (data?.local == true) SmallNote(R.string.focus_local)
                if (failed) {
                    SmallNote(R.string.focus_failure)
                    TextButton(onClick = onRetry, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.focus_retry))
                    }
                } else if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (data.items.isEmpty()) SmallNote(R.string.focus_changes_empty)
            }
            items(data?.items.orEmpty(), key = { it.ref.platformId }) { change ->
                val label = buildList {
                    add(stringResource(if (change.late) R.string.focus_late else R.string.focus_fresh))
                    change.floor?.let { add(stringResource(R.string.focus_floor, it)) }
                    change.author.takeIf { it.isNotBlank() }?.let { add(it) }
                }.joinToString(" · ")
                ListItem(
                    modifier = Modifier.clickable { onOpen(change.ref.target) },
                    overlineContent = { Text(label, color = MaterialTheme.colorScheme.primary) },
                    headlineContent = {
                        Text(change.ref.title.ifBlank { change.excerpt }.ifBlank { change.ref.platformId },
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    },
                    supportingContent = { Text(displayTime(change.capturedAt)) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
            }
            if (page > 0 || data?.hasMore == true) item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = page > 0, onClick = { onPage(page - 1) }) { Text(stringResource(R.string.focus_previous)) }
                    Text(stringResource(R.string.focus_page, page + 1), style = MaterialTheme.typography.labelLarge)
                    TextButton(enabled = data?.hasMore == true, onClick = { onPage(page + 1) }) { Text(stringResource(R.string.focus_next)) }
                }
            }
        }
    }
}
