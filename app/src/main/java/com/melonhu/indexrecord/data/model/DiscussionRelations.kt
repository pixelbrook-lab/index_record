package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import java.net.URI

private val zhihuQuestionId = Regex("zhihu_question_[1-9][0-9]*")
private val numericId = Regex("[1-9][0-9]{0,24}")
private val xStatusId = Regex("twitter_status_[1-9][0-9]{0,24}")
private val ngaPostId = Regex("nga_post_[1-9][0-9]*")
private val ngaCommentId = Regex("nga_comment_[1-9][0-9]*")
private val tiebaThreadId = Regex("tieba_thread_[1-9][0-9]*")
private val zhihuCommentSource = Regex("(?:/api/v4)?/comment_v5/(answers|questions|comment)/([1-9][0-9]*)(?:/segment)?/(root_comment|child_comment)/?")

internal fun RecordContent.hasDiscussion(): Boolean = when (platform) {
    "zhihu" -> recordType == "answer" || recordType == "question" ||
        (recordType == "comment" && !parentId.startsWith("zhihu_pin_") && !parentId.startsWith("zhihu_article_"))
    "bilibili" -> topicId() != null
    "twitter" -> (recordType == "tweet" || recordType == "comment") && identity.contentId.matches(xStatusId)
    "stage1st", "nga" -> recordType == "post" || recordType == "comment"
    "tieba" -> recordType in setOf("lou", "floor", "comment")
    else -> false
}

private fun RecordContent.discussionMeta(): JsonObject =
    runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrDefault(JsonObject())

private fun JsonObject.field(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

/** Captures before topic_type/topic_id can still carry a fully scoped key. */
internal fun bilibiliDiscussionSubject(id: String): BilibiliTopic? {
    val parts = id.split('_')
    val topic = when {
        parts.size == 3 && parts[1] == "video" -> BilibiliTopic(1L, parts[2].toLongOrNull() ?: return null)
        parts.size == 4 && parts[1] == "opus" ->
            BilibiliTopic(parts[2].toLongOrNull() ?: return null, parts[3].toLongOrNull() ?: return null)
        else -> return null
    }
    return topic.takeIf { it.type > 0 && it.oid > 0 && it.parentId == id }
}

/** Legacy rows may lack metadata. Contradictory type, OID or parent evidence is not a legacy row. */
internal fun RecordContent.bilibiliDiscussionOwner(): BilibiliTopic? {
    if (platform != "bilibili") return null
    val owner = when (recordType) {
        "video", "opus" -> bilibiliDiscussionSubject(platformId)
        "comment" -> BilibiliTopic.fromCommentId(platformId)
        else -> null
    } ?: return null
    if (parentId.isNotBlank() &&
        (parentId == platformId || (parentId != owner.parentId && !owner.ownsCommentId(parentId)))) return null
    val meta = discussionMeta()
    if (meta.has("topic_type") && meta.bilibiliInteger("topic_type") != owner.type) return null
    if (meta.has("topic_id") && meta.bilibiliInteger("topic_id") != owner.oid) return null
    return owner
}

/** A root RPID is only meaningful within this (type, OID), never as a global record ID. */
internal fun RecordContent.bilibiliRootCommentId(): String? {
    if (platform != "bilibili" || recordType != "comment") return null
    val owner = BilibiliTopic.fromCommentId(platformId) ?: return null
    return discussionMeta().bilibiliInteger("root")?.takeIf { it > 0 }
        ?.let(owner::commentId)?.takeUnless { it == platformId }
}

internal fun RecordContent.bilibiliReplyId(): String? {
    val owner = bilibiliDiscussionOwner() ?: return null
    if (parentId.isNotBlank()) return parentId
    val meta = discussionMeta()
    meta.bilibiliInteger("parent")?.takeIf { it > 0 }?.let { parent ->
        return owner.commentId(parent).takeUnless { it == platformId }
    }
    return owner.parentId.takeIf { (meta.bilibiliInteger("root") ?: 0L) == 0L }
}

internal fun RecordContent.xConversationId(): String? {
    if (platform != "twitter") return null
    val meta = discussionMeta()
    if (meta.field("is_retweet") == "true") return null
    return meta.field("conversation_id").takeIf(numericId::matches)?.let { "twitter_status_$it" }
}

internal fun RecordContent.xReplyId(): String? {
    if (platform != "twitter") return null
    val meta = discussionMeta()
    if (meta.field("is_retweet") == "true") return null
    val id = meta.field("in_reply_to_status_id").takeIf(numericId::matches)?.let { "twitter_status_$it" }
        ?: RecordIdentity.contentIdOf(platform, parentId).takeIf(xStatusId::matches)
    return id?.takeUnless { it == identity.contentId }
}

/** Refresh the content without throwing away a reply edge captured under the other X role. */
internal fun resolveDiscussionStatus(rows: List<DetailRecord>): DetailRecord? {
    if (rows.size < 2) return rows.firstOrNull()
    val latest = resolveRecordIdentity(rows.map { it.toEntity() })?.toDetailRecord() ?: return null
    val meta = latest.discussionMeta()
    if (meta.field("is_retweet") == "true") return latest
    val ordered = rows.sortedWith(compareByDescending<DetailRecord> { it.captureTime }
        .thenByDescending { it.publishTime }.thenByDescending { it.platformId })
    val scope = ordered.firstNotNullOfOrNull { it.xConversationId() }
    val reply = ordered.firstNotNullOfOrNull { it.xReplyId() }
    if (scope != null) meta.addProperty("conversation_id", scope.substringAfterLast('_'))
    if (reply != null) meta.addProperty("in_reply_to_status_id", reply.substringAfterLast('_'))
    return latest.copy(extraMetadata = meta.toString())
}

/** Ownership is independent of the immediate reply edge and does not require the parent page. */
internal fun RecordContent.topicId(): String? = when (platform) {
    "zhihu" -> when (recordType) {
        "question" -> platformId.takeIf(zhihuQuestionId::matches)
        "answer" -> parentId.takeIf(zhihuQuestionId::matches)
            ?: discussionMeta().field("question_id").takeIf(numericId::matches)?.let { "zhihu_question_$it" }
        else -> null
    }
    "bilibili" -> bilibiliDiscussionOwner()?.parentId
    "twitter" -> xConversationId() ?: identity.contentId.takeIf {
        recordType == "tweet" && it.matches(xStatusId) && xReplyId() == null
    }
    "stage1st" -> (Stage1stThread.fromCommentId(platformId) ?: Stage1stThread.fromPostPlatformId(platformId))?.parentId
    "tieba" -> when {
        recordType == "lou" -> platformId.takeIf(tiebaThreadId::matches)
        else -> TiebaMetadata(extraMetadata).threadId.takeIf(numericId::matches)?.let { "tieba_thread_$it" }
            ?: parentId.takeIf(tiebaThreadId::matches)
    }
    "nga" -> when {
        recordType == "post" -> platformId.takeIf(ngaPostId::matches)
        else -> discussionMeta().let { meta ->
            meta.field("post_id").takeIf(ngaPostId::matches)
                ?: parentId.takeIf(ngaPostId::matches)
                ?: meta.field("tid").takeIf(numericId::matches)?.let { "nga_post_$it" }
        }
    }
    else -> null
}

/** A missing parent can still have an explicit owner. Never infer a parent from time or author. */
internal fun RecordContent.zhihuContextHints(): List<String> {
    if (platform != "zhihu" || recordType != "comment") return emptyList()
    val root = discussionMeta().field("reply_root_comment_id").takeIf(numericId::matches)
    val url = runCatching { URI(sourceUrl) }.getOrNull()
    val route = url?.takeIf {
        it.scheme in setOf("http", "https") && it.host in setOf("api.zhihu.com", "www.zhihu.com", "zhihu.com")
    }?.path?.let(zhihuCommentSource::matchEntire)
    val source = route?.destructured?.let { (type, id, scope) ->
        if ((type == "comment") != (scope == "child_comment")) null
        else "zhihu_${type.removeSuffix("s")}_$id"
    }
    return listOfNotNull(root?.let { "zhihu_comment_$it" }, source).distinct().filterNot { it == platformId }
}

internal fun RecordContent.floorNumber(): Long? = when (platform) {
    "tieba" -> TiebaMetadata(extraMetadata).floorNumber
    "stage1st" -> discussionMeta().field("floor").toLongOrNull()
    "nga" -> discussionMeta().field("lou").toLongOrNull()
    else -> null
}?.takeIf { it >= 0 }

internal fun RecordContent.discussionVotes(): Long? = when (platform) {
    "zhihu", "twitter" -> discussionMeta().field("voteup_count").toLongOrNull()
    "bilibili" -> discussionMeta().field("like").toLongOrNull()
    "nga" -> discussionMeta().field("vote_good").toLongOrNull()
    "tieba" -> TiebaMetadata(extraMetadata).agreeCount
    else -> null
}

/** Read references from old S1 captures without rewriting their stored text or snapshots. */
internal fun Stage1stThread.quotedRecordIds(html: String, selfId: String): List<String> {
    if (!html.contains("findpost", ignoreCase = true)) return emptyList()
    return Jsoup.parseBodyFragment(html)
        .select("blockquote a[href]")
        .mapNotNull { link ->
            // Jsoup decodes &amp; in attributes. Query order differs across Discuz clients.
            val href = link.attr("href").trim()
            if (href.length > 4096) return@mapNotNull null
            val uri = runCatching { URI(href) }.getOrNull() ?: return@mapNotNull null
            if (uri.isAbsolute && uri.scheme !in setOf("http", "https")) return@mapNotNull null
            if (uri.rawAuthority != null && uri.host?.lowercase() !in setOf(
                    "bbs.saraba1st.com", "www.saraba1st.com", "saraba1st.com", "bbs.stage1st.com", "stage1st.com"
                )) return@mapNotNull null
            val params = uri.rawQuery?.split('&')?.takeIf { it.size <= 80 }
                ?.groupBy({ it.substringBefore('=') }, { it.substringAfter('=', "") })
                ?: return@mapNotNull null
            if (params["goto"]?.singleOrNull() != "findpost" || (params["ptid"] ?: params["tid"])?.singleOrNull() != tid) {
                return@mapNotNull null
            }
            params["pid"]?.singleOrNull()?.takeIf(numericId::matches)?.let(::commentId)?.takeIf { it != selfId }
        }.distinct()
}

internal fun RecordContent.discussionReferences(): List<String> {
    if (platform != "stage1st" && platform != "nga") return emptyList()
    val stored = discussionMeta()["reference_ids"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { value -> value.isJsonPrimitive }?.asString }
    val ids = if (platform == "stage1st") {
        val thread = Stage1stThread.fromCommentId(platformId) ?: Stage1stThread.fromPostPlatformId(platformId) ?: return emptyList()
        val candidates = buildList {
            addAll(thread.quotedRecordIds(content, platformId))
            addAll(stored.orEmpty())
            if (thread.ownsCommentId(parentId)) add(parentId)
        }
        candidates.filter { it == thread.parentId || thread.ownsCommentId(it) }
    } else {
        val post = topicId() ?: return emptyList()
        stored.orEmpty().filter { it == post || it.matches(ngaCommentId) }
    }
    return ids.distinct().filterNot { it == platformId }
}
