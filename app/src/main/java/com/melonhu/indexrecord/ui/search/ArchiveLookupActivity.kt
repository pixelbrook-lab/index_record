package com.melonhu.indexrecord.ui.search

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.ImageSearch
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.settings.LocaleHelper
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.filterPlatformLabel
import com.melonhu.indexrecord.ui.theme.IndexRecordTheme
import com.melonhu.indexrecord.viewmodel.DetailNavigationViewModel
import com.melonhu.indexrecord.viewmodel.SettingsViewModel
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException

/** Shares carry untrusted clues, never a record ID, an authenticated operation or an auto-submit. */
class ArchiveLookupActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = intent.action == Intent.ACTION_SEND
        if (!shared && intent.action != OPEN) return finish()
        val image = shared && intent.type?.startsWith("image/") == true
        val incoming = runCatching {
            when {
                image -> null
                !shared || intent.type == "text/plain" ->
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(::safeLookupText)
                else -> null
            }
        }.getOrNull()
        val media = if (image && intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
            runCatching {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            }.getOrNull()?.takeIf { it.scheme == "content" }
        } else null
        val initialMode = when {
            image -> LookupMode.IMAGE
            shared -> LookupMode.POST
            else -> runCatching { LookupMode.valueOf(intent.getStringExtra("mode").orEmpty()) }
                .getOrDefault(LookupMode.POST)
        }
        enableEdgeToEdge()
        setContent {
            val settings: SettingsViewModel = viewModel()
            val theme by settings.themeMode.collectAsState()
            val accent by settings.themeColor.collectAsState()
            val dynamic by settings.monetDynamicColor.collectAsState()
            IndexRecordTheme(theme, accent, dynamic) {
                Surface(Modifier.fillMaxSize()) {
                    LookupScreen(
                        initialMode, incoming.orEmpty(), media, image && media == null, onBack = ::finish
                    )
                }
            }
        }
    }

    internal companion object {
        private const val OPEN = "com.melonhu.indexrecord.LOOKUP"
        fun launch(host: Activity, mode: LookupMode, text: String) {
            host.startActivity(
                Intent(host, ArchiveLookupActivity::class.java)
                    .setAction(OPEN).putExtra("mode", mode.name).putExtra(Intent.EXTRA_TEXT, safeLookupText(text))
            )
        }
    }
}

@Composable
internal fun LookupShortcuts(onOpen: (LookupMode) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for ((mode, label, icon) in listOf(
            Triple(LookupMode.IMAGE, R.string.lookup_image, Icons.Outlined.ImageSearch),
            Triple(LookupMode.VERSIONS, R.string.lookup_history, Icons.Outlined.History),
            Triple(LookupMode.POST, R.string.lookup_link, Icons.Outlined.Link)
        )) {
            AssistChip(
                onClick = { onOpen(mode) }, label = { Text(stringResource(label)) },
                leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) }
            )
        }
    }
}

@Composable
private fun observeLocalOnly(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("search_privacy", Context.MODE_PRIVATE) }
    var only by remember(prefs) { mutableStateOf(prefs.getBoolean("local_only", false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            if (key == "local_only") only = p.getBoolean("local_only", false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return only
}

@Composable
private fun LookupScreen(
    initialMode: LookupMode, inbound: String, initialUri: Uri?, imageDenied: Boolean, onBack: () -> Unit
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val cfg by NasSettings.config.collectAsState()
    val support by NasSyncManager.readingSupport.collectAsState()
    val revision by NasSearchAccess.revision.collectAsState()
    val local = observeLocalOnly()
    val enabled = !local && cfg.usesRemoteSearch
    val bound = remember(cfg, enabled, revision, support) {
        if (enabled && NasSearchAccess.allowed(cfg)) NasSearchAccess.header(cfg) else null
    }
    val remote = remember(cfg, bound, support) {
        if (bound != null && support?.archive == bound && support?.lookup == true) LookupRemote(cfg, bound)
        else null
    }
    val nav: DetailNavigationViewModel = viewModel()
    val scope = rememberCoroutineScope()
    val session = remember(bound, cfg.bearerToken, cfg.lanBaseUrl, cfg.wanBaseUrl, enabled) {
        LookupSession(scope, nav::push)
    }
    DisposableEffect(session) { onDispose { session.reset() } }
    var mode by rememberSaveable { mutableStateOf(initialMode) }
    var query by rememberSaveable { mutableStateOf(inbound) }
    var uri by rememberSaveable { mutableStateOf(initialUri) }
    var pickNumber by remember { mutableIntStateOf(0) }
    var photo by remember { mutableStateOf<LookupPhoto?>(null) }
    var lines by remember { mutableStateOf(emptyList<String>()) }
    var imageNote by remember { mutableStateOf(if (imageDenied) "无权读取分享的图片，请从相册选择。" else "") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { picked ->
        if (picked != null) {
            session.reset()
            photo = null
            lines = emptyList()
            uri = picked
            pickNumber++
        }
    }
    val list = rememberLazyListState()
    LaunchedEffect(uri, pickNumber) {
        val chosen = uri ?: return@LaunchedEffect
        try {
            imageNote = "正在本机识别文字…"
            lines = readLookupPhoto(context, chosen) { photo = it }
            imageNote = if (lines.isEmpty()) "未识别到可用文字" else "点击一行文字可编辑并查找"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            imageNote = "图片无法读取，请选择 32 MiB 以内的图片"
        }
    }
    fun change(next: LookupMode) {
        keyboard?.hide()
        session.reset()
        mode = next
    }
    val canFind = if (mode == LookupMode.IMAGE) photo != null && remote != null else safeLookupText(query).isNotBlank()
    fun find() {
        if (!canFind) return
        keyboard?.hide()
        session.search(mode, query, if (enabled && NasSearchAccess.allowed(cfg)) cfg else null, remote, photo)
    }
    val version = session.version
    LaunchedEffect(mode, session.searched) { if (session.searched) list.scrollToItem(0) }
    BackHandler(enabled = version != null && nav.entries.isEmpty()) { session.back() }
    SearchDetailHost(nav, null) {
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                DetailTopAppBar(
                    title = stringResource(if (version != null) R.string.lookup_history else R.string.lookup_title),
                    onBack = { if (version == null) onBack() else session.back() }
                )
            }
        ) { padding ->
            if (version != null) {
                VersionReader(version, session, query, Modifier.padding(padding))
            } else {
                LazyColumn(
                    state = list, modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((key, label) in listOf(
                                LookupMode.POST to R.string.lookup_post, LookupMode.IMAGE to R.string.lookup_image,
                                LookupMode.VERSIONS to R.string.lookup_history
                            )) {
                                FilterChip(
                                    selected = mode == key, onClick = { if (mode != key) change(key) },
                                    label = { Text(stringResource(label)) }
                                )
                            }
                        }
                        val plainText = mode == LookupMode.POST && PublicLink.from(query) == null
                        Hint(when {
                            local -> "只搜本机 · 不向 NAS 发送查询"
                            !enabled -> "搜索本机记录 · 可在设置中开启 NAS 联合搜索"
                            bound == null -> "NAS 尚未连接到当前资料库，暂时只查本机"
                            remote == null && !plainText -> "此项需要 NAS 1.9.0 或更新版本，暂时只查本机"
                            mode == LookupMode.IMAGE -> "点击查找后，仅发送图片指纹和去除元数据的缩略图至配对 NAS。查询图片不存档。"
                            mode == LookupMode.VERSIONS -> "查找本机快照和 NAS 已收录的标题与正文，打开时保留当次版本。"
                            else -> "搜索本机和已配对的 NAS，不访问原站。"
                        })
                    }
                    if (mode == LookupMode.IMAGE) {
                        item {
                            val selected = photo
                            if (selected != null) {
                                AsyncImage(
                                    model = selected.preview, contentDescription = "待查图片",
                                    modifier = Modifier.fillMaxWidth().height(156.dp)
                                )
                            }
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(onClick = { picker.launch("image/*") }) {
                                    Text(if (selected == null) "从相册选择" else "重新选图")
                                }
                                if (selected != null && remote != null) {
                                    FilledTonalButton(onClick = ::find, enabled = !session.busy) { Text("查找同图") }
                                    if (session.searched) {
                                        TextButton(onClick = { session.similar(selected) }, enabled = !session.busy) {
                                            Text("查相似画面")
                                        }
                                    }
                                }
                            }
                            Hint(if (selected == null) imageNote.ifBlank { "可选截图或原图，文字在本机识别。" }
                                else "${selected.width} × ${selected.height} · $imageNote")
                            if (lines.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    for (clue in lines) {
                                        AssistChip(
                                            onClick = { query = clue; change(LookupMode.POST) },
                                            label = {
                                                Text(clue, Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        item {
                            OutlinedTextField(
                                value = query, onValueChange = {
                                    query = it.take(2048)
                                    session.reset()
                                }, modifier = Modifier.fillMaxWidth(),
                                label = { Text(if (mode == LookupMode.VERSIONS) "历史标题或正文" else "粘贴文字或原文链接") },
                                minLines = 1, maxLines = 4,
                                keyboardActions = KeyboardActions(onSearch = { find() }),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search)
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                FilledTonalButton(onClick = ::find, enabled = canFind && !session.busy) {
                                    Text(if (mode == LookupMode.VERSIONS) "搜索快照" else "查找原帖")
                                }
                            }
                        }
                    }
                    if (session.busy) item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                    if (session.notice.isNotBlank()) item { Hint(session.notice) }
                    if (!session.busy && session.searched && session.rows.isEmpty() &&
                        !session.moreLocal && !session.moreRemote && session.notice.isBlank()) {
                        item { Hint("未找到匹配内容，请换一条线索重试。") }
                    }
                    items(session.rows) { hit -> Result(hit) { session.select(hit) } }
                    if (session.moreLocal) item {
                        TextButton(onClick = { session.more(true) }, enabled = !session.busy) { Text("更多本机快照") }
                    }
                    if (session.moreRemote) item {
                        TextButton(onClick = { session.more(false) }, enabled = !session.busy) { Text("更多 NAS 版本") }
                    }
                }
            }
        }
    }
}

@Composable
private fun Hint(label: String) = Text(
    label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
)

@Composable
private fun Result(hit: LookupHit, open: () -> Unit) {
    OutlinedCard(onClick = open, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (hit.preview != null) {
                AsyncImage(hit.preview, contentDescription = "匹配的归档图片", modifier = Modifier.size(78.dp))
            }
            ResultSummary(hit, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ResultSummary(hit: LookupHit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            hit.label + " · " + filterPlatformLabel(hit.platform),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary
        )
        if (hit.title.isNotBlank()) Text(
            hit.title, style = MaterialTheme.typography.titleMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        if (hit.excerpt.isNotBlank()) Text(
            hit.excerpt, style = MaterialTheme.typography.bodyMedium,
            maxLines = 4, overflow = TextOverflow.Ellipsis
        )
        val time = if (hit.time > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(hit.time)) else ""
        Hint(listOf(hit.author, time).filter { it.isNotBlank() }.joinToString(" · "))
    }
}

@Composable
private fun VersionReader(version: TextVersion, session: LookupSession, query: String, modifier: Modifier) {
    val blocks = remember(version.text) { versionBlocks(version.text) }
    val index = remember(version.hit.history) {
        blocks.indexOfFirst { it.contains(query.trim(), ignoreCase = true) }
    }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = if (index > 0) index + 1 else 0)
    LazyColumn(
        modifier.fillMaxSize(),
        state = scroll,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(version.title.ifBlank { "历史快照" }, style = MaterialTheme.typography.headlineSmall)
            val date = DateFormat.getDateTimeInstance().format(Date(version.hit.time))
            Hint("${version.hit.label} · $date 收录")
        }
        if (blocks.isEmpty()) item { Hint("这次快照没有保存正文") }
        items(blocks) { block ->
            SelectionContainer {
                val color = MaterialTheme.colorScheme.tertiaryContainer
                val highlighted = remember(block, query, color) {
                    androidx.compose.ui.text.buildAnnotatedString {
                        append(block)
                        val word = query.trim()
                        if (word.isNotEmpty()) {
                            var index = block.indexOf(word, ignoreCase = true)
                            while (index >= 0) {
                                addStyle(androidx.compose.ui.text.SpanStyle(background = color), index, index + word.length)
                                index = block.indexOf(word, index + word.length, ignoreCase = true)
                            }
                        }
                    }
                }
                Text(highlighted, style = MaterialTheme.typography.bodyLarge)
            }
        }
        if (session.notice.isNotBlank()) item { Hint(session.notice) }
        if (version.offset != null) item {
            TextButton(onClick = session::continueVersion, enabled = !session.busy) {
                Text(if (session.busy) "读取中…" else "继续读取此版本")
            }
        }
    }
}
