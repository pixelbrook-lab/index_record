package com.melonhu.indexrecord.share

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ArchiveShareAction(record: RecordContent, historical: Boolean = false) {
    val canShare = remember(record) { ArchiveShareDoc.hasShareableContent(record) }
    // Freeze the detail/snapshot value at the tap. Do not re-query the live record while exporting.
    var selected by remember(record.platform, record.platformId) { mutableStateOf<RecordContent?>(null) }
    if (canShare) IconButton(onClick = { selected = record }) {
        Icon(Icons.Default.Share, if (historical) "分享这次快照" else "分享单篇网页")
    }
    selected?.let { ArchiveSharePreview(it, historical) { selected = null } }
}

@Composable
private fun ArchiveSharePreview(record: RecordContent, historical: Boolean, dismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val host = LocalActivityResultRegistryOwner.current as? Activity
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    // A URI in an old snapshot does not prove today's cached file has the same bytes.
    var pictures by remember { mutableStateOf(!historical) }
    var retry by remember { mutableIntStateOf(0) }
    var ready by remember(pictures, retry) { mutableStateOf<ArchiveShareFiles.Ready?>(null) }
    var progress by remember(pictures, retry) { mutableStateOf("整理图文…") }
    var error by remember(pictures, retry) { mutableStateOf(false) }
    fun message(text: String) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
    val save = remember {
        HtmlSaveRequest(busy = { busy = it }, report = {
            message(if (it == HtmlSaveResult.SAVED) "网页已保存" else "未保存，请重试")
        })
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        scope.launch { save.finish(uri?.let { target -> { app.contentResolver.openOutputStream(target) } }) }
    }
    LaunchedEffect(pictures, retry) {
        try {
            ready = ArchiveShareFiles.prepare(app, record, historical, pictures) { note ->
                launch { progress = note }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
        }
    }
    val current = ready
    fun share(asFile: Boolean) {
        if (busy || current == null) return
        if (host == null) return message("当前页面无法打开系统分享，请使用保存网页")
        busy = true
        scope.launch {
            try {
                SharedDocument.send(host, current.file, "html", asFile, "分享离线网页")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message("未能分享，请尝试保存网页或临时分享")
            } finally {
                busy = false
            }
        }
    }

    val close: () -> Unit = { if (!busy) dismiss() }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PreviewHeader(
                    if (historical) "小茵 · 快照预览" else "小茵 · 单篇预览",
                    PlatformCatalog.displayName(record.platform), current?.file?.length(), current != null && !busy,
                    close, { current?.let { save.start(it.file) { name -> picker.launch(name) } } }, { share(false) }
                ) { done ->
                    if (current != null && current.doc.totalImageSlots > 0) {
                        DropdownMenuItem(text = { Text(if (pictures) "仅排正文" else "加入现有本地缓存配图") },
                            onClick = { done(); pictures = !pictures })
                    }
                }
                if (current == null) {
                    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                        if (!error) {
                            CircularProgressIndicator()
                            Text(progress)
                        } else {
                            Text("无法导出这条记录。请检查正文、图片或可用存储空间。")
                            TextButton(onClick = { retry++ }) { Text("重试") }
                            if (pictures) TextButton(onClick = { pictures = false }) { Text("仅排正文") }
                        }
                    }
                } else {
                    val counts = current.counts
                    if (current.doc.totalImageSlots > 0 && !pictures) {
                        PreviewNotice(if (historical) "仅导出当次正文。可在菜单加入现有缓存图，图片可能与当时不同。"
                            else "已选择仅排正文，可在菜单恢复配图。", !busy)
                    } else if (counts.totalMissing > 0) {
                        PreviewNotice("有 ${counts.totalMissing} 处缺图或超限，网页内已标注。", !busy) { retry++ }
                    }
                    key(current.file.path) { OfflineArticle(current.file, Modifier.weight(1f).fillMaxWidth(), OfflineSource.ARCHIVE) }
                    PreviewActions(
                        summary = buildList {
                            add("${current.doc.textLength} 字")
                            if (counts.embedded > 0) add("${counts.embedded} 张静态图")
                            if (counts.mathFallbacks > 0) add("${counts.mathFallbacks} 处公式转为文本")
                        }.joinToString(" · "),
                        busy = busy, onShare = { share(true) }, title = current.doc.title
                    )
                }
            }
        }
    }
}
