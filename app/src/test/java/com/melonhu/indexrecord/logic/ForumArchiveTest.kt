package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.parser.stage1st.Stage1stParser
import org.junit.Assert.*
import org.junit.Test

class ForumArchiveTest {
    private val rows = MemoryRecordRepository()
    private val history = mutableListOf<RecordSnapshot>()
    private val repo = object : RecordRepository by rows {
        override val history = object : RecordSnapshotStorage {
            override fun contains(key: String) = this@ForumArchiveTest.history.any { it.key == key }
            override fun hasIdentity(identity: RecordIdentity) = this@ForumArchiveTest.history.any {
                it.identityId == identity.contentId && it.platform == identity.platform
            }
            override fun append(snapshot: RecordSnapshot) { this@ForumArchiveTest.history.add(snapshot) }
        }
    }
    private val writer = RecordPersistence(repo)
    private val body = """<p>安装说明</p><img src="https://image.example.org/old.jpg">"""
    private val banner = "提示: <em>作者被禁止或删除 内容自动屏蔽</em>"
    private fun observed(time: Long, text: String, pid: Long = 500L, number: Int = 20, deleted: Boolean = false): UniversalRecord {
        val item = JsonObject().apply {
            addProperty("number", number); addProperty("pid", pid)
            addProperty("first", false); addProperty("message", text)
            addProperty("author", "原作者"); addProperty("deleted", deleted)
        }
        val url = "https://bbs.saraba1st.com/2b/api/mobile/index.php?module=viewthread&tid=456&page=1"
        val raw = RawData(timestamp = time, hostApp = "me.ykrank.s1next", url = url,
            json = """{"thread":{"tid":"456","subject":"安装"},"postlist":[$item]}""")
        return Stage1stParser.parse(raw, url.substringBefore('?')).single()
    }

    private fun current() = checkNotNull(rows.find("stage1st_comment_456_500"))

    @Test fun laterPageNeverReplacesAnOmittedFloorOrItsIdentity() {
        writer.persist(observed(100, body))
        writer.persist(observed(200, "后来回复", 701, number = 20))
        writer.persist(observed(300, "后来回复", 701, number = 1))
        assertEquals(body, current().content)
        assertEquals(setOf("stage1st_comment_456_500", "stage1st_comment_456_701"), rows.rows.keys)
        assertEquals(1L, rows.find("stage1st_comment_456_701")!!.floorNumber())
        assertEquals(3, history.size)
        assertNull(current().archiveNotice())
    }

    @Test fun structuredStatusRetainsLastReadableDisplayAndUnmodifiedCaptures() {
        writer.persist(observed(100, body))
        writer.persist(observed(300, banner))
        assertEquals(body, current().content)
        assertEquals(ArchiveNotice(ArchiveVisibility.UNAVAILABLE, 100), current().archiveNotice())
        assertEquals(300, current().captureTime)
        assertEquals(100, current().publishTime)
        assertEquals(banner, history.last().toRecord().content)
        writer.persist(observed(400, "该内容已删除", deleted = true))
        assertEquals(ArchiveNotice(ArchiveVisibility.DELETED, 100), current().archiveNotice())
        assertEquals(body, current().content)
        assertEquals("该内容已删除", history.last().toRecord().content)
        writer.persist(observed(500, "短"))
        assertEquals("短", current().content)
        assertNull(current().archiveNotice())
        assertEquals(body, history.first().toRecord().content)
        assertEquals(4, history.size)
    }

    @Test fun lateDeliveryCanFillHistoryWithoutRevertingVisibilityOrNewerEdits() {
        writer.persist(observed(300, banner))
        assertTrue(current().content.isBlank())
        writer.persist(observed(200, "中间版本"))
        writer.persist(observed(100, body))
        assertEquals("中间版本", current().content)
        assertEquals(ArchiveNotice(ArchiveVisibility.UNAVAILABLE, 200), current().archiveNotice())
        writer.persist(observed(400, "新版"))
        writer.persist(observed(350, banner))
        assertEquals("新版", current().content)
        assertEquals(400L, current().captureTime)
        assertNull(current().archiveNotice())
        assertEquals(5, history.size)
    }

    @Test fun literalUserWordingAndQuotedDeletionNoticeAreNormalPosts() {
        writer.persist(observed(100, body))
        writer.persist(observed(200, "该内容已删除"))
        assertEquals("该内容已删除", current().content)
        writer.persist(observed(300, "<blockquote>$banner</blockquote>评论"))
        assertNull(current().archiveNotice())
        assertTrue(current().content.endsWith("评论"))
    }

    @Test fun zipMergeOfTombstoneAndLateBodyIsOrderIndependent() {
        for (platform in listOf("stage1st", "nga", "tieba")) {
            val from = observed(100, body).copy(platform = platform, platformId = "${platform}_test")
            val hidden = from.copy(captureTime = 300, content = "deleted", extraMetadata = """{"archive_visibility":"deleted"}""")
            for (ordered in listOf(listOf(from, hidden), listOf(hidden, from))) {
                val db = MemoryRecordRepository()
                val saves = RecordPersistence(db)
                ordered.forEach { saves.mergeImportedRecord(it) }
                val row = db.find(from.platformId)!!
                assertEquals(body, row.content)
                assertEquals(ArchiveNotice(ArchiveVisibility.DELETED, 100), row.archiveNotice())
                assertEquals(300L, row.captureTime)
            }
        }
    }

    @Test fun lateLongTiebaPayloadCannotOverwriteNewerCompleteEdit() {
        val old = UniversalRecord(platform = "tieba", platformId = "tieba_post_43", recordType = "floor",
            content = "这篇较长的旧内容带有配图", captureTime = 100,
            extraMetadata = """{"floor":42,"is_preview":false,"image_urls":["a.png"]}""")
        val edit = old.copy(content = "改短", captureTime = 300,
            extraMetadata = """{"floor":41,"is_preview":false}""")
        writer.persist(edit)
        writer.persist(old)
        val row = rows.find(old.platformId)!!
        assertEquals("改短", row.content)
        assertFalse(row.extraMetadata.contains("a.png"))
        assertEquals(41L, row.floorNumber())
        assertEquals(2, history.size)
    }

    @Test fun legacyUnmarkedServerNoticeCannotBecomeTheRetainedBody() {
        val notification = observed(300, banner).copy(extraMetadata = """{"floor":42}""")
        writer.mergeImportedRecord(notification)
        writer.mergeImportedRecord(observed(200, body))
        assertEquals(ArchiveNotice(ArchiveVisibility.UNAVAILABLE, 200), current().archiveNotice())
        assertEquals(body, current().content)
    }
}
