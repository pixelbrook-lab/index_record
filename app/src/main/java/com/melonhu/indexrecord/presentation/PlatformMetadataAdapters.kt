package com.melonhu.indexrecord.presentation

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.TiebaMetadata
import com.melonhu.indexrecord.data.model.RecordIdentity

/** Decode once at the boundary; platform adapters only receive the captured object. */
internal fun parseMetadataObject(extraMetadata: String): JsonObject =
    runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrElse { JsonObject() }

internal class ZhihuRecordMetadata(values: JsonObject) {
    val questionTarget: RecordIdentity? = values.metadataText("question_id").trim()
        .takeIf { it.isNotBlank() }?.let { RecordIdentity.of("zhihu", "zhihu_question_$it") }
    val excerpt: String = values.metadataText("excerpt")
    val titleImage: String = values.metadataText("title_image")
    val authorHeadline: String = values.metadataText("author_headline")
    val ipInfo: String? = values.metadataText("ip_info").takeIf { it.isNotBlank() }
}

/** Record-level fields, not the subject page's full-record fallbacks or aggregate rating. */
internal class DoubanRecordMetadata(values: JsonObject) {
    val intro: String = values.metadataText("intro")
    val cardSubtitle: String = values.metadataText("card_subtitle")
    val titleImage: String = values.metadataText("title_image")
    val groupName: String = values.metadataText("group_name")
    val subjectId: String = values.metadataText("subject_id")
    val subjectType: String = values.metadataText("subject_type").trim()
    val subjectTarget: RecordIdentity? = subjectId.trim().takeIf { it.isNotBlank() }?.let {
        RecordIdentity.of("douban", if (subjectType.isBlank()) "douban_$it" else "douban_${subjectType}_$it")
    }
    val subjectTitle: String = values.metadataText("subject_title")
    val ipInfo: String? = values.metadataText("ip_info").takeIf { it.isNotBlank() }
    val starCount: Double = values.metadataDecimal("star_count")?.takeIf { it > 0 && it <= 5 }
        ?: values.metadataDecimal("rating_value")?.takeIf { it in 0.0..5.0 } ?: 0.0
}

internal class CoolapkRecordMetadata(values: JsonObject) {
    val deviceTitle: String = values.metadataText("device_title")
    val ttitle: String = values.metadataText("ttitle")
    val feedType: String = values.metadataText("feed_type")
    val messageCover: String = values.metadataText("message_cover")
    val ratingScore: Double? = values.metadataDecimal("rating_score")
}

internal class HupuRecordMetadata(values: JsonObject) {
    val forumName: String = values.metadataText("forum_name")
    val fid: String = values.metadataText("fid")
    val floor: String = values.metadataText("floor")
    val location: String = values.metadataText("location")
}

internal class XiaoheiheRecordMetadata(values: JsonObject) {
    val ipLocation: String = values.metadataText("ip_location")
    val floor: String = values.metadataText("floor")
    val linkId: String = values.metadataText("link_id")
    val batteryCount: Long? = values.optionalEngagementCount("battery_count")
}

internal class BilibiliRecordMetadata(values: JsonObject) {
    val cover: String = values.metadataText("cover")
    val durationSeconds: Long? = values.optionalEngagementCount("duration")
    val danmakuCount: Long? = values.optionalEngagementCount("danmaku")
    val coinCount: Long? = values.optionalEngagementCount("coin")
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
}

internal class NeteaseRecordMetadata(values: JsonObject) {
    val cover: String = values.metadataText("cover")
    val albumName: String = values.metadataText("album_name")
    val radioName: String = values.metadataText("radio_name")
    val durationSeconds: Long? = values.optionalEngagementCount("duration")
    val ipLocation: String = values.metadataText("ip_location")
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
}

internal class XiaohongshuRecordMetadata(values: JsonObject) {
    val cover: String = values.metadataText("cover")
    val durationSeconds: Long? = values.optionalEngagementCount("duration")
    val ipLocation: String = values.metadataText("ip_location")
    val topics: List<String> = values.get("topics")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
}

internal class Stage1stRecordMetadata(values: JsonObject) {
    val forumName: String = values.metadataText("forum_name")
    val typeName: String = values.metadataText("type_name")
    val floor: Long? = values.optionalEngagementCount("floor")
}

/** Only the selected platform gets an adapter, even if the payload contains foreign keys. */
internal class PlatformMetadataAdapters(values: JsonObject, platform: String) {
    constructor(extraMetadata: String, platform: String) : this(parseMetadataObject(extraMetadata), platform)

    val hasValues: Boolean = values.size() > 0
    val engagement: EngagementMetadata = platformEngagement(platform, values)
    val zhihu: ZhihuRecordMetadata? = if (platform == "zhihu") ZhihuRecordMetadata(values) else null
    val douban: DoubanRecordMetadata? = if (platform == "douban") DoubanRecordMetadata(values) else null
    val tieba: TiebaMetadata? = if (platform == "tieba") TiebaMetadata(values) else null
    val reddit: RedditMetadata? = if (platform == "reddit") RedditMetadata(values) else null
    val coolapk: CoolapkRecordMetadata? = if (platform == "coolapk") CoolapkRecordMetadata(values) else null
    val hupu: HupuRecordMetadata? = if (platform == "hupu") HupuRecordMetadata(values) else null
    val xiaoheihe: XiaoheiheRecordMetadata? = if (platform == "xiaoheihe") XiaoheiheRecordMetadata(values) else null
    val bilibili: BilibiliRecordMetadata? = if (platform == "bilibili") BilibiliRecordMetadata(values) else null
    val netease: NeteaseRecordMetadata? = if (platform == "netease") NeteaseRecordMetadata(values) else null
    val xiaohongshu: XiaohongshuRecordMetadata? = if (platform == "xiaohongshu") XiaohongshuRecordMetadata(values) else null
    val stage1st: Stage1stRecordMetadata? = if (platform == "stage1st") Stage1stRecordMetadata(values) else null
}

private fun JsonObject.metadataText(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

private fun JsonObject.metadataDecimal(key: String): Double? {
    val value = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    if (!value.isNumber && !value.isString) return null
    return value.asString.toDoubleOrNull()?.takeIf { it.isFinite() }
}
