package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionOrder
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.xConversationId
import com.melonhu.indexrecord.data.model.xReplyId

private fun reconcileNode(first: DiscussionNode?, second: DiscussionNode?): DiscussionNode? {
    if (first == null) return second
    if (second == null || first.id != second.id) return first
    val item = when {
        first.canOpen != second.canOpen -> if (first.canOpen) first else second
        !first.canOpen && first.excerpt.isBlank() -> second
        second.captured > first.captured -> second
        else -> first
    }
    return item.copy(
        replies = listOfNotNull(first.replies, second.replies).maxOrNull(),
        backlinks = maxOf(first.backlinks, second.backlinks),
        references = immutableList((first.references + second.references).distinct())
    )
}

private fun mergeItems(first: List<DiscussionNode>, second: List<DiscussionNode>): List<DiscussionNode> {
    val merged = first.associateByTo(LinkedHashMap()) { it.id }
    for (item in second) merged[item.id] = reconcileNode(merged[item.id], item)!!
    return immutableList(merged.values)
}

/** Hold only small NAS summaries between pages. Never replace a stored answer with its feed excerpt. */
internal fun appendDiscussionPage(previous: DiscussionPage?, page: DiscussionPage, before: Boolean = false): DiscussionPage {
    if (previous == null) return page
    require(previous.topicId == page.topicId)
    return if (before) page.copy(items = mergeItems(page.items, previous.items), nextPage = previous.nextPage)
        else page.copy(items = mergeItems(previous.items, page.items), previousPage = previous.previousPage)
}

/**
 * A standalone tweet capture can look like an original until another role
 * supplies a reply edge. Drop only that provisional heading, never the body
 * or an explicit local conversation. A missing target is not evidence.
 */
internal fun DiscussionPage.withVerifiedOwner(remote: DiscussionPage?): DiscussionPage {
    val owner = topicId ?: return this
    val remoteOwner = remote?.topicId ?: return this
    if (owner == remoteOwner || target?.id != owner || remote.target?.id != owner) return this
    val root = topic?.record ?: return this
    if (root.platform != "twitter" || root.recordType != "tweet" || !remoteOwner.startsWith("twitter_status_") ||
        root.xConversationId() != null || root.xReplyId() != null) return this
    if (remote.topic == null && (remote.branch == null || remote.branch.id == remoteOwner)) return this
    if (items.any { it.record?.xConversationId()?.let { id -> id != remoteOwner } == true }) return this
    return copy(topicId = null, topic = null, title = "", branch = null, partial = true)
}

internal fun mergeDiscussion(
    source: DiscussionPage,
    remote: DiscussionPage?,
    filter: DiscussionFilter
): DiscussionPage {
    val local = source.withVerifiedOwner(remote)
    require(local.topicId == null || remote?.topicId == null || local.topicId == remote.topicId)
    val query = filter.query.trim()
    val platform = (local.topicId ?: remote?.topicId ?: local.target?.id)?.substringBefore('_')
    val floor = filter.floor.takeIf { platform in setOf("nga", "tieba", "stage1st") }
    val localItems = local.items.filter { item ->
        if (filter.authorId.isNotEmpty() && item.authorId != filter.authorId) return@filter false
        if (floor != null) return@filter item.floor == floor.toLong()
        query.isBlank() || item.author.contains(query, true) || item.excerpt.contains(query, true) ||
            item.record?.title?.contains(query, true) == true ||
            item.record?.bodyPlainText()?.contains(query, true) == true
    }
    val order = when (filter.order) {
        DiscussionOrder.ORIGINAL -> compareBy<DiscussionNode> { it.floor ?: Long.MAX_VALUE }
            .thenBy { it.published.takeIf { stamp -> stamp > 0 } ?: it.captured }
        DiscussionOrder.CAPTURED -> compareByDescending { it.captured }
        DiscussionOrder.LATEST -> compareByDescending { it.published }
        DiscussionOrder.VOTES -> compareByDescending<DiscussionNode> { it.votes }.thenByDescending { it.published }
    }
    val merged = mergeItems(localItems, remote?.items.orEmpty()).let { entries ->
        val since = filter.sinceMillis ?: return@let entries
        immutableList(entries.filter { it.canOpen && it.captured > since })
    }
    val items = if (filter.view == DiscussionView.REFERENCES) merged
        else immutableList(merged.sortedWith(compareByDescending<DiscussionNode> { it.canOpen }
            .then(order).thenBy { it.id }))
    val branch = when {
        local.branch == null -> remote?.branch
        local.partial && remote?.branch != null && (!remote.partial ||
            (local.branch.id == local.target?.id && remote.branch.id != remote.target?.id)) -> remote.branch
        else -> reconcileNode(local.branch, remote?.branch)
    }
    return local.copy(
        topicId = local.topicId ?: remote?.topicId,
        title = when {
            local.topic != null && local.title.isNotBlank() -> local.title
            remote?.topic != null && remote.title.isNotBlank() -> remote.title
            else -> local.title.ifBlank { remote?.title.orEmpty() }
        },
        topic = reconcileNode(local.topic, remote?.topic),
        description = local.description.ifBlank { remote?.description.orEmpty() },
        branch = branch,
        target = reconcileNode(local.target, remote?.target),
        ancestors = if (remote != null && (remote.ancestors.size > local.ancestors.size ||
                (local.partial && !remote.partial))) remote.ancestors else local.ancestors,
        items = items,
        partial = if (remote?.target != null) local.partial && remote.partial else local.partial,
        nextPage = remote?.nextPage,
        previousPage = remote?.previousPage,
        total = remote?.total ?: items.size
    )
}
