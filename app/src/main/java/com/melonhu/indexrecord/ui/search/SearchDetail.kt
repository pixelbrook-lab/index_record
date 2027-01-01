@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.melonhu.indexrecord.ui.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.markdown.LocalMarkdownMarker
import com.melonhu.indexrecord.markdown.MarkdownMark
import com.melonhu.indexrecord.markdown.RenderMarkdownText
import com.melonhu.indexrecord.presentation.RecordBodyPresentation
import com.melonhu.indexrecord.search.SearchTextAnchor
import com.melonhu.indexrecord.search.SearchTextMatch
import com.melonhu.indexrecord.search.match
import com.melonhu.indexrecord.ui.detail.DetailOverlayHost
import com.melonhu.indexrecord.ui.reading.LocalPassageReader
import com.melonhu.indexrecord.viewmodel.DetailNavigationEntry
import com.melonhu.indexrecord.viewmodel.DetailNavigationViewModel

private val LocalSearchAnchor = compositionLocalOf<SearchTextAnchor?> { null }
private val LocalSearchBody = compositionLocalOf<SearchBody?> { null }

@Composable
internal fun SearchDetailHost(navigation: DetailNavigationViewModel, anchor: SearchTextAnchor?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSearchAnchor provides anchor) {
        DetailOverlayHost(navigation, content)
    }
}

@Composable
internal fun currentSearchAnchor(record: RecordContent): SearchTextAnchor? {
    val entry = LocalViewModelStoreOwner.current as? DetailNavigationEntry ?: return null
    return LocalSearchAnchor.current?.takeIf { it.entry == entry.key && it.record == record.identity }
}

private class MarkedLine(val match: SearchTextMatch) {
    val requester = BringIntoViewRequester()
    var layout: TextLayoutResult? = null
}

/** A Markdown document is composed as one lazy item. Ask its actual Text for the measured
 * character box instead of estimating pixels from an offset in HTML or raw Markdown. */
private class SearchBody(val anchor: SearchTextAnchor) {
    private val locations = linkedSetOf<MarkedLine>()

    @Composable
    fun mark(text: AnnotatedString): MarkdownMark? {
        val match = remember(anchor, text.text) { anchor.match(text.text) } ?: return null
        val line = remember(match) { MarkedLine(match) }
        DisposableEffect(this, line) {
            locations.add(line)
            onDispose { locations.remove(line) }
        }
        return remember(line, text) {
            MarkdownMark(highlightedText(text, match.ranges), Modifier.bringIntoViewRequester(line.requester)) {
                line.layout = it
            }
        }
    }

    suspend fun locate(list: LazyListState, itemIndex: Int): Boolean {
        withFrameNanos { }
        if (locations.isEmpty() && list.layoutInfo.visibleItemsInfo.none { it.index == itemIndex }) {
            list.scrollToItem(itemIndex)
        }
        withFrameNanos { }
        val line = locations.asSequence().filter { it.layout != null }.maxByOrNull { it.match.score } ?: return false
        val box = line.layout?.getBoundingBox(line.match.focus) ?: return false
        val context = list.layoutInfo.viewportSize.height * .30f
        line.requester.bringIntoView(Rect(box.left, box.top - context, box.right, box.bottom + context))
        return true
    }
}

@Composable
internal fun SearchBodyFrame(
    record: RecordContent,
    list: LazyListState,
    bodyIndex: Int,
    content: @Composable () -> Unit
) {
    val anchor = currentSearchAnchor(record)
    if (anchor == null || bodyIndex < 0) {
        content()
        return
    }
    var visited by rememberSaveable(anchor.entry) { mutableStateOf(false) }
    var missing by rememberSaveable(anchor.entry) { mutableStateOf(false) }
    var request by remember(anchor) { mutableIntStateOf(if (visited) 0 else 1) }
    val body = remember(anchor) { SearchBody(anchor) }
    LaunchedEffect(request, record.content, bodyIndex) {
        if (request == 0) return@LaunchedEffect
        visited = true
        missing = !body.locate(list, bodyIndex)
        if (missing) list.scrollToItem(0)
        request = 0
    }
    val headerMatch = missing && anchor.terms.any { record.title.contains(it, true) || record.authorName.contains(it, true) }
    Column(Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = when {
                    headerMatch -> stringResource(R.string.archive_search_heading_match)
                    missing -> stringResource(R.string.archive_search_unlocated)
                    anchor.semantic -> stringResource(R.string.search_source_text_semantic)
                    else -> anchor.terms.joinToString(" ")
                }
                Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = { request++ }) {
                    Text(stringResource(if (missing && !headerMatch) R.string.common_retry else R.string.archive_search_locate))
                }
            }
        }
        Box(Modifier.weight(1f)) {
            CompositionLocalProvider(LocalSearchBody provides body) { content() }
        }
    }
}

@Composable
internal fun SearchableRecordText(
    record: RecordContent, presentation: RecordBodyPresentation, onImageClick: (List<String>, Int) -> Unit
) {
    val body = LocalSearchBody.current?.takeIf { it.anchor.record == record.identity }
    val passage = LocalPassageReader.current?.takeIf { it.key.identity == record.identity }
    val marker: (@Composable (AnnotatedString) -> MarkdownMark?)? =
        if (body == null && passage == null) null else { text ->
            val mark = body?.mark(text)
            passage?.observe(text, mark) ?: mark
        }
    CompositionLocalProvider(LocalMarkdownMarker provides marker) {
        RenderMarkdownText(
            markdown = presentation.content,
            modifier = Modifier.fillMaxWidth(),
            enableScroll = false,
            selectable = true,
            onImageClick = onImageClick,
            contentFormat = presentation.contentFormat,
            enableMath = presentation.enableMath
        )
    }
}
