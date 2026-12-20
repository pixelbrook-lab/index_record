package com.melonhu.indexrecord

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RecordIdentityKind
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.Stage1stThread
import com.melonhu.indexrecord.data.model.discussionReferences
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.stage1stThread
import com.melonhu.indexrecord.data.repository.selectStage1stComments
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import com.melonhu.indexrecord.network.secureStage1stImageUrl
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.parser.ParserRegistry
import com.melonhu.indexrecord.parser.stage1st.Stage1stParser
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.StatisticKind
import com.melonhu.indexrecord.presentation.StatisticsSurface
import com.melonhu.indexrecord.presentation.contentStructure
import com.melonhu.indexrecord.presentation.recordContext
import com.melonhu.indexrecord.presentation.recordStatistics
import com.melonhu.indexrecord.ui.stats.colorFromPackage
import com.melonhu.indexrecord.ui.theme.Stage1stTeal
import com.melonhu.indexrecord.ui.theme.getPlatformThemeColor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage1stIntegrationTest {

    private val pkg = PlatformCatalog.STAGE1ST_PACKAGE
    private val threadUrl = "https://bbs.saraba1st.com/2b/api/mobile/index.php?module=viewthread&tid=2200001&page=1"

    private fun parse(url: String, body: String, host: String = pkg): ParseResult =
        ParserRegistry.parseResult(
            RawData(url = url, hostApp = host, json = body, timestamp = 1_796_000_000_000L),
            url.substringBefore('?')
        )

    @Test
    fun catalogThemeAndImageInterceptorSupportStage1st() {
        val light = getPlatformThemeColor("stage1st", isDark = false)
        val dark = getPlatformThemeColor("stage1st", isDark = true)
        assertNotEquals(light.container, dark.container)
        for (key in listOf("stage1st", pkg)) {
            assertEquals(Stage1stTeal, colorFromPackage(key))
            assertEquals(light, getPlatformThemeColor(key, isDark = false))
            assertEquals(dark, getPlatformThemeColor(key, isDark = true))
        }
        assertTrue(pkg in PlatformCatalog.hostPackages)
        assertEquals("stage1st", PlatformCatalog.platformForPackage(pkg))
        assertEquals("Stage1st", PlatformCatalog.displayName("stage1st"))
        assertEquals("Stage1st帖子", RecordContentPolicy.filterTypeLabel("stage1st:post"))
        assertEquals("Stage1st回复", RecordContentPolicy.filterTypeLabel("stage1st:comment"))
        assertEquals("Reddit 帖子", PlatformCatalog.filterTypeLabel("post"))
        assertEquals(
            listOf("post", "comment"),
            RecordContentPolicy.statsRecordTypes("stage1st", includeRepliesAndComments = true)
        )

        val upgraded = secureStage1stImageUrl("http://img.saraba1st.com/forum/sample.jpg".toHttpUrl())
        assertEquals("https://img.saraba1st.com/forum/sample.jpg", upgraded.toString())

        val rewritten = PlatformImageInterceptor.rewrite(
            Request.Builder().url("http://avatar.saraba1st.com/000/12/34/56_avatar_big.jpg").build()
        )
        assertEquals("https://avatar.saraba1st.com/000/12/34/56_avatar_big.jpg", rewritten.url.toString())
        assertEquals("https://bbs.saraba1st.com/2b/", rewritten.header("Referer"))

        assertEquals(
            "https://avatar.saraba1st.com/000/12/34/56_avatar_big.jpg",
            Stage1stParser.buildAvatarUrl("123456")
        )
    }

    @Test
    fun parsesDiscuzModelPayloadWithSeparateQuoteLinksAndImages() {
        val payload = """
        {
          "source": "discuz_model",
          "thread": {
            "tid": "2200001",
            "subject": "S1 外野测试主帖",
            "author": "楼主A",
            "authorid": 123456,
            "replies": "42",
            "views": 1200,
            "fid": "75",
            "forum_name": "卓明谷",
            "type_name": "讨论"
          },
          "postlist": [
            {
              "pid": 60000001,
              "author": "楼主A",
              "authorid": "123456",
              "message": "<p>主帖正文</p><img src=\"static/image/smiley/face2017/001.png\"/><img src=\"http://img.saraba1st.com/forum/a.jpg\"/>",
              "first": "1",
              "number": "1",
              "dbdateline": 1796000100
            },
            {
              "pid": 60000002,
              "author": "回帖B",
              "authorid": "234567",
              "message": "<p>沙发回复</p>",
              "first": "0",
              "number": "2",
              "dbdateline": 1796000200
            },
            {
              "pid": 60000003,
              "author": "回帖C",
              "authorid": "345678",
              "message": "<blockquote><a href=\"forum.php?mod=redirect&goto=findpost&pid=60000002&ptid=2200001\">回帖B</a></blockquote><p>引用二楼</p>",
              "first": "0",
              "number": "3",
              "dbdateline": 1796000300
            }
          ]
        }
        """.trimIndent()

        val result = parse(threadUrl, payload)
        assertTrue(result is ParseResult.Success)
        assertEquals(3, result.records.size)

        val mainPost = result.records[0]
        val floor2 = result.records[1]
        val floor3 = result.records[2]

        assertEquals("stage1st", mainPost.platform)
        assertEquals("stage1st_post_2200001", mainPost.platformId)
        assertEquals("post", mainPost.recordType)
        assertEquals(RecordIdentityKind.POST, mainPost.identity.kind)
        assertEquals(RecordBodyFormat.HTML, mainPost.bodyFormat())
        assertEquals(1796000100000L, mainPost.publishTime)
        assertEquals("https://avatar.saraba1st.com/000/12/34/56_avatar_big.jpg", mainPost.authorAvatar)
        assertTrue(mainPost.content.contains("https://bbs.saraba1st.com/2b/static/image/smiley/face2017/001.png"))
        assertTrue(mainPost.content.contains("https://img.saraba1st.com/forum/a.jpg"))
        assertEquals("卓明谷 · 讨论 · 1 楼", recordContext(mainPost))
        assertTrue(RecordContentPolicy.isPrimaryContent(mainPost))
        assertTrue(contentStructure(mainPost).supportsLocalReplies)
        val stats = recordStatistics(mainPost, StatisticsSurface.DETAIL)
        assertTrue(stats.any { it.kind == StatisticKind.REPLY && it.value == 42L })
        assertTrue(stats.any { it.kind == StatisticKind.VIEW && it.value == 1200L })

        assertEquals("stage1st_comment_2200001_60000002", floor2.platformId)
        assertEquals("stage1st_post_2200001", floor2.parentId)
        assertEquals(RecordIdentityKind.COMMENT, floor2.identity.kind)
        assertEquals(RecordRelation.ReplyTo(mainPost.identity), floor2.directRelation())

        assertEquals("stage1st_comment_2200001_60000003", floor3.platformId)
        assertEquals(mainPost.platformId, floor3.parentId)
        assertEquals(RecordRelation.ReplyTo(mainPost.identity), floor3.directRelation())
        assertEquals(listOf(floor2.platformId), floor3.discussionReferences())

        val threadObj: Stage1stThread = mainPost.stage1stThread()!!
        val foreign = UniversalRecord(
            platform = "stage1st",
            platformId = "stage1st_comment_9999999_1",
            parentId = "stage1st_post_9999999",
            recordType = "comment",
            extraMetadata = """{"tid":"9999999"}"""
        )
        val comments = listOf(floor2, floor3, foreign)
        assertEquals(2, selectStage1stComments(mainPost, threadObj, comments).size)
        assertTrue(selectStage1stComments(floor2, threadObj, comments).isEmpty())
    }

    @Test
    fun handlesRawDiscuzVariablesEnvelopeAndMalformedPayloads() {
        val rawDiscuz = """
        {
          "Variables": {
            "thread": { "tid": "2200002", "subject": "原生 Discuz 包装", "author": "测试", "replies": "1" },
            "postlist": [
              { "pid": "7001", "author": "测试", "authorid": "100", "message": "正文", "first": "1", "number": "1", "dbdateline": "1796000500" }
            ]
          }
        }
        """.trimIndent()
        val res = parse("https://bbs.saraba1st.com/2b/api/mobile/index.php?module=viewthread&tid=2200002", rawDiscuz)
        assertEquals("stage1st_post_2200002", res.records.single().platformId)

        assertTrue(parse(threadUrl, "{}", "other.pkg") is ParseResult.Ignored)
        assertTrue(parse("https://bbs.saraba1st.com/2b/api/mobile/index.php?module=forumdisplay", "{}") is ParseResult.Ignored)
        assertTrue(parse(threadUrl, "{broken") is ParseResult.Failure)
        assertTrue(parse(threadUrl, """{"thread":{}}""") is ParseResult.Failure)
    }
}
