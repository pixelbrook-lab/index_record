@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.melonhu.indexrecord.ui.reading

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.markdown.MarkdownMark
import com.melonhu.indexrecord.presentation.displayTime
import com.melonhu.indexrecord.reading.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal val LocalPassageReader = staticCompositionLocalOf<PassageReader?> { null }

private class MeasuredRun(val text: String) {
    var coordinates: LayoutCoordinates? = null
    var layout: TextLayoutResult? = null
    var moved: Channel<Unit>? = null
    val y: Float get() = coordinates?.takeIf { it.isAttached }?.positionInWindow()?.y ?: Float.NaN
}

/** Share the original Text layout with search highlighting. No second Markdown render or pixel ratios. */
internal class PassageReader(val key: ShelfKey, private val list: LazyListState, private val bodyIndex: Int) {
    private val runs = linkedSetOf<MeasuredRun>()
    private var tracking: Channel<Unit>? = null
    fun stopTracking() { tracking?.close(); tracking = null }
    var viewport: LayoutCoordinates? = null
    private fun sorted() = runs.filter { it.y.isFinite() && it.layout != null && it.text.isNotBlank() }.sortedBy { it.y }

    @Composable fun observe(text: AnnotatedString, highlight: MarkdownMark?): MarkdownMark {
        val run = remember(this,text.text) { MeasuredRun(text.text) }
        DisposableEffect(this,run) {
            runs.add(run)
            onDispose { runs.remove(run) }
        }
        return remember(run,text,highlight) {
            MarkdownMark(highlight?.text ?: text,
                (highlight?.modifier ?: Modifier).onGloballyPositioned {
                    run.coordinates = it
                    run.moved?.trySend(Unit)
                }) {
                run.layout = it
                highlight?.onLayout?.invoke(it)
            }
        }
    }

    private fun focus(blocks: List<MeasuredRun>): PassageAnchors.Spot? {
        val frame = viewport?.takeIf { it.isAttached } ?: return null
        val top = frame.positionInWindow().y
        val bottom = top + frame.size.height
        val target = top + frame.size.height * .18f
        for ((index,block) in blocks.withIndex()) {
            val layout = block.layout ?: continue
            if (block.y >= bottom || block.y + layout.size.height <= target) continue
            val line = layout.getLineForVerticalPosition((target-block.y).coerceAtLeast(0f))
            return PassageAnchors.Spot(index, layout.getLineStart(line))
        }
        return null
    }

    fun rememberPosition(record: RecordContent) {
        if (ReadingLibrary.access.value.archive != key.archive) return
        val blocks = sorted()
        val spot = focus(blocks) ?: return
        val limit = 120
        val content = blocks.map { it.text }
        val start = minOf(spot.offset,(content[spot.index].length-24).coerceAtLeast(0))
        PassageAnchors.save(key, "position", content, spot.index, start, limit, record.readingTitle(),
            record.captureTime)?.let(PassageLibrary::save)
    }

    private suspend fun measured(): List<MeasuredRun> {
        if (sorted().isEmpty()) list.scrollToItem(bodyIndex)
        repeat(5) {
            withFrameNanos {}
            val ready=sorted()
            if (ready.isNotEmpty()) return ready
        }
        return emptyList()
    }
    suspend fun pieces(): Pair<List<String>,PassageAnchors.Spot?> {
        val blocks=measured()
        return blocks.map { it.text } to focus(blocks)
    }
    suspend fun locate(p: Passage): Boolean {
        if (p.key != key) return false
        stopTracking()
        val blocks=measured()
        val text=blocks.map { it.text }
        val spot=withContext(Dispatchers.Default) { PassageAnchors.resolve(text,p) } ?: return false
        val line=blocks[spot.index]
        if (!line.y.isFinite() || line.layout == null) return false
        // Images above the target may acquire their final height after the initial jump.
        // Realign on measured changes only, stopping immediately on a user's first drag.
        val events = Channel<Unit>(Channel.CONFLATED)
        tracking = events
        line.moved = events
        events.trySend(Unit)
        try {
            withTimeoutOrNull(5000) {
                for (event in events) {
                    withFrameNanos {}
                    if (tracking !== events || list.isScrollInProgress) break
                    val frame = viewport?.takeIf { it.isAttached } ?: break
                    val box = line.layout?.getBoundingBox(spot.offset) ?: break
                    val delta = line.y + box.top - frame.positionInWindow().y - frame.size.height * .18f
                    if (delta.isFinite() && abs(delta) >= 2f) list.scrollBy(delta)
                }
            }
        } finally {
            if (line.moved === events) line.moved = null
            if (tracking === events) tracking = null
            events.close()
        }
        return true
    }
}

@Composable
internal fun rememberPassageReader(record: RecordContent, list: LazyListState, bodyIndex: Int): PassageReader? {
    val access by ReadingLibrary.access.collectAsState()
    if (access.archive.isEmpty() || record.platformId.isBlank() || record.content.isBlank() ||
        !currentShelf(access.archive)) return null
    val reader = remember(access.archive,record.identity,record.content,bodyIndex,list) {
        PassageReader(ShelfKey(access.archive,record.identity),list,bodyIndex)
    }
    LaunchedEffect(reader) {
        list.interactionSource.interactions.collect { event ->
            if (event is DragInteraction.Start) reader.stopTracking()
            // Only a real drag may replace a remembered position, never a search jump or first render.
            if (event is DragInteraction.Stop) {
                withFrameNanos {}
                snapshotFlow { list.isScrollInProgress }.first { !it }
                reader.rememberPosition(record)
            }
        }
    }
    return reader
}

@Composable
private fun EditPassage(value: Passage, close: () -> Unit) {
    var note by remember(value) { mutableStateOf(value.note) }
    var confirm by remember(value) { mutableStateOf(false) }
    val stored=value.changedAt>0
    AlertDialog(onDismissRequest=close,
        title={ Text(if (confirm) "删除这条摘录？" else if (stored) "编辑摘录" else "收藏段落") },
        text={
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(value.quote, maxLines=5,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                if (confirm) Text("原文和历史快照会保留。")
                else OutlinedTextField(value=note,onValueChange={note=it.take(512)},label={Text("批注（可选）")},maxLines=4)
            }
        },
        dismissButton={
            Row {
                if (stored && !confirm) TextButton({confirm=true}) { Text("删除",color=MaterialTheme.colorScheme.error) }
                TextButton(close) { Text("取消") }
            }
        },
        confirmButton={
            TextButton({
                PassageLibrary.save(value.copy(note=note.trim(),removed=confirm,
                    changedAt=maxOf(System.currentTimeMillis(), value.changedAt+1)))
                close()
            }) { Text(if (confirm) "确认删除" else "保存") }
        })
}

@Composable
private fun PassageCard(p: Passage, jump: () -> Unit, edit: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick=jump).padding(horizontal=20.dp,vertical=12.dp)) {
        Text(p.title.ifBlank { p.key.identity.platform },style=MaterialTheme.typography.titleSmall,
            color=MaterialTheme.colorScheme.primary,maxLines=2,overflow=TextOverflow.Ellipsis)
        SelectionContainer { Text(p.quote,style=MaterialTheme.typography.bodyLarge,modifier=Modifier.padding(vertical=6.dp)) }
        if (p.note.isNotBlank()) Text(p.note,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.secondary)
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text(if (p.captureTime>0) "收录于 "+displayTime(p.captureTime) else p.key.identity.platform,
                modifier=Modifier.weight(1f),style=MaterialTheme.typography.labelSmall)
            if (!p.position) TextButton(edit) { Text("编辑") }
            TextButton(jump) { Text(if (p.position) "接着读" else "回原文") }
        }
    }
    HorizontalDivider()
}

@Composable
private fun rememberPassages(archive: String, key: ShelfKey?, page: Int): Pair<List<Passage>, Boolean> {
    var rows by remember(archive,key) { mutableStateOf(emptyList<Passage>()) }
    var remoteMore by remember(archive,key) { mutableStateOf(false) }
    val access by ReadingLibrary.access.collectAsState()
    val revision by PassageLibrary.changes.collectAsState()
    val context=LocalContext.current
    LaunchedEffect(key,archive,revision,page) {
        try { rows=PassageLibrary.local(archive,key,60*(page+1)+1) }
        catch(e: CancellationException) { throw e }
        catch (_: Exception) { Toast.makeText(context,"本机摘录暂时不可用",Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(archive,key,access.passages,page) {
        if (access.passages) try {
            remoteMore=PassageLibrary.refresh(archive,key,page)
        } catch(e: CancellationException) { throw e }
        catch (_: Exception) { Toast.makeText(context,"暂时显示本机保留的摘录",Toast.LENGTH_SHORT).show() }
    }
    val limit=60*(page+1)
    return rows.take(limit) to (rows.size>limit || remoteMore)
}

@Composable
internal fun PassageShelf(archive: String, onOpen: (Passage) -> Unit) {
    var page by remember(archive) { mutableIntStateOf(0) }
    val (rows,more)=rememberPassages(archive,null,page)
    var edit by remember(archive) { mutableStateOf<Passage?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        if (rows.isEmpty()) item { Text("打开一篇记录，在右上角的段落菜单收藏文字。",Modifier.padding(20.dp)) }
        items(rows, key={it.slot+it.key.identity}) { p -> PassageCard(p,{onOpen(p)},{edit=p}) }
        if (more) item { TextButton({page++},Modifier.fillMaxWidth()){ Text("显示更多摘录") } }
    }
    edit?.let { EditPassage(it) { edit=null } }
}

@Composable
internal fun PassageAction(record: RecordContent, reader: PassageReader) {
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    var opened by remember(reader) { mutableStateOf(false) }
    var edit by remember(reader) { mutableStateOf<Passage?>(null) }
    var page by remember(reader) { mutableIntStateOf(0) }
    var showParts by remember(reader) { mutableStateOf(false) }
    var measured by remember(reader) { mutableStateOf(emptyList<String>()) }
    var parts by remember(reader) { mutableStateOf(emptyList<PassageAnchors.Part>()) }
    var first by remember(reader) { mutableIntStateOf(0) }
    fun locate(p: Passage) {
        opened=false
        scope.launch {
            if (!reader.locate(p)) Toast.makeText(context,"当前版本无法唯一定位，摘录原文仍在。",Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(reader) {
        val target = PassageJump.take(reader.key)
        if (target != null) locate(target)
    }
    IconButton({ opened=true }) { Icon(Icons.Outlined.Bookmarks,"段落与续读") }
    if (!opened) return
    val (saved,more)=rememberPassages(reader.key.archive,reader.key,page)
    if (showParts) LaunchedEffect(reader) {
        val (lines,spot)=reader.pieces()
        measured=lines
        val rows=withContext(Dispatchers.Default) { PassageAnchors.parts(lines) }
        first=if (spot==null) 0 else rows.indexOfLast { it.index < spot.index || (it.index == spot.index && it.offset<=spot.offset) }.coerceAtLeast(0)
        parts=rows
    }
    ModalBottomSheet(onDismissRequest={opened=false},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=20.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            FilterChip(!showParts,{showParts=false},{Text("摘录与续读")})
            FilterChip(showParts,{showParts=true},{Text("选段收藏")})
        }
        if (!showParts) {
            LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.7f)) {
                if (saved.isEmpty()) item {
                    Text("滑动长文后会记下位置。在「选段收藏」可保存原文和批注。",Modifier.padding(20.dp))
                    TextButton({showParts=true},Modifier.padding(horizontal=12.dp)){Text("选择段落")}
                }
                items(saved,key={it.slot}) { p -> PassageCard(p,{locate(p)},{edit=p}) }
                if (more) item { TextButton({page++}){Text("显示更多")} }
            }
        } else key(parts) {
            LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.7f),state=rememberLazyListState(first)) {
                if (parts.isEmpty()) item { Text("当前没有可收藏的文字段落。",Modifier.padding(20.dp)) }
                items(parts) { part ->
                    Column(Modifier.fillMaxWidth().clickable {
                        edit=PassageAnchors.save(reader.key, UUID.randomUUID().toString(), measured,
                            part.index,part.offset,part.quote.length,record.readingTitle(),record.captureTime)?.copy(changedAt=0L)
                    }.padding(horizontal=20.dp,vertical=16.dp)) {
                        Text(part.quote,style=MaterialTheme.typography.bodyLarge)
                    }
                    HorizontalDivider()
                }
            }
        }
        edit?.let { p -> EditPassage(p){ edit=null; showParts=false } }
    }
}

/** Single navigation handoff. It expires if opening the detail was cancelled. */
internal object PassageJump {
    private var last: Pair<Passage,Long>?=null
    fun request(p: Passage) { last=p to android.os.SystemClock.elapsedRealtime() }
    fun take(key: ShelfKey): Passage? {
        val handoff=last ?: return null
        last=null
        return handoff.first.takeIf { it.key==key && android.os.SystemClock.elapsedRealtime()-handoff.second<30000 }
    }
}
