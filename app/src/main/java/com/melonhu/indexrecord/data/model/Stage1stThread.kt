package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Scoped Stage1st thread identity, e.g. tid = 2201234. */
internal data class Stage1stThread(val tid: String) {
    val parentId: String get() = "stage1st_post_$tid"
    val sourceUrl: String get() = "https://bbs.saraba1st.com/2b/thread-$tid-1-1.html"
    val commentPrefix: String get() = "stage1st_comment_${tid}_"

    fun commentId(pid: String): String = "$commentPrefix$pid"

    fun commentSourceUrl(pid: String): String =
        "https://bbs.saraba1st.com/2b/forum.php?mod=redirect&goto=findpost&ptid=$tid&pid=$pid"

    fun ownsCommentId(id: String): Boolean {
        if (!id.startsWith(commentPrefix)) return false
        val suffix = id.removePrefix(commentPrefix)
        return suffix.isNotEmpty() && ID_REGEX.matches(suffix) && commentId(suffix) == id
    }

    fun writeTo(values: JsonObject) {
        values.addProperty("tid", tid)
    }

    companion object {
        private val ID_REGEX = Regex("^[0-9]+$")
        private const val POST_PREFIX = "stage1st_post_"
        private const val COMMENT_PREFIX = "stage1st_comment_"

        fun parse(tid: String): Stage1stThread? {
            val trimmed = tid.trim()
            if (trimmed.isEmpty() || !ID_REGEX.matches(trimmed)) return null
            return Stage1stThread(trimmed)
        }

        fun fromMetadata(values: JsonObject): Stage1stThread? {
            val el = values.get("tid")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
            val raw = if (el.isString || el.isNumber) el.asString else return null
            return parse(raw)
        }

        fun fromPostPlatformId(id: String): Stage1stThread? {
            if (!id.startsWith(POST_PREFIX)) return null
            return parse(id.removePrefix(POST_PREFIX))
        }

        fun fromCommentId(id: String): Stage1stThread? {
            if (!id.startsWith(COMMENT_PREFIX)) return null
            val rest = id.removePrefix(COMMENT_PREFIX)
            val sep = rest.indexOf('_')
            if (sep <= 0 || sep >= rest.length - 1) return null
            val tid = rest.substring(0, sep)
            val pid = rest.substring(sep + 1)
            if (!ID_REGEX.matches(pid)) return null
            return parse(tid)?.takeIf { it.ownsCommentId(id) }
        }
    }
}

internal fun RecordContent.stage1stThread(): Stage1stThread? {
    if (platform != "stage1st") return null
    val values = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull()
    val fromMeta = values?.let { Stage1stThread.fromMetadata(it) }
    val resolved = fromMeta ?: when (recordType) {
        "post" -> Stage1stThread.fromPostPlatformId(platformId)
        "comment" -> Stage1stThread.fromCommentId(platformId)
        else -> null
    } ?: return null
    return resolved.takeIf {
        when (recordType) {
            "post" -> platformId == it.parentId
            "comment" -> it.ownsCommentId(platformId)
            else -> false
        }
    }
}
