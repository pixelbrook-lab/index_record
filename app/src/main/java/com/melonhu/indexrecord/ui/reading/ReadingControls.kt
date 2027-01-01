package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.PinSummary
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.reading.ReadingMark
import com.melonhu.indexrecord.reading.ShelfKey
import com.melonhu.indexrecord.viewmodel.DetailNavigationEntry
import com.melonhu.indexrecord.viewmodel.DiscussionState
import com.melonhu.indexrecord.viewmodel.DiscussionViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun currentShelf(archive: String): Boolean {
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry ?: return true
    SideEffect { entry.attachReadingArchive(archive) }
    return entry.readingArchive.isBlank() || entry.readingArchive == archive
}

/** Keep the visit outside of the lazy header. Scrolling, recomposition, and returning
 * from a child entry must not consume unread items or move a position backwards. */
@Composable
internal fun RecordVisit(record: RecordContent, parent: RecordContent?, ready: Boolean) {
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry
    val access by ReadingLibrary.access.collectAsState()
    if (!currentShelf(access.archive)) return
    ForegroundVisit(access.archive, record, parent, ready)
    var noted by rememberSaveable(record.platform, record.platformId) { mutableStateOf(false) }
    LaunchedEffect(record.platform, record.platformId, ready, access.archive) {
        if (!noted && ready && access.archive.isNotEmpty() && entry?.removed != true) {
            noted = true
            ReadingLibrary.opened(access.archive, record, parent, entry?.readingTopic)
        }
    }
}

internal fun PinSummary.status() = when {
    !withImages -> "仅正文"
    expected == 0 -> "正文 · 未发现图片"
    saved == expected -> "正文 · $saved 张图片"
    else -> "正文 · 图片 $saved/$expected"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingToolbar(record: RecordContent, topic: String? = null, privateCopy: ShelfKey? = null) {
    val access by ReadingLibrary.access.collectAsState()
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry
    if (access.archive.isBlank() || record.platformId.isBlank()) return
    if (privateCopy == null && !currentShelf(access.archive)) {
        Text("资料库已切换，请重新打开详情。", style = MaterialTheme.typography.bodySmall)
        return
    }
    val key = privateCopy ?: ShelfKey(access.archive, record.identity)
    if (!access.canReadCopy(key.archive)) return
    ArchiveBanner(record)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (privateCopy == null) FocusButton(record, topic ?: entry?.readingTopic)
        OfflineChip(key, record, topic ?: entry?.readingTopic, privateCopy != null)
        if (privateCopy == null) ReadingActions(record)
        if (privateCopy == null && access.research) com.melonhu.indexrecord.ui.research.AddToTopic(record)
    }
}

@Composable
private fun OfflineChip(key: ShelfKey, record: RecordContent, topic: String?, privateCopy: Boolean) {
    val revision by ReadingLibrary.revision.collectAsState()
    val jobs by ReadingLibrary.working.collectAsState()
    val busy = key in jobs
    var summary by remember(key) { mutableStateOf<PinSummary?>(null) }
    var menu by remember(key) { mutableStateOf(false) }
    var preview by remember(key) { mutableStateOf(false) }
    var remove by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, revision) { summary = runCatching { ReadingLibrary.summary(key) }.getOrNull() }
    Box {
        FilterChip(selected = summary != null, onClick = { menu = true }, label = {
            Text(when {
                busy -> summary?.takeIf { it.expected > 0 }?.let { "保存图片 ${it.saved}/${it.expected}" } ?: "保存中"
                summary == null -> "离线保留"
                else -> "离线 · ${summary?.status()}"
            })
        })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (busy) {
                DropdownMenuItem(text = { Text("停止保存") }, onClick = { menu = false; ReadingLibrary.cancel(key) })
            } else {
                if (summary != null && !privateCopy) {
                    DropdownMenuItem(text = { Text("查看离线副本") }, onClick = { menu = false; preview = true })
                }
                DropdownMenuItem(text = { Text("仅保留正文") }, onClick = {
                    menu = false
                    ReadingLibrary.keep(key, record, false, topic)
                })
                DropdownMenuItem(text = {
                    Text(if (summary?.let { it.saved < it.expected } == true) "补存缺失图片" else "保留正文和图片")
                }, onClick = {
                    menu = false
                    ReadingLibrary.keep(key, record, true, topic)
                })
                if (summary != null) {
                    DropdownMenuItem(text = { Text("取消离线保留") }, onClick = { menu = false; remove = true })
                }
            }
        }
    }
    if (preview) OfflineReader(key) { preview = false }
    if (remove) AlertDialog(
        onDismissRequest = { remove = false },
        title = { Text("取消离线保留？") },
        text = { Text("将删除手机上的离线副本和单独保留的图片。采集记录和 NAS 归档不变，之后冷数据清理可移除本机的这条记录。") },
        confirmButton = { TextButton(onClick = { remove = false; ReadingLibrary.remove(key) }) { Text("取消保留") } },
        dismissButton = { TextButton(onClick = { remove = false }) { Text("继续保留") } }
    )
}

/** If a local copy exists the user can read immediately without waiting for a NAS timeout. */
@Composable
internal fun rememberReadingOpener(onOpen: (UniversalRecord) -> Unit): (RecordIdentity) -> Unit {
    val access by ReadingLibrary.access.collectAsState()
    val scope = rememberCoroutineScope()
    var pending by remember(access.archive) { mutableStateOf(false) }
    var failed by remember(access.archive) { mutableStateOf(false) }
    var offline by remember(access.archive) { mutableStateOf<ShelfKey?>(null) }
    if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) Text("本机未找到正文。请确认 NAS 连接和详情回源设置后再试。", style = MaterialTheme.typography.bodySmall)
    offline?.let { OfflineReader(it) { offline = null } }
    return { identity ->
        if (!pending) {
            val key = ShelfKey(access.archive, identity)
            pending = true
            failed = false
            scope.launch {
                try {
                    val saved = ReadingLibrary.summary(key)
                    val record = ReadingLibrary.resolve(key, allowRemote = saved == null)
                    if (ReadingLibrary.access.value.archive != key.archive) return@launch
                    when {
                        record != null -> onOpen(record)
                        saved != null -> offline = key
                        else -> failed = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                } finally {
                    pending = false
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingProgressRow(
    seed: RecordContent, state: DiscussionState, model: DiscussionViewModel, onOpen: (UniversalRecord) -> Unit
) {
    val access by ReadingLibrary.access.collectAsState()
    val revision by ReadingLibrary.revision.collectAsState()
    val page = state.page
    if (!currentShelf(access.archive)) {
        Text("资料库已切换，请重新打开目录。", style = MaterialTheme.typography.bodySmall)
        return
    }
    if (seed.platform == "zhihu" && page.topic?.record != null) {
        ReadingToolbar(page.topic.record, page.topicId)
    } else if (page.topicId != null) {
        FocusButton(seed, page.topicId)
    }
    if (access.archive.isBlank()) return
    val key = ReadingMark.key(access.archive, seed.platform, page.topicId) ?: return
    var progress by remember(key) { mutableStateOf<ReadingMark?>(null) }
    LaunchedEffect(key, revision) { progress = runCatching { ReadingLibrary.progress(key) }.getOrNull() }
    LaunchedEffect(key, access.connected) { ReadingLibrary.refresh(key) }
    val mark = progress ?: return
    val open = rememberReadingOpener(onOpen)
    Text("上次阅读 · ${displayTime(mark.openedAt)}", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (mark.target != page.topic?.record?.identity || seed.platform != "zhihu") {
            FilterChip(false, { open(mark.target) }, label = {
                Text(mark.floor?.let { "继续阅读 · $it 楼" } ?: "继续阅读")
            })
        }
        if (state.filter.view == DiscussionView.MEMBERS && mark.seenThrough > 0) {
            val active = state.filter.sinceMillis != null
            FilterChip(active, {
                model.setFilter(state.filter.copy(sinceMillis = if (active) null else mark.seenThrough))
            }, label = { Text("新增收录") })
        }
    }
}
