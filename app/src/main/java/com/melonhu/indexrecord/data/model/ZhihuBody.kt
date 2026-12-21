package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Only the actual response fields determine completeness. Never guess by length. */
internal enum class ZhihuBody(val wire: String) {
    BODY("body"), EXCERPT("excerpt"), PARTIAL("partial"), UNKNOWN("unknown");

    val canShareAsAnswer get() = this != EXCERPT && this != PARTIAL

    companion object {
        const val FIELD = "zhihu_body"

        fun classify(data: JsonObject, hasBody: Boolean): ZhihuBody = when {
            !hasBody -> EXCERPT
            listOf("content_need_truncated", "contentNeedTruncated", "is_truncated", "isTruncated").any { key ->
                data.get(key)?.takeIf { it.isJsonPrimitive }?.asString == "true"
            } -> PARTIAL
            else -> BODY
        }
    }
}

internal fun RecordContent.zhihuBody(): ZhihuBody {
    if (platform != "zhihu" || recordType != "answer") return ZhihuBody.UNKNOWN
    val meta = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull()
    val value = meta?.get(ZhihuBody.FIELD)?.takeIf { it.isJsonPrimitive }?.asString
    return ZhihuBody.entries.firstOrNull { it.wire == value } ?: ZhihuBody.UNKNOWN
}

/** Keep the latest capture and interaction metadata while preserving a better body and its source. */
internal fun mergeZhihuBody(previous: UniversalRecord, current: UniversalRecord) {
    if (current.recordType != "answer" || previous.recordType != "answer" || previous.content.isBlank()) return
    val incoming = current.zhihuBody()
    val saved = previous.zhihuBody()
    val fallback = current.content.isBlank() ||
        (incoming == ZhihuBody.EXCERPT && saved != ZhihuBody.EXCERPT) ||
        (incoming == ZhihuBody.PARTIAL && saved.canShareAsAnswer)
    if (!fallback) return
    current.content = previous.content
    current.contentFormat = previous.contentFormat
    current.sourceUrl = previous.sourceUrl
    if (previous.title.isNotBlank()) current.title = previous.title
    val meta = runCatching { JsonParser.parseString(current.extraMetadata).asJsonObject }.getOrDefault(JsonObject())
    meta.addProperty(ZhihuBody.FIELD, saved.wire)
    current.extraMetadata = meta.toString()
}
