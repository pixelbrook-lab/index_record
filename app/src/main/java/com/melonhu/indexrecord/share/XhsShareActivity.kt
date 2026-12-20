package com.melonhu.indexrecord.share

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.ui.theme.IndexRecordTheme
import kotlinx.coroutines.*
import java.io.File

class XhsShareActivity : ComponentActivity() {
    private val files by lazy { XhsFiles(applicationContext) }
    private var note by mutableStateOf<XhsNote?>(null)
    private var incoming by mutableStateOf<XhsLink?>(null)
    private var options by mutableStateOf<XhsOptions?>(null)
    private var preview by mutableStateOf<XhsFiles.Ready?>(null)
    private var error by mutableStateOf<String?>(null)
    private var progress by mutableStateOf("")
    private var editor by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var generation: Job? = null
    private var saving: File? = null

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val file = saving
        saving = null
        if (uri == null || file == null) {
            busy = false
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openOutputStream(uri)).use { dest ->
                        file.inputStream().use { source -> check(source.copyTo(dest) == file.length()) }
                    }
                }
                toast("网页已保存")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast("保存失败，请换一个目录重试")
            } finally {
                busy = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { IndexRecordTheme { Screen() } }
        // Only a startActivityForResult call from this package can supply an archived projection.
        // External SEND intents never supply a body, an image URL or a file to open.
        if (callingPackage == packageName && intent.action == PREVIEW) {
            val clip = runCatching {
                XhsNote(
                    requireNotNull(XiaohongshuNote.parse(intent.getStringExtra("id").orEmpty())),
                    intent.getStringExtra("title").orEmpty(),
                    intent.getStringExtra("author").orEmpty(),
                    intent.getStringExtra("text").orEmpty(),
                    intent.getStringArrayListExtra("images").orEmpty()
                )
            }.getOrNull()
            if (clip == null) return finish()
            note = clip
            generate()
            return
        }
        val search = callingPackage == packageName && intent.action == SEARCH
        if (!search && (intent.action != Intent.ACTION_SEND || intent.type != "text/plain")) return finish()
        incoming = runCatching {
            XhsLink.fromText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty())
        }.getOrNull()
        if (incoming == null) {
            error = "请分享一篇小红书图文笔记的链接，或在小茵已收录的笔记详情页点分享。"
        } else if (search) {
            generate()
        }
    }

    private fun generate(choice: XhsOptions? = options) {
        val previous = generation
        previous?.cancel()
        editor = false
        error = null
        preview = null
        progress = if (note == null) "正在匹配本机笔记…" else "准备图文…"
        generation = lifecycleScope.launch {
            previous?.join()
            try {
                val current = note ?: sharedXhsNote(requireNotNull(incoming)).also { note = it }
                val selected = choice ?: XhsOptions.all(current)
                options = selected
                val owner = currentCoroutineContext()[Job]
                preview = files.prepare(current, selected) { message ->
                    runOnUiThread { if (owner?.isActive == true) progress = message }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is IllegalArgumentException) {
                    e.message?.takeIf { it.firstOrNull()?.let { c -> c in '\u4e00'..'\u9fff' } == true }
                } else null
                if (error == null) {
                    error = if (note == null) "未能匹配笔记，请检查链接或从小茵详情页打开"
                        else "生成网页失败，请检查剩余空间或减少选图后重试"
                }
            } finally {
                if (isActive) progress = ""
            }
        }
    }

    override fun onDestroy() {
        val work = generation
        if (work != null) {
            work.invokeOnCompletion { files.clear() }
            work.cancel()
        }
        super.onDestroy()
    }

    private fun publish(asFile: Boolean) {
        val ready = preview ?: return
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                SharedDocument.send(this@XhsShareActivity, ready.file, "html", asFile, "分享图文")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(if (asFile) "无法分享文件，可尝试临时分享" else "无法临时分享，请保存后再试")
            } finally {
                busy = false
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    @Composable
    private fun Screen() {
        val ready = preview
        val current = note
        val chosen = options
        val working = progress.isNotEmpty()
        val shareable = ready != null && chosen != null && current != null &&
            (ready.included > 0 || chosen.hasText(current))
        var menu by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).systemBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 58.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = ::finish) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                }
                Column(Modifier.weight(1f)) {
                    Text("小茵 · 图文预览", style = MaterialTheme.typography.titleMedium)
                    val hint = if (ready == null) "小红书 · 本机排版"
                        else "离线 HTML · " + Formatter.formatShortFileSize(this@XhsShareActivity, ready.file.length())
                    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = shareable && !busy) {
                        Icon(Icons.Default.MoreVert, "更多分享方式")
                    }
                    if (ready != null) {
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("保存网页到手机") }, onClick = {
                                menu = false
                                saving = ready.file
                                busy = true
                                try {
                                    save.launch(ready.file.name)
                                } catch (_: Exception) {
                                    busy = false
                                    saving = null
                                    toast("无法打开文件选择器")
                                }
                            })
                            DropdownMenuItem(text = { Text("临时分享 HTML（不保存）") }, onClick = {
                                menu = false
                                publish(false)
                            })
                        }
                    }
                }
            }
            HorizontalDivider()
            if (ready == null) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
                ) {
                    when {
                        working -> {
                            CircularProgressIndicator()
                            Text(progress)
                            if (current != null && current.text.isNotBlank() && chosen?.selected?.isNotEmpty() == true) {
                                TextButton(onClick = { generate(chosen.copy(selected = emptySet(), includeText = true)) }) {
                                    Text("仅排正文")
                                }
                            }
                        }
                        error != null -> {
                            Text(error.orEmpty())
                            if (current != null || incoming != null) {
                                Button(onClick = { generate() }) { Text("重试") }
                            }
                            if (chosen != null) TextButton(onClick = { editor = true }) { Text("调整图文") }
                        }
                        else -> {
                            Text("从本机记录中匹配笔记", style = MaterialTheme.typography.titleMedium)
                            Text("仅处理已收录的同一篇图文。短链接需要联网确认笔记编号，缺少的配图将从小红书加载。")
                            Button(onClick = { generate() }) { Text("匹配并排版") }
                        }
                    }
                }
            } else if (current != null && chosen != null) {
                if (ready.missing.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer)
                            .padding(horizontal = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val warning = if (shareable) "${ready.missing.size} 张图未加载，将保留缺图标记" else "配图均未加载，请重试或保留正文"
                        Text(warning, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { generate() }, enabled = !busy) { Text("重新加载") }
                    }
                }
                key(ready.file.path) {
                    OfflineArticle(ready.file, Modifier.weight(1f).fillMaxWidth(), OfflineSource.XHS)
                }
                HorizontalDivider()
                Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 9.dp)) {
                    val summary = listOfNotNull(
                        if (chosen.hasText(current)) "${current.text.length} 字" else "无正文",
                        "${ready.included} 张图",
                        if (ready.included > 0) chosen.quality.label else null,
                        "不含评论"
                    ).joinToString(" · ")
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        OutlinedButton(onClick = { editor = true }, enabled = !busy) { Text("调整图文") }
                        Button(onClick = { publish(true) }, enabled = shareable && !busy) {
                            Icon(Icons.Default.Share, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (busy) "准备中…" else "分享网页")
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 29) Text("分享文件会保存在「下载 / 小茵分享」",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (editor && current != null && chosen != null) {
                XhsOptionsSheet(current, chosen, ready?.thumbnails.orEmpty(), onDismiss = { editor = false }) {
                    if (ready != null && it == chosen) editor = false else generate(it)
                }
            }
        }
    }

    companion object {
        private const val PREVIEW = "com.melonhu.indexrecord.share.XHS_PREVIEW"
        private const val SEARCH = "com.melonhu.indexrecord.share.XHS_SEARCH"

        fun launch(host: Activity, record: RecordContent) {
            (host as? androidx.lifecycle.LifecycleOwner)?.lifecycleScope?.launch {
                try {
                    val clip = withContext(Dispatchers.Default) { XhsNote.from(record) }
                    require(clip.text.length + clip.images.sumOf(String::length) < 220_000)
                    val request = Intent(host, XhsShareActivity::class.java).setAction(PREVIEW)
                        .putExtra("id", clip.identity.noteId)
                        .putExtra("title", clip.title)
                        .putExtra("author", clip.author)
                        .putExtra("text", clip.text)
                        .putStringArrayListExtra("images", ArrayList(clip.images))
                    host.startActivityForResult(request, 0x45A4)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(host, "内容缺失或体积过大，暂时无法分享", Toast.LENGTH_LONG).show()
                }
            }
        }

        internal fun openLink(host: Activity, text: String) {
            val request = Intent(host, XhsShareActivity::class.java).setAction(SEARCH)
                .putExtra(Intent.EXTRA_TEXT, text)
            host.startActivityForResult(request, 0x45A5)
        }
    }
}
