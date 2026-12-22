package com.melonhu.indexrecord.reading

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.floorNumber
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import java.util.UUID

internal enum class FocusState(val wire: String) {
    DEFAULT("default"), FOLLOWED("followed"), MUTED("muted");

    companion object {
        fun of(wire: String) = entries.first { it.wire == wire }
    }
}

internal enum class FocusSection(val wire: String) {
    FOLLOWED("followed"), REPEATED("repeated"), MUTED("muted")
}

internal const val VISIT_WINDOW_MS = 30L * 24 * 60 * 60 * 1_000
internal const val VISIT_BREAK_MS = 30L * 60 * 1_000

internal data class TopicRef(val key: ShelfKey, val platformId: String, val title: String) {
    val platform get() = key.identity.platform
    val topicId get() = key.identity.contentId
    val target get() = RecordIdentity.of(platform, platformId)
    val params get() = mapOf("platform" to platform, "topicId" to topicId)

    init {
        require(key.archive.isNotBlank() && validPlatform.matches(platform))
        require(idFor(platform, topicId) && idFor(platform, platformId))
    }

    fun payload() = JsonObject().apply {
        addProperty("platform", platform)
        addProperty("topicId", topicId)
        addProperty("platformId", platformId)
    }

    companion object {
        private val validPlatform = Regex("[a-zA-Z0-9_+-]{1,64}")
        private val validId = Regex("[^\\s\\p{Cntrl}]{1,512}")
        fun idFor(platform: String, id: String) = validId.matches(id) &&
            (id.startsWith("${platform}_") || PlatformCatalog.knownDisplayName(platform) == null)

        /** Only connect replies using a real owner or the directory that the user opened. */
        fun from(
            archive: String, record: RecordContent, parent: RecordContent? = null, topic: String? = null
        ): TopicRef? {
            val platform = record.platform
            if (archive.isBlank() || !validPlatform.matches(platform) || !idFor(platform, record.platformId)) return null
            val owner = parent?.takeIf { it.platform == platform }
            val key = record.readingTopic(topic, owner)
                ?: record.xiaohongshuNote()?.parentId
                ?: record.identity.contentId.takeIf { RecordContentPolicy.isPrimaryContent(platform, record.recordType) }
                ?: return null
            if (!idFor(platform, key)) return null
            val title = owner?.title?.takeIf { it.isNotBlank() } ?: record.title.ifBlank {
                if (record.platformId == key) record.readingTitle() else ""
            }
            return TopicRef(ShelfKey(archive, RecordIdentity.of(platform, key)), record.platformId, title.trim().take(240))
        }
    }
}

internal data class Visit(
    val ref: TopicRef, val openedAt: Long, val id: String = UUID.randomUUID().toString(),
    val source: String = "android"
) {
    init {
        require(openedAt > 0 && id.length == 36 && UUID.fromString(id).toString() == id)
        require(source == "android" || (source == "host" && ref.platform == "stage1st"))
    }

    /** No URL, title, text, device identifier or image in the visit protocol. */
    fun payload() = ref.payload().apply {
        addProperty("eventId", id)
        addProperty("openedAt", openedAt)
        addProperty("source", source)
    }
}

internal data class FocusTopic(
    val ref: TopicRef, val state: FocusState = FocusState.DEFAULT, val changedAt: Long = 0,
    val lastOpened: Long = 0, val sessions: Int = 0, val days: Int = 0,
    val newCount: Int = 0, val lateCount: Int = 0, val stored: Boolean = true,
    val dirty: Boolean = false, val baseline: Long? = null
) {
    fun payload() = ref.payload().apply {
        addProperty("state", state.wire)
        addProperty("changedAt", changedAt)
    }
    val candidate get() = state == FocusState.DEFAULT && sessions >= 3 && days >= 2

    companion object {
        fun parse(archive: String, raw: JsonObject): FocusTopic {
            val platform = raw["platform"].asString
            val topic = raw["topicId"].asString
            val key = ShelfKey(archive, RecordIdentity.of(platform, topic))
            val target = raw["platformId"]?.takeIf { it.isJsonPrimitive }?.asString?.ifBlank { null } ?: topic
            fun count(name: String) = raw[name]?.takeIf { it.isJsonPrimitive }?.asInt?.coerceAtLeast(0) ?: 0
            return FocusTopic(
                TopicRef(key, target, raw["title"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().take(240)),
                FocusState.of(raw["state"].asString), raw["changedAt"].asLong,
                raw["lastOpenedAt"]?.takeIf { it.isJsonPrimitive }?.asLong ?: 0,
                count("sessions"), count("days"), count("newCount"), count("lateCount"),
                raw["stored"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
            ).also { require(it.changedAt >= 0 && it.lastOpened >= 0) }
        }
    }
}

internal data class TopicChange(
    val ref: TopicRef, val excerpt: String, val author: String, val floor: Long?,
    val capturedAt: Long, val publishedAt: Long, val late: Boolean
) {
    companion object {
        fun parse(key: ShelfKey, raw: JsonObject): TopicChange {
            val ref = TopicRef(key, raw["platformId"].asString, raw["title"]?.asString.orEmpty().take(240))
            require(raw["platform"].asString == ref.platform && raw["topicId"].asString == ref.topicId)
            val kind = raw["kind"].asString
            require(kind == "new" || kind == "late")
            return TopicChange(ref, raw["excerpt"]?.asString.orEmpty(), raw["author"]?.asString.orEmpty(),
                raw["floor"]?.takeIf { it.isJsonPrimitive }?.asLong, raw["captureTime"].asLong,
                raw["publishTime"]?.takeIf { it.isJsonPrimitive }?.asLong ?: 0, kind == "late")
        }

        fun local(topic: FocusTopic, row: RecordContent, summary: String) = TopicChange(
            TopicRef(topic.ref.key, row.platformId, row.title.take(240)), summary,
            row.authorName, row.floorNumber(), row.captureTime, row.publishTime,
            row.publishTime.takeIf { it > 0L }?.let { it < topic.changedAt } ?: (row.captureTime < topic.changedAt)
        )
    }
}
