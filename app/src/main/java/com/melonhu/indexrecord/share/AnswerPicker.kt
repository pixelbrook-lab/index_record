package com.melonhu.indexrecord.share

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.model.ZhihuBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AnswerEditor { PARTS, BOOK }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnswerPicker(
    mode: AnswerEditor,
    original: AnswerClip,
    preview: AnswerFiles.Ready,
    onDismiss: () -> Unit,
    onApply: (AnswerClip) -> Unit
) {
    ModalBottomSheet(sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth()
            .heightIn(max = (LocalConfiguration.current.screenHeightDp * .83f).dp)
            .navigationBarsPadding().padding(horizontal = 18.dp)) {
            Text(stringResource(if (mode == AnswerEditor.PARTS) R.string.ux_share_part else R.string.ux_share_book),
                style = MaterialTheme.typography.titleLarge)
            Text(original.title, modifier = Modifier.padding(vertical = 6.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (mode == AnswerEditor.PARTS) PartPicker(original, preview, onDismiss, onApply)
            else BookPicker(original, preview.clip, onDismiss, onApply)
        }
    }
}

@Composable
private fun ColumnScope.PickerList(
    count: Int, total: Int, enabled: Boolean, busy: Boolean, onToggleAll: () -> Unit,
    onDismiss: () -> Unit, onApply: () -> Unit, rows: LazyListScope.() -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.answer_selection_count, count, total),
            style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = onToggleAll, enabled = !busy && total > 0) {
            Text(stringResource(if (count == total) R.string.ux_select_none else R.string.ux_select_all))
        }
    }
    HorizontalDivider()
    LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false), content = rows)
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.ux_cancel)) }
        Spacer(Modifier.width(12.dp))
        Button(enabled = enabled && !busy, onClick = onApply) { Text(stringResource(R.string.ux_apply)) }
    }
}

@Composable
private fun CheckRow(
    selected: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit, content: @Composable RowScope.() -> Unit
) {
    Row(Modifier.fillMaxWidth().toggleable(selected, enabled, role = Role.Checkbox, onValueChange = change)
        .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        content()
    }
}

@Composable
private fun ColumnScope.PartPicker(
    original: AnswerClip, preview: AnswerFiles.Ready, onDismiss: () -> Unit, onApply: (AnswerClip) -> Unit
) {
    val indices = remember(original) { original.blocks.indices.filter { original.blocks[it] != AnswerClip.Rule } }
    var selection by remember { mutableStateOf(preview.clip.selected) }
    Text(stringResource(R.string.answer_select_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    PickerList(selection.size, indices.size, selection.isNotEmpty(), false,
        onToggleAll = { selection = if (selection.size == indices.size) emptySet() else indices.toSet() },
        onDismiss = onDismiss, onApply = { onApply(original.selectParts(selection)) }) {
        items(indices, key = { it }) { index ->
            CheckRow(index in selection, change = { selection = if (it) selection + index else selection - index }) {
                when (val part = original.blocks[index]) {
                    is AnswerClip.Paragraph -> {
                        val text = remember(part) { part.runs.joinToString("") { it.value } }
                        var expanded by remember { mutableStateOf(false) }
                        Column(Modifier.weight(1f)) {
                            Text(text, style = if (part.kind == AnswerClip.Kind.HEADING) MaterialTheme.typography.titleSmall
                                else MaterialTheme.typography.bodyMedium,
                                maxLines = if (expanded || text.length <= 140) Int.MAX_VALUE else 5,
                                overflow = TextOverflow.Ellipsis)
                            if (text.length > 140) TextButton(onClick = { expanded = !expanded }) {
                                Text(stringResource(if (expanded) R.string.answer_hide_part else R.string.answer_show_part))
                            }
                        }
                    }
                    is AnswerClip.Photo -> {
                        preview.images[part.url]?.let { local ->
                            AsyncImage(local, contentDescription = null, modifier = Modifier.size(72.dp), contentScale = ContentScale.Fit)
                            Spacer(Modifier.width(10.dp))
                        }
                        val caption = part.caption.takeUnless { it.contains("://") || it.isBlank() }
                        Text(caption ?: stringResource(R.string.answer_picture), style = MaterialTheme.typography.bodyMedium)
                    }
                    AnswerClip.Rule -> Unit
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.BookPicker(
    original: AnswerClip, current: AnswerClip, onDismiss: () -> Unit, onApply: (AnswerClip) -> Unit
) {
    val scope = rememberCoroutineScope()
    var choices by remember { mutableStateOf<AnswerChoices?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableIntStateOf(0) }
    var selection by remember { mutableStateOf(emptyList<String>()) }
    var compiling by remember { mutableStateOf(false) }
    LaunchedEffect(original) {
        try {
            val loaded = withContext(Dispatchers.IO) { AnswerBookStore(ObjectBox.store).choices(original) }
            if (loaded == null) error = R.string.answer_unknown_question else {
                val previous = current.chapters.map { it.source.substringAfterLast('/') }
                if (previous.all { key -> loaded.rows.any { it.key == key && it.available } }) {
                    selection = previous.ifEmpty { listOf(loaded.rows.first().key) }
                } else error = R.string.answer_changed
                choices = loaded
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = R.string.answer_load_error
        } finally {
            loading = false
        }
    }
    Text(stringResource(R.string.answer_book_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (error != 0) Text(
        if (error == R.string.answer_book_images) stringResource(error, AnswerClip.MAX_PHOTOS) else stringResource(error),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
    val loaded = choices
    if (loaded == null) {
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.ux_cancel)) }
        return
    }
    val available = remember(loaded) { loaded.rows.filter { it.available }.map { it.key } }
    if (available.size < 2) Text(stringResource(R.string.answer_no_others), style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(top = 8.dp))
    PickerList(selection.size, available.size, selection.size >= 2, compiling,
        onToggleAll = { selection = if (selection.size == available.size) emptyList() else available },
        onDismiss = onDismiss, onApply = {
            val selected = selection
            compiling = true
            scope.launch {
                try {
                    val book = withContext(Dispatchers.IO) { AnswerBookStore(ObjectBox.store).compile(loaded, selected) }
                    onApply(book)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: AnswerBookImageLimit) {
                    error = R.string.answer_book_images
                } catch (_: AnswerBookTooLarge) {
                    error = R.string.answer_book_large
                } catch (_: Exception) {
                    error = R.string.answer_changed
                } finally { compiling = false }
            }
        }) {
        items(loaded.rows, key = { it.key }) { item ->
            val order = selection.indexOf(item.key)
            CheckRow(order >= 0, item.available && !compiling, change = {
                error = 0
                selection = if (it) selection + item.key else selection - item.key
            }) {
                Column(Modifier.weight(1f)) {
                    val author = item.author.ifBlank { stringResource(R.string.answer_no_author) }
                    val prefix = if (order >= 0) (order + 1).toString() + " · " else ""
                    Text(prefix + author, style = MaterialTheme.typography.titleSmall)
                    val state = when (item.state) {
                        ZhihuBody.BODY -> R.string.ux_share_full
                        ZhihuBody.PARTIAL -> R.string.ux_share_expand
                        ZhihuBody.EXCERPT -> R.string.ux_share_excerpt
                        ZhihuBody.UNKNOWN -> R.string.ux_share_unknown
                    }
                    val label = if (item.rowId == null) stringResource(R.string.answer_current) + " · " else ""
                    Text(label + stringResource(state), style = MaterialTheme.typography.labelMedium,
                        color = if (item.state == ZhihuBody.BODY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                    if (item.preview.isNotBlank()) Text(item.preview, style = MaterialTheme.typography.bodySmall,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
