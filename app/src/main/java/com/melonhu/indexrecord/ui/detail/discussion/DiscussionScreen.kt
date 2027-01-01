package com.melonhu.indexrecord.ui.detail.discussion

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionOrder
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.hasDiscussion
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.shouldFoldDescription
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.markdown.RenderMarkdownText
import com.melonhu.indexrecord.presentation.displayAuthor
import com.melonhu.indexrecord.presentation.displayPublishTime
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.SourceLinkAction
import com.melonhu.indexrecord.ui.detail.DetailLoadContent
import com.melonhu.indexrecord.viewmodel.DetailLoadState
import com.melonhu.indexrecord.ui.detail.history.RecordHistoryAction
import com.melonhu.indexrecord.viewmodel.DetailNavigationEntry
import com.melonhu.indexrecord.viewmodel.DetailNavigationViewModel
import com.melonhu.indexrecord.viewmodel.DiscussionState
import com.melonhu.indexrecord.viewmodel.DiscussionViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun discussionModel(entry: DetailNavigationEntry): DiscussionViewModel = viewModel(
    viewModelStoreOwner = entry,
    key = "discussion:${entry.key}",
    factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            DiscussionViewModel(entry.record.toDetailRecord(), requireNotNull(entry.directory)) as T
    }
)

/** Resolve a NAS summary on demand. A summary or failed read never opens an empty article. */
@Composable
private fun rememberOpener(
    model: DiscussionViewModel,
    onOpen: (UniversalRecord) -> Unit
): (DiscussionNode) -> Unit {
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error) Note("暂时无法读取正文，检查 NAS 连接后可再次点选。")
    return { node ->
        if (!pending && node.canOpen) {
            error = false
            pending = true
            scope.launch {
                try {
                    val record = model.resolve(node)
                    if (record != null) onOpen(record.toEntity()) else error = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = true
                } finally {
                    pending = false
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiscussionShortcuts(
    record: RecordContent,
    navigation: DetailNavigationViewModel,
    entry: DetailNavigationEntry
) {
    if (!record.hasDiscussion()) return
    val zhihu = record.platform == "zhihu"
    val forumQuotes = record.platform == "stage1st" || record.platform == "nga"
    val social = record.platform == "twitter" || record.platform == "bilibili"
    val previous = navigation.entries.takeWhile { it != entry }.lastOrNull { it.directory != null }
        ?.takeIf { it.record.platform == record.platform && entry in navigation.entries }
    val fromDirectory = previous?.let { discussionModel(it) }
    val directory = fromDirectory?.state?.collectAsState()?.value
    val context = directory?.takeIf { it.filter.view == DiscussionView.MEMBERS || social }?.page
    val available = context?.items.orEmpty().filter { it.canOpen }
    val position = available.indexOfFirst { it.id == record.identity.contentId }
    val open = if (fromDirectory != null && position >= 0) rememberOpener(fromDirectory) {
        if (navigation.entries.lastOrNull() === entry) {
            navigation.push(it)
            navigation.entries.lastOrNull()?.readingTopic = directory?.page?.topicId
        }
    } else null
    fun show(view: DiscussionView) = navigation.pushDiscussion(record.toEntity(), view)

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        FilterChip(false, { show(DiscussionView.MEMBERS) }, label = {
            Text(when {
                record.platform == "twitter" -> "查看对话串"
                record.platform == "bilibili" -> if (record.recordType == "comment") "所属内容与根评" else "根评目录"
                !zhihu -> "楼层目录"
                record.recordType == "comment" -> "所属回答与同题目录"
                else -> "同题回答"
            })
        })
        if (forumQuotes && record.recordType == "comment") {
            FilterChip(false, { show(DiscussionView.REFERENCES) }, label = { Text("引用与被引") })
        }
        com.melonhu.indexrecord.ui.reading.BranchAction(record, entry.readingArchive) { target ->
            if (navigation.entries.lastOrNull() === entry) navigation.push(target)
        }
        if (record.platform != "stage1st" || record.recordType != "comment") {
            FilterChip(false, { show(DiscussionView.REPLIES) }, label = {
                Text(when {
                    record.platform == "twitter" -> "这条的回复"
                    record.platform == "bilibili" -> if (record.recordType == "comment") "楼中楼" else "全部评论"
                    record.recordType == "answer" -> "查看评论"
                    else -> "回复路径"
                })
            })
        }
    }
    if (open != null && fromDirectory != null && context != null &&
        (available.size > 1 || context.previousPage != null || context.nextPage != null)) {
        val prev = position == 0 && context.previousPage != null
        val more = position == available.lastIndex && context.nextPage != null
        val unit = when { zhihu -> "答"; social -> "条"; else -> "楼" }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = position > 0 || prev, onClick = {
                if (prev) fromDirectory.requestPage(previous = true) else available.getOrNull(position - 1)?.let(open)
            }) { Text(if (prev) "加载前一页" else "上一$unit") }
            Text("${position + 1} / ${available.size}", Modifier.padding(vertical = 12.dp))
            TextButton(enabled = position < available.lastIndex || more, onClick = {
                if (more) fromDirectory.requestPage() else available.getOrNull(position + 1)?.let(open)
            }) { Text(if (more) "加载后一页" else "下一$unit") }
        }
        if (social) directory.remoteNotice?.let { Note(it) }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
internal fun DiscussionScreen(
    entry: DetailNavigationEntry,
    onBack: () -> Unit,
    onOpen: (UniversalRecord) -> Unit,
    listState: LazyListState
) {
    val seed = entry.record
    val zhihu = seed.platform == "zhihu"
    val bili = seed.platform == "bilibili"
    val x = seed.platform == "twitter"
    val seedId = seed.identity.contentId
    val scope = rememberCoroutineScope()
    val model = discussionModel(entry)
    val state by model.state.collectAsState()
    val retrying by model.isRetrying.collectAsState()
    val page = state.page
    androidx.compose.runtime.SideEffect { entry.readingTopic = page.topicId }
    val topic = page.topic?.record
    val isMembers = state.filter.view == DiscussionView.MEMBERS
    val selected = if (zhihu || bili) page.branch?.id else seedId
    val position = page.items.indexOfFirst { it.id == selected }
    var fullPath by rememberSaveable(seedId) { mutableStateOf(false) }
    val stored = page.items.count { it.canOpen }
    val summaries = page.items.count { it.state == RelatedTargetState.REFERENCE_ONLY }
    val missing = page.items.count { it.state == RelatedTargetState.MISSING }
    val description = topic?.takeIf { it.content.isNotBlank() && zhihu }?.let { recordBodyPresentation(it) }
    val foldable = zhihu && shouldFoldDescription(description?.content ?: page.description)
    var expanded by rememberSaveable(page.topicId) { mutableStateOf(false) }
    val heading = when {
        zhihu -> "同题回答"
        bili -> "根评目录"
        x -> "对话串"
        else -> "楼层目录"
    }
    val subject = when {
        x -> "原帖"
        bili -> if (page.topicId?.startsWith("bilibili_opus_") == true) "动态" else "视频"
        zhihu -> "问题"
        else -> "主帖"
    }
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            DetailTopAppBar(
                title = if (isMembers) heading else "讨论上下文",
                onBack = onBack,
                actions = {
                    if (topic != null && zhihu) {
                        RecordHistoryAction(topic.toEntity())
                        SourceLinkAction(resolveRecordSourceLink(topic), topic.platform)
                    } else if (x || bili) {
                        SourceLinkAction(resolveRecordSourceLink(seed, topic), seed.platform)
                    }
                }
            )
        }
    ) { padding ->
        DetailLoadContent(state.load, retrying, model::retryLocal, Modifier.padding(padding)) {
            if (isMembers && topic != null && entry.readingArchive.isNotBlank()) {
                com.melonhu.indexrecord.ui.reading.ForegroundVisit(
                    entry.readingArchive, topic, null, state.load == DetailLoadState.Ready, page.topicId
                )
            }
            Column(Modifier.fillMaxSize()) {
                val open = rememberOpener(model, onOpen)
                if (state.remoteBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "context") {
                        Text(
                            page.title.ifBlank { "${subject}标题未收录" },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 12.dp, bottom = 8.dp)
                        )
                        com.melonhu.indexrecord.ui.reading.ReadingProgressRow(seed, state, model, onOpen)
                        com.melonhu.indexrecord.ui.reading.BranchAction(seed, entry.readingArchive, onOpen)
                        when {
                            page.topicId == null && !state.remoteBusy -> Note("暂时无法确定所属主题，只展示可追溯的讨论。")
                            page.topic == null && page.topicId != null -> Note(when {
                                zhihu -> "问题原页未收录，按已有回答整理"
                                x -> "原帖未收录，仅展示能确认属于这段对话的内容"
                                bili -> "${subject}未收录，按评论区编号整理"
                                else -> "主帖未收录，按已有楼层整理"
                            })
                            foldable && !expanded -> {
                                val excerpt = page.description.ifBlank { page.topic?.excerpt.orEmpty() }
                                if (excerpt.isNotBlank()) Text(
                                    excerpt, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            description != null -> RenderMarkdownText(
                                markdown = description.content, contentFormat = description.contentFormat,
                                enableMath = description.enableMath, modifier = Modifier.fillMaxWidth(),
                                enableScroll = false, selectable = true, onImageClick = { _, _ -> }
                            )
                            page.description.isNotBlank() -> Text(page.description, style = MaterialTheme.typography.bodyMedium)
                            zhihu && page.topic != null -> Note("尚未收录问题描述")
                        }
                        if (foldable) TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "收起问题描述" else "展开问题描述")
                        }
                        if (page.tags.isNotEmpty()) Note(page.tags.joinToString("   ") { "#$it" })
                        page.topic?.takeIf { !zhihu && it.id != seedId }?.let { item ->
                            TextButton(onClick = { open(item) }) { Text("打开$subject · ${displayAuthor(item.author)}") }
                        }
                        page.branch?.takeIf { it.id != seedId && it.id != page.topic?.id }?.let { item ->
                            TextButton(onClick = { open(item) }, enabled = item.canOpen) {
                                val label = when {
                                    bili -> if (item.canOpen) "根评论" else "根评论尚未收录"
                                    x || page.partial -> "可追溯的上级"
                                    zhihu -> "所属回答"
                                    else -> "所属楼层"
                                }
                                Text(if (item.canOpen) "$label · ${displayAuthor(item.author)}" else label)
                            }
                        }
                        if (page.partial) Note("部分上级未收录，缺失的回复关系保留为空。")
                        val path = page.ancestors.filterNot { it.id == page.branch?.id || it.id == page.topic?.id }
                        if (path.isNotEmpty()) {
                            Note("回复路径")
                            if (path.size > 3) TextButton(onClick = { fullPath = !fullPath }) {
                                Text(if (fullPath) "收起路径" else "展开其余 ${path.size - 3} 条上级回复")
                            }
                            (if (fullPath) path else path.takeLast(3)).forEach { parent ->
                                TextButton(onClick = { open(parent) }, enabled = parent.canOpen) {
                                    Text("↳ ${displayAuthor(parent.author)}  ${parent.excerpt}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        page.target?.takeIf { (bili || x) && it.id != page.topic?.id }?.let { target ->
                            Note("当前 · ${displayAuthor(target.author)}")
                            Text(target.excerpt, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    item(key = "filters") {
                        DirectoryFilters(seed, state, heading, model)
                        state.remoteNotice?.let { Note(it) }
                        if (state.remoteRetry) TextButton(onClick = { model.requestPage() }) { Text("重新连接 NAS") }
                        val label = buildList {
                            add("已收录 $stored 条")
                            if (summaries > 0) add("仅有摘要 $summaries 条")
                            if (missing > 0) add("未收录 $missing 条")
                            if (page.nextPage != null || page.previousPage != null) add("NAS 已载入 ${state.remoteLoaded} / ${page.total}")
                        }.joinToString(" · ")
                        Note(label)
                        if (isMembers && (x || bili) && position >= 0) {
                            TextButton(onClick = {
                                // Context and filters occupy the first two lazy items.
                                scope.launch { listState.animateScrollToItem(position + 2) }
                            }) { Text(if (bili) "定位所属根评" else "定位当前发言") }
                        }
                        if (page.previousPage != null && !state.remoteRetry) {
                            TextButton(
                                onClick = { model.requestPage(previous = true) }, enabled = !state.remoteBusy,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("加载前一页 NAS 记录") }
                        }
                    }
                    items(page.items, key = { "member:${it.id}" }) { item ->
                        DiscussionCard(item, isMembers && selected == item.id, open)
                    }
                    if (page.nextPage != null && !state.remoteRetry) item(key = "more") {
                        TextButton(
                            onClick = { model.requestPage() }, enabled = !state.remoteBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (state.remoteBusy) "正在读取…" else "加载更多 NAS 记录") }
                    }
                    if (page.items.isEmpty() && !state.remoteBusy) item(key = "empty") {
                        Note(when (state.filter.view) {
                            DiscussionView.MEMBERS -> when {
                                x -> "没有符合条件的已收录发言"
                                bili -> "没有符合条件的已收录评论"
                                zhihu -> "没有符合条件的已收录回答"
                                else -> "没有符合条件的已收录楼层"
                            }
                            DiscussionView.REPLIES -> "未找到已收录的回复"
                            DiscussionView.REFERENCES -> "未找到可确认的楼层引用"
                            DiscussionView.BACKLINKS -> "未找到引用当前楼层的记录"
                        })
                    }
                    item { Spacer(Modifier.height(32.dp)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectoryFilters(
    seed: UniversalRecord,
    state: DiscussionState,
    heading: String,
    model: DiscussionViewModel
) {
    val filter = state.filter
    val focus = LocalFocusManager.current
    val isForum = seed.platform in setOf("nga", "stage1st", "tieba")
    val x = seed.platform == "twitter"
    val bili = seed.platform == "bilibili"
    val showReferences = seed.platform == "nga" || seed.platform == "stage1st"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (view in DiscussionView.entries) {
            if (!showReferences && view in setOf(DiscussionView.REFERENCES, DiscussionView.BACKLINKS)) continue
            if (view == DiscussionView.REPLIES && seed.platform == "stage1st" && seed.recordType == "comment") continue
            FilterChip(
                selected = filter.view == view,
                onClick = { model.selectView(view) },
                label = {
                    Text(when (view) {
                        DiscussionView.MEMBERS -> heading
                        DiscussionView.REPLIES -> when {
                            bili -> if (seed.recordType == "comment") "楼中楼" else "全部评论"
                            seed.recordType == "answer" -> "回答评论"
                            else -> "回复"
                        }
                        DiscussionView.REFERENCES -> "引用来源"
                        DiscussionView.BACKLINKS -> "被引用"
                    })
                }
            )
        }
    }
    var query by rememberSaveable(filter.view) { mutableStateOf(filter.query) }
    OutlinedTextField(
        value = query, singleLine = true, modifier = Modifier.fillMaxWidth(),
        onValueChange = { value ->
            query = value.take(120)
            model.setFilter(filter.copy(query = query))
        },
        placeholder = { Text(if (isForum) "搜内容、作者，或输入 #23 定位楼层" else "搜索作者或内容") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        trailingIcon = if (query.isEmpty()) null else {
            { TextButton(onClick = { query = ""; model.setFilter(filter.copy(query = "")) }) { Text("清空") } }
        }
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (filter.view != DiscussionView.REFERENCES) {
            for (order in DiscussionOrder.entries) {
                if (order == DiscussionOrder.VOTES && (isForum || filter.view != DiscussionView.MEMBERS)) continue
                FilterChip(filter.order == order, { model.setFilter(filter.copy(order = order)) }, label = {
                    Text(when (order) {
                        DiscussionOrder.ORIGINAL -> if (isForum) "按楼层" else "按时间"
                        DiscussionOrder.LATEST -> "最新发布"
                        DiscussionOrder.CAPTURED -> "最近收录"
                        DiscussionOrder.VOTES -> "按赞同"
                    })
                })
            }
        }
        val owner = state.page.topic?.authorId.orEmpty()
        val current = state.page.target?.authorId?.ifBlank { null } ?: seed.authorId
        fun toggle(id: String) = model.setFilter(filter.copy(authorId = if (filter.authorId == id) "" else id))
        if (x && owner.isNotBlank() && current != owner) {
            FilterChip(filter.authorId == owner, { toggle(owner) }, label = { Text("只看原帖作者") })
        }
        if ((x || bili) && current.isNotBlank()) {
            FilterChip(filter.authorId == current, { toggle(current) }, label = { Text("只看当前作者") })
        }
        if (isForum && owner.isNotBlank()) {
            FilterChip(filter.authorId == owner, { toggle(owner) }, label = { Text("只看楼主") })
        }
        if (isForum && current.isNotBlank() && current != owner) {
            FilterChip(filter.authorId == current, { toggle(current) }, label = { Text("只看此人") })
        }
    }
}

@Composable
private fun DiscussionCard(item: DiscussionNode, selected: Boolean, open: (DiscussionNode) -> Unit) {
    Surface(
        onClick = { open(item) },
        enabled = item.canOpen,
        modifier = Modifier.fillMaxWidth(),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(Modifier.padding(12.dp)) {
            val heading = buildList {
                if (selected) add("当前")
                item.floor?.let { add("$it 楼") }
                add(displayAuthor(item.author))
            }
            Text(heading.joinToString(" · "), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
            if (item.excerpt.isNotBlank()) Text(
                item.excerpt, maxLines = 4, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp)
            )
            val meta = buildList {
                add(when (item.state) {
                    RelatedTargetState.REFERENCE_ONLY -> "仅有摘要"
                    RelatedTargetState.MISSING -> "引用楼层尚未收录"
                    RelatedTargetState.RECORDED -> if (item.record == null || item.record.id < 0) "NAS 已收录" else "本机已收录"
                })
                item.votes?.let { if (it > 0) add("$it 赞") }
                item.replies?.let { if (it > 0) add("已存 $it 条回复") }
                if (item.references.isNotEmpty()) add("引用 ${item.references.size} 条")
                if (item.backlinks > 0) add("被引用 ${item.backlinks} 次")
                if (item.published > 0) add(displayPublishTime(item.published))
            }
            Note(meta.joinToString(" · "))
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 4.dp)
    )
}
