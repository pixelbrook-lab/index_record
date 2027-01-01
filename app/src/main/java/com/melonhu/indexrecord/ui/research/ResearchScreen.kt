package com.melonhu.indexrecord.ui.research

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.nas.NasArchiveHoldException
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal typealias OpenSource = (String, String) -> Unit

private fun failure(error: Exception) = when (error) {
    is NasArchiveHoldException -> "资料库已变更，请返回后重新打开。"
    is NasHttpFailure -> when (error.code) {
        401, 403 -> "配对已失效，请重新连接 NAS。"
        404 -> "未找到对应资料，请检查是否已同步。"
        409 -> "资料库身份已变化，请先核对资料库。"
        422 -> "请检查填写内容和专题名称是否重复。"
        503 -> "NAS 正在整理资料，请稍后重试。"
        else -> "NAS 暂时无法响应，请稍后重试。"
    }
    else -> "操作未完成，请检查 NAS 连接。"
}

/** Reuse the phone's archive binding, transport policy and cancellable requests. */
internal class ResearchSession(
    private val archive: String, private val scope: CoroutineScope, private val context: Context
) {
    var revision by mutableIntStateOf(0)
    var saving by mutableStateOf(false)
        private set

    private fun config() = NasSettings.current().also {
        val access = ReadingLibrary.access.value
        if (access.archive != archive || !access.research || !access.connected)
            throw NasArchiveHoldException("资料库已切换")
    }

    private fun verified(data: JsonObject): JsonObject {
        config()
        if (data.str("archiveId") != archive) throw NasArchiveHoldException("资料库不匹配")
        return data
    }

    suspend fun load(path: String, params: Map<String,String>) =
        verified(NasReadingTransport.get(config(), path, params, archive))

    suspend fun put(path: String, body: JsonObject) =
        verified(NasReadingTransport.put(config(), path, body, archive))

    suspend fun remove(id: Long) = verified(NasReadingTransport.delete(config(), "collections/$id", archive))

    fun save(block: suspend ResearchSession.() -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                block(this@ResearchSession)
                revision++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, failure(e), Toast.LENGTH_LONG).show()
            } finally {
                saving = false
            }
        }
    }
}

@Composable
internal fun rememberSession(archive: String): ResearchSession {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    return remember(archive, scope) { ResearchSession(archive, scope, context) }
}

@Composable
internal fun ResearchScreen(onBack: () -> Unit, onOpen: OpenSource) {
    val access by ReadingLibrary.access.collectAsState()
    val cfg by NasSettings.config.collectAsState()
    val tabs = listOf("项目", "资源", "专题", "年度")
    var index by rememberSaveable { mutableIntStateOf(0) }
    var folderId by rememberSaveable(access.archive) { mutableStateOf<Long?>(null) }
    val nested = index == 2 && folderId != null
    val back: () -> Unit = { if (nested) folderId = null else onBack() }
    BackHandler(enabled = nested, onBack = back)
    LaunchedEffect(access.archive) {
        if (cfg.isConfigured && cfg.detailFallbackEnabled && !access.research) {
            NasSyncManager.refreshDashboardStatusAsync()
        }
    }
    key(access.archive) {
        val session = rememberSession(access.archive)
        val states = rememberSaveableStateHolder()
        Scaffold(
            contentWindowInsets = WindowInsets(0,0,0,0),
            topBar = {
                DetailTopAppBar("资料库", back, actions = {
                    IconButton(onClick = {
                        if (access.research) session.revision++
                        else NasSyncManager.refreshDashboardStatusAsync(force = true)
                    }) { Icon(Icons.Outlined.Refresh, "刷新") }
                })
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (!access.research || !access.connected) {
                    val message = when {
                        !cfg.isConfigured -> "连接 NAS 后可查看资料库。"
                        !cfg.detailFallbackEnabled -> "请在 NAS 设置中开启详情回源。"
                        !access.connected -> "请检查 NAS 连接和资料库身份，然后刷新。"
                        else -> "需要 NAS 1.9.0 或更新版本。升级后请刷新。"
                    }
                    Text(message, Modifier.padding(20.dp))
                    return@Column
                }
                PrimaryTabRow(selectedTabIndex = index) {
                    tabs.forEachIndexed { tab, title ->
                        Tab(selected = index == tab, onClick = { index = tab }, text = { Text(title) })
                    }
                }
                if (session.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                states.SaveableStateProvider(index) {
                    when(index) {
                        0 -> ResourceTab(session, true, onOpen)
                        1 -> ResourceTab(session, false, onOpen)
                        2 -> CollectionsTab(session, folderId, { folderId = it }, onOpen)
                        else -> AnnualTab(session, onOpen)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LoadLibrary(
    session: ResearchSession, path: String, params: Map<String, String> = emptyMap(),
    content: @Composable (JsonObject) -> Unit
) {
    var result by remember(path, params) { mutableStateOf<JsonObject?>(null) }
    var error by remember(path, params) { mutableStateOf<String?>(null) }
    LaunchedEffect(session, session.revision, path, params) {
        error = null
        try {
            result = session.load(path, params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = failure(e)
        }
    }
    val data = result
    when {
        error != null -> Column(Modifier.padding(12.dp)) {
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { session.revision++ }) { Text("重试") }
        }
        data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        else -> content(data)
    }
}

@Composable
internal fun ResearchSearchBar(query: String, hint: String, commit: (String) -> Unit) {
    var draft by rememberSaveable(query) { mutableStateOf(query) }
    val focus = LocalFocusManager.current
    val submit: () -> Unit = { focus.clearFocus(); commit(draft.trim()) }
    OutlinedTextField(
        value = draft, onValueChange = { if (it.length <= 200) draft = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal=16.dp, vertical=8.dp),
        singleLine = true, placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
        leadingIcon = { IconButton(onClick = submit) { Icon(Icons.Outlined.Search, "查找") } },
        trailingIcon = {
            if (draft.isNotEmpty() || query.isNotEmpty()) {
                IconButton(onClick = { draft = ""; focus.clearFocus(); commit("") }) {
                    Icon(Icons.Outlined.Close, "清空")
                }
            }
        }
    )
}

@Composable
internal fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SourceRow(ref: ResearchRef, onOpen: OpenSource) {
    val label = listOf(PlatformCatalog.displayName(ref.platform), ref.author, displayTime(ref.captureTime))
        .filter { it.isNotBlank() }.joinToString(" · ")
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().clickable(enabled = ref.canOpen) {
            onOpen(ref.platform, ref.platformId)
        }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Caption(label)
            Text(ref.title.ifBlank { ref.excerpt.ifBlank { ref.platformId } },
                style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (ref.title.isNotEmpty() && ref.excerpt.isNotEmpty()) {
                Text(ref.excerpt, style = MaterialTheme.typography.bodySmall,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun Results(
    data: JsonObject, go: (Int) -> Unit, row: @Composable (JsonObject) -> Unit
) {
    val page = data.num("page")
    val size = data.num("size").coerceAtLeast(1)
    val count = data.num("total")
    val entries = data.rows()
    LaunchedEffect(data) {
        if (page > 0 && entries.isEmpty()) go(((count - 1) / size).coerceAtLeast(0))
    }
    Column(Modifier.fillMaxSize()) {
        if (entries.isEmpty()) {
            Text("没有符合条件的内容", Modifier.padding(16.dp))
        } else {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(entries) { item -> row(item) }
            }
            if (count > size) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = page > 0, onClick = { go(page-1) }) { Text("上一页") }
                Caption("${page+1} / ${(count+size-1)/size} · $count 条")
                TextButton(enabled = (page + 1) * size < count, onClick = { go(page+1) }) { Text("下一页") }
            }
        }
    }
}
