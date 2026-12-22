package com.melonhu.indexrecord.parser.stage1st

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.ArchiveVisibility
import com.melonhu.indexrecord.data.model.S1_UNAVAILABLE
import com.melonhu.indexrecord.data.model.copyArchiveStatus
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.Stage1stThread
import com.melonhu.indexrecord.data.model.quotedRecordIds
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.hook.Stage1stHook
import com.melonhu.indexrecord.parser.ParseDiagnostic
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.parser.RawDataParser

/**
 * Stage1st (S1 Next Goose) parser.
 * Supports both Stage1stHook typed-model payloads and raw Discuz! viewthread JSON payloads.
 */
object Stage1stParser : RawDataParser {
    override val platform = "stage1st"

    private const val BASE_SITE_URL = "https://bbs.saraba1st.com/2b/"
    private const val BASE_STATIC_URL = "https://static.saraba1st.com/"
    private const val BASE_AVATAR_URL = "https://avatar.saraba1st.com/"

    private val TID_PARAM_REGEX = Regex("""[?&]tid=(\d+)""")
    private val RELATIVE_IMG_SRC_REGEX = Regex("""(<img\b[^>]*?\bsrc=["'])(?!https?://|data:)([^"']+)(["'])""", RegexOption.IGNORE_CASE)
    private val HTTP_S1_IMG_REGEX = Regex("""(<img\b[^>]*?\bsrc=["'])http://([^"']*(?:saraba1st|stage1st)\.com[^"']*)(["'])""", RegexOption.IGNORE_CASE)

    override fun canHandle(cleanUrl: String, raw: RawData): Boolean =
        raw.hostApp == PlatformCatalog.STAGE1ST_PACKAGE &&
            Stage1stHook.isTargetUrl(raw.url.ifEmpty { cleanUrl })

    override fun parse(raw: RawData, cleanUrl: String): List<UniversalRecord> =
        parseResult(raw, cleanUrl).records

    override fun parseResult(raw: RawData, cleanUrl: String): ParseResult = ParseResult.attempt(platform) {
        if (!canHandle(cleanUrl, raw)) {
            return@attempt ParseResult.Ignored("Not a Stage1st capture route")
        }
        val root = JsonParser.parseString(raw.json).asJsonObject
        val container = root.obj("Variables") ?: root
        val threadObj = container.obj("thread") ?: error("Missing Stage1st thread object")
        val postList = container.arr("postlist") ?: error("Missing Stage1st postlist array")

        val targetUrl = raw.url.ifEmpty { cleanUrl }
        val urlTid = TID_PARAM_REGEX.find(targetUrl)?.groupValues?.getOrNull(1).orEmpty()
        val tidStr = threadObj.str("tid").ifBlank { urlTid }
        val thread = Stage1stThread.parse(tidStr) ?: error("Missing or invalid Stage1st tid")

        val threadTitle = threadObj.str("subject").ifBlank { threadObj.str("title") }
        val threadAuthor = threadObj.str("author")
        val threadAuthorId = threadObj.str("authorid")
        val threadReplies = threadObj.optionalLong("replies")
        val threadViews = threadObj.optionalLong("views")
        val fid = threadObj.str("fid")
        val forumName = threadObj.str("forum_name").ifBlank { threadObj.str("fname") }
        val typeName = threadObj.str("type_name")

        val records = mutableListOf<UniversalRecord>()
        val diagnostics = mutableListOf<ParseDiagnostic>()
        val seenIds = mutableSetOf<String>()

        postList.forEachIndexed { idx, el ->
            if (!el.isJsonObject) return@forEachIndexed
            val post = el.asJsonObject
            val pid = post.str("pid")
            val number = post.str("number")
            // A displayed floor may be renumbered. Prefer an explicit OP marker.
            val isFirst = when (post.str("first")) {
                "1", "true" -> true
                "0", "false" -> false
                else -> number == "1"
            }

            if (!isFirst && (pid == "0" || !thread.ownsCommentId(thread.commentId(pid)))) {
                diagnostics.add(ParseDiagnostic("stage1st.postlist[$idx]", "Missing post pid"))
                return@forEachIndexed
            }

            val authorName = post.str("author").ifBlank { if (isFirst) threadAuthor else "" }
            val authorId = post.str("authorid").ifBlank { if (isFirst) threadAuthorId else "" }
            val authorAvatar = upgradeHttps(
                post.str("avatarurl").ifBlank { buildAvatarUrl(authorId) }
            )
            val publishTime = normalizeTimestamp(
                post.optionalLong("dbdateline") ?: post.optionalLong("dateline")
            ).let { if (it > 0L) it else raw.timestamp }

            val rawMessage = post.str("message").ifBlank { post.str("reply") }
            val htmlContent = normalizeHtmlImages(rawMessage)
            val floor = number.toIntOrNull()?.takeIf { it > 0 }

            val meta = JsonObject().apply {
                thread.writeTo(this)
                // Matches S1-Next's Post.filterReply. The author's own words, local
                // keyword filters and pages that omit a PID carry no removal signal.
                if (rawMessage == S1_UNAVAILABLE ||
                    (rawMessage.isBlank() && post.optionalBoolean("banned") == true)) {
                    addProperty("archive_visibility", ArchiveVisibility.UNAVAILABLE.wire)
                }
                copyArchiveStatus(post)
                if (fid.isNotBlank()) addProperty("fid", fid)
                if (forumName.isNotBlank()) addProperty("forum_name", forumName)
                if (typeName.isNotBlank()) addProperty("type_name", typeName)
                if (floor != null) addProperty("floor", floor)
                if (isFirst) {
                    threadReplies?.let { addProperty("replies", it) }
                    threadViews?.let { addProperty("views", it) }
                } else {
                    addProperty("pid", pid)
                }
            }

            if (isFirst) {
                val platformId = thread.parentId
                if (!seenIds.add(platformId)) return@forEachIndexed
                records.add(
                    UniversalRecord(
                        platform = platform,
                        platformId = platformId,
                        parentId = "",
                        recordType = "post",
                        title = threadTitle,
                        content = htmlContent,
                        contentFormat = RecordBodyFormat.HTML.storageValue,
                        authorId = authorId,
                        authorName = authorName,
                        authorAvatar = authorAvatar,
                        publishTime = publishTime,
                        captureTime = raw.timestamp,
                        sourceUrl = thread.sourceUrl,
                        sourceApp = raw.hostApp.ifEmpty { PlatformCatalog.STAGE1ST_PACKAGE },
                        extraMetadata = meta.toString()
                    )
                )
            } else {
                val platformId = thread.commentId(pid)
                if (!seenIds.add(platformId)) return@forEachIndexed
                // Quoting a floor does not make it the parent. Preserve all scoped references.
                val references = thread.quotedRecordIds(rawMessage, platformId)
                meta.add("reference_ids", JsonArray().apply { references.forEach(::add) })
                records.add(
                    UniversalRecord(
                        platform = platform,
                        platformId = platformId,
                        parentId = thread.parentId,
                        recordType = "comment",
                        title = "",
                        content = htmlContent,
                        contentFormat = RecordBodyFormat.HTML.storageValue,
                        authorId = authorId,
                        authorName = authorName,
                        authorAvatar = authorAvatar,
                        publishTime = publishTime,
                        captureTime = raw.timestamp,
                        sourceUrl = thread.commentSourceUrl(pid),
                        sourceApp = raw.hostApp.ifEmpty { PlatformCatalog.STAGE1ST_PACKAGE },
                        extraMetadata = meta.toString()
                    )
                )
            }
        }

        return@attempt ParseResult.decoded(records, diagnostics)
    }

    internal fun buildAvatarUrl(userId: String): String {
        val numeric = userId.trim().toLongOrNull() ?: return ""
        if (numeric <= 0L) return ""
        val padded = String.format(java.util.Locale.ROOT, "%09d", numeric)
        return "${BASE_AVATAR_URL}${padded.substring(0, 3)}/${padded.substring(3, 5)}/" +
            "${padded.substring(5, 7)}/${padded.substring(7, 9)}_avatar_big.jpg"
    }

    private fun normalizeHtmlImages(html: String): String {
        if (html.isBlank()) return ""
        val withAbs = RELATIVE_IMG_SRC_REGEX.replace(html) { m ->
            val prefix = m.groupValues[1]
            val src = m.groupValues[2].trim()
            val suffix = m.groupValues[3]
            val resolved = when {
                src.startsWith("//") -> "https:$src"
                src.startsWith("image/smiley/") -> "$BASE_STATIC_URL$src"
                src.startsWith("/2b/") -> "https://bbs.saraba1st.com$src"
                src.startsWith("/") -> "https://bbs.saraba1st.com$src"
                else -> "$BASE_SITE_URL$src"
            }
            "$prefix$resolved$suffix"
        }
        return HTTP_S1_IMG_REGEX.replace(withAbs) { m ->
            "${m.groupValues[1]}https://${m.groupValues[2]}${m.groupValues[3]}"
        }
    }

    private fun normalizeTimestamp(raw: Long?): Long {
        if (raw == null || raw <= 0L) return 0L
        return if (raw < 100_000_000_000L) raw * 1000L else raw
    }

    private fun upgradeHttps(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("http://", ignoreCase = true)) {
            "https://" + trimmed.substring(7)
        } else {
            trimmed
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.arr(key: String): JsonArray? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun JsonObject.optionalLong(key: String): Long? {
        val p = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        return when {
            p.isNumber -> runCatching { p.asLong }.getOrNull()
            p.isString -> p.asString.trim().toLongOrNull()
            else -> null
        }
    }

    private fun JsonObject.optionalBoolean(key: String): Boolean? {
        val p = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        return if (p.isBoolean) p.asBoolean else null
    }
}
