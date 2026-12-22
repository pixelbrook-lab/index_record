package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.data.repository.DiscussionQueries
import java.util.concurrent.Callable

/** The local id is an arrival cursor only. Topic and item identity are always platform IDs. */
internal fun localArrivals(
    refs: Collection<DetailRecord>, baseline: Long, opened: Set<RecordIdentity>
): List<DetailRecord> = refs.groupBy { it.identity }.mapNotNull { (id, same) ->
    if (id in opened || same.any { it.id <= baseline }) null else same.maxBy { it.captureTime }
}.sortedByDescending { it.id }

internal fun localChanges(focus: FocusTopic, page: Int, opened: Set<RecordIdentity>): ChangePage {
    val ref = focus.ref
    val store = ObjectBox.store
    val arrivals = store.callInReadTx(Callable {
        val queries = DiscussionQueries(store.boxFor(UniversalRecord::class.java), ref.platform)
        val records = linkedMapOf<String, DetailRecord>()
        queries.find(ref.topicId)?.let { records[it.platformId] = it }
        queries.members(ref.topicId).forEach { row ->
            if (row.topicId() == ref.topicId) records[row.platformId] = row
        }
        // Walk only explicit parent links. Ignore missing branches and records
        // with a contradictory topic id, even when their title or author matches.
        var parents = records.keys + ref.topicId
        while (parents.isNotEmpty()) {
            val next = mutableSetOf<String>()
            for (child in queries.comments(parents)) {
                if (child.platformId in records) continue
                val own = child.topicId() ?: child.xiaohongshuNote()?.parentId
                if (own != null && own != ref.topicId) continue
                records[child.platformId] = child
                next.add(child.platformId)
            }
            parents = next
        }
        localArrivals(records.values, checkNotNull(focus.baseline), opened)
    })
    val offset = page * FocusSync.CHANGE_PAGE_SIZE
    val items = arrivals.drop(offset).take(FocusSync.CHANGE_PAGE_SIZE).map {
        TopicChange.local(focus, it, runCatching { it.bodyPlainText().take(160) }.getOrDefault(""))
    }
    return ChangePage(items, page, arrivals.size, offset + items.size < arrivals.size, local = true)
}
