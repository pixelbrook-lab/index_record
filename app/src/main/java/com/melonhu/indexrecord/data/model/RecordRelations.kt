package com.melonhu.indexrecord.data.model

/** Relation semantics, not a generic 'parent': each kind has its own navigation/missing policy. */
internal sealed interface RecordRelation {
    val target: RecordIdentity
    data class AnswerToQuestion(override val target: RecordIdentity) : RecordRelation
    data class ReplyTo(override val target: RecordIdentity) : RecordRelation
    data class BelongsToSubject(override val target: RecordIdentity) : RecordRelation
    data class FloorInThread(override val target: RecordIdentity) : RecordRelation
    data class ReferencesContent(override val target: RecordIdentity) : RecordRelation
}

/** Whether the relation target is captured locally, only described by a reference, or absent. */
internal enum class RelatedTargetState {
    RECORDED,
    REFERENCE_ONLY,
    MISSING
}

/** The storage boundary is the only place that interprets the overloaded parentId column. */
internal fun RecordContent.directRelation(): RecordRelation? {
    if (platform == "zhihu" && recordType == "answer") {
        return topicId()?.let { RecordRelation.AnswerToQuestion(RecordIdentity.of(platform, it)) }
    }
    if (platform == "twitter" && hasDiscussion()) {
        return xReplyId()?.let { RecordRelation.ReplyTo(RecordIdentity.of(platform, it)) }
    }
    if (platform == "bilibili" && recordType == "comment") {
        return bilibiliReplyId()?.let { RecordRelation.ReplyTo(RecordIdentity.of(platform, it)) }
    }
    if (parentId.isBlank()) return null
    val target = RecordIdentity.of(platform, parentId)
    return when {
        platform == "coolapk" && recordType == "answer" && parentId.startsWith("coolapk_question_") ->
            RecordRelation.AnswerToQuestion(target)
        platform == "douban" && recordType != "comment" && parentId.startsWith("douban_") ->
            RecordRelation.BelongsToSubject(target)
        platform == "tieba" && recordType == "floor" -> RecordRelation.FloorInThread(target)
        platform == "netease" && recordType == "comment" -> NeteaseThread.fromCommentId(platformId)
            ?.takeIf { parentId != platformId && (parentId == it.parentId || it.ownsCommentId(parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        platform == "xiaohongshu" && recordType == "comment" -> XiaohongshuNote.fromCommentId(platformId)
            ?.takeIf { parentId != platformId && (parentId == it.parentId || it.ownsCommentId(parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        platform == "stage1st" && recordType == "comment" -> Stage1stThread.fromCommentId(platformId)
            ?.takeIf { parentId != platformId && (parentId == it.parentId || it.ownsCommentId(parentId)) }
            // Older S1 rows stored the first quoted floor in parentId. It is a citation, not a reply.
            ?.let { RecordRelation.ReplyTo(RecordIdentity.of(platform, it.parentId)) }
        recordType == "comment" -> RecordRelation.ReplyTo(target)
        platform in setOf("weibo", "threads", "bluesky") -> RecordRelation.ReferencesContent(target)
        else -> null
    }
}

internal fun RecordContent.replyTarget(): RecordIdentity? =
    (directRelation() as? RecordRelation.ReplyTo)?.target
