package com.melonhu.indexrecord.presentation

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.BilibiliTopic
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.bilibiliDiscussionOwner
import com.melonhu.indexrecord.data.model.neteaseThread
import com.melonhu.indexrecord.data.model.stage1stThread
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import java.net.URI

internal enum class SourceLinkMode {
    BROWSER,
    APP_SCHEME
}

internal data class ResolvedSourceLink(
    val url: String,
    val mode: SourceLinkMode,
    val targetPackage: String? = null,
    val fallbackBrowserUrl: String? = null
)

private val DOUBAN_SUBJECT_ID_REGEX = Regex("^douban_([a-z]+)_(\\d+)$")
private val DOUBAN_TYPE_ID_REGEX = Regex("^douban_(group_topic|forum_topic|review|note|status)_(\\d+)$")
private val DOUBAN_API_COMMENTS_REGEX =
    Regex("^https?://[^/]*douban\\.com/api/v2/(group/topic|review|note|forum_topic|status)/(\\d+)/comments/?")
private val DOUBAN_COMMENT_SUFFIX_REGEX = Regex("/comment/\\d+$")
private val WEIBO_DETAIL_URL_REGEX = Regex("^https?://m\\.weibo\\.cn/detail/(\\d+)")
private val ZHIHU_COMMENT_API_REGEX =
    Regex("^https?://(?:api\\.zhihu\\.com|(?:www\\.)?zhihu\\.com/api/v4)/comment_v5/(answers|articles|pins|questions)/(\\d+)")
private val WEIBO_PACKAGES = setOf("com.sina.weibo", "com.weico.international")

/**
 * Resolves how a record should be opened externally:
 * - Douban / Weibo use app URL schemes (with a web URL fallback if no client handles them).
 * - URL-only platforms open in the default browser.
 * - Comments without their own openable link fall back to their root/main content link.
 */
internal fun resolveRecordSourceLink(
    record: RecordContent,
    rootRecord: RecordContent? = null
): ResolvedSourceLink? {
    val resolved = when (record.platform) {
        "douban" -> resolveDoubanSourceLink(record, rootRecord)
        "weibo" -> resolveWeiboSourceLink(record, rootRecord)
        "xiaohongshu" -> resolveXiaohongshuSourceLink(record, rootRecord)
        "stage1st" -> resolveStage1stSourceLink(record, rootRecord)
        "zhihu" -> resolveZhihuWebUrl(record, rootRecord)?.let { ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
        "bilibili" -> resolveBilibiliWebUrl(record, rootRecord)?.let { ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
        else -> resolveGenericBrowserLink(record, rootRecord)
    }
    if (resolved != null) return resolved
    if (record.recordType == "comment" && rootRecord != null && rootRecord.platform == record.platform && rootRecord.recordType != "comment") {
        return resolveRecordSourceLink(rootRecord, null)
    }
    return null
}

private fun resolveDoubanSourceLink(record: RecordContent, rootRecord: RecordContent?): ResolvedSourceLink? {
    val extra = parseMetadataObject(record.extraMetadata)
    val doubanPkg = PlatformCatalog.defaultPackage("douban")

    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == "douban" && it.recordType != "comment" }?.let { root ->
            resolveDoubanSourceLink(root, null)?.let { return it }
        }
        val scheme = extra.text("app_scheme")
            .takeIf { it.startsWith("douban://") }
            ?.replace(DOUBAN_COMMENT_SUFFIX_REGEX, "")
            ?.takeIf { it.isNotBlank() }
            ?: doubanSchemeFromCommentUrl(record.sourceUrl)
            ?: doubanSchemeFromId(record.parentId)
        val webFallback = doubanWebFallbackFromScheme(scheme)
        return scheme?.let {
            ResolvedSourceLink(it, SourceLinkMode.APP_SCHEME, doubanPkg, webFallback)
        }
    }

    val scheme = extra.text("app_scheme").takeIf { it.startsWith("douban://") }
        ?: doubanSchemeForMainRecord(record, extra)
        ?: if (record.recordType == "interest") {
            rootRecord?.takeIf { it.platform == "douban" && it.recordType != "comment" }
                ?.let { return resolveDoubanSourceLink(it, null) }
        } else null
    val webFallback = validHttpUrl(extra.text("web_url"))
        ?: doubanWebFallbackFromScheme(scheme)
        ?: validHttpUrl(record.sourceUrl)?.takeUnless { it.contains("frodo.douban.com") }

    return when {
        scheme != null -> ResolvedSourceLink(scheme, SourceLinkMode.APP_SCHEME, doubanPkg, webFallback)
        webFallback != null -> ResolvedSourceLink(webFallback, SourceLinkMode.BROWSER)
        else -> null
    }
}

private fun doubanSchemeForMainRecord(record: RecordContent, extra: JsonObject): String? {
    if (record.recordType == "interest") {
        val interestId = record.platformId.removePrefix("douban_interest_")
            .takeIf { it != record.platformId && it.isNotBlank() } ?: return null
        val subjectType = extra.text("subject_type")
        val subjectId = extra.text("subject_id")
        if (subjectType.isNotBlank() && subjectId.isNotBlank()) {
            return "douban://douban.com/$subjectType/$subjectId/interest/$interestId"
        }
        return null
    }
    if (record.recordType == "subject") {
        val match = DOUBAN_SUBJECT_ID_REGEX.matchEntire(record.platformId) ?: return null
        return "douban://douban.com/${match.groupValues[1]}/${match.groupValues[2]}"
    }
    return doubanSchemeFromId(record.platformId)
}

private fun doubanSchemeFromCommentUrl(url: String): String? {
    val match = DOUBAN_API_COMMENTS_REGEX.find(url) ?: return null
    return "douban://douban.com/${match.groupValues[1]}/${match.groupValues[2]}"
}

private fun doubanSchemeFromId(platformId: String): String? {
    val match = DOUBAN_TYPE_ID_REGEX.matchEntire(platformId) ?: return null
    val pathType = when (match.groupValues[1]) {
        "group_topic" -> "group/topic"
        else -> match.groupValues[1]
    }
    return "douban://douban.com/$pathType/${match.groupValues[2]}"
}

private fun doubanWebFallbackFromScheme(scheme: String?): String? {
    if (scheme == null || !scheme.startsWith("douban://douban.com/")) return null
    val path = scheme.removePrefix("douban://douban.com/").substringBefore('?').trimEnd('/')
    if (path.isBlank()) return null
    val parts = path.split('/')
    return when {
        parts.size == 2 && parts[0] in setOf("movie", "book", "music", "game", "tv", "drama") ->
            "https://www.douban.com/doubanapp/dispatch/${parts[0]}/${parts[1]}"
        parts.size == 3 && parts[0] == "group" && parts[1] == "topic" ->
            "https://www.douban.com/group/topic/${parts[2]}/"
        parts.size == 2 && parts[0] in setOf("review", "note") ->
            "https://www.douban.com/${parts[0]}/${parts[1]}/"
        parts.size == 2 && parts[0] == "forum_topic" ->
            "https://www.douban.com/doubanapp/dispatch?uri=/forum_topic/${parts[1]}/"
        parts.size == 2 && parts[0] == "status" ->
            "https://www.douban.com/doubanapp/dispatch?uri=/status/${parts[1]}/"
        else -> "https://www.douban.com/doubanapp/dispatch?uri=/$path"
    }
}

private fun resolveWeiboSourceLink(record: RecordContent, rootRecord: RecordContent?): ResolvedSourceLink? {
    val extra = parseMetadataObject(record.extraMetadata)
    val targetPkg = record.sourceApp?.takeIf { it in WEIBO_PACKAGES }
        ?: PlatformCatalog.defaultPackage("weibo")

    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == "weibo" && it.recordType == "status" }?.let {
            return resolveWeiboSourceLink(it, null)
        }
        val statusId = extra.text("status_id").takeIf { it.isNotBlank() }
            ?: WEIBO_DETAIL_URL_REGEX.find(record.sourceUrl)?.groupValues?.getOrNull(1)
            ?: record.parentId.removePrefix("weibo_status_").takeIf { it != record.parentId && it.isNotBlank() }
        if (!statusId.isNullOrBlank()) {
            val scheme = "sinaweibo://detail/?mblogid=$statusId&id=$statusId"
            val webFallback = validHttpUrl(record.sourceUrl) ?: "https://m.weibo.cn/detail/$statusId"
            return ResolvedSourceLink(scheme, SourceLinkMode.APP_SCHEME, targetPkg, webFallback)
        }
        return validHttpUrl(record.sourceUrl)?.let { ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
    }

    val statusId = record.platformId.removePrefix("weibo_status_")
        .takeIf { it != record.platformId && it.isNotBlank() }
    val scheme = extra.text("app_scheme")
        .takeIf { it.startsWith("sinaweibo://") || it.startsWith("weibointernational://") }
        ?: statusId?.let { "sinaweibo://detail/?mblogid=$it&id=$it" }
    val webFallback = validHttpUrl(record.sourceUrl)
        ?: statusId?.let { "https://m.weibo.cn/detail/$it" }

    return when {
        scheme != null -> ResolvedSourceLink(scheme, SourceLinkMode.APP_SCHEME, targetPkg, webFallback)
        webFallback != null -> ResolvedSourceLink(webFallback, SourceLinkMode.BROWSER)
        else -> null
    }
}

private fun resolveZhihuWebUrl(record: RecordContent, rootRecord: RecordContent?): String? {
    val extra = parseMetadataObject(record.extraMetadata)
    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == "zhihu" && it.recordType != "comment" }?.let { root ->
            resolveZhihuWebUrl(root, null)?.let { return it }
        }
        val apiMatch = ZHIHU_COMMENT_API_REGEX.find(record.sourceUrl)
        if (apiMatch != null) {
            val resource = apiMatch.groupValues[1]
            val id = apiMatch.groupValues[2]
            return when (resource) {
                "answers" -> "https://www.zhihu.com/answer/$id"
                "articles" -> "https://zhuanlan.zhihu.com/p/$id"
                "pins" -> "https://www.zhihu.com/pin/$id"
                "questions" -> "https://www.zhihu.com/question/$id"
                else -> null
            }
        }
        return zhihuWebUrlForTargetId(record.parentId)
    }

    validHttpUrl(record.sourceUrl)?.takeIf(::isPublicZhihuWebUrl)?.let { return it }

    return when (record.recordType) {
        "answer" -> {
            val id = record.platformId.removePrefix("zhihu_answer_").takeIf { it != record.platformId && it.isNotBlank() }
                ?: return null
            val qid = extra.text("question_id").ifBlank {
                record.parentId.removePrefix("zhihu_question_").takeIf { it != record.parentId }.orEmpty()
            }
            if (qid.isNotBlank()) "https://www.zhihu.com/question/$qid/answer/$id" else "https://www.zhihu.com/answer/$id"
        }
        else -> zhihuWebUrlForTargetId(record.platformId)
    }
}

private fun zhihuWebUrlForTargetId(platformId: String): String? = when {
    platformId.startsWith("zhihu_question_") ->
        platformId.removePrefix("zhihu_question_").takeIf { it.isNotBlank() }?.let { "https://www.zhihu.com/question/$it" }
    platformId.startsWith("zhihu_answer_") ->
        platformId.removePrefix("zhihu_answer_").takeIf { it.isNotBlank() }?.let { "https://www.zhihu.com/answer/$it" }
    platformId.startsWith("zhihu_article_") ->
        platformId.removePrefix("zhihu_article_").takeIf { it.isNotBlank() }?.let { "https://zhuanlan.zhihu.com/p/$it" }
    platformId.startsWith("zhihu_pin_") ->
        platformId.removePrefix("zhihu_pin_").takeIf { it.isNotBlank() }?.let { "https://www.zhihu.com/pin/$it" }
    else -> null
}

private fun isPublicZhihuWebUrl(url: String): Boolean = runCatching {
    val uri = URI(url)
    val host = uri.host.orEmpty().lowercase()
    val path = uri.path.orEmpty()
    val isZhihuWebHost = host == "zhihu.com" || host == "www.zhihu.com" || host == "zhuanlan.zhihu.com"
    isZhihuWebHost && !path.startsWith("/api/") && !path.startsWith("/appview/")
}.getOrDefault(false)

private fun resolveBilibiliWebUrl(record: RecordContent, rootRecord: RecordContent?): String? {
    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == "bilibili" && it.recordType != "comment" }?.let { root ->
            resolveBilibiliWebUrl(root, null)?.let { return it }
        }
        val topic = record.bilibiliDiscussionOwner()
        if (topic != null && topic.type == BilibiliTopic.VIDEO) {
            return "https://www.bilibili.com/video/av${topic.oid}"
        }
        return null
    }
    validHttpUrl(record.sourceUrl)
        ?.takeUnless { it.contains("grpc.biliapi.net", ignoreCase = true) }
        ?.let { return it }
    if (record.recordType == "video") {
        val aid = record.platformId.removePrefix("bilibili_video_")
            .takeIf { it != record.platformId && it.isNotBlank() }
        if (aid != null) return "https://www.bilibili.com/video/av$aid"
    }
    return null
}

private fun resolveXiaohongshuSourceLink(record: RecordContent, rootRecord: RecordContent?): ResolvedSourceLink? {
    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == "xiaohongshu" && it.recordType != "comment" }?.let { root ->
            resolveXiaohongshuSourceLink(root, null)?.let { return it }
        }
    }
    val note = record.xiaohongshuNote()
    val webFallback = validHttpUrl(record.sourceUrl) ?: note?.sourceUrl
    if (note != null) {
        val scheme = when (record.recordType) {
            "video_note" -> "xhsdiscover://item/${note.noteId}?type=video"
            "image_note" -> "xhsdiscover://item/${note.noteId}?type=normal"
            else -> "xhsdiscover://item/${note.noteId}"
        }
        return ResolvedSourceLink(scheme, SourceLinkMode.APP_SCHEME, PlatformCatalog.XIAOHONGSHU_PACKAGE, webFallback)
    }
    return webFallback?.let { ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
}

private fun resolveStage1stSourceLink(record: RecordContent, rootRecord: RecordContent?): ResolvedSourceLink? {
    val url = validHttpUrl(record.sourceUrl)
        ?: rootRecord?.takeIf { it.platform == "stage1st" && it.recordType != "comment" }
            ?.let { validHttpUrl(it.sourceUrl) }
        ?: record.stage1stThread()?.sourceUrl
        ?: return null
    return ResolvedSourceLink(url, SourceLinkMode.APP_SCHEME, PlatformCatalog.STAGE1ST_PACKAGE, url)
}

private fun resolveGenericBrowserLink(record: RecordContent, rootRecord: RecordContent?): ResolvedSourceLink? {
    validHttpUrl(record.sourceUrl)?.let { return ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
    if (record.recordType == "comment") {
        rootRecord?.takeIf { it.platform == record.platform && it.recordType != "comment" }?.let { root ->
            resolveGenericBrowserLink(root, null)?.let { return it }
        }
    }
    val extra = parseMetadataObject(record.extraMetadata)
    val fallbackUrl = when (record.platform) {
        "reddit" -> extra.text("post_id").removePrefix("reddit_post_").takeIf { it.isNotBlank() }
            ?.let { "https://www.reddit.com/comments/$it/" }
        "xiaoheihe" -> extra.text("link_id").takeIf { it.isNotBlank() }
            ?.let { "https://api.xiaoheihe.cn/bbs/app/link/web/view?link_id=$it" }
        "hupu" -> extra.text("tid").takeIf { it.isNotBlank() }
            ?.let { "https://bbs.hupu.com/$it.html" }
        "nga" -> extra.text("tid").takeIf { it.isNotBlank() }
            ?.let { "https://ngabbs.com/read.php?tid=$it" }
        "netease" -> record.neteaseThread()?.sourceUrl?.let(::validHttpUrl)
        "twitter" -> record.platformId
            .removePrefix("twitter_tweet_")
            .removePrefix("twitter_comment_")
            .takeIf { it != record.platformId && it.isNotBlank() }
            ?.let { "https://x.com/i/status/$it" }
        else -> null
    }
    return fallbackUrl?.let { ResolvedSourceLink(it, SourceLinkMode.BROWSER) }
}

private fun validHttpUrl(value: String): String? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null
    return runCatching {
        val uri = URI(trimmed)
        trimmed.takeIf { uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() }
    }.getOrNull()
}

private fun JsonObject.text(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim().orEmpty()
