package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.TiebaMetadata
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.discussionReferences
import com.melonhu.indexrecord.data.model.discussionVotes
import com.melonhu.indexrecord.data.model.floorNumber
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.replyTarget
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.model.zhihuContextHints

internal class LocalDiscussion(
    val overview: DiscussionPage,
    replies: List<DiscussionNode>,
    references: List<DiscussionNode>,
    backlinks: List<DiscussionNode>
) {
    private val lists = mapOf(
        DiscussionView.MEMBERS to overview.items, DiscussionView.REPLIES to immutableList(replies),
        DiscussionView.REFERENCES to immutableList(references), DiscussionView.BACKLINKS to immutableList(backlinks)
    )

    fun page(view: DiscussionView): DiscussionPage {
        val items = lists.getValue(view)
        return overview.copy(items = items, total = items.size)
    }
}

private class Lineage(
    val chain: List<DetailRecord>,
    val incomplete: Boolean,
    val topic: String?
)

/** Follow the direct parent chain, stopping at the first owner. A hint can identify
 * the missing branch's owner but must never fill an unknown gap in the reply path. */
private fun lineage(seed: DetailRecord, find: (String) -> DetailRecord?): Lineage {
    val chain = arrayListOf(seed)
    val seen = hashSetOf(seed.platformId)
    var cursor = seed
    var partial = false
    while (cursor.recordType == "comment") {
        val next = cursor.replyTarget()?.contentId
        val parent = next?.takeIf { seen.add(it) && seen.size <= 64 }?.let(find)
        if (parent == null) {
            partial = true
            break
        }
        if (seed.topicId() != null && parent.topicId() != null && seed.topicId() != parent.topicId()) {
            partial = true
            break
        }
        chain.add(parent)
        cursor = parent
    }
    if (partial && seed.platform == "zhihu") {
        val candidates = chain.flatMap { it.zhihuContextHints() }.mapNotNull { hint ->
            var candidate = find(hint) ?: return@mapNotNull null
            val visited = hashSetOf<String>()
            while (candidate.recordType == "comment") {
                if (visited.size >= 64 || !visited.add(candidate.platformId)) return@mapNotNull null
                val id = candidate.replyTarget()?.contentId ?: return@mapNotNull null
                candidate = find(id) ?: return@mapNotNull null
            }
            candidate.takeIf { it.recordType == "answer" || it.recordType == "question" }
        }.distinctBy { it.platformId }
        candidates.singleOrNull()?.let(chain::add)
    }
    val topic = chain.firstNotNullOfOrNull { it.topicId() }
        ?: cursor.replyTarget()?.contentId?.takeIf {
            seed.platform == "zhihu" && it.matches(Regex("zhihu_question_[1-9][0-9]*"))
        }
    return Lineage(chain, partial, topic)
}

private fun ZhihuAnswerRef.summary() = DiscussionNode(
    "zhihu_answer_$id", RelatedTargetState.REFERENCE_ONLY,
    author = authorName, authorId = authorId, excerpt = bodyPlainText(excerpt, excerptFormat).take(220),
    published = maxOf(createdTimeSec, updatedTimeSec) * 1000L, votes = voteupCount
)

/** All supplied data comes from one read transaction. Actual membership wins over
 * snippets. A reference is never promoted to a stored record or a reply edge. */
internal fun assembleLocalDiscussion(
    seed: DetailRecord,
    lookup: (String) -> DetailRecord?,
    membersOf: (String) -> List<DetailRecord>,
    commentsOf: (Set<String>) -> List<DetailRecord>
): LocalDiscussion {
    if (seed.platform == "twitter" || seed.platform == "bilibili") {
        return assembleSocialDiscussion(seed, lookup, membersOf, commentsOf)
    }
    val fetched = hashMapOf<String, DetailRecord?>()
    val find: (String) -> DetailRecord? = { id ->
        if (!fetched.containsKey(id)) fetched[id] = lookup(id)?.takeIf {
            it.platform == seed.platform && it.platformId == id
        }
        fetched[id]
    }
    val current = find(seed.platformId) ?: seed
    val trace = lineage(current, find)
    val topicId = trace.topic
    val topic = if (topicId == current.platformId) current else topicId?.let(find)
    val branch = when (seed.platform) {
        "stage1st", "nga" -> topic
        else -> trace.chain.last()
    }
    val question = topic?.takeIf { it.platform == "zhihu" && it.recordType == "question" }
        ?.let { item -> assembleQuestionDetailSnapshot(item) { find(it.contentId) } }
    val members = LinkedHashMap<String, DetailRecord>()
    fun addMember(item: DetailRecord) {
        if (item.platform == seed.platform && item.platformId != topicId && item.topicId() == topicId &&
            topicId != null && when (seed.platform) {
                "zhihu" -> item.recordType == "answer"
                "tieba" -> item.recordType == "floor"
                else -> item.recordType == "comment"
            }) members[item.platformId] = item
    }
    if (topicId != null) membersOf(topicId).forEach(::addMember)
    trace.chain.forEach(::addMember)
    // A stored answer without any parent is still supported by the question's own feed.
    question?.existingAnswers?.values?.forEach {
        if (it.recordType == "answer" && it.topicId() == null && it.parentId.isBlank()) members[it.platformId] = it
    }

    val known = LinkedHashMap(members)
    if (topic != null) known[topic.platformId] = topic
    trace.chain.forEach { known[it.platformId] = it }

    // Collect by explicit reply edges only. A floor number or a user id is not a reply id.
    if (seed.platform == "zhihu" || seed.platform == "tieba") {
        var frontier: Set<String> = known.keys.toSet()
        while (frontier.isNotEmpty()) {
            val next = linkedSetOf<String>()
            for (child in commentsOf(frontier)) {
                if (child.platform != seed.platform || child.recordType != "comment" ||
                    child.platformId.isBlank() || child.replyTarget()?.contentId !in frontier ||
                    (child.topicId() != null && child.topicId() != topicId)) continue
                if (known.putIfAbsent(child.platformId, child) == null) next.add(child.platformId)
            }
            frontier = next
        }
    }

    val replies = DiscussionReplies(known.mapValues { (_, row) ->
        row.takeIf { it.recordType == "comment" }?.replyTarget()?.contentId
    })
    val references = known.mapValues { it.value.discussionReferences() }
    val backlinks = references.flatMap { (source, ids) -> ids.map { it to source } }
        .groupBy({ it.first }, { it.second })

    val nodes = HashMap<String, DiscussionNode>()
    fun node(item: DetailRecord): DiscussionNode = nodes.getOrPut(item.platformId) {
        val id = item.platformId
        DiscussionNode(
            id, RelatedTargetState.RECORDED, record = item, author = item.authorName,
            authorId = item.authorId, excerpt = item.bodyPlainText().take(220),
            published = item.publishTime, captured = item.captureTime, floor = item.floorNumber(),
            votes = item.discussionVotes(),
            replies = replies.count(id),
            references = immutableList(references[id].orEmpty()), backlinks = backlinks[id].orEmpty().size
        )
    }
    val summaries = question?.answerRefs.orEmpty().filterNot {
        val id = "zhihu_answer_${it.id}"
        members.containsKey(id) || find(id) != null
    }
        .map { it.summary() }
    val entries = members.values.map(::node) + summaries
    val branchNode = branch?.let(::node)
    val ancestors = trace.chain.drop(1).filterNot { it == branch || it == topic }.asReversed().map(::node)
    return LocalDiscussion(
        overview = DiscussionPage(
            topicId, topic?.title?.takeIf { it.isNotBlank() } ?: members.values.asSequence()
                .filter { it.recordType == "answer" && it.title.isNotBlank() }
                .maxByOrNull { it.captureTime }?.title ?: branch?.title.orEmpty().ifBlank {
                    if (current.platform == "tieba") TiebaMetadata(current.extraMetadata).threadTitle else ""
                }, topic?.let(::node),
            description = question?.excerpt?.let { bodyPlainText(it, RecordBodyFormat.HTML) }.orEmpty(),
            target = node(current), branch = branchNode, ancestors = immutableList(ancestors),
            items = immutableList(entries), partial = trace.incomplete, total = entries.size,
            tags = immutableList(question?.topics.orEmpty().map { it.name })
        ),
        replies = replies.descendants(current.platformId).mapNotNull { known[it]?.let(::node) },
        references = references[current.platformId].orEmpty().map { id ->
            known[id]?.let(::node) ?: DiscussionNode(id, RelatedTargetState.MISSING)
        },
        backlinks = backlinks[current.platformId].orEmpty().mapNotNull { known[it]?.let(::node) }
    )
}

/** Accumulate reply counts once per directory. Cyclic residue stays unknown. */
internal class DiscussionReplies(parents: Map<String, String?>) {
    private val children = parents.keys.groupBy { parents[it] }
    private val remaining = parents.keys.associateWithTo(HashMap()) { children[it].orEmpty().size }
    private val counts = HashMap<String, Int>()

    init {
        val leaves = java.util.ArrayDeque(remaining.filterValues { it == 0 }.keys)
        while (leaves.isNotEmpty()) {
            val child = leaves.removeFirst()
            val parent = parents[child] ?: continue
            val pending = remaining[parent] ?: continue
            counts[parent] = (counts[parent] ?: 0) + (counts[child] ?: 0) + 1
            remaining[parent] = pending - 1
            if (pending == 1) leaves.addLast(parent)
        }
    }

    fun count(id: String): Int? = if (remaining[id] == 0) counts[id] ?: 0 else null

    fun descendants(id: String): List<String> {
        val seen = linkedSetOf(id)
        val queue = java.util.ArrayDeque<String>().apply { addLast(id) }
        val result = arrayListOf<String>()
        while (queue.isNotEmpty()) {
            for (child in children[queue.removeFirst()].orEmpty()) {
                if (seen.add(child)) {
                    queue.addLast(child)
                    result.add(child)
                }
            }
        }
        return result
    }
}
