package com.melonhu.indexrecord.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.melonhu.indexrecord.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.floorNumber
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.nas.SearchIssue
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchResultItem
import com.melonhu.indexrecord.search.SearchThreadGroup
import com.melonhu.indexrecord.search.groupSearchHits
import com.melonhu.indexrecord.search.searchKey
import com.melonhu.indexrecord.viewmodel.SearchUiState

@Composable
internal fun SearchIssueNotice(issue: SearchIssue, retry: () -> Unit) {
    val message = when (issue) {
        SearchIssue.PAIRING -> R.string.archive_search_pairing
        SearchIssue.LIBRARY_CHANGED -> R.string.archive_search_changed
        SearchIssue.BUSY -> R.string.archive_search_busy
        SearchIssue.TIMEOUT -> R.string.archive_search_timeout
        SearchIssue.OFFLINE -> R.string.archive_search_offline
        SearchIssue.REMOTE_MODEL -> R.string.archive_search_model
        SearchIssue.REMOTE_ERROR -> R.string.archive_search_remote_error
        SearchIssue.LOCAL_ERROR -> R.string.archive_search_local_error
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = .52f),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
    ) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(message), modifier = Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            if (issue != SearchIssue.PAIRING && issue != SearchIssue.LIBRARY_CHANGED) {
                TextButton(onClick = retry) { Text(stringResource(R.string.common_retry)) }
            }
        }
    }
}

@Composable
internal fun SearchHits(
    state: SearchUiState,
    filter: SearchFilter,
    listState: LazyListState,
    onOpen: (UniversalRecord) -> Unit,
    onImageClick: (List<String>, Int) -> Unit
) {
    val groupedListState = rememberLazyListState()
    var grouped by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable(state.query, filter) { mutableStateOf(emptyList<String>()) }
    var selected by rememberSaveable(state.query, filter) { mutableStateOf("") }
    var showAll by rememberSaveable(state.query, filter) { mutableStateOf(false) }
    val visible = remember(state.results, state.limit, showAll) {
        if (showAll) state.results else state.results.take(state.limit)
    }
    val groups = remember(visible) { groupSearchHits(visible) }
    fun open(record: UniversalRecord) {
        if (!state.previous) {
            selected = record.identity.searchKey()
            onOpen(record)
        }
    }
    if (state.previous) {
        Text(stringResource(R.string.archive_search_previous), modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium)
    } else if (visible.isNotEmpty()) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(selected = !grouped, onClick = { grouped = false }, label = { Text(stringResource(R.string.archive_search_by_hit, visible.size)) })
            FilterChip(selected = grouped, onClick = { grouped = true }, label = { Text(stringResource(R.string.archive_search_by_thread, groups.size)) })
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        state = if (grouped) groupedListState else listState,
        contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp)
    ) {
        if (grouped) {
            for (group in groups) {
                val groupKey = group.thread.id.searchKey()
                val expandedGroup = groupKey in expanded
                item(key = "group:$groupKey") {
                    ThreadHeading(group, expandedGroup, state.highlightTerms) {
                        expanded = if (expandedGroup) expanded - groupKey else expanded + groupKey
                    }
                }
                if (expandedGroup) {
                    items(group.hits, key = { "hit:${it.record.identity.searchKey()}" }) { hit ->
                        MatchCard(hit, selected, state.highlightTerms, ::open, onImageClick)
                    }
                }
            }
        } else {
            items(visible, key = { "hit:${it.record.identity.searchKey()}" }) { hit ->
                MatchCard(hit, selected, state.highlightTerms, ::open, onImageClick)
            }
        }
        if (!showAll && state.results.size > visible.size) {
            item(key = "more") {
                TextButton(modifier = Modifier.fillMaxWidth(), onClick = { showAll = true }) {
                    Text(stringResource(R.string.archive_search_show_more, state.results.size - visible.size))
                }
            }
        }
    }
}

@Composable
private fun ThreadHeading(group: SearchThreadGroup, expanded: Boolean, terms: List<String>, toggle: () -> Unit) {
    val first = group.hits.first()
    val thread = group.thread
    val title = thread.title.ifBlank { first.textExactSnippet ?: first.textSemanticSnippet ?: first.record.authorName }
    Surface(
        onClick = toggle, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (expanded) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(highlightKeywords(title.ifBlank { stringResource(R.string.archive_search_untitled) }, terms),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!expanded) {
                    val excerpt = remember(first, title) {
                        listOfNotNull(first.textExactSnippet, first.matchedOcrSnippet, first.textSemanticSnippet)
                            .firstOrNull { it.isNotBlank() && it.trim() != title.trim() }
                    }
                    if (!excerpt.isNullOrBlank()) {
                        Text(highlightKeywords(excerpt, terms), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 5.dp),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                val floors = remember(group.hits) {
                    group.hits.mapNotNull { it.record.floorNumber() }.distinct().sorted()
                        .joinToString("  ", limit = 4, truncated = "…") { "#$it" }
                }
                val label = listOfNotNull(
                    PlatformCatalog.displayName(thread.id.platform),
                    stringResource(R.string.archive_search_matches, group.hits.size),
                    floors.takeIf(String::isNotEmpty),
                    if (thread.partial) stringResource(R.string.archive_search_partial) else null
                ).joinToString(" · ")
                Text(label, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                if (expanded) stringResource(R.string.archive_search_collapse) else stringResource(R.string.archive_search_expand))
        }
    }
}

@Composable
private fun MatchCard(
    hit: SearchResultItem, selected: String, terms: List<String>, open: (UniversalRecord) -> Unit,
    onImageClick: (List<String>, Int) -> Unit
) {
    SearchResultCard(hit, terms, { open(hit.record) }, onImageClick,
        wasSelected = selected == hit.record.identity.searchKey())
    for (alternate in hit.alternateRoles) {
        TextButton(onClick = { open(alternate) }, modifier = Modifier.padding(horizontal = 14.dp)) {
            Text(stringResource(R.string.archive_search_open_as, RecordContentPolicy.filterTypeLabel(alternate)))
        }
    }
}
