package com.melonhu.indexrecord.parser.zhihu

import com.google.gson.Gson
import com.melonhu.indexrecord.data.model.ZhihuBody
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.markdown.zhihuHtmlToMarkdown
import com.melonhu.indexrecord.parser.zhihu.ZhihuItemV2Parser.safeObject
import com.melonhu.indexrecord.parser.zhihu.ZhihuItemV2Parser.safeString
import org.jsoup.Jsoup
import java.util.regex.Pattern

/**
 * 知乎回答解析器。
 * 支持 v1 HTML 页面回答与 v2 卡片模式回答。
 */
object ZhihuAnswerParser {

    private val PATTERN_HTML_ANSWER = Pattern.compile("https?://www\\.zhihu\\.com/appview/v2/answer/[^/]+/?")
    private val PATTERN_ZHIHU_ANSWER_V2 = Pattern.compile("https?://api\\.zhihu\\.com/answers/v2/([^/]+)/?")
    private val PATTERN_ZHIHU_ANSWER_V4 = Pattern.compile("https?://(?:(?:www\\.)?zhihu\\.com/api|api\\.zhihu\\.com)/v4/answers/(\\d+)/?")

    private val gson = Gson()

    internal fun isHtmlAnswerUrl(cleanUrl: String): Boolean = PATTERN_HTML_ANSWER.matcher(cleanUrl).matches()

    internal fun isIgnorableEmptyOrNonAnswerHtml(rawBody: String): Boolean {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase()
        if (!lower.contains("<html") && !lower.contains("<script") && !lower.contains("<!doctype")) {
            return true
        }
        return false
    }

    fun canHandle(cleanUrl: String): Boolean {
        return PATTERN_ZHIHU_ANSWER_V2.matcher(cleanUrl).matches() ||
                PATTERN_ZHIHU_ANSWER_V4.matcher(cleanUrl).matches() ||
                isHtmlAnswerUrl(cleanUrl)
    }

    fun parse(raw: RawData, cleanUrl: String): List<UniversalRecord> {
        if (PATTERN_ZHIHU_ANSWER_V2.matcher(cleanUrl).matches()) {
            val jsonParams = JsonParser.parseString(raw.json).asJsonObject
            val record = ZhihuItemV2Parser.parse(jsonParams, raw, defaultType = "answer")
            return listOfNotNull(record)
        }
        if (PATTERN_ZHIHU_ANSWER_V4.matcher(cleanUrl).matches()) {
            return listOfNotNull(parseJsonAnswerV4(raw, cleanUrl))
        }

        return listOfNotNull(parseHtmlAnswerV1(raw, cleanUrl))
    }

    private fun parseJsonAnswerV4(raw: RawData, cleanUrl: String): UniversalRecord? {
        val jsonParams = JsonParser.parseString(raw.json).asJsonObject
        val answerId = jsonParams.safeString("id").ifBlank { cleanUrl.trimEnd('/').substringAfterLast('/') }
        if (answerId.isBlank()) return null
        val actualBody = jsonParams.safeString("content")
            .ifBlank { jsonParams.safeObject("paid_info")?.safeString("content").orEmpty() }
        val rawContent = actualBody.ifBlank { jsonParams.safeString("excerpt") }
        if (rawContent.isBlank()) return null
        val content = zhihuHtmlToMarkdown(rawContent)

        val authorObj = jsonParams.safeObject("author")
        val authorName = authorObj?.safeString("name")?.ifBlank { "知乎用户" } ?: "知乎用户"
        val authorId = authorObj?.safeString("id") ?: ""
        val authorAvatar = authorObj?.safeString("avatar_url") ?: ""
        val authorHeadline = authorObj?.safeString("headline") ?: ""

        val questionData = jsonParams.safeObject("question")
        val questionTitle = questionData?.safeString("title")?.ifBlank { "知乎回答 $answerId" } ?: "知乎回答 $answerId"
        val questionId = questionData?.safeString("id") ?: ""

        val extraJson = JsonObject()
        extraJson.addProperty(ZhihuBody.FIELD, ZhihuBody.classify(jsonParams, actualBody.isNotBlank()).wire)
        for (field in listOf("voteup_count", "comment_count", "updated_time", "created_time", "ip_info")) {
            if (jsonParams.has(field) && !jsonParams.get(field).isJsonNull) {
                val targetField = when (field) {
                    "updated_time" -> "updated"
                    "created_time" -> "created"
                    else -> field
                }
                extraJson.add(targetField, jsonParams.get(field))
            }
        }
        if (authorHeadline.isNotBlank()) extraJson.addProperty("author_headline", authorHeadline)
        if (questionId.isNotBlank()) extraJson.addProperty("question_id", questionId)

        val createdTime = runCatching {
            jsonParams.get("created_time")?.takeIf { !it.isJsonNull }?.asLong?.times(1000)
        }.getOrNull() ?: raw.timestamp
        val updatedTime = runCatching {
            jsonParams.get("updated_time")?.takeIf { !it.isJsonNull }?.asLong?.times(1000)
        }.getOrNull() ?: createdTime
        return UniversalRecord(
            contentFormat = RecordBodyFormat.MARKDOWN_MATH.storageValue,
            platform = "zhihu",
            recordType = "answer",
            sourceApp = raw.hostApp,
            platformId = "zhihu_answer_$answerId",
            title = questionTitle,
            content = content,
            authorId = authorId,
            authorName = authorName,
            authorAvatar = authorAvatar,
            sourceUrl = raw.url,
            parentId = if (questionId.isNotBlank()) "zhihu_question_$questionId" else "",
            publishTime = updatedTime,
            captureTime = raw.timestamp,
            extraMetadata = gson.toJson(extraJson)
        )
    }

    private fun parseHtmlAnswerV1(raw: RawData, cleanUrl: String): UniversalRecord {
        val answerId = cleanUrl.trimEnd('/').substringAfterLast('/')
        val doc = Jsoup.parse(raw.json)
        val scriptTag = doc.select("script#js-initialData[type=\"text/json\"]").first()
            ?: doc.select("script#js-initialData").first()
            ?: throw Exception("script#js-initialData tag NOT found in HTML!")

        val fullJson = JsonParser.parseString(scriptTag.html()).asJsonObject
        val answerData = fullJson
            .getAsJsonObject("initialState")
            ?.getAsJsonObject("answers")
            ?.getAsJsonObject(answerId)
            ?: throw Exception("Answer data not found for id: $answerId")

        val rawContent = answerData.safeString("content")
            .ifBlank { answerData.safeObject("paidInfo")?.safeString("content").orEmpty() }
        val content = zhihuHtmlToMarkdown(rawContent)

        val initialState = fullJson.getAsJsonObject("initialState")

        var authorName = "知乎用户"
        var authorId = ""
        var authorAvatar = ""
        var authorHeadline = ""

        if (answerData.has("author") && answerData.get("author").isJsonObject) {
            val authorObj = answerData.getAsJsonObject("author")
            authorName = authorObj.safeString("name")
            authorId = authorObj.safeString("id")
            authorAvatar = authorObj.safeString("avatarUrl").ifBlank { authorObj.safeString("avatar_url") }
            authorHeadline = authorObj.safeString("headline")
        } else {
            val authorToken = answerData.safeString("author")
            if (authorToken.isNotBlank()) {
                val userMap = initialState?.getAsJsonObject("user")
                val userObj = userMap?.getAsJsonObject(authorToken)
                if (userObj != null) {
                    authorName = userObj.safeString("name").ifBlank { authorToken }
                    authorId = userObj.safeString("id")
                    authorAvatar = userObj.safeString("avatarUrl").ifBlank { userObj.safeString("avatar_url") }
                    authorHeadline = userObj.safeString("headline")
                } else {
                    authorName = authorToken
                }
            }
        }

        val questionData = answerData.getAsJsonObject("question")
        val questionTitle = questionData?.safeString("title") ?: "知乎回答 $answerId"
        val questionId = questionData?.safeString("id") ?: ""

        val extraJson = JsonObject()
        extraJson.addProperty("parse_mode", "html_script")
        extraJson.addProperty(ZhihuBody.FIELD, ZhihuBody.classify(answerData, rawContent.isNotBlank()).wire)

        val fieldsToExtract = listOf("voteupCount", "commentCount", "updatedTime", "createdTime", "ipInfo")
        for (field in fieldsToExtract) {
            if (answerData.has(field)) {
                val value = answerData.get(field)
                if (value == null || value.isJsonNull) continue
                val targetField = when(field) {
                    "voteupCount" -> "voteup_count"
                    "commentCount" -> "comment_count"
                    "updatedTime" -> "updated"
                    "createdTime" -> "created"
                    "ipInfo" -> "ip_info"
                    else -> field
                }
                extraJson.add(targetField, value)
            }
        }
        if (authorHeadline.isNotBlank()) extraJson.addProperty("author_headline", authorHeadline)
        if (questionId.isNotBlank()) extraJson.addProperty("question_id", questionId)

        val createdTime = runCatching {
            answerData.get("createdTime")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong?.times(1000)
        }.getOrNull() ?: raw.timestamp
        val updatedTime = runCatching {
            answerData.get("updatedTime")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong?.times(1000)
        }.getOrNull() ?: createdTime
        return UniversalRecord(
            contentFormat = RecordBodyFormat.MARKDOWN_MATH.storageValue,
            platform = "zhihu",
            recordType = "answer",
            sourceApp = raw.hostApp,
            platformId = "zhihu_answer_$answerId",
            title = questionTitle,
            content = content,
            authorId = authorId,
            authorName = authorName,
            authorAvatar = authorAvatar,
            sourceUrl = raw.url,
            parentId = if (questionId.isNotBlank()) "zhihu_question_$questionId" else "",
            publishTime = updatedTime,
            captureTime = raw.timestamp,
            extraMetadata = gson.toJson(extraJson)
        )
    }
}
