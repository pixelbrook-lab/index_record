package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.identity

internal sealed interface SearchRow {
    val key: String
    data class Heading(val group: SearchThreadGroup, val expanded: Boolean) : SearchRow {
        override val key = "group:" + group.thread.id.searchKey()
    }
    data class Match(val hit: SearchResultItem) : SearchRow {
        override val key = "hit:" + hit.record.identity.searchKey()
    }
}

internal data class SearchPage(
    val rows: List<SearchRow>,
    val hidden: Int
) {
    fun locate(key: String): Int = rows.indexOfFirst { it.key == "hit:$key" }
}

/** Limit the number of discussions only after folding the entire, already ranked candidate window. */
internal fun searchPage(
    results: List<SearchResultItem>,
    groups: List<SearchThreadGroup>,
    grouped: Boolean,
    limit: Int,
    expanded: Collection<String>
): SearchPage {
    if (!grouped) return SearchPage(results.take(limit).map(SearchRow::Match), (results.size - limit).coerceAtLeast(0))
    val rows = buildList {
        for (group in groups.take(limit)) {
            val open = group.thread.id.searchKey() in expanded
            add(SearchRow.Heading(group, open))
            if (open) group.hits.mapTo(this, SearchRow::Match)
        }
    }
    return SearchPage(rows, (groups.size - limit).coerceAtLeast(0))
}
