package com.melonhu.indexrecord.ui.research

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.presentation.ResolvedSourceLink
import com.melonhu.indexrecord.presentation.SourceLinkMode
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.ui.components.openSourceLink

@Composable
private fun Option(value: String, choices: Map<String,String>, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text(choices[value] ?: "请选择") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { (key, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onSelect(key) })
            }
        }
    }
}

private val states = ProjectState.entries.associate { it.wire to it.label }
private val categories = AssetCategory.entries.associate { it.wire to it.label }

@Composable
internal fun ResourceTab(session: ResearchSession, projects: Boolean, onOpen: OpenSource) {
    var query by rememberSaveable { mutableStateOf("") }
    var platform by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val platforms = remember { mapOf("" to "全部平台") + PlatformCatalog.platforms.associate { it.id to it.name } }
    val filters = remember(projects) {
        if (projects) mapOf("" to "全部状态") + states else mapOf("" to "全部分类") + categories
    }
    val path = if (projects) "projects" else "assets"
    val field = if (projects) "state" else "category"
    val params = mapOf("q" to query, "platform" to platform, field to filter, "page" to "$page")
    Column(Modifier.fillMaxSize()) {
        ResearchSearchBar(query, if (projects) "GitHub 仓库、讨论内容" else "资源网址、标题或作者") {
            query = it; page = 0
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Option(platform, platforms) { platform = it; page = 0 }
            Option(filter, filters) { filter = it; page = 0 }
        }
        Box(Modifier.padding(horizontal=16.dp, vertical=4.dp)) {
            Caption(if (projects) "项目简介摘自收录记录，附原帖与评论出处。" else "仅整理已收录链接，按需打开外部网站。")
        }
        LoadLibrary(session, path, params) { data ->
            Results(data, {page = it}) { row ->
                if (projects) {
                    val project = ResearchJson.project(row)
                    key(project.repo) {
                        ProjectCard(project, session, onOpen) { expanded = project.repo }
                    }
                } else {
                    val source = ResearchJson.source(row.getAsJsonObject("source"))
                    key(source.platform, source.platformId, row.str("url")) {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Caption((categories[row.str("category")] ?: "网页") + " · " + row.str("host"))
                                Text(row.str("url"), style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                                LinkButtons(row.str("url"))
                                SourceRow(source, onOpen)
                                PinButton(session, source.platform, source.platformId)
                            }
                        }
                    }
                }
            }
        }
    }
    expanded?.let { repo ->
        var sourcePage by rememberSaveable(repo) { mutableIntStateOf(0) }
        AlertDialog(
            onDismissRequest = { expanded = null }, title = { Text(repo, maxLines = 2) },
            text = {
                Box(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    LoadLibrary(session, "projects/sources",
                        mapOf("repo" to repo, "platform" to platform, "page" to "$sourcePage")) { data ->
                        Results(data, {sourcePage = it}) { row ->
                            val ref = ResearchJson.source(row)
                            Column {
                                SourceRow(ref) { p, id -> expanded = null; onOpen(p, id) }
                                PinButton(session, ref.platform, ref.platformId)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = null }) { Text("关闭") } }
        )
    }
}

@Composable
private fun ProjectCard(project: ResearchProject, session: ResearchSession, onOpen: OpenSource, showAll: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(project.repo, style = MaterialTheme.typography.titleMedium)
            if (project.purpose.isNotBlank()) Text(project.purpose, style = MaterialTheme.typography.bodyMedium)
            val first = displayTime(project.firstSeen, "yyyy-MM-dd")
            val last = displayTime(project.lastSeen, "yyyy-MM-dd")
            Caption("来源收录于 " + if (first == last) first else "$first 至 $last")
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Option(project.state, states) { choice ->
                    if (choice != project.state) session.save {
                        session.put("projects", JsonObject().apply {
                            addProperty("repo", project.repo)
                            addProperty("state", choice)
                        })
                    }
                }
                LinkButtons(project.url)
            }
            project.sources.firstOrNull()?.let {
                SourceRow(it, onOpen)
                PinButton(session, it.platform, it.platformId)
            }
            if (project.sourceCount > 1) TextButton(onClick = showAll) { Text("查看全部 ${project.sourceCount} 处引用") }
        }
    }
}

@Composable
private fun LinkButtons(rawUrl: String) {
    val context = LocalContext.current
    val url = remember(rawUrl) { ResearchJson.browserUrl(rawUrl) } ?: return
    Row {
        TextButton(onClick = {
            if (!openSourceLink(context, ResolvedSourceLink(url, SourceLinkMode.BROWSER))) {
                Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
            }
        }) { Text("打开链接") }
        TextButton(onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("资源链接", url))
        }) { Text("复制") }
    }
}
