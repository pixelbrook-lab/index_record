package com.melonhu.indexrecord.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.runtime.LaunchedEffect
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
import com.melonhu.indexrecord.nas.MAX_SEARCH_WINDOW
import com.melonhu.indexrecord.nas.SearchIssue
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchResultItem
import com.melonhu.indexrecord.search.SearchThreadGroup
import com.melonhu.indexrecord.search.SearchRow
import com.melonhu.indexrecord.search.discussionKey
import com.melonhu.indexrecord.search.searchPage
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
    grouped: Boolean,
    onGrouped: (Boolean) -> Unit,
    loadMore: () -> Unit,
    onOpen: (SearchResultItem, UniversalRecord) -> Unit,
    onImageClick: (List<String>, Int) -> Unit
) {
    val groupedListState = rememberLazyListState()
    val currentList = if (grouped) groupedListState else listState
    var expanded by rememberSaveable(state.query, filter) { mutableStateOf(emptyList<String>()) }
    var selected by rememberSaveable(state.query, filter) { mutableStateOf("") }
    var showAll by rememberSaveable(state.query, filter) { mutableStateOf(false) }
    var locating by remember { mutableStateOf(false) }
    val groups = remember(state.results) { groupSearchHits(state.results) }
    val page = remember(state.results, groups, grouped, showAll, state.limit, expanded) {
        searchPage(state.results, groups, grouped, if (showAll) Int.MAX_VALUE else state.limit, expanded)
    }
    val selectedHit = remember(state.results, selected) {
        if (selected.isBlank()) null else state.results.firstOrNull { it.record.identity.searchKey() == selected }
    }
    // Locate against the current row keys, not a remembered index that can move as hits arrive.
    LaunchedEffect(locating, currentList, page, selectedHit) {
        if (!locating) return@LaunchedEffect
        val index = page.locate(selected)
        if (index >= 0) {
            currentList.scrollToItem(index)
            locating = false
        } else if (selectedHit != null) {
            showAll = true
            val key = selectedHit.discussionKey().searchKey()
            if (grouped && key !in expanded) expanded = expanded + key
        } else locating = false
    }
    fun open(hit: SearchResultItem, record: UniversalRecord) {
        if (!state.previous) {
            selected = record.identity.searchKey()
            onOpen(hit, record)
        }
    }
    if (state.previous) {
        Text(stringResource(R.string.archive_search_previous), modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium)
    } else if (state.results.isNotEmpty()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item {
                FilterChip(selected = !grouped, onClick = { onGrouped(false) },
                    label = { Text(stringResource(R.string.archive_search_by_hit, state.results.size)) })
            }
            item {
                FilterChip(selected = grouped, onClick = { onGrouped(true) },
                    label = { Text(stringResource(R.string.archive_search_by_thread, groups.size)) })
            }
            if (selectedHit != null) item {
                TextButton(onClick = { locating = true }) { Text(stringResource(R.string.archive_search_locate)) }
            }
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxWidth(), state = currentList,
        contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp)
    ) {
        items(page.rows, key = { it.key }) { row ->
            when (row) {
                is SearchRow.Heading -> ThreadHeading(row.group, row.expanded, state.highlightTerms) {
                    val key = row.group.thread.id.searchKey()
                    expanded = if (row.expanded) expanded - key else expanded + key
                }
                is SearchRow.Match -> MatchCard(row.hit, selected, state.highlightTerms,
                    ::open, onImageClick)
            }
        }
        if (!state.previous && page.hidden > 0) {
            item(key = "more") {
                TextButton(modifier = Modifier.fillMaxWidth(), onClick = { showAll = true }) {
                    Text(stringResource(if (grouped) R.string.archive_search_more_threads else R.string.archive_search_show_more, page.hidden))
                }
            }
        } else if (state.canLoadMore) {
            item(key = "widen") {
                TextButton(modifier = Modifier.fillMaxWidth(), onClick = { showAll = true; loadMore() }) {
                    Text(stringResource(R.string.archive_search_load_more))
                }
            }
        } else if (state.atCap) {
            item(key = "limit") {
                Text(stringResource(R.string.archive_search_limit, MAX_SEARCH_WINDOW),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
    }
}

@Composable
private fun ThreadHeading(group: SearchThreadGroup, expanded: Boolean, terms: List<String>, toggle: () -> Unit) {
    val first = group.hits.first()
    val thread = group.thread
    val title = thread.title.ifBlank { first.record.authorName }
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
    hit: SearchResultItem, selected: String, terms: List<String>, open: (SearchResultItem, UniversalRecord) -> Unit,
    onImageClick: (List<String>, Int) -> Unit
) {
    SearchResultCard(hit, terms, { open(hit, hit.record) }, onImageClick,
        wasSelected = selected == hit.record.identity.searchKey(),
        onSnippet = { source -> open(hit.copy(sources = setOf(source)), hit.record) })
    for (alternate in hit.alternateRoles) {
        TextButton(onClick = { open(hit, alternate) }, modifier = Modifier.padding(horizontal = 14.dp)) {
            Text(stringResource(R.string.archive_search_open_as, RecordContentPolicy.filterTypeLabel(alternate)))
        }
    }
}
