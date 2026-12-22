package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.inCaptureRole
import com.melonhu.indexrecord.data.model.resolveRecordIdentity
import com.melonhu.indexrecord.presentation.RecordContentPolicy

internal data class SearchFacets(
    val platforms: Set<String> = emptySet(),
    val types: Set<String> = emptySet()
) {
    operator fun plus(other: SearchFacets) = SearchFacets(platforms + other.platforms, types + other.types)

    companion object {
        fun fromHits(hits: List<SearchResultItem>): SearchFacets {
            val platforms = linkedSetOf<String>()
            val types = linkedSetOf<String>()
            fun include(record: UniversalRecord) {
                if (record.platform.isBlank()) return
                platforms.add(record.platform)
                if (record.recordType.isNotBlank()) types.add(RecordContentPolicy.filterTypeKey(record))
            }
            for (hit in hits) {
                include(hit.record)
                hit.alternateRoles.forEach(::include)
            }
            return SearchFacets(platforms, types)
        }
    }
}

internal data class SearchThread(
    val id: RecordIdentity,
    val title: String = "",
    val partial: Boolean = false,
    // Missing pages are safe to group only when the capture itself identifies the owner.
    val anchored: Boolean = !partial
)

internal data class SearchThreadGroup(
    val thread: SearchThread,
    val hits: List<SearchResultItem>
)

internal fun RecordIdentity.searchKey(): String = "${platform.length}:$platform:$contentId"

private fun mergeRecord(a: UniversalRecord, b: UniversalRecord): UniversalRecord {
    val winner = when {
        a.content.isNotBlank() && b.content.isBlank() -> a
        b.content.isNotBlank() && a.content.isBlank() -> b
        else -> resolveRecordIdentity(listOf(a, b)) ?: a
    }
    // Preserve the ObjectBox id only for the exact same storage role.
    val local = listOf(a, b).firstOrNull { it.id > 0 && it.platformId == winner.platformId }
    return if (local == null) winner else winner.copy(id = local.id)
}

/** Keep the original hit in place. RRF scores from different result lists are not comparable. */
private fun SearchResultItem.enrich(other: SearchResultItem): SearchResultItem {
    val latest = mergeRecord(record, other.record)
    val roles = (listOf(record) + alternateRoles + other.record + other.alternateRoles)
        .groupBy { it.platformId }.values.map { it.reduce(::mergeRecord) }
    val preferred = roles.first()
    val visual = (matchedVisualItems + other.matchedVisualItems).groupBy { it.imageUrl }
        .values.map { same -> same.maxBy { it.similarity } }
    return copy(
        record = if (roles.size > 1) latest.inCaptureRole(preferred) else latest,
        alternateRoles = roles.drop(1).map { latest.inCaptureRole(it) },
        sources = sources + other.sources,
        textExactSnippet = textExactSnippet?.takeIf(String::isNotBlank) ?: other.textExactSnippet,
        textSemanticSnippet = textSemanticSnippet?.takeIf(String::isNotBlank) ?: other.textSemanticSnippet,
        textSimilarity = listOfNotNull(textSimilarity, other.textSimilarity).maxOrNull(),
        matchedOcrItems = (matchedOcrItems + other.matchedOcrItems).distinct(),
        matchedVisualItems = visual,
        thread = when {
            thread == null -> other.thread
            other.thread == null -> thread
            thread.partial && !other.thread.partial -> other.thread
            !thread.anchored && other.thread.anchored -> other.thread
            thread.title.isBlank() && thread.id == other.thread.id -> thread.copy(title = other.thread.title)
            else -> thread
        }
    )
}

internal fun mergeSearchHits(
    first: List<SearchResultItem>, later: List<SearchResultItem>
): List<SearchResultItem> {
    val rows = LinkedHashMap<RecordIdentity, SearchResultItem>(first.size + later.size)
    for (hit in first.asSequence() + later.asSequence()) {
        val key = hit.record.identity
        rows[key] = rows[key]?.enrich(hit) ?: hit
    }
    return rows.values.toList()
}

internal fun SearchResultItem.discussionKey(): RecordIdentity = thread?.id?.takeIf {
    thread.anchored && it.platform == record.platform && it.contentId.isNotBlank()
} ?: record.identity

internal fun groupSearchHits(hits: List<SearchResultItem>): List<SearchThreadGroup> {
    val rows = hits.groupBy { it.discussionKey() }
    return rows.map { (key, matches) ->
        var root: UniversalRecord? = null
        var threadTitle: String? = null
        var fallback: String? = null
        var anchored = false
        var partial = false
        for (hit in matches) {
            val record = hit.record
            if (root == null && record.identity == key) root = record
            if (fallback == null && record.title.isNotBlank()) fallback = record.title
            val context = hit.thread ?: continue
            partial = partial || context.partial
            if (context.anchored) {
                anchored = true
                if (threadTitle == null && context.title.isNotBlank()) threadTitle = context.title
            }
        }
        val title = threadTitle ?: root?.title?.takeIf(String::isNotBlank) ?: fallback.orEmpty()
        val incomplete = partial && (root == null || !RecordContentPolicy.isPrimaryContent(root))
        SearchThreadGroup(SearchThread(key, title, incomplete, anchored), matches)
    }
}
