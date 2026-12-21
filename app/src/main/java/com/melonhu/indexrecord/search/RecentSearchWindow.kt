package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.contentSnippet
import com.melonhu.indexrecord.presentation.recordDisplayTitle
import io.objectbox.Box

/** Small ingestion-to-index bridge. Retain ids only, never duplicate article bodies in memory. */
internal class RecentSearchWindow(private val capacity: Int = 64) {
    private val pending = linkedMapOf<Long, Long>()

    @Synchronized
    fun remember(rows: List<UniversalRecord>) {
        for (row in rows.takeLast(capacity)) {
            if (row.id <= 0L) continue
            pending.remove(row.id)
            pending[row.id] = row.captureTime
            if (pending.size > capacity) pending.remove(pending.keys.first())
        }
    }

    @Synchronized
    fun clear() = pending.clear()

    /** Seed once on startup in case the process was killed after the ObjectBox commit. */
    fun seed(box: Box<UniversalRecord>, fts: SearchFtsStore) {
        val ids = box.query().orderDesc(UniversalRecord_.id).build().use { it.findIds(0, capacity.toLong()) }
        val missing = ids.filterNot { fts.hasRecord(it) }
        if (missing.isEmpty()) return
        val rows = box.get(missing).reversed()
        synchronized(this) {
            val newer = pending.toMap()
            pending.clear()
            remember(rows)
            pending.putAll(newer)
            while (pending.size > capacity) pending.remove(pending.keys.first())
        }
    }

    @Synchronized
    fun indexed(rows: List<UniversalRecord>) {
        for (row in rows) if (pending[row.id] == row.captureTime) pending.remove(row.id)
    }

    @Synchronized
    fun backfilled(rows: List<RecordTextInput>) {
        for (row in rows) if (pending[row.recordId] == row.captureTime) pending.remove(row.recordId)
    }

    @Synchronized
    fun remove(ids: Collection<Long>) { ids.forEach(pending::remove) }

    fun search(
        terms: List<String>,
        filter: SearchFilter,
        limit: Int,
        lookup: (List<Long>) -> List<UniversalRecord>
    ): List<SearchResultItem> {
        if (SearchMatchSource.TEXT_EXACT !in filter.sources || terms.isEmpty()) return emptyList()
        val ids = synchronized(this) { pending.keys.toList().asReversed() }
        if (ids.isEmpty()) return emptyList()
        return lookup(ids).asSequence().filter { row ->
            row.id in ids &&
                filter.acceptsRole(row) &&
                (filter.startMillis == null || row.captureTime >= filter.startMillis) &&
                (filter.endMillis == null || row.captureTime <= filter.endMillis) &&
                (filter.platforms.isEmpty() || row.platform in filter.platforms) &&
                (filter.types.isEmpty() || RecordContentPolicy.filterTypeKey(row) in filter.types) &&
                (filter.author.isBlank() || row.authorName.contains(filter.author.trim(), true) ||
                    row.authorId.equals(filter.author.trim(), true)) &&
                (!filter.onlyWithImages || ImageSearchProcessor.extractImageUrls(row).isNotEmpty())
        }.mapNotNull { row ->
            val body = buildSearchableBody(row)
            val full = listOf(recordDisplayTitle(row), row.authorName, body).joinToString(" ")
            if (!terms.all { full.contains(it, ignoreCase = true) }) return@mapNotNull null
            SearchResultItem(row, 0.0, setOf(SearchMatchSource.TEXT_EXACT),
                textExactSnippet = contentSnippet(body, terms.first()))
        }.take(limit).toList()
    }
}
