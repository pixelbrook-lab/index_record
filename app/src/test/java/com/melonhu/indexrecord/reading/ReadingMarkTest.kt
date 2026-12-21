package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.nas.NasArchiveBinding
import com.melonhu.indexrecord.nas.NasArchiveIdentity
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.viewmodel.DetailNavigationViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReadingMarkTest {
    @get:Rule val tmp = TemporaryFolder()
    private val record = UniversalRecord(platform = "stage1st", recordType = "comment",
        platformId = "stage1st_comment_123_5", extraMetadata = """{"floor":32}""", captureTime = 90)
    private val mark = ReadingMark.opened("one", record, null, 150, true)!!

    @Test fun readingTargetPreservesWireRoleAndFloor() {
        assertEquals("stage1st_post_123", mark.key.identity.contentId)
        assertEquals(record.identity, mark.target)
        assertEquals(32L, mark.floor)
        assertEquals(90L, mark.seenThrough)
        assertEquals(150L, mark.openedAt)
        assertTrue(mark.dirty)
        assertEquals(mark.copy(title = "", dirty = false), ReadingMark.parse("one", mark.payload()))
        assertTrue(mark.payload().keySet().none { it in setOf("title", "author", "content", "dirty") })
    }

    @Test fun stableTopicsAreNeverInferredFromTitles() {
        val z = UniversalRecord(platform = "zhihu", recordType = "answer",
            platformId = "zhihu_answer_12", title = "zhihu_question_5", parentId = "")
        assertNull(ReadingMark.opened("one", z, null, 100, true))
        val answer = z.copy(parentId = "zhihu_question_5")
        val reply = z.copy(recordType = "comment", platformId = "zhihu_comment_93", parentId = z.platformId)
        val child = ReadingMark.opened("one", reply, answer, 101, true)!!
        assertEquals("zhihu_question_5", child.key.identity.contentId)
        assertEquals("zhihu_comment_93", child.platformId)
        assertTrue(child.payload().get("floor").isJsonNull)
        assertNull(ReadingMark.opened("one", reply, record, 102, true))
        assertNull(ReadingMark.opened("one", reply, null, 103, true, "stage1st_post_123"))
        assertFalse(ReadingMark.opened(DEVICE_SHELF, answer, null, 102, true)!!.dirty)
    }

    @Test fun theSameNumericIdInDifferentForumsIsIsolated() {
        val nga = record.copy(platform = "nga", platformId = "nga_comment_88", parentId = "nga_post_123",
            extraMetadata = """{"lou":9}""")
        val tieba = record.copy(platform = "tieba", recordType = "floor", platformId = "tieba_floor_88",
            parentId = "tieba_thread_123")
        val a = ReadingMark.opened("one", nga, null, 100, true)!!
        val b = ReadingMark.opened("one", tieba, null, 200, true)!!
        assertEquals(9L, a.floor)
        assertEquals("tieba_thread_123", b.key.identity.contentId)
        assertEquals(3, setOf(a.key, b.key, mark.key).size)
        assertNull(ReadingMark.parse("one", mark.payload().apply { addProperty("platform", "tieba") }))
        assertNull(ReadingMark.parse("one", mark.payload().apply { addProperty("platformId", "nga_comment_88") }))
        assertNull(ReadingMark.parse("one", mark.payload().apply { addProperty("seenThrough", -1) }))
    }

    @Test fun canonicalXTopicAndTypedBilibiliIdsKeepTheActualTarget() {
        val tweet = record.copy(platform = "twitter", platformId = "twitter_comment_77")
        val a = ReadingMark.opened("one", tweet, null, 100, true, "twitter_tweet_12")!!
        assertEquals("twitter_status_12", a.key.identity.contentId)
        val standalone = tweet.copy(platformId = "twitter_tweet_77", recordType = "tweet")
        assertEquals("twitter_status_12", standalone.readingTopic("twitter_status_12"))
        assertEquals("twitter_comment_77", a.payload().get("platformId").asString)
        assertEquals(RecordIdentity.of("twitter", "twitter_tweet_77"), a.target)
        assertEquals(ReadingMark.key("one", "twitter", "twitter_comment_12"), a.key)
        val video = ReadingMark.key("one", "bilibili", "bilibili_video_123")!!
        val opus = ReadingMark.key("one", "bilibili", "bilibili_opus_17_123")!!
        assertNotEquals(video, opus)
        assertNull(ReadingMark.key("one", "bilibili", "bilibili_opus_123"))
    }

    @Test fun directoryDoesNotMoveProgressBackToTheFirstFloor() {
        val main = mark.copy(platformId = "stage1st_post_123", floor = 1, openedAt = 200)
        assertEquals(mark, mergeReadingMark(mark, main, local = true))
        assertEquals(mark.copy(dirty = false), mergeReadingMark(main, mark.copy(dirty = false), local = false))
        val earlier = mark.copy(floor = 2, platformId = "stage1st_comment_123_11", openedAt = 201, seenThrough = 70)
        assertEquals(earlier.copy(seenThrough = 90), mergeReadingMark(mark, earlier, local = true))
    }

    @Test fun resolvedDiscussionEntryCarriesItsTopicAndConsolidatesXRoles() {
        val nav = DetailNavigationViewModel()
        val x = record.copy(platform = "twitter", platformId = "twitter_tweet_77", recordType = "tweet")
        nav.push(x)
        nav.pushDiscussion(x, DiscussionView.MEMBERS)
        val directory = nav.entries.last()
        directory.readingTopic = "twitter_status_33"
        nav.openFromDirectory(directory, x.copy(platformId = "twitter_comment_77", recordType = "comment"))
        assertEquals(1, nav.entries.size)
        nav.pushDiscussion(x, DiscussionView.MEMBERS)
        val next = nav.entries.last()
        next.readingTopic = "twitter_status_33"
        nav.openFromDirectory(next, x.copy(platformId = "twitter_comment_88", recordType = "comment"))
        assertEquals("twitter_status_33", nav.entries.last().readingTopic)
        nav.pop()
        nav.openFromDirectory(directory, x.copy(platformId = "twitter_comment_99"))
        assertSame(next, nav.entries.last())
    }

    @Test fun offlineBindingNeverAuthorizesAnUncheckedServer() {
        val anchor = File(tmp.root, "anchor.json")
        val cfg = NasConfigSnapshot(true, "https://nas.example", bearerToken = "test")
        val id = NasArchiveIdentity("9552e3e4-cb04-4f24-b253-80de49228808", 9, 15, 0)
        NasArchiveBinding(anchor).observe(cfg, id, 0, 0)
        val restarted = NasArchiveBinding(anchor)
        assertEquals(id.id, restarted.offlineId())
        assertNull(restarted.readId(cfg))
        val other = id.copy(id = "30f9ede3-2e1b-4513-9adb-cc8873e77e4c")
        restarted.observe(cfg, other, 0, 0)
        assertEquals(id.id, restarted.offlineId())
        assertNull(restarted.readId(cfg))
    }

    @Test fun changingAnArchiveCannotRebindAnOpenDetailOrRevealOldPins() {
        val nav = DetailNavigationViewModel()
        nav.push(record)
        val entry = nav.entries.single()
        entry.attachReadingArchive("first")
        entry.attachReadingArchive("second")
        assertEquals("first", entry.readingArchive)
        val shelf = ShelfAccess("second", true)
        assertFalse(shelf.canReadCopy("first"))
        assertTrue(shelf.canReadCopy("second"))
        assertTrue(shelf.canReadCopy(DEVICE_SHELF))
        assertFalse(ShelfAccess().canReadCopy(DEVICE_SHELF))
    }

    @Test fun pathsAreSameOriginAndValuesAreEncodedOnce() {
        val base = "https://nas.example/proxy/"
        val u = NasReadingTransport.url(base, "progress/recent", mapOf("filter" to "A & B/中文"))
        assertEquals("nas.example", u.host)
        assertEquals("/proxy/api/v1/library/progress/recent", u.encodedPath)
        assertEquals("A & B/中文", u.queryParameter("filter"))
        assertEquals("/proxy/api/v1/custom/test",
            NasReadingTransport.url(base, "/api/v1/custom/test", emptyMap()).encodedPath)
        for (name in listOf("https://other.example", "../x", "//nas", "progress/%2F..", "tag?x=y")) {
            assertTrue(runCatching { NasReadingTransport.url(base, name, emptyMap()) }.isFailure)
        }
    }
}
