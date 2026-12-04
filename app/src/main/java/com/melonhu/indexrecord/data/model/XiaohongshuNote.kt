package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Scoped Xiaohongshu note identity, e.g. 69cb363d00000000220276cd. */
internal data class XiaohongshuNote(val noteId: String) {
    val parentId: String get() = "xiaohongshu_note_$noteId"
    val sourceUrl: String get() = "https://www.xiaohongshu.com/explore/$noteId"
    val commentPrefix: String get() = "xiaohongshu_comment_${noteId}_"

    fun commentId(id: String): String = "$commentPrefix$id"

    fun ownsCommentId(id: String): Boolean {
        if (!id.startsWith(commentPrefix)) return false
        val suffix = id.removePrefix(commentPrefix)
        return suffix.isNotEmpty() && ID_REGEX.matches(suffix) && commentId(suffix) == id
    }

    fun writeTo(values: JsonObject) {
        values.addProperty("note_id", noteId)
    }

    companion object {
        private val ID_REGEX = Regex("^[A-Za-z0-9-]+$")
        private const val NOTE_PREFIX = "xiaohongshu_note_"
        private const val COMMENT_PREFIX = "xiaohongshu_comment_"

        fun parse(noteId: String): XiaohongshuNote? {
            val trimmed = noteId.trim()
            if (trimmed.isEmpty() || !ID_REGEX.matches(trimmed)) return null
            return XiaohongshuNote(trimmed)
        }

        fun fromMetadata(values: JsonObject): XiaohongshuNote? {
            val raw = values.get("note_id")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString ?: return null
            return parse(raw)
        }

        fun fromNotePlatformId(id: String): XiaohongshuNote? {
            if (!id.startsWith(NOTE_PREFIX)) return null
            return parse(id.removePrefix(NOTE_PREFIX))
        }

        fun fromCommentId(id: String): XiaohongshuNote? {
            if (!id.startsWith(COMMENT_PREFIX)) return null
            val rest = id.removePrefix(COMMENT_PREFIX)
            val sep = rest.indexOf('_')
            if (sep <= 0 || sep >= rest.length - 1) return null
            val noteId = rest.substring(0, sep)
            val commentId = rest.substring(sep + 1)
            if (!ID_REGEX.matches(commentId)) return null
            return parse(noteId)?.takeIf { it.ownsCommentId(id) }
        }
    }
}

internal fun RecordContent.xiaohongshuNote(): XiaohongshuNote? {
    if (platform != "xiaohongshu") return null
    val values = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull()
    val fromMeta = values?.let { XiaohongshuNote.fromMetadata(it) }
    val resolved = fromMeta ?: when (recordType) {
        "image_note", "video_note" -> XiaohongshuNote.fromNotePlatformId(platformId)
        "comment" -> XiaohongshuNote.fromCommentId(platformId)
        else -> null
    } ?: return null
    return resolved.takeIf {
        when (recordType) {
            "image_note", "video_note" -> platformId == it.parentId
            "comment" -> it.ownsCommentId(platformId)
            else -> false
        }
    }
}
