package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.bilibiliRootCommentId
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.discussionVotes
import com.melonhu.indexrecord.data.model.hasDiscussion
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.replyTarget
import com.melonhu.indexrecord.data.model.resolveDiscussionStatus
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.model.xConversationId

/**
 * A Bilibili comment names its video/opus. An X status can instead have just a
 * direct reply edge. Only that edge or a conversation ID proves membership.
 * Identical authors, quotations and adjacent captures never create an edge.
 */
internal fun assembleSocialDiscussion(
    seed: DetailRecord,
    lookup: (String) -> DetailRecord?,
    membersOf: (String) -> List<DetailRecord>,
    commentsOf: (Set<String>) -> List<DetailRecord>
): LocalDiscussion {
    val platform = seed.platform
    val x = platform == "twitter"
    val selected = seed.identity.contentId
    val missing = hashSetOf<String>()
    val known = LinkedHashMap<String, DetailRecord>()
    fun find(id: String): DetailRecord? {
        known[id]?.let { return it }
        if (id in missing) return null
        val key = RecordIdentity.of(platform, id)
        val exact = lookup(id)?.takeIf { it.identity == key }
        val stored = if (exact != null || !x) exact else resolveDiscussionStatus(
            key.storageIds().mapNotNull(lookup).filter { it.identity == key }
        )
        if (stored == null) missing.add(id)
        return stored
    }
    val captured = find(selected)
    val current = when {
        captured == null -> seed
        x -> resolveDiscussionStatus(listOf(seed, captured)) ?: captured
        captured.captureTime < seed.captureTime -> seed
        else -> captured
    }
    val chain = mutableListOf<String>()
    var owner = current.topicId()
    var cursor = current
    var gap = false
    var rootId = current.bilibiliRootCommentId()
    while (true) {
        val id = cursor.identity.contentId
        known[id] = cursor
        chain.add(id)
        val next = cursor.replyTarget()?.contentId ?: break
        val parent = next.takeIf { it !in known && known.size <= 512 }?.let(::find)
        if (parent == null || !parent.hasDiscussion()) {
            gap = true
            break
        }
        val scope = parent.topicId()
        val root = parent.bilibiliRootCommentId()
        if ((owner != null && scope != null && owner != scope) ||
            (rootId != null && root != null && rootId != root)) {
            gap = true
            break
        }
        owner = owner ?: scope
        rootId = rootId ?: root
        cursor = parent
    }
    val topicId = owner
    val topic = topicId?.let(::find)?.takeIf {
        it.topicId() == topicId && it.replyTarget() == null && it.hasDiscussion()
    }
    if (topic != null) known[topic.identity.contentId] = topic
    if (topicId != null) {
        val candidates = membersOf(topicId).filter { it.platform == platform && it.hasDiscussion() }
        val peers = if (x) candidates.groupBy { it.identity }.values.mapNotNull(::resolveDiscussionStatus) else candidates
        for (item in peers) {
            val id = item.identity.contentId
            val belongs = if (x) item.xConversationId() == topicId else item.recordType == "comment" && item.topicId() == topicId
            if (belongs) known.putIfAbsent(id, item)
        }
    }
    if (x) {
        // Current Android X captures may only carry a parent key. Walk the
        // reverse index across both roles and stop at already-visited statuses.
        var frontier: Set<String> = known.keys.toSet()
        while (frontier.isNotEmpty()) {
            val next = linkedSetOf<String>()
            for (child in commentsOf(frontier)) {
                if (child.platform != platform || !child.hasDiscussion() || child.replyTarget()?.contentId !in frontier) continue
                val scope = child.xConversationId()
                if (scope != null && topicId != scope) continue
                val id = child.identity.contentId
                if (known.putIfAbsent(id, child) == null) next.add(id)
            }
            frontier = next
        }
    }
    val parents = known.mapValues { (_, row) ->
        val direct = row.replyTarget()?.contentId
        val root = row.bilibiliRootCommentId()
        val parent = known[direct]
        when {
            parent != null && root != null && parent.bilibiliRootCommentId()?.let { it != root } == true -> null
            parent != null -> direct
            x || row.recordType != "comment" -> null
            root in known -> root
            else -> topic?.identity?.contentId
        }
    }
    val replies = DiscussionReplies(parents)
    val nodes = HashMap<String, DiscussionNode>()
    fun node(id: String): DiscussionNode = nodes.getOrPut(id) {
        val item = known[id] ?: return@getOrPut DiscussionNode(id, RelatedTargetState.MISSING)
        DiscussionNode(
            id, RelatedTargetState.RECORDED, record = item, author = item.authorName, authorId = item.authorId,
            excerpt = item.bodyPlainText().take(220), published = item.publishTime, captured = item.captureTime,
            votes = item.discussionVotes(), replies = replies.count(id)
        )
    }
    val branch = if (x) chain.last() else rootId ?: chain.lastOrNull { it != topicId } ?: selected
    val items = known.keys.filter { id -> x || id != topicId && (parents[id] == null || parents[id] == topicId) }
        .map(::node)
    val ancestors = chain.drop(1).filterNot { it == topicId || it == branch }.take(64).asReversed()
    return LocalDiscussion(
        overview = DiscussionPage(
            topicId = topicId, title = topic?.title.orEmpty().ifBlank { topic?.bodyPlainText()?.take(90).orEmpty() },
            topic = topic?.let { node(it.identity.contentId) }, target = node(selected), branch = node(branch),
            ancestors = immutableList(ancestors.map(::node)), items = immutableList(items),
            partial = gap || topic == null || chain.last() != topicId, total = items.size
        ),
        replies = replies.descendants(selected).map(::node), references = emptyList(), backlinks = emptyList()
    )
}
