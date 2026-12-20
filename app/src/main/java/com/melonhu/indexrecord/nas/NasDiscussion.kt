package com.melonhu.indexrecord.nas

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.immutableList
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Brief pages carry no article body. The full record is requested by identity on tap. */
internal fun discussionUrl(base: String, id: RecordIdentity, filter: DiscussionFilter, page: Int): HttpUrl =
    base.toHttpUrl().newBuilder().addPathSegments("api/v1/library/topic")
        .addQueryParameter("platform", id.platform)
        .addQueryParameter("platformId", id.contentId)
        .addQueryParameter("view", filter.view.wire)
        .addQueryParameter("page", page.toString())
        .addQueryParameter("size", "40")
        .addQueryParameter("brief", "true")
        .addQueryParameter("sort", filter.order.wire)
        .apply {
            if (id.platform != "zhihu" && filter.floor != null) addQueryParameter("floor", filter.floor.toString())
            else if (filter.query.isNotBlank()) addQueryParameter("query", filter.query.trim())
            if (filter.authorId.isNotBlank()) addQueryParameter("authorId", filter.authorId)
        }.build()

private fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
private fun JsonObject.obj(name: String) = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.array(name: String) = get(name)?.takeIf { it.isJsonArray }?.asJsonArray

internal fun parseDiscussionPage(body: String, target: RecordIdentity, page: Int): DiscussionPage {
    val data = JsonParser.parseString(body).asJsonObject
    val info = requireNotNull(data.obj("topic"))
    val topicId = info.text("platformId").ifBlank { null }
    require(info.text("platform") == target.platform && data.text("page").toInt() == page)
    val total = data.text("total").toInt().also { require(it >= 0) }
    val size = data.text("size").toInt().also { require(it in 1..100) }
    fun node(item: JsonObject): DiscussionNode {
        val id = item.text("platformId")
        require(item.text("platform") == target.platform && id.isNotBlank())
        val record = item.obj("record")
        if (record != null) {
            require(record.text("platform") == target.platform && record.text("platformId") == id)
        }
        val state = when (item.text("state")) {
            "stored" -> RelatedTargetState.RECORDED
            "summary" -> RelatedTargetState.REFERENCE_ONLY
            else -> RelatedTargetState.MISSING
        }
        return DiscussionNode(
            id = id, state = state,
            author = item.text("authorName"), authorId = item.text("authorId"),
            excerpt = item.text("excerpt").ifBlank { record?.text("plainText").orEmpty() },
            published = item.text("publishTime").toLongOrNull() ?: 0,
            captured = item.text("captureTime").toLongOrNull() ?: 0,
            floor = item.text("floor").toLongOrNull(),
            votes = item.text("voteCount").toLongOrNull(),
            replies = item.text("replyCount").toIntOrNull()?.takeIf { it >= 0 },
            references = immutableList(item.array("referenceIds")?.mapNotNull {
                it.takeIf { key -> key.isJsonPrimitive }?.asString
            }.orEmpty()),
            backlinks = item.text("backlinkCount").toIntOrNull() ?: 0
        )
    }
    val selected = data.obj("target")?.let(::node)
    require(selected == null || selected.id == target.contentId)
    val original = info.obj("record")?.let {
        require(it.text("platform") == target.platform && it.text("platformId") == topicId)
        DiscussionNode(
            id = requireNotNull(topicId), state = RelatedTargetState.RECORDED,
            author = it.text("authorName"), authorId = it.text("authorId"),
            published = it.text("publishTime").toLongOrNull() ?: 0
        )
    }
    val items = requireNotNull(data.array("items")).map { node(it.asJsonObject) }
    require(items.size <= size)
    return DiscussionPage(
        topicId, info.text("title"), original, info.text("description"),
        target = selected,
        branch = data.obj("branch")?.let(::node),
        ancestors = immutableList(data.array("ancestors")?.map { node(it.asJsonObject) }.orEmpty()),
        items = immutableList(items),
        partial = data.text("partial") == "true" || data.obj("target")?.text("partial") == "true",
        nextPage = (page + 1).takeIf { items.isNotEmpty() && it.toLong() * size < total },
        total = total
    )
}
