package com.melonhu.indexrecord.reading

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.floorNumber
import com.melonhu.indexrecord.data.model.topicId

internal const val DEVICE_SHELF = "device"

internal data class ShelfKey(val archive: String, val identity: RecordIdentity)

internal fun RecordContent.readingTitle() = title.trim().ifBlank { authorName.trim() }
    .ifBlank { platformId }.take(400)

/** X can return the same status as a standalone tweet without its reply edge. A topic
 * confirmed by the directory is stronger evidence than the standalone presentation. */
internal fun RecordContent.readingTopic(known: String?, parent: RecordContent? = null): String? {
    val directory = ReadingMark.key(DEVICE_SHELF, platform, known)?.identity?.contentId
    if (platform == "twitter" && directory != null) return directory
    return topicId() ?: parent?.takeIf { it.platform == platform }?.topicId() ?: directory
}

/** The wire target is the actual storage id. Only the topic and local lookup are canonical. */
internal data class ReadingMark(
    val key: ShelfKey,
    val platformId: String,
    val floor: Long?,
    val openedAt: Long,
    val seenThrough: Long,
    val title: String,
    val dirty: Boolean = false
) {
    val target get() = RecordIdentity.of(key.identity.platform, platformId)
    fun payload() = JsonObject().apply {
        addProperty("platform", key.identity.platform)
        addProperty("topicId", key.identity.contentId)
        addProperty("platformId", platformId)
        if (floor == null) add("floor", JsonNull.INSTANCE) else addProperty("floor", floor)
        addProperty("openedAt", openedAt)
        addProperty("seenThrough", seenThrough)
    }

    companion object {
        private val topics = mapOf(
            "zhihu" to Regex("zhihu_question_[1-9][0-9]*"),
            "stage1st" to Regex("stage1st_post_[1-9][0-9]*"),
            "tieba" to Regex("tieba_thread_[1-9][0-9]*"),
            "nga" to Regex("nga_post_[1-9][0-9]*"),
            "bilibili" to Regex("bilibili_(?:video|opus_[0-9]+)_[1-9][0-9]*"),
            "twitter" to Regex("twitter_status_[1-9][0-9]*")
        )

        fun key(archive: String, platform: String, topic: String?): ShelfKey? {
            val id = RecordIdentity.of(platform, topic ?: return null)
            return ShelfKey(archive, id).takeIf { topics[platform]?.matches(id.contentId) == true }
        }

        fun opened(
            archive: String, record: RecordContent, parent: RecordContent?, time: Long, sync: Boolean,
            knownTopic: String? = null
        ): ReadingMark? {
            // Never infer ownership by author, list proximity or extraction time.
            val root = parent?.takeIf { it.platform == record.platform }
            val id = key(archive, record.platform, record.readingTopic(knownTopic, root)) ?: return null
            if (record.platformId.isBlank() || time <= 0) return null
            return ReadingMark(id, record.platformId, record.floorNumber(), time,
                record.captureTime.coerceAtLeast(0), root?.title?.trim()?.takeIf { it.isNotEmpty() }?.take(400)
                    ?: record.readingTitle(), sync && archive != DEVICE_SHELF)
        }

        fun parse(archive: String, obj: JsonObject): ReadingMark? {
            fun field(name: String) = obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString
            val platform = field("platform") ?: return null
            val key = key(archive, platform, field("topicId")) ?: return null
            val raw = field("platformId")?.takeIf { it.startsWith("${platform}_") && it.length <= 256 } ?: return null
            val floor = field("floor")?.toLongOrNull()?.takeIf { it >= 0 }
            val opened = field("openedAt")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val seen = field("seenThrough")?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return ReadingMark(key, raw, floor, opened, seen, field("title").orEmpty().trim().take(400))
        }
    }
}

/** Protect a later local open from an old GET or a PUT response delivered out of order. */
internal fun mergeReadingMark(
    before: ReadingMark?, next: ReadingMark, local: Boolean, acknowledged: ReadingMark? = null
): ReadingMark {
    if (before == null) return next
    require(before.key == next.key)
    if (!local && before.dirty && before.target == before.key.identity &&
        next.target != next.key.identity && acknowledged == null) {
        return next.copy(title = next.title.ifBlank { before.title })
    }
    if (next.openedAt < before.openedAt) return before
    if (local) {
        // Opening a topic just to get to its directory must not erase the previous floor.
        if (next.target == next.key.identity && before.target != next.target) return before
    } else if (next.openedAt == before.openedAt) {
        if (before.dirty && before != acknowledged) return before
        if (next.target != before.target && before != acknowledged) return before
    }
    return next.copy(
        seenThrough = maxOf(before.seenThrough, next.seenThrough),
        title = next.title.ifBlank { before.title }
    )
}
