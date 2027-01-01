package com.melonhu.indexrecord.ui.research

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.viewmodel.DetailNavigationEntry

@Composable
internal fun AddToTopic(record: RecordContent) {
    val access by ReadingLibrary.access.collectAsState()
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry
    if (!access.research || !access.connected || record.platformId.isBlank()) return
    if (entry != null) {
        SideEffect { entry.attachReadingArchive(access.archive) }
        if (entry.readingArchive.isNotBlank() && entry.readingArchive != access.archive) return
    }
    key(access.archive, record.platform, record.platformId) {
        PinButton(rememberSession(access.archive), record.platform, record.platformId)
    }
}

@Composable
internal fun PinButton(session: ResearchSession, platform: String, platformId: String) {
    var visible by remember(platform, platformId) { mutableStateOf(false) }
    var create by remember(platform, platformId) { mutableStateOf(false) }
    val context = LocalContext.current
    TextButton(onClick = { visible = true }) { Text("加入专题") }
    fun add(topic: ResearchCollection) {
        session.save {
            put("collections/${topic.id}/entries", ResearchJson.pin(platform, platformId, true))
            visible = false
            Toast.makeText(context, "已固定到「${topic.name}」", Toast.LENGTH_SHORT).show()
        }
    }
    if (create) {
        EditTopic(session, null, {create = false}) { topic ->
            // A new folder may exist even if the record is still awaiting upload.
            create = false
            session.put("collections/${topic.id}/entries", ResearchJson.pin(platform, platformId, true))
            visible = false
            Toast.makeText(context, "已固定到「${topic.name}」", Toast.LENGTH_SHORT).show()
        }
    } else if (visible) {
        AlertDialog(onDismissRequest = { visible = false }, title = { Text("加入专题") },
            text = {
                LoadLibrary(session, "collections") { data ->
                    val folders = data.rows().map(ResearchJson::folder)
                    if (folders.isEmpty()) Text("还没有专题，先新建一个。")
                    else LazyColumn(Modifier.heightIn(max = 370.dp)) {
                        items(folders, key = { it.id }) { t ->
                            ListItem(
                                headlineContent = { Text(t.name) },
                                supportingContent = { Caption(if (t.mcpAllowed) "允许 MCP 查询此专题" else "未允许 MCP 查询此专题") },
                                modifier = Modifier.clickable(enabled = !session.saving) { add(t) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !session.saving, onClick = { create = true }) { Text("新建专题") }
            },
            dismissButton = { TextButton(onClick = { visible = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun EditTopic(
    session: ResearchSession, current: ResearchCollection?, cancel: () -> Unit,
    onSaved: suspend (ResearchCollection) -> Unit
) {
    var name by rememberSaveable(current?.id) { mutableStateOf(current?.name.orEmpty()) }
    var keyword by rememberSaveable(current?.id) { mutableStateOf(current?.keyword.orEmpty()) }
    var allowed by rememberSaveable(current?.id) { mutableStateOf(current?.mcpAllowed == true) }
    val valid = ResearchJson.validKeywords(keyword)
    AlertDialog(
        onDismissRequest = { if (!session.saving) cancel() },
        title = { Text(if (current == null) "新建专题" else "编辑专题") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { if (it.length <= 48) name = it }, label = { Text("名称") }, singleLine = true)
                OutlinedTextField(keyword, { if (it.length <= 120) keyword = it }, isError = !valid,
                    label = { Text("自动收集关键词（可选）") }, maxLines = 3)
                Caption("最多 5 个词，用逗号分隔。标题、正文或资源链接命中一个词即可。留空只看手动固定的资料。")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("允许 MCP 查询这个专题", Modifier.weight(1f))
                    Switch(checked = allowed, onCheckedChange = { allowed = it })
                }
                Caption("开启后，已授权的智能体可按专题查询固定和自动收集的内容。普通归档搜索权限不变。")
            }
        },
        confirmButton = {
            TextButton(enabled = !session.saving && name.isNotBlank() && valid, onClick = {
                session.save {
                    val body = ResearchJson.upsert(current, name, keyword, allowed)
                    onSaved(ResearchJson.folder(put("collections", body).getAsJsonObject("item")))
                }
            }) { Text(if (session.saving) "保存中…" else "保存") }
        },
        dismissButton = { TextButton(enabled = !session.saving, onClick = cancel) { Text("取消") } }
    )
}

@Composable
internal fun CollectionsTab(
    session: ResearchSession, id: Long?, choose: (Long?) -> Unit, onOpen: OpenSource
) {
    var creating by remember { mutableStateOf(false) }
    if (creating) EditTopic(session, null, {creating = false}) {
        creating = false
        choose(it.id)
    }
    if (id != null) {
        CollectionDetail(session, id, {choose(null)}, onOpen)
        return
    }
    Column(Modifier.fillMaxSize()) {
        TextButton(onClick = { creating = true }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("新建专题") }
        LoadLibrary(session, "collections") { data ->
            val list = data.rows().map(ResearchJson::folder)
            if (list.isEmpty()) Text("将不同平台的帖子和评论放入同一个专题。", Modifier.padding(16.dp))
            else LazyColumn {
                items(list, key = {it.id}) { topic ->
                    ListItem(
                        headlineContent = { Text(topic.name) },
                        supportingContent = {
                            Caption("已固定 ${topic.pinned} 条 · " +
                                topic.keyword.ifBlank { "仅手动固定" } +
                                if (topic.mcpAllowed) " · 已允许 MCP 查专题" else "")
                        },
                        modifier = Modifier.clickable { choose(topic.id) }
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun CollectionDetail(session: ResearchSession, id: Long, back: () -> Unit, onOpen: OpenSource) {
    var query by rememberSaveable(id) { mutableStateOf("") }
    var page by rememberSaveable(id) { mutableIntStateOf(0) }
    var edit by remember(id) { mutableStateOf(false) }
    var remove by remember(id) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        ResearchSearchBar(query, "从全库查找可加入的条目") { query = it; page = 0 }
        if (query.isNotBlank()) TextButton(onClick = { query = ""; page = 0 }) { Text("返回专题内容") }
        LoadLibrary(session, "collections/$id", mapOf("q" to query, "page" to "$page")) { data ->
            val topic = ResearchJson.folder(data.getAsJsonObject("item"))
            if (edit) EditTopic(session, topic, { edit = false }) {
                edit = false
                page = 0
                query = ""
            }
            if (remove) AlertDialog(
                title = { Text("移除专题") },
                text = { Text("移除「${topic.name}」后，原始记录和历史快照仍会保留。") },
                onDismissRequest = { remove = false },
                confirmButton = {
                    TextButton(enabled = !session.saving, onClick = {
                        session.save { this.remove(id); back() }
                    }) { Text("确认移除") }
                },
                dismissButton = { TextButton(onClick = {remove = false}) { Text("取消") } }
            )
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(topic.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                Caption("已固定 ${topic.pinned} 条 · " + topic.keyword.ifBlank { "只看手动固定" })
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    Caption((if (query.isNotBlank()) "全库找到 " else "专题共 ") + data.num("total") + " 条")
                    TextButton(onClick = { edit = true }) { Text("编辑") }
                    TextButton(onClick = { remove = true }) { Text("移除专题") }
                }
            }
            Results(data, {page = it}) { entry ->
                val ref = ResearchJson.source(entry)
                val pinned = entry.flag("pinned")
                Column {
                    SourceRow(ref, onOpen)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Caption(when {
                            entry.flag("matched") -> "符合自动收集规则"
                            pinned -> "手动固定"
                            else -> "尚未加入"
                        })
                        TextButton(enabled = !session.saving && ref.canOpen, onClick = {
                            session.save {
                                put("collections/$id/entries", ResearchJson.pin(ref.platform, ref.platformId, !pinned))
                            }
                        }) { Text(if (pinned) "取消固定" else "固定到专题") }
                    }
                }
            }
        }
    }
}
