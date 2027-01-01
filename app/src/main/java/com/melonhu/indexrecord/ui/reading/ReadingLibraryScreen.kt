package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import com.melonhu.indexrecord.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.markdown.RenderMarkdownDocument
import com.melonhu.indexrecord.presentation.displayAuthor
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.PinSummary
import com.melonhu.indexrecord.reading.DEVICE_SHELF
import com.melonhu.indexrecord.reading.FocusSection
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.reading.ReadingMark
import com.melonhu.indexrecord.reading.SavedArticle
import com.melonhu.indexrecord.reading.ShelfKey
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.ImageViewerDialog
import kotlinx.coroutines.CancellationException

@Composable
internal fun ReadingLibraryScreen(onBack: () -> Unit, onOpen: (UniversalRecord) -> Unit) {
    val access by ReadingLibrary.access.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var page by rememberSaveable(access.archive) { mutableStateOf("") }
    val open = rememberReadingOpener(onOpen)
    BackHandler(page.isNotBlank()) { page = "" }
    if (page == "research") {
        com.melonhu.indexrecord.ui.research.ResearchScreen({ page = "" }) { platform, id ->
            open(RecordIdentity.of(platform,id))
        }
        return
    }
    if (page == "passages") {
        Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = { DetailTopAppBar("我的摘录", { page = "" }) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                PassageShelf(access.archive) { p ->
                    PassageJump.request(p)
                    open(p.key.identity)
                }
            }
        }
        return
    }
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            DetailTopAppBar("阅读", onBack, actions = {
                TextButton({ page = "passages" }) { Text("摘录") }
                if (access.archive != DEVICE_SHELF && access.archive.isNotEmpty()) {
                    TextButton({ page = "research" }) { Text("资料库") }
                }
            })
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            PrimaryTabRow(selectedTabIndex = tab) {
                val compact = LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale < 330
                listOf(if (compact) R.string.ux_recent else R.string.ux_continue,
                    if (compact) R.string.focus_tab_short else R.string.focus_tab,
                    if (compact) R.string.focus_repeat_short else R.string.focus_repeat,
                    R.string.ux_offline_tab, R.string.ux_library_tab).forEachIndexed { index, title ->
                    Tab(selected = index == tab, onClick = { tab = index }) {
                        Text(stringResource(title), modifier = Modifier.padding(vertical = 14.dp),
                            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            key(access.archive) {
                if (access.archive.isEmpty()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    when (tab) {
                        0 -> {
                            LaunchedEffect(access.connected) { ReadingLibrary.refresh() }
                            RecentReads(access.archive, onOpen)
                        }
                        1 -> FocusList(access, FocusSection.FOLLOWED, rememberReadingOpener(onOpen))
                        2 -> FocusList(access, FocusSection.REPEATED, rememberReadingOpener(onOpen))
                        3 -> OfflineList(access.archive)
                        else -> ReadingLibraryCollection(rememberReadingOpener(onOpen))
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentReads(archive: String, onOpen: (UniversalRecord) -> Unit) {
    val revision by ReadingLibrary.revision.collectAsState()
    val open = rememberReadingOpener(onOpen)
    var rows by remember { mutableStateOf<List<ReadingMark>?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        try {
            rows = ReadingLibrary.recent(archive)
            error = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
        }
    }
    if (error) Note("无法读取本机阅读进度。")
    val marks = rows ?: return
    if (marks.isEmpty()) Note("打开讨论里的正文或回复后，这里会保留每个主题最后阅读的位置。")
    LazyColumn(Modifier.fillMaxSize()) {
        items(marks, key = { it.key.identity.toString() }) { mark ->
            val label = buildList {
                add(PlatformCatalog.displayName(mark.key.identity.platform))
                mark.floor?.let { add("$it 楼") }
                add(displayTime(mark.openedAt))
            }
            RowTitle(mark.title.ifBlank { mark.key.identity.contentId }, label.joinToString(" · ")) { open(mark.target) }
        }
    }
}

@Composable
private fun OfflineList(archive: String) {
    val revision by ReadingLibrary.revision.collectAsState()
    var rows by remember { mutableStateOf<List<PinSummary>?>(null) }
    var selected by remember { mutableStateOf<ShelfKey?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        try {
            rows = ReadingLibrary.offlineList(archive)
            error = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
        }
    }
    selected?.let { OfflineReader(it) { selected = null } }
    if (error) Note("无法读取本机离线列表。")
    val pins = rows ?: return
    var device by rememberSaveable(archive) { mutableStateOf(false) }
    val count = pins.count { it.key.archive == DEVICE_SHELF }
    val canSelectDevice = archive != DEVICE_SHELF && count > 0
    if (canSelectDevice) {
        FilterChip(device, { device = !device }, modifier = Modifier.padding(horizontal = 16.dp),
            label = { Text("查看配对前保留的副本 · $count") })
    }
    val section = if (canSelectDevice && device) DEVICE_SHELF else archive
    val visible = pins.filter { it.key.archive == section }
    if (visible.isEmpty()) Note("在详情页点“离线保留”，可单独保存正文或连同图片一起保存。")
    LazyColumn(Modifier.fillMaxSize()) {
        items(visible, key = { it.key.toString() }) { info ->
            val platform = PlatformCatalog.displayName(info.key.identity.platform)
            RowTitle(info.title, "$platform · ${info.status()} · ${displayTime(info.keptAt, "MM-dd HH:mm")}") {
                selected = info.key
            }
        }
    }
}

@Composable
private fun RowTitle(title: String, subtitle: String, click: () -> Unit) {
    ListItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(subtitle) },
        modifier = Modifier.fillMaxWidth().clickable(onClick = click)
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

@Composable
private fun Note(text: String) {
    Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun OfflineReader(key: ShelfKey, deviceCollection: Boolean = false, onClose: () -> Unit) {
    val access by ReadingLibrary.access.collectAsState()
    val jobs by ReadingLibrary.working.collectAsState()
    val revision by ReadingLibrary.revision.collectAsState()
    var article by remember(key) { mutableStateOf<SavedArticle?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    var noted by rememberSaveable { mutableStateOf(false) }
    var images by remember { mutableStateOf(emptyList<String>()) }
    var current by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, access.archive, key in jobs, revision) {
        if (!access.canReadCopy(key.archive)) {
            onClose()
            return@LaunchedEffect
        }
        if (article != null && key in jobs) return@LaunchedEffect
        try {
            // A quick unpin can finish between UI frames. Observe the durable revision
            // too, without parsing the whole document for unrelated progress changes.
            if (article != null && article?.item?.summary == ReadingLibrary.summary(key)) {
                return@LaunchedEffect
            }
            val copy = if(deviceCollection) ReadingLibrary.deviceCollectionArticle(key) else ReadingLibrary.read(key)
            if (copy == null) {
                if(deviceCollection) failed=true else onClose()
                return@LaunchedEffect
            }
            article = copy
            failed = false
            if (!noted && !deviceCollection) {
                noted = true
                ReadingLibrary.opened(key.archive, copy.item.record, null, copy.item.topic)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = { DetailTopAppBar(if(deviceCollection) "配对前的收藏" else "离线副本", onClose) }) { padding ->
            article?.item?.let {
                ForegroundVisit(key.archive, it.record, null, !failed && !deviceCollection, it.topic)
            }
            LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
                if (failed) item { Note(if(deviceCollection) "本机没有可打开的原文或离线副本，收藏信息仍保留。"
                    else "离线副本暂时无法打开，请从原详情重新保留。") }
                val copy = article
                if (copy == null && !failed) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (copy != null) {
                    val item = copy.item
                    val info = item.summary
                    item {
                        Text(info.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        val source = if(info.keptAt==0L) "本机原文" else displayTime(info.keptAt)+" 保留"
                        Text("${displayAuthor(item.record.authorName)} · $source",
                            Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                        if (!deviceCollection) ReadingToolbar(item.record, item.topic, privateCopy = key)
                        if (!deviceCollection && info.expected > info.saved && key !in jobs) {
                            Text("还有 ${info.expected - info.saved} 张图片未保存。点上方离线按钮可重试。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        }
                        Text("只保留所选内容，不含下方回复和视频。", Modifier.padding(bottom = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    item {
                        RenderMarkdownDocument(
                            document = copy.document, enableScroll = false, selectable = true,
                            onImageClick = { urls, index -> images = urls; current = index },
                            onLinkClick = {}
                        )
                    }
                }
            }
        }
        if (images.isNotEmpty()) ImageViewerDialog(images, current) { images = emptyList() }
    }
}
