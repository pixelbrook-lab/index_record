package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.bilibiliTopic
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.neteaseThread
import com.melonhu.indexrecord.data.model.replyTarget
import com.melonhu.indexrecord.data.model.resolveRecordIdentity
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.data.model.zhihuContextHints
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE

/** Keep the matching member as the navigation target. Only its discussion key changes.
 * In particular a Zhihu answer owns its comments, independently of its question. */
private fun UniversalRecord.threadParent(): RecordIdentity? {
    val id = when (platform) {
        "stage1st", "tieba", "nga" -> topicId()
        "bilibili" -> bilibiliTopic()?.parentId
        "netease" -> neteaseThread()?.parentId
        "xiaohongshu" -> xiaohongshuNote()?.parentId
        "reddit" -> PlatformMetadataAdapters(extraMetadata, platform).reddit?.postId
        else -> null
    }
    if (!id.isNullOrBlank()) return RecordIdentity.of(platform, id).takeIf { it != identity }
    return replyTarget()?.takeIf { it != identity }
}

/** Resolve a batch of missing ancestors in one ObjectBox query per level. Never read the whole store. */
internal fun List<SearchResultItem>.withThreadContexts(store: BoxStore): List<SearchResultItem> {
    if (isEmpty()) return this
    val box = store.boxFor(UniversalRecord::class.java)
    return resolveSearchThreads(this) { keys ->
        val ids = keys.flatMap { it.storageIds() }.distinct()
        ids.chunked(200).flatMap { chunk ->
            val query = box.query().`in`(UniversalRecord_.platformId, chunk.toTypedArray(), CASE_SENSITIVE).build()
            try { query.find() } finally { query.close() }
        }
    }
}

internal fun resolveSearchThreads(
    hits: List<SearchResultItem>,
    lookup: (Set<RecordIdentity>) -> List<UniversalRecord> = { emptyList() }
): List<SearchResultItem> {
    val records = hits.associateByTo(mutableMapOf(), { it.record.identity }, { it.record })
    var frontier = hits.filter { it.thread == null || it.thread.partial }.map { it.record }
    val seen = mutableSetOf<RecordIdentity>()
    val parents = mutableMapOf<RecordIdentity, RecordIdentity>()
    var depth = 0
    while (frontier.isNotEmpty() && depth++ < 64) {
        val ids = linkedSetOf<RecordIdentity>()
        for (row in frontier) {
            if (!seen.add(row.identity)) continue
            val parent = row.threadParent() ?: continue
            parents[row.identity] = parent
            if (parent !in seen) ids.add(parent)
        }
        val missing = ids - records.keys
        if (missing.isNotEmpty()) {
            lookup(missing).filter { it.identity in missing }.groupBy { it.identity }.forEach { (key, rows) ->
                resolveRecordIdentity(rows)?.let { records[key] = it }
            }
        }
        frontier = ids.mapNotNull { records[it] }
    }
    return hits.map { item ->
        if (item.thread?.partial == false) return@map item
        val reached = linkedSetOf<RecordIdentity>()
        var key = item.record.identity
        var incomplete = false
        while (true) {
            if (!reached.add(key)) {
                key = reached.minBy { it.contentId }
                incomplete = true
                break
            }
            val parent = parents[key] ?: break
            if (parent !in records) {
                val anchor = records[key]?.zhihuContextHints()?.firstOrNull { it.startsWith("zhihu_answer_") }
                key = if (anchor == null) parent else RecordIdentity.of(key.platform, anchor)
                incomplete = true
                break
            }
            key = parent
        }
        val direct = item.thread
        val thread = when {
            direct != null && (incomplete || key == item.record.identity) && direct.id != item.record.identity -> direct
            else -> SearchThread(key, records[key]?.title.orEmpty(), incomplete)
        }
        item.copy(thread = thread)
    }
}
