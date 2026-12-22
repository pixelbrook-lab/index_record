package com.melonhu.indexrecord.data.model

internal enum class DiscussionView(val wire: String) {
    MEMBERS("members"), REPLIES("replies"), REFERENCES("references"), BACKLINKS("backlinks")
}

internal enum class DiscussionOrder(val wire: String) {
    ORIGINAL("default"), LATEST("publish_desc"), CAPTURED("capture_desc"), VOTES("votes")
}

/** Keep the directory and reply filters reachable even for illustrated questions. */
internal fun shouldFoldDescription(body: String): Boolean =
    body.length > 90 || body.count { it == '\n' } > 2 || body.contains("<img", ignoreCase = true) ||
        body.contains("<figure", ignoreCase = true) || body.contains("![") ||
        body.contains("<video", ignoreCase = true)

internal data class DiscussionFilter(
    val view: DiscussionView = DiscussionView.MEMBERS,
    val order: DiscussionOrder = DiscussionOrder.ORIGINAL,
    val query: String = "",
    val authorId: String = "",
    val sinceMillis: Long? = null
) {
    // Chinese input methods may emit a full-width number sign. Only parse
    // a complete floor token, leaving the original query intact for text search.
    val floor: Int? get() = query.trim().takeIf { it.startsWith('#') || it.startsWith('＃') }
        ?.drop(1)?.toIntOrNull()?.takeIf { it >= 0 }
}

/** A directory entry may represent a NAS preview, a feed excerpt or a missing quote.
 * Only [record] represents a complete record already available to the reader. */
internal data class DiscussionNode(
    val id: String,
    val state: RelatedTargetState,
    val record: DetailRecord? = null,
    val author: String = "",
    val authorId: String = "",
    val excerpt: String = "",
    val published: Long = 0,
    val captured: Long = 0,
    val floor: Long? = null,
    val votes: Long? = null,
    val replies: Int? = null,
    val references: List<String> = emptyList(),
    val backlinks: Int = 0
) {
    val canOpen: Boolean get() = state == RelatedTargetState.RECORDED
}

/** A topic is a projection, not an ObjectBox row. Its original page may never have been seen. */
internal data class DiscussionPage(
    val topicId: String?,
    val title: String,
    val topic: DiscussionNode?,
    val description: String = "",
    val target: DiscussionNode? = null,
    val branch: DiscussionNode? = null,
    val ancestors: List<DiscussionNode> = emptyList(),
    val items: List<DiscussionNode> = emptyList(),
    val tags: List<String> = emptyList(),
    val partial: Boolean = false,
    val nextPage: Int? = null,
    val total: Int = 0,
    val previousPage: Int? = null
)
