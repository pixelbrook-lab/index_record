package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

// S1-Next Post.filterReply uses this exact formatted server notice.
internal const val S1_UNAVAILABLE = "提示: <em>作者被禁止或删除 内容自动屏蔽</em>"

/** A missing page is never a removal signal. Only the platform parser can assert visibility. */
internal enum class ArchiveVisibility(val wire: String) {
    DELETED("deleted"), UNAVAILABLE("unavailable")
}

internal data class ArchiveNotice(val state: ArchiveVisibility, val bodyTime: Long?)

internal fun JsonObject.archiveNotice(): ArchiveNotice? {
    val flag = get("archive_visibility")?.takeIf { it.isJsonPrimitive }?.asString
    val status = ArchiveVisibility.entries.firstOrNull { it.wire == flag } ?: return null
    val time = get("archive_body_time")?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
    return ArchiveNotice(status, time?.takeIf { it > 0 })
}

internal fun RecordContent.archiveNotice(): ArchiveNotice? {
    if (platform == "stage1st" && content.trim() == S1_UNAVAILABLE) {
        return ArchiveNotice(ArchiveVisibility.UNAVAILABLE, null)
    }
    if (!extraMetadata.contains("archive_visibility")) return null
    return runCatching { JsonParser.parseString(extraMetadata).asJsonObject.archiveNotice() }.getOrNull()
}

/** Use only explicit structured status flags, never a substring of the author's message. */
internal fun JsonObject.copyArchiveStatus(post: JsonObject) {
    fun flag(key: String): Boolean {
        val value = post.get(key)?.takeIf { it.isJsonPrimitive }?.asString
        return value == "true" || value == "1"
    }
    if (flag("is_deleted") || flag("isDeleted") || flag("deleted")) {
        addProperty("archive_visibility", ArchiveVisibility.DELETED.wire)
    }
}
