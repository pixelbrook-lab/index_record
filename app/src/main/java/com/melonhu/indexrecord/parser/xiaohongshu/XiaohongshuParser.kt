package com.melonhu.indexrecord.parser.xiaohongshu

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.hook.XiaohongshuHook
import com.melonhu.indexrecord.parser.ParseDiagnostic
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.parser.RawDataParser
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

object XiaohongshuParser : RawDataParser {
    override val platform = "xiaohongshu"

    private val TOPIC_TAG_REGEX = Regex("#([^#\\r\\n]+?)\\[话题\\]#")

    override fun canHandle(cleanUrl: String, raw: RawData): Boolean {
        if (raw.hostApp != PlatformCatalog.XIAOHONGSHU_PACKAGE) return false
        val url = raw.url.ifEmpty { cleanUrl }
        if (XiaohongshuHook.isTargetUrl(url)) return true
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return "edith.xiaohongshu.com".equals(uri.host, ignoreCase = true) &&
            uri.path == "/api/sns/v4/note/user/posted"
    }

    override fun parse(raw: RawData, cleanUrl: String): List<UniversalRecord> =
        parseResult(raw, cleanUrl).records

    override fun parseResult(raw: RawData, cleanUrl: String): ParseResult = ParseResult.attempt(platform) {
        if (!canHandle(cleanUrl, raw)) {
            return@attempt ParseResult.Ignored("Not a Xiaohongshu capture route")
        }
        val targetUrl = raw.url.ifEmpty { cleanUrl }
        val path = runCatching { URI.create(targetUrl).path }.getOrNull().orEmpty()
        val root = JsonParser.parseString(raw.json).asJsonObject

        val code = root.optionalLong("code")
        val success = root.optionalBoolean("success")
        if ((code != null && code != 0L) || success == false) {
            return@attempt ParseResult.Ignored("Non-success Xiaohongshu response: code=$code success=$success")
        }

        when (path) {
            "/api/sns/v1/note/imagefeed",
            "/api/sns/v1/note/feed",
            "/api/sns/v2/note/feed",
            "/api/sns/v3/note/videofeed",
            "/api/sns/v4/note/videofeed",
            "/api/sns/v4/note/user/posted" -> parseNotesPayload(raw, targetUrl, root)

            "/api/sns/v5/note/comment/list",
            "/api/sns/v4/note/comment",
            "/api/sns/v3/note/comment/sub_comments",
            "/api/sns/v5/note/comment/sub/list" -> parseCommentsPayload(raw, targetUrl, root)

            else -> ParseResult.Ignored("Unsupported Xiaohongshu path: $path")
        }
    }

    private fun parseNotesPayload(raw: RawData, targetUrl: String, root: JsonObject): ParseResult {
        val dataEl = root.get("data") ?: error("Missing Xiaohongshu data field")
        val allEntries = extractNoteEntries(dataEl)
        val requestedNoteId = extractQueryParam(targetUrl, "note_id")?.trim().orEmpty()
        val noteEntries = if (requestedNoteId.isNotBlank() && allEntries.size > 1) {
            val matched = allEntries.filter { (obj, _) ->
                obj.str("id").ifBlank { obj.str("note_id") } == requestedNoteId
            }
            if (matched.isNotEmpty()) matched else allEntries
        } else {
            allEntries
        }
        val records = mutableListOf<UniversalRecord>()
        val diagnostics = mutableListOf<ParseDiagnostic>()
        val seenIds = mutableSetOf<String>()

        noteEntries.forEachIndexed { idx, (obj, fallbackUser) ->
            val rawId = obj.str("id").ifBlank { obj.str("note_id") }
            val note = XiaohongshuNote.parse(rawId)
            if (note == null) {
                diagnostics.add(ParseDiagnostic("xiaohongshu.notes[$idx]", "Missing or invalid note id"))
                return@forEachIndexed
            }
            if (!seenIds.add(note.noteId)) return@forEachIndexed

            val rawType = obj.str("type").lowercase()
            val hasVideoNode = obj.obj("video") != null || obj.obj("video_info_v2") != null
            val isVideo = rawType == "video" || (rawType.isBlank() && hasVideoNode)
            val recordType = if (isVideo) "video_note" else "image_note"

            val title = obj.str("title").ifBlank { obj.str("display_title") }
            val rawDesc = obj.str("desc")
            val desc = cleanTopicSyntax(rawDesc)
            val user = obj.obj("user") ?: fallbackUser
            val authorId = user?.str("userid").orEmpty()
                .ifBlank { user?.str("user_id").orEmpty() }
                .ifBlank { user?.str("id").orEmpty() }
            val authorName = user?.str("nickname").orEmpty().ifBlank { user?.str("name").orEmpty() }
            val authorAvatar = upgradeHttps(
                user?.str("image").orEmpty()
                    .ifBlank { user?.str("images").orEmpty() }
                    .ifBlank { user?.str("avatar").orEmpty() }
            )

            val publishTime = normalizeTimestamp(
                obj.optionalLong("create_time")
                    ?: obj.optionalLong("time")
                    ?: obj.optionalLong("last_update_time")
            )

            val images = extractNoteImages(obj)
            val cover = images.firstOrNull().orEmpty().ifBlank { extractVideoCover(obj) }
            val topics = extractTopics(obj, rawDesc)
            val durationSeconds = extractVideoDurationSeconds(obj)
            val ipLocation = obj.str("ip_location")

            val meta = JsonObject().apply {
                note.writeTo(this)
                if (cover.isNotBlank()) addProperty("cover", cover)
                if (images.isNotEmpty()) {
                    val arr = JsonArray()
                    images.forEach(arr::add)
                    add("images", arr)
                }
                if (topics.isNotEmpty()) {
                    val arr = JsonArray()
                    topics.forEach(arr::add)
                    add("topics", arr)
                }
                durationSeconds?.let { addProperty("duration", it) }
                if (ipLocation.isNotBlank()) addProperty("ip_location", ipLocation)
                extractCount(obj, "likes", "liked_count")?.let { addProperty("like", it) }
                extractCount(obj, "comments_count", "comment_count")?.let { addProperty("reply", it) }
                extractCount(obj, "collected_count")?.let { addProperty("favorite", it) }
                extractCount(obj, "share_count", "shared_count")?.let { addProperty("share", it) }
                extractCount(obj, "view_count")?.takeIf { it > 0L }?.let { addProperty("view", it) }
            }

            records.add(
                UniversalRecord(
                    platform = platform,
                    platformId = note.parentId,
                    recordType = recordType,
                    title = title,
                    content = desc,
                    contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
                    authorId = authorId,
                    authorName = authorName,
                    authorAvatar = authorAvatar,
                    publishTime = publishTime,
                    captureTime = raw.timestamp,
                    sourceUrl = note.sourceUrl,
                    sourceApp = raw.hostApp,
                    extraMetadata = meta.toString()
                )
            )
        }

        return ParseResult.decoded(records, diagnostics)
    }

    private fun extractNoteEntries(dataEl: JsonElement): List<Pair<JsonObject, JsonObject?>> {
        val result = mutableListOf<Pair<JsonObject, JsonObject?>>()
        when {
            dataEl.isJsonArray -> {
                dataEl.asJsonArray.forEach { el ->
                    if (!el.isJsonObject) return@forEach
                    val obj = el.asJsonObject
                    val wrapperUser = obj.obj("user")
                    val nested = obj.arr("note_list") ?: obj.arr("notes")
                    if (nested != null) {
                        nested.forEach { n -> if (n.isJsonObject) result.add(n.asJsonObject to wrapperUser) }
                    } else if (obj.has("id") || obj.has("note_id")) {
                        result.add(obj to wrapperUser)
                    }
                }
            }
            dataEl.isJsonObject -> {
                val obj = dataEl.asJsonObject
                val wrapperUser = obj.obj("user")
                val list = obj.arr("notes") ?: obj.arr("note_list") ?: obj.arr("items")
                if (list != null) {
                    list.forEach { n ->
                        if (!n.isJsonObject) return@forEach
                        val item = n.asJsonObject
                        val itemUser = item.obj("user") ?: wrapperUser
                        val innerNote = item.obj("note_card") ?: item.obj("note")
                        if (innerNote != null && !item.has("desc")) {
                            result.add(innerNote to itemUser)
                        } else {
                            result.add(item to itemUser)
                        }
                    }
                } else if (obj.obj("note") != null) {
                    result.add(obj.obj("note")!! to wrapperUser)
                } else if (obj.has("id") || obj.has("note_id")) {
                    result.add(obj to wrapperUser)
                }
            }
            else -> error("Unexpected Xiaohongshu data element")
        }
        return result
    }

    private fun parseCommentsPayload(raw: RawData, targetUrl: String, root: JsonObject): ParseResult {
        val data = root.obj("data") ?: error("Missing Xiaohongshu comments data object")
        val comments = data.arr("comments") ?: error("Missing Xiaohongshu comments array")
        val fallbackNoteId = extractQueryParam(targetUrl, "note_id").orEmpty()

        val records = mutableListOf<UniversalRecord>()
        val diagnostics = mutableListOf<ParseDiagnostic>()
        val seenIds = mutableSetOf<String>()

        comments.forEachIndexed { idx, el ->
            if (!el.isJsonObject) return@forEachIndexed
            val obj = el.asJsonObject
            val commentId = obj.str("id")
            val noteId = obj.str("note_id").ifBlank { fallbackNoteId }
            val note = XiaohongshuNote.parse(noteId)
            if (note == null || commentId.isBlank()) {
                diagnostics.add(ParseDiagnostic("xiaohongshu.comments[$idx]", "Missing note_id or comment id"))
                return@forEachIndexed
            }

            val rootPlatformId = note.commentId(commentId)
            val targetCommentId = obj.obj("target_comment")?.str("id").orEmpty()
            val rootParentId = if (targetCommentId.isNotBlank() && targetCommentId != commentId) {
                note.commentId(targetCommentId)
            } else {
                note.parentId
            }

            if (seenIds.add(rootPlatformId)) {
                records.add(buildCommentRecord(raw, note, obj, rootPlatformId, rootParentId))
            }

            obj.arr("sub_comments")?.forEachIndexed { subIdx, subEl ->
                if (!subEl.isJsonObject) return@forEachIndexed
                val subObj = subEl.asJsonObject
                val subId = subObj.str("id")
                val subNote = XiaohongshuNote.parse(subObj.str("note_id").ifBlank { note.noteId }) ?: note
                if (subId.isBlank()) {
                    diagnostics.add(ParseDiagnostic("xiaohongshu.comments[$idx].sub_comments[$subIdx]", "Missing sub comment id"))
                    return@forEachIndexed
                }
                val subPlatformId = subNote.commentId(subId)
                if (!seenIds.add(subPlatformId)) return@forEachIndexed
                val subTargetId = subObj.obj("target_comment")?.str("id").orEmpty()
                val subParentId = if (subTargetId.isNotBlank() && subTargetId != subId) {
                    subNote.commentId(subTargetId)
                } else {
                    rootPlatformId
                }
                records.add(buildCommentRecord(raw, subNote, subObj, subPlatformId, subParentId))
            }
        }

        return ParseResult.decoded(records, diagnostics)
    }

    private fun buildCommentRecord(
        raw: RawData,
        note: XiaohongshuNote,
        obj: JsonObject,
        platformId: String,
        parentId: String
    ): UniversalRecord {
        val user = obj.obj("user")
        val authorId = user?.str("userid").orEmpty()
            .ifBlank { user?.str("user_id").orEmpty() }
            .ifBlank { user?.str("id").orEmpty() }
        val authorName = user?.str("nickname").orEmpty().ifBlank { user?.str("name").orEmpty() }
        val authorAvatar = upgradeHttps(
            user?.str("images").orEmpty()
                .ifBlank { user?.str("image").orEmpty() }
                .ifBlank { user?.str("avatar").orEmpty() }
        )
        val content = obj.str("content")
        val publishTime = normalizeTimestamp(obj.optionalLong("time") ?: obj.optionalLong("create_time"))
        val ipLocation = obj.str("ip_location")
        val commentImages = extractCommentImages(obj)

        val meta = JsonObject().apply {
            note.writeTo(this)
            obj.optionalLong("like_count")?.let { addProperty("like", it) }
            obj.optionalLong("sub_comment_count")?.let { addProperty("reply", it) }
            if (ipLocation.isNotBlank()) addProperty("ip_location", ipLocation)
            if (commentImages.isNotEmpty()) {
                val arr = JsonArray()
                commentImages.forEach(arr::add)
                add("images", arr)
            }
        }

        return UniversalRecord(
            platform = platform,
            platformId = platformId,
            parentId = parentId,
            recordType = "comment",
            title = "",
            content = content,
            contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
            authorId = authorId,
            authorName = authorName,
            authorAvatar = authorAvatar,
            publishTime = publishTime,
            captureTime = raw.timestamp,
            sourceUrl = note.sourceUrl,
            sourceApp = raw.hostApp,
            extraMetadata = meta.toString()
        )
    }

    private fun extractNoteImages(obj: JsonObject): List<String> {
        // 留住笔记中的每个位置，下载与索引阶段再按地址去重。
        val urls = mutableListOf<String>()
        val list = obj.arr("images_list") ?: obj.arr("image_list")
        list?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val img = el.asJsonObject
            val candidate = img.str("url_size_large")
                .ifBlank { img.str("original") }
                .ifBlank { img.str("url_default") }
                .ifBlank { extractInfoListImageUrl(img.arr("info_list")) }
                .ifBlank { img.str("url") }
            val normalized = upgradeHttps(candidate)
            if (normalized.isNotBlank()) urls.add(normalized)
        }
        return urls
    }

    private fun extractCommentImages(obj: JsonObject): List<String> {
        val urls = LinkedHashSet<String>()
        obj.arr("pictures")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val pic = el.asJsonObject
            val candidate = pic.str("url_default")
                .ifBlank { extractInfoListImageUrl(pic.arr("info_list")) }
                .ifBlank { pic.str("url") }
            val normalized = upgradeHttps(candidate)
            if (normalized.isNotBlank()) urls.add(normalized)
        }
        return urls.toList()
    }

    private fun extractInfoListImageUrl(infoList: JsonArray?): String {
        if (infoList == null || infoList.size() == 0) return ""
        var fallback = ""
        for (el in infoList) {
            if (!el.isJsonObject) continue
            val item = el.asJsonObject
            val url = item.str("url")
            if (url.isBlank()) continue
            val scene = item.str("image_scene")
            if (scene.equals("WB_DFT", ignoreCase = true) || scene.equals("CRD_WM_WEBP", ignoreCase = true)) {
                return url
            }
            fallback = url
        }
        return fallback
    }

    private fun extractVideoCover(obj: JsonObject): String {
        val cover = obj.obj("cover")?.let { c ->
            c.str("url_default").ifBlank { extractInfoListImageUrl(c.arr("info_list")) }.ifBlank { c.str("url") }
        }.orEmpty()
        return upgradeHttps(cover)
    }

    private fun extractVideoDurationSeconds(obj: JsonObject): Long? {
        val raw = obj.obj("video_info_v2")?.obj("capa")?.optionalLong("duration")
            ?: obj.obj("video")?.obj("capa")?.optionalLong("duration")
            ?: obj.obj("video")?.obj("media")?.obj("video")?.optionalLong("duration")
            ?: obj.obj("video_info_v2")?.obj("media")?.obj("video")?.optionalLong("duration")
            ?: obj.obj("video")?.optionalLong("duration")
            ?: obj.optionalLong("duration")
            ?: return null
        if (raw <= 0L) return null
        return if (raw > 10_000L) raw / 1000L else raw
    }

    private fun extractTopics(obj: JsonObject, rawDesc: String): List<String> {
        val topics = LinkedHashSet<String>()
        for (arrayKey in listOf("hash_tag", "tag_list", "topics")) {
            obj.arr(arrayKey)?.forEach { el ->
                if (el.isJsonObject) {
                    val name = el.asJsonObject.str("name").trim()
                    if (name.isNotBlank()) topics.add(name)
                }
            }
        }
        TOPIC_TAG_REGEX.findAll(rawDesc).forEach { match ->
            val tag = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (tag.isNotBlank()) topics.add(tag)
        }
        return topics.toList()
    }

    private fun cleanTopicSyntax(rawDesc: String): String =
        TOPIC_TAG_REGEX.replace(rawDesc) { match ->
            val tag = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (tag.isNotBlank()) "#$tag" else match.value
        }

    private fun extractCount(obj: JsonObject, vararg keys: String): Long? {
        val interact = obj.obj("interact_info")
        for (key in keys) {
            obj.optionalLong(key)?.let { return it }
            interact?.optionalLong(key)?.let { return it }
        }
        return null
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

    private fun extractQueryParam(url: String, key: String): String? {
        val query = runCatching { URI.create(url).rawQuery }.getOrNull() ?: return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq)
            if (k == key) {
                return runCatching {
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                }.getOrNull()
            }
        }
        return null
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
