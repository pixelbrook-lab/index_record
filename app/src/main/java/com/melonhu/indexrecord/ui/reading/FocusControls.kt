package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdded
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.model.ArchiveVisibility
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.archiveNotice
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.FocusLibrary
import com.melonhu.indexrecord.reading.FocusState
import com.melonhu.indexrecord.reading.FocusTopic
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.reading.TopicRef
import com.melonhu.indexrecord.viewmodel.DetailNavigationEntry
import kotlinx.coroutines.delay

/** Detail destinations only. Scrolling, reopening a modal, recomposition and network
 * refreshes do not count. A page covered before it became visible has no event. */
@Composable
internal fun ForegroundVisit(
    archive: String, record: RecordContent, parent: RecordContent?, ready: Boolean,
    topic: String? = null
) {
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry
    val focused = LocalWindowInfo.current.isWindowFocused
    val current by rememberUpdatedState(record)
    val owner by rememberUpdatedState(parent)
    var noted by rememberSaveable(archive, record.platform, record.platformId) { mutableStateOf(false) }
    LaunchedEffect(archive, record.platform, record.platformId, ready, focused) {
        if (!ready || !focused || noted || archive.isBlank()) return@LaunchedEffect
        delay(1_000)
        if (entry?.removed == true || !ReadingLibrary.access.value.canReadCopy(archive)) return@LaunchedEffect
        noted = true
        FocusLibrary.opened(archive, current, owner, topic ?: entry?.readingTopic)
    }
}

@Composable
internal fun ArchiveBanner(record: RecordContent) {
    val event = remember(record.extraMetadata) { record.archiveNotice() } ?: return
    val label = stringResource(if (event.state == ArchiveVisibility.DELETED)
        R.string.archive_deleted else R.string.archive_hidden)
    val body = if (event.bodyTime != null && record.content.isNotBlank())
        stringResource(R.string.archive_kept, displayTime(event.bodyTime))
    else stringResource(R.string.archive_not_saved)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.VisibilityOff, null)
            Text("$label · $body", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun FocusButton(record: RecordContent, topic: String?) {
    val access by ReadingLibrary.access.collectAsState()
    val revision by FocusLibrary.revision.collectAsState()
    var ref by remember(access.archive, record.platformId, topic) { mutableStateOf<TopicRef?>(null) }
    LaunchedEffect(access.archive, record.platformId, topic) {
        ref = runCatching { FocusLibrary.resolve(access.archive, record, null, topic) }.getOrNull()
    }
    val focus = ref ?: return
    var row by remember(focus.key) { mutableStateOf<FocusTopic?>(null) }
    var ready by remember(focus.key) { mutableStateOf(false) }
    LaunchedEffect(focus.key, revision) {
        val captured = revision
        val local = runCatching { FocusLibrary.local(focus.key) }
        if (captured == FocusLibrary.revision.value) {
            row = local.getOrNull()
            ready = local.isSuccess
        }
    }
    LaunchedEffect(focus.key, access.supportsActivity) {
        if (access.supportsActivity) FocusLibrary.refresh(access, ref = focus)
    }
    val followed = row?.state == FocusState.FOLLOWED
    FilterChip(
        selected = followed,
        onClick = {
            ready = false
            FocusLibrary.change(focus, if (followed) FocusState.DEFAULT else FocusState.FOLLOWED)
        },
        enabled = ready,
        leadingIcon = if (followed) ({ Icon(Icons.Outlined.BookmarkAdded, null) }) else null,
        label = { Text(stringResource(if (followed) R.string.focus_yes else R.string.focus_add)) }
    )
}
