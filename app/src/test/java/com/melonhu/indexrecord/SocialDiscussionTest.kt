package com.melonhu.indexrecord

import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.data.repository.*
import com.melonhu.indexrecord.nas.discussionUrl
import com.melonhu.indexrecord.nas.parseDiscussionPage
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic local ObjectBox rows and NAS responses. No running client or signed-in app required. */
class SocialDiscussionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun row(key: String, parent: String = "", extra: String = "{}", at: Long = 1, author: String = "alice") =
        DetailRecord(
            platform = key.substringBefore('_'), recordType = key.split('_')[1], platformId = key,
            parentId = parent, extraMetadata = extra, captureTime = at, publishTime = at,
            authorId = author, authorName = author, content = "归档 $key"
        )

    private val video = row("bilibili_video_12")
    private val top = row("bilibili_comment_1_12_11", video.platformId, """{"parent":0,"root":"0"}""", at = 2)
    private val mid = row("bilibili_comment_1_12_12", top.platformId, """{"parent":11,"root":11}""", at = 3)
    private val nested = row("bilibili_comment_1_12_13", mid.platformId, """{"parent":"12","root":"11","like":5}""", at = 4)
    private val root = row("twitter_tweet_10", extra = """{"conversation_id":"10"}""")
    private val a = row("twitter_comment_11", root.platformId, """{"conversation_id":"10"}""", at = 2)
    private val alternate = row("twitter_tweet_11", at = 3)
    private val b = row("twitter_comment_12", "twitter_tweet_11", at = 4, author = "bob")

    private fun assemble(seed: DetailRecord, vararg others: DetailRecord): LocalDiscussion {
        val rows = listOf(seed, *others)
        return assembleLocalDiscussion(seed, { key -> rows.find { it.platformId == key } }, { rows },
            { ids -> rows.filter { it.replyTarget()?.contentId in ids } })
    }

    @Test fun scopedRpidDoesNotBecomeTheDirectParent() {
        assertTrue(nested.hasDiscussion())
        assertEquals(video.platformId, nested.topicId())
        assertEquals(top.platformId, nested.bilibiliRootCommentId())
        assertEquals(mid.identity, nested.replyTarget())
        assertEquals("https://www.bilibili.com/video/av12", resolveRecordSourceLink(nested)?.url)
        assertNull(nested.copy(parentId = "bilibili_comment_11_12_11").replyTarget())
        assertNull(nested.copy(extraMetadata = """{"topic_type":17,"topic_id":"12"}""").topicId())
        val noVideo = assemble(nested).overview
        assertNull(noVideo.topic)
        assertEquals(top.platformId, noVideo.branch?.id)
        assertFalse(noVideo.branch!!.canOpen)
        assertTrue(noVideo.partial)
        val orphan = assemble(nested, top, video).overview
        assertEquals(video.platformId, orphan.topic?.id)
        assertEquals(top.platformId, orphan.branch?.id)
        assertEquals(mid.platformId, orphan.target?.record?.parentId)
        assertTrue(orphan.partial)
        val complete = assemble(nested, top, mid, video).overview
        assertEquals(top.platformId, complete.items.single().id)
        assertEquals(2, complete.items.single().replies)
        assertEquals(mid.platformId, complete.ancestors.single().id)
        assertEquals(5L, complete.target?.votes)
        assertFalse(complete.partial)
    }

    @Test fun objectBoxSeparatesVideoAndOpusTypesAndOrphanReplies() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val other = row("bilibili_opus_11_12", extra = """{"opus_id":99}""")
            val reply = row("bilibili_comment_11_12_11", other.platformId)
            val unrelated = row("bilibili_comment_17_12_11", other.platformId)
            val box = store.boxFor(UniversalRecord::class.java)
            box.put(listOf(video, top, mid, nested, other, reply, unrelated).map { it.toEntity() })
            val repo = DiscussionRepository(store)
            val path = repo.observe(top).first().getOrThrow()
            assertEquals(setOf(mid.platformId, nested.platformId), path.page(DiscussionView.REPLIES).items.map { it.id }.toSet())
            assertEquals(top.platformId, path.overview.items.single().id)
            assertEquals(reply.platformId, repo.observe(other).first().getOrThrow().overview.items.single().id)
            assertFalse(row("bilibili_opus_12").hasDiscussion())
            assertEquals(7L, box.count())
        }
    }

    @Test fun duplicateStatusUsesNewerBodyWithEarlierRelationship() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val quoted = row("twitter_tweet_15", extra = """{"quoted_status_id":"twitter_tweet_10"}""", at = 5)
            val other = row("twitter_tweet_16", extra = """{"conversation_id":"100"}""", at = 6)
            val box = store.boxFor(UniversalRecord::class.java)
            box.put(listOf(root, a, alternate, b, quoted, other).map { it.toEntity() })
            val repo = DiscussionRepository(store)
            val snapshot = repo.observe(b).first().getOrThrow().overview
            assertEquals(root.identity.contentId, snapshot.topicId)
            assertEquals(root.identity.contentId, snapshot.branch?.id)
            assertEquals(a.identity.contentId, snapshot.ancestors.single().id)
            assertEquals(alternate.content, snapshot.ancestors.single().record?.content)
            assertEquals(a.parentId, snapshot.ancestors.single().record?.parentId)
            assertFalse(snapshot.partial)
            assertEquals(3, snapshot.items.size)
            assertEquals(2, snapshot.items.single { it.id == root.identity.contentId }.replies)
            val filtered = mergeDiscussion(snapshot, null, DiscussionFilter(authorId = "alice"))
            assertEquals(listOf(root.identity.contentId, a.identity.contentId), filtered.items.map { it.id })
            val newer = mergeDiscussion(snapshot, null, DiscussionFilter(sinceMillis = 3))
            assertEquals(b.identity.contentId, newer.items.single().id)
            val nestedOnly = repo.observe(alternate).first().getOrThrow().page(DiscussionView.REPLIES)
            assertEquals(b.identity.contentId, nestedOnly.items.single().id)
            assertEquals(6L, box.count())
        }
    }

    @Test fun onlyExplicitChainsJoinMissingOrDisconnectedStatuses() {
        val linked = row("twitter_comment_17", "twitter_comment_16", """{"conversation_id":"10"}""", at = 17)
        val stranger = row("twitter_comment_18", "twitter_comment_19", at = 18)
        val quote = row("twitter_tweet_21", extra = """{"quoted_status_id":"twitter_tweet_10"}""")
        val page = assemble(linked, a, stranger, quote).overview
        assertTrue(page.partial)
        assertNull(page.topic)
        assertEquals(root.identity.contentId, page.topicId)
        assertEquals(setOf(a.identity.contentId, linked.identity.contentId), page.items.map { it.id }.toSet())
        assertTrue(assemble(linked, root).overview.partial)
        assertTrue(assemble(root, linked, quote).page(DiscussionView.REPLIES).items.isEmpty())
        val bridge = row("twitter_tweet_16", extra = """{"in_reply_to_status_id":"10"}""")
        assertEquals(root.identity, bridge.replyTarget())
        val restored = assemble(linked, bridge, root).overview
        assertEquals(bridge.identity.contentId, restored.ancestors.single().id)
        assertFalse(restored.partial)
        val cycle = assemble(stranger, row("twitter_comment_19", stranger.platformId)).overview
        assertTrue(cycle.partial)
        assertNull(cycle.topicId)
    }

    @Test fun serverCanLocateCurrentStatusWithoutSkippingEarlierPages() {
        val id = b.identity
        val filter = DiscussionFilter(query = "#13", authorId = "author+1", sinceMillis = 99)
        val url = discussionUrl("https://example.org", id, filter, 0, locate = true)
        assertEquals(id.contentId, url.queryParameter("locate"))
        assertEquals("99", url.queryParameter("sinceMillis"))
        assertNull(url.queryParameter("floor"))
        assertEquals("#13", url.queryParameter("query"))
        val status = """{"platform":"twitter","platformId":"twitter_status_12","state":"stored",
            "record":{"platform":"twitter","platformId":"twitter_comment_12"},"captureTime":101}"""
        val json = """{"topic":{"platform":"twitter","platformId":"twitter_status_10",
            "record":{"platform":"twitter","platformId":"twitter_tweet_10"}},
            "page":2,"size":1,"total":4,"targetIndex":2,"target":$status,"items":[$status]}"""
        val page = parseDiscussionPage(json, id, 0, locate = true)
        assertEquals(id.contentId, page.target?.id)
        assertEquals(1, page.previousPage)
        assertEquals(3, page.nextPage)
        assertThrows(IllegalArgumentException::class.java) { parseDiscussionPage(json, id, 0) }
        assertThrows(IllegalArgumentException::class.java) {
            parseDiscussionPage(json.replace("twitter_comment_12", "twitter_comment_99"), id, 0, true)
        }
        val left = page.copy(previousPage = 0, nextPage = 2, items = listOf(page.items.single().copy(id = "twitter_status_11")))
        val more = appendDiscussionPage(page, left, before = true)
        assertEquals(0, more.previousPage)
        assertEquals(3, more.nextPage)
        assertEquals(listOf(a.identity.contentId, b.identity.contentId), more.items.map { it.id })
        val right = page.copy(previousPage = 2, nextPage = null, items = listOf(page.items.single().copy(id = "twitter_status_13")))
        val end = appendDiscussionPage(more, right)
        assertNull(end.nextPage)
        assertEquals(0, end.previousPage)
        assertEquals(3, end.items.size)
    }

    @Test fun nasReplyRoleResolvesAnUnscopedLocalTweetButCannotReplaceExplicitEvidence() {
        val local = assemble(alternate).overview
        val remote = assemble(a, root).overview
        val merged = mergeDiscussion(local, remote, DiscussionFilter())
        assertEquals(root.identity.contentId, merged.topicId)
        assertEquals(root.identity.contentId, merged.topic?.id)
        assertEquals(root.identity.contentId, merged.branch?.id)
        assertEquals(alternate.content, merged.target?.record?.content)
        val explicitRoot = assemble(alternate.copy(extraMetadata = """{"conversation_id":"11"}""")).overview
        assertThrows(IllegalArgumentException::class.java) {
            mergeDiscussion(explicitRoot, remote, DiscussionFilter())
        }
        assertThrows(IllegalArgumentException::class.java) {
            mergeDiscussion(local, assemble(b, a, root).overview, DiscussionFilter())
        }
    }

    @Test fun nonStoredSummariesAreNeverNewCaptures() {
        val summary = DiscussionNode("zhihu_answer_2", RelatedTargetState.REFERENCE_ONLY, published = 300, captured = 300)
        val older = DiscussionNode("zhihu_answer_3", RelatedTargetState.RECORDED, captured = 100)
        val latest = DiscussionNode("zhihu_answer_4", RelatedTargetState.RECORDED, captured = 101)
        val page = DiscussionPage("zhihu_question_1", "归档", null, items = listOf(summary, older))
        val merged = mergeDiscussion(page, page.copy(items = listOf(latest)), DiscussionFilter(sinceMillis = 100))
        assertEquals(latest, merged.items.single())
    }
}
