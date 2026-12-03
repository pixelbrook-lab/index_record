package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.melonhu.indexrecord.logic.WordCountUtils
import com.melonhu.indexrecord.parser.zhihu.ZhihuQuestionParser
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique
import java.io.StringReader

/** Append-only capture payload. The current index's IDs and completion writes do not own this row. */
@Entity
data class RecordSnapshot(
    @Id var id: Long = 0,
    @Unique var key: String = "",
    @Index var platform: String = "",
    @Index var identityId: String = "",
    var captureTime: Long = 0,
    var legacy: Boolean = false,
    var recordJson: String = ""
)

internal fun recordSnapshot(key: String, record: UniversalRecord, legacy: Boolean = false): RecordSnapshot =
    RecordSnapshot(
        key = key, platform = record.identity.platform, identityId = record.identity.contentId,
        captureTime = record.captureTime, legacy = legacy, recordJson = encodeSnapshotRecord(record)
    )

/** Explicit wire names: never reflect on UniversalRecord fields, which R8 may rename. */
internal fun encodeSnapshotRecord(record: UniversalRecord): String = JsonObject().apply {
    addProperty("version", 1)
    addProperty("id", record.id)
    addProperty("platform", record.platform)
    addProperty("recordType", record.recordType)
    addProperty("sourceApp", record.sourceApp)
    addProperty("platformId", record.platformId)
    addProperty("title", record.title)
    addProperty("content", record.content)
    addProperty("authorId", record.authorId)
    addProperty("authorName", record.authorName)
    addProperty("authorAvatar", record.authorAvatar)
    addProperty("sourceUrl", record.sourceUrl)
    addProperty("parentId", record.parentId)
    addProperty("publishTime", record.publishTime)
    addProperty("captureTime", record.captureTime)
    addProperty("extraMetadata", record.extraMetadata)
    addProperty("contentFormat", record.contentFormat)
}.toString()

internal fun RecordSnapshot.toRecord(): UniversalRecord = decodeSnapshotRecord(recordJson)

internal fun decodeSnapshotRecord(recordJson: String): UniversalRecord {
    val json = JsonParser.parseString(recordJson).asJsonObject
    require(json.get("version")?.asInt == 1) { "Unsupported record snapshot version" }
    fun text(name: String): String = json.get(name).asString
    return UniversalRecord(
        id = json.get("id").asLong,
        platform = text("platform"), recordType = text("recordType"),
        sourceApp = json.get("sourceApp")?.takeUnless { it.isJsonNull }?.asString,
        platformId = text("platformId"), title = text("title"), content = text("content"),
        authorId = text("authorId"), authorName = text("authorName"), authorAvatar = text("authorAvatar"),
        sourceUrl = text("sourceUrl"), parentId = text("parentId"),
        publishTime = json.get("publishTime").asLong, captureTime = json.get("captureTime").asLong,
        extraMetadata = text("extraMetadata"), contentFormat = text("contentFormat")
    )
}

internal data class SnapshotStatsEntry(
    val platform: String,
    val recordType: String,
    val sourceApp: String?,
    val captureTime: Long,
    val wordCount: Long
)

/**
 * Stream-parses only the fields needed for statistics and immediately counts words so neither
 * a Gson DOM tree nor large content/extraMetadata strings are retained in memory.
 */
internal fun decodeSnapshotStatsEntry(recordJson: String): SnapshotStatsEntry? {
    var version: Int? = null
    var platform: String? = null
    var recordType: String? = null
    var sourceApp: String? = null
    var title: String? = null
    var content: String? = null
    var captureTime: Long? = null
    var authorId: String? = null
    var authorName: String? = null
    var sourceUrl: String? = null
    var extraMetadata: String? = null

    fun needsAuxiliaryFields(): Boolean =
        platform == null || recordType == null || (platform == "zhihu" && recordType == "question")

    JsonReader(StringReader(recordJson)).use { reader ->
        reader.isLenient = true
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "version" -> version = reader.nextInt()
                "platform" -> platform = reader.nextString()
                "recordType" -> recordType = reader.nextString()
                "sourceApp" -> sourceApp = if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull()
                    null
                } else {
                    reader.nextString()
                }
                "title" -> title = reader.nextString()
                "content" -> content = reader.nextString()
                "captureTime" -> captureTime = reader.nextLong()
                "authorId" -> if (needsAuxiliaryFields()) authorId = reader.nextString() else reader.skipValue()
                "authorName" -> if (needsAuxiliaryFields()) authorName = reader.nextString() else reader.skipValue()
                "sourceUrl" -> if (needsAuxiliaryFields()) sourceUrl = reader.nextString() else reader.skipValue()
                "extraMetadata" -> if (needsAuxiliaryFields()) extraMetadata = reader.nextString() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
    }

    require(version == 1) { "Unsupported record snapshot version" }
    val resolvedPlatform = requireNotNull(platform) { "Missing platform in snapshot" }
    val resolvedRecordType = requireNotNull(recordType) { "Missing recordType in snapshot" }
    val resolvedTitle = requireNotNull(title) { "Missing title in snapshot" }
    val resolvedContent = requireNotNull(content) { "Missing content in snapshot" }
    val resolvedCaptureTime = requireNotNull(captureTime) { "Missing captureTime in snapshot" }

    if (ZhihuQuestionParser.isAuxiliaryQuestion(
            platform = resolvedPlatform,
            recordType = resolvedRecordType,
            sourceUrl = sourceUrl.orEmpty(),
            extraMetadata = extraMetadata ?: "{}",
            content = resolvedContent,
            authorId = authorId.orEmpty(),
            authorName = authorName.orEmpty()
        )
    ) {
        return null
    }

    return SnapshotStatsEntry(
        platform = resolvedPlatform,
        recordType = resolvedRecordType,
        sourceApp = sourceApp,
        captureTime = resolvedCaptureTime,
        wordCount = WordCountUtils.countWords(resolvedTitle, resolvedContent)
    )
}

/** Remains identical when an on-demand legacy backup replaces the live-index fallback. */
internal fun legacySnapshotKey(record: UniversalRecord): String = "legacy:${record.id}:${record.platform}:${record.platformId}"
