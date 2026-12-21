package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.BilibiliTopic
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.TiebaMetadata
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
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE

/** Keep the matching member as the navigation target. Only its discussion key changes.
 * In particular a Zhihu answer owns its comments, independently of its question. */
private val answerOrQuestion = Regex("zhihu_(answer|question)_[1-9][0-9]*")

private fun UniversalRecord.knownOwner(): RecordIdentity? {
    val id = when (platform) {
        "stage1st", "tieba", "nga", "twitter" -> topicId()
        "bilibili" -> bilibiliTopic()?.parentId ?: BilibiliTopic.fromCommentId(platformId)?.parentId
        "netease" -> neteaseThread()?.parentId
        "xiaohongshu" -> xiaohongshuNote()?.parentId
        "reddit" -> PlatformMetadataAdapters(extraMetadata, platform).reddit?.postId
        "zhihu" -> if (recordType == "comment") {
            parentId.takeIf(answerOrQuestion::matches) ?: zhihuContextHints().firstOrNull(answerOrQuestion::matches)
        } else null
        else -> null
    }
    return id?.takeIf(String::isNotBlank)?.let { RecordIdentity.of(platform, it) }
}

private fun UniversalRecord.threadParent(): RecordIdentity? {
    val owner = knownOwner()
    if (owner != null) return owner.takeIf { it != identity }
    return replyTarget()?.takeIf { it != identity }
}

/** Keep incomplete server hints isolated until an explicit owner or a stored ancestor verifies them. */
internal fun UniversalRecord.serverThread(
    threadId: String, threadTitle: String, topicId: String, topicTitle: String, partial: Boolean
): SearchThread {
    val key = RecordIdentity.of(platform, threadId)
    val owner = knownOwner()
    val question = platform == "zhihu" && topicId.startsWith("zhihu_question_")
    val verifiedTitle = if (question || (owner != null && owner == RecordIdentity.of(platform, topicId))) {
        topicTitle.ifBlank { threadTitle }
    } else threadTitle
    // A rootless NAS branch can still be placed when the stored compound ID encodes its owner.
    if (owner != null && key != owner) {
        return SearchThread(owner, topicTitle.takeIf { topicId == owner.contentId }.orEmpty(), true, true)
    }
    if (platform == "zhihu" && recordType == "answer" && key != identity) {
        return SearchThread(identity, title, partial = true, anchored = true)
    }
    return SearchThread(key, verifiedTitle, partial,
        anchored = !partial || key == owner || (key == identity && RecordContentPolicy.isPrimaryContent(this)))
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
    // Titles belong to the original question, not a random comment which happened to match.
    val questions = records.values.asSequence()
        .filter { it.platform == "zhihu" && it.recordType == "answer" && (it.title.isBlank() || it.title.startsWith("知乎回答 ")) }
        .mapNotNull { it.topicId() }.map { RecordIdentity.of("zhihu", it) }.toSet() - records.keys
    if (questions.isNotEmpty()) lookup(questions).filter { it.identity in questions }.forEach { records[it.identity] = it }

    return hits.map { item ->
        val direct = item.thread
        if (direct?.partial == false) return@map item
        val self = item.record.identity
        val reached = mutableSetOf<RecordIdentity>()
        var key = self
        var incomplete = false
        var anchored = true
        while (true) {
            if (!reached.add(key)) {
                // A cycle proves nothing about common ownership.
                key = self
                anchored = false
                incomplete = true
                break
            }
            val parent = parents[key] ?: break
            if (parent !in records) {
                val owner = records[key]?.knownOwner()
                anchored = owner != null
                key = owner ?: self
                incomplete = true
                break
            }
            key = parent
        }
        val root = records[key]
        if (root != null && !RecordContentPolicy.isPrimaryContent(root)) {
            anchored = false
            incomplete = true
            key = self
        }
        val title = when {
            root != null && root.platform == "zhihu" && root.recordType == "answer" ->
                root.topicId()?.let { records[RecordIdentity.of("zhihu", it)]?.title }
                    ?.takeIf(String::isNotBlank) ?: root.title
            root != null && root.title.isNotBlank() -> root.title
            item.record.platform == "tieba" -> TiebaMetadata(item.record.extraMetadata).threadTitle
            else -> ""
        }
        val thread = when {
            direct?.anchored == true && !anchored -> direct
            direct?.anchored == true && direct.id == key && direct.title.isNotBlank() ->
                direct.copy(partial = incomplete && direct.partial)
            else -> SearchThread(key, title, incomplete, anchored)
        }
        item.copy(thread = thread)
    }
}
