package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.*
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BranchAction(record: RecordContent, archive: String, onOpen: (UniversalRecord) -> Unit) {
    val access by ReadingLibrary.access.collectAsState()
    if (!access.branches || !access.connected || access.archive != archive) return
    var show by rememberSaveable(archive, record.platform, record.platformId) { mutableStateOf(false) }
    FilterChip(false, { show = true }, label = { Text(stringResource(R.string.branch_entry)) })
    if (show) {
        val main = record.recordType in setOf("post", "question", "lou", "opus", "video")
        BranchReader(access, BranchQuery(record.identity, topic = main), { show = false }) { id ->
            val target = ReadingLibrary.resolve(ShelfKey(access.archive, id), allowRemote = true)
            if (target == null || ReadingLibrary.access.value.archive != access.archive) false
            else { show = false; onOpen(target); true }
        }
    }
}

@Composable
internal fun BranchShelf(access: ShelfAccess, open: (RecordIdentity) -> Unit) {
    var show by rememberSaveable(access.archive) { mutableStateOf(false) }
    FilterChip(false, { show = true }, label = { Text(stringResource(R.string.branch_shelf)) })
    if (show) BranchReader(access, BranchQuery(), { show = false }) { id ->
        if (ReadingLibrary.access.value.archive != access.archive) false
        else { show = false; open(id); true }
    }
}

@Composable
private fun BranchReader(
    access: ShelfAccess, initial: BranchQuery, close: () -> Unit, open: suspend (RecordIdentity) -> Boolean
) {
    var query by remember(initial) { mutableStateOf(initial) }
    var previous by remember(initial) { mutableStateOf(initial) }
    var revision by remember { mutableIntStateOf(0) }
    var data by remember(query, revision) { mutableStateOf<BranchPage?>(null) }
    var error by remember(query, revision) { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val back: () -> Unit = {
        if (initial.target == null && query.target != null) query = previous else close()
    }
    LaunchedEffect(access, query, revision) {
        try {
            val result = BranchFocus.read(access, query)
            if (query.page > 0 && result.items.isEmpty()) {
                query = query.copy(page = ((result.total - 1) / result.size).coerceAtLeast(0))
            } else data = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = if (e is NasHttpFailure && e.code == 404) R.string.branch_unknown else R.string.branch_failed
        }
    }

    fun perform(failure: Int, action: suspend () -> Boolean) {
        if (pending) return
        pending = true
        error = 0
        scope.launch {
            try {
                if (!action()) error = failure
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = failure
            } finally {
                pending = false
            }
        }
    }

    fun toggle(id: RecordIdentity, at: Long) = perform(R.string.branch_follow_failed) {
        BranchFocus.toggle(access, id, at)
        query = query.copy(page = 0, mode = "all")
        revision++
        true
    }
    fun openItem(id: RecordIdentity) = perform(R.string.branch_open_failed) { open(id) }

    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val target = query.target
        val result = data
        Scaffold(topBar = {
            DetailTopAppBar(stringResource(if (target == null) R.string.branch_shelf else R.string.branch_entry),
                back, actions = {
                    IconButton(onClick = { revision++ }, enabled = !pending) {
                        Icon(Icons.Outlined.Refresh, stringResource(R.string.focus_refresh))
                    }
                })
        }) { insets ->
            Column(Modifier.padding(insets).fillMaxSize()) {
                if ((result == null && error == 0) || pending) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error != 0) {
                    Text(stringResource(error), Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { revision++ }, Modifier.padding(horizontal = 8.dp)) {
                        Text(stringResource(R.string.focus_refresh))
                    }
                }
                if (target != null) {
                    BranchFilters(query, result?.summary, !pending) { query = it.copy(page = 0) }
                }
                if (result == null) return@Column
                key(query) {
                    LazyColumn(Modifier.weight(1f)) {
                        val summary = result.summary
                        if (target != null && summary != null) item {
                            BranchOverview(summary, query, enabled = !pending,
                                toggle = { toggle(target, summary.followedAt) },
                                open = if (initial.target == null) ({ openItem(target) }) else null)
                        }
                        if (result.items.isEmpty()) item {
                            Text(stringResource(if (target == null) R.string.branch_empty else R.string.branch_empty_filtered),
                                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        items(result.items, key = { it.identity.toString() }) { row ->
                            BranchItem(row, shelf = target == null, enabled = !pending,
                                remove = { toggle(row.identity, row.followedAt) },
                                open = {
                                    if (target != null) openItem(row.identity)
                                    else {
                                        previous = query
                                        query = BranchQuery(row.identity, mode = if (row.fresh + row.late > 0) "updates" else "all")
                                    }
                                })
                        }
                    }
                }
                if (result.total > result.size) Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { query = query.copy(page = query.page - 1) }, enabled = !pending && query.page > 0) {
                        Text(stringResource(R.string.focus_previous))
                    }
                    Text("${query.page + 1} / ${(result.total - 1) / result.size + 1} · ${result.total} 条",
                        style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { query = query.copy(page = query.page + 1) },
                        enabled = !pending && (query.page + 1) * result.size < result.total) {
                        Text(stringResource(R.string.focus_next))
                    }
                }
            }
        }
    }
}

@Composable
private fun BranchFilters(
    query: BranchQuery, stats: BranchSummary?, enabled: Boolean, update: (BranchQuery) -> Unit
) {
    val range = remember(query.since) {
        if (query.since == 0L) 0 else if (System.currentTimeMillis() - query.since < 2 * DAY) 1
        else if (System.currentTimeMillis() - query.since < 8 * DAY) 7 else 30
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(!query.topic, { update(query.copy(topic = false, mode = "all")) },
            label = { Text("本条分支") }, enabled = enabled)
        FilterChip(query.topic, { update(query.copy(topic = true, mode = "all")) },
            label = { Text("整个主题") }, enabled = enabled)
        BranchMenu(listOf(0 to "全部时间", 1 to "24 小时", 7 to "近 7 天", 30 to "近 30 天"),
            range, enabled) { days -> update(query.copy(since = if (days == 0) 0 else System.currentTimeMillis() - days * DAY)) }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BranchMenu(listOf("all" to "全部内容", "substantial" to "精简阅读", "author" to "只看原作者",
            "images" to "带图", "links" to "含链接", "long" to "80 字以上", "versions" to "多版本"),
            query.filter, enabled) { update(query.copy(filter = it)) }
        if ((stats?.followedAt ?: 0) > 0 || query.mode != "all") BranchMenu(
            listOf("all" to "全部进度", "updates" to "新增和补录", "new" to "只看新增", "late" to "只看补录"),
            query.mode, enabled) { update(query.copy(mode = it)) }
        if (query.filter != "all" || query.mode != "all" || query.since > 0) {
            TextButton(enabled = enabled, onClick = { update(BranchQuery(query.target, query.topic)) }) { Text("重置") }
        }
    }
}

private const val DAY = 86_400_000L

@Composable
private fun <T> BranchMenu(options: List<Pair<T, String>>, selected: T, enabled: Boolean, choose: (T) -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected != options.first().first, { show = true }, enabled = enabled, label = {
            Text(options.first { it.first == selected }.second + " ▾")
        })
        DropdownMenu(show, { show = false }) {
            for ((value, label) in options) DropdownMenuItem(text = { Text(label) },
                onClick = { show = false; choose(value) })
        }
    }
}

@Composable
private fun BranchOverview(
    summary: BranchSummary, query: BranchQuery, enabled: Boolean, toggle: () -> Unit, open: (() -> Unit)?
) {
    var help by remember { mutableStateOf(false) }
    val followed = summary.followedAt > 0
    Surface(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (summary.text.isNotBlank()) Text(summary.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
            if (followed) {
                Text("关注后未读 · 新增 ${summary.fresh} 条 · 补录 ${summary.late} 条",
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            }
            Text(buildList {
                add("时段内 ${summary.count} 条")
                if (summary.ownerKnown) add("原作者 ${summary.owner}")
                add("带图 ${summary.images}")
                add("链接 ${summary.links}")
                if (summary.versions > 0) add("多版本 ${summary.versions}")
            }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            if (!summary.ownerKnown && query.filter == "author") Text("未收录可确认的原作者编号",
                style = MaterialTheme.typography.labelMedium)
            if (!query.topic && summary.anchorVersions) Text("起始内容有不同的文字版本，可在详情比较",
                style = MaterialTheme.typography.labelMedium)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                if (!query.topic) TextButton(onClick = toggle, enabled = enabled) {
                    Text(stringResource(if (followed) R.string.branch_remove else R.string.branch_follow))
                }
                if (open != null) TextButton(onClick = open, enabled = enabled) { Text("打开起始内容") }
                TextButton(onClick = { help = !help }) { Text(if (help) "收起说明" else "统计说明") }
            }
            if (help) {
                Text(stringResource(R.string.branch_scope_help), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.branch_times_help), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BranchItem(row: BranchRow, shelf: Boolean, enabled: Boolean, remove: () -> Unit, open: () -> Unit) {
    val label = buildList {
        if (shelf) add(PlatformCatalog.displayName(row.identity.platform))
        when (row.kind) { "new" -> add("新增"); "late" -> add("补录") }
        row.floor?.let { add(stringResource(R.string.focus_floor, it)) }
        if (row.author.isNotBlank()) add(row.author)
        if (row.owner) add("原作者")
        when (row.relation) { "quote" -> add("引用"); "reply" -> add("回复") }
        if (row.images) add("带图")
        if (row.links) add("含链接")
        if (row.versions) add("多版本")
    }.joinToString(" · ")
    ListItem(
        modifier = Modifier.clickable(enabled = enabled && row.stored, onClick = open),
        overlineContent = { Text(label, color = MaterialTheme.colorScheme.primary) },
        headlineContent = {
            Text(row.excerpt.ifBlank { row.title }.ifBlank { row.identity.contentId },
                maxLines = 3, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            if (!row.stored) TextButton(onClick = remove, enabled = enabled) { Text(stringResource(R.string.branch_remove)) }
            else if (shelf) Text("未读 · 新增 ${row.fresh} · 补录 ${row.late}")
            else Text(displayTime(row.stamp))
        }
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
}
