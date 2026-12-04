package com.melonhu.indexrecord

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RecordIdentityKind
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.data.repository.selectXiaohongshuComments
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import com.melonhu.indexrecord.network.secureXiaohongshuImageUrl
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.parser.ParserRegistry
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.StatisticKind
import com.melonhu.indexrecord.presentation.StatisticsSurface
import com.melonhu.indexrecord.presentation.contentStructure
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import com.melonhu.indexrecord.presentation.recordContext
import com.melonhu.indexrecord.presentation.recordHeaderPresentation
import com.melonhu.indexrecord.presentation.recordStatistics
import com.melonhu.indexrecord.search.ImageSearchProcessor
import com.melonhu.indexrecord.ui.stats.colorFromPackage
import com.melonhu.indexrecord.ui.theme.XiaohongshuRed
import com.melonhu.indexrecord.ui.theme.getPlatformThemeColor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaohongshuIntegrationTest {

    private val pkg = PlatformCatalog.XIAOHONGSHU_PACKAGE
    private val postedUrl = "https://edith.xiaohongshu.com/api/sns/v4/note/user/posted?user_id=u1&num=4"
    private val imageFeedUrl = "https://edith.xiaohongshu.com/api/sns/v1/note/imagefeed?note_id=000000000000000000000001"
    private val videoFeedUrl = "https://rec.xiaohongshu.com/api/sns/v4/note/videofeed?note_id=000000000000000000000002"
    private val commentUrl = "https://edith.xiaohongshu.com/api/sns/v5/note/comment/list?note_id=000000000000000000000001"

    private fun parse(url: String, body: String, host: String = pkg): ParseResult =
        ParserRegistry.parseResult(
            RawData(url = url, hostApp = host, json = body, timestamp = 1_775_000_000_000L),
            url.substringBefore('?')
        )

    @Test
    fun catalogThemeAndImageInterceptorSupportXiaohongshu() {
        val light = getPlatformThemeColor("xiaohongshu", isDark = false)
        val dark = getPlatformThemeColor("xiaohongshu", isDark = true)
        assertNotEquals(light.container, dark.container)
        for (key in listOf("xiaohongshu", pkg)) {
            assertEquals(XiaohongshuRed, colorFromPackage(key))
            assertEquals(light, getPlatformThemeColor(key, isDark = false))
            assertEquals(dark, getPlatformThemeColor(key, isDark = true))
        }
        assertTrue(pkg in PlatformCatalog.hostPackages)
        assertEquals("xiaohongshu", PlatformCatalog.platformForPackage(pkg))
        assertEquals("小红书", PlatformCatalog.displayName("xiaohongshu"))
        assertEquals("小红书图文笔记", RecordContentPolicy.filterTypeLabel("xiaohongshu:image_note"))
        assertEquals("小红书视频笔记", RecordContentPolicy.filterTypeLabel("xiaohongshu:video_note"))
        assertEquals("小红书评论", RecordContentPolicy.filterTypeLabel("xiaohongshu:comment"))
        assertEquals("豆瓣日记", PlatformCatalog.filterTypeLabel("note"))
        assertEquals("Bilibili视频", PlatformCatalog.filterTypeLabel("video"))
        assertEquals(
            listOf("image_note", "video_note", "comment"),
            RecordContentPolicy.statsRecordTypes("xiaohongshu", includeRepliesAndComments = true)
        )

        val upgraded = secureXiaohongshuImageUrl("http://sns-na-i6.xhscdn.com/notes_pre_post/sample.webp".toHttpUrl())
        assertEquals("https://sns-na-i6.xhscdn.com/notes_pre_post/sample.webp", upgraded.toString())

        val rewritten = PlatformImageInterceptor.rewrite(
            Request.Builder().url("http://sns-webpic-qc.xhscdn.com/test.jpg").build()
        )
        assertEquals("https://sns-webpic-qc.xhscdn.com/test.jpg", rewritten.url.toString())
        assertEquals("https://www.xiaohongshu.com/", rewritten.header("Referer"))
    }

    @Test
    fun parsesImageNoteVideoNoteAndCommentsWithTreeOwnership() {
        val imageNoteJson = """
        {
          "code": 0,
          "success": true,
          "data": {
            "notes": [{
              "id": "000000000000000000000001",
              "type": "normal",
              "title": "摘牙套一年变化",
              "desc": "图一是摘完一年后。\n#矫正变化[话题]# #牙套日记[话题]#",
              "create_time": 1774925373,
              "likes": 3642,
              "collected_count": 262,
              "comments_count": 253,
              "share_count": 104,
              "ip_location": "江苏",
              "user": {
                "userid": "u1",
                "nickname": "测试作者",
                "images": "http://sns-avatar-qc.xhscdn.com/avatar/1.jpg"
              },
              "images_list": [
                {"url": "http://sns-na-i6.xhscdn.com/img1.webp"},
                {"url_size_large": "http://sns-na-i6.xhscdn.com/img2_large.webp"}
              ]
            }]
          }
        }
        """.trimIndent()

        val imageNote = parse(postedUrl, imageNoteJson).records.single()
        assertEquals("xiaohongshu", imageNote.platform)
        assertEquals("xiaohongshu_note_000000000000000000000001", imageNote.platformId)
        assertEquals("image_note", imageNote.recordType)
        assertEquals(RecordIdentityKind.POST, imageNote.identity.kind)
        assertEquals(RecordBodyFormat.PLAIN_TEXT, imageNote.bodyFormat())
        assertEquals(1774925373000L, imageNote.publishTime)
        assertEquals("https://sns-avatar-qc.xhscdn.com/avatar/1.jpg", imageNote.authorAvatar)
        assertEquals("图一是摘完一年后。\n#矫正变化 #牙套日记", imageNote.content)
        assertTrue(RecordContentPolicy.isPrimaryContent(imageNote))
        assertTrue(contentStructure(imageNote).supportsLocalReplies)
        assertEquals("", recordHeaderPresentation(imageNote).titleImage)
        assertTrue(recordBodyPresentation(imageNote).fullWidthImages)
        assertEquals(
            listOf("https://sns-na-i6.xhscdn.com/img1.webp", "https://sns-na-i6.xhscdn.com/img2_large.webp"),
            recordBodyPresentation(imageNote).images
        )
        assertEquals(
            listOf("https://sns-na-i6.xhscdn.com/img1.webp", "https://sns-na-i6.xhscdn.com/img2_large.webp"),
            ImageSearchProcessor.extractImageUrls(imageNote)
        )
        assertEquals("#矫正变化 · #牙套日记", recordContext(imageNote))
        val stats = recordStatistics(imageNote, StatisticsSurface.DETAIL)
        assertTrue(stats.any { it.kind == StatisticKind.LIKE && it.value == 3642L })
        assertTrue(stats.any { it.kind == StatisticKind.REPLY && it.label == "评论" && it.value == 253L })
        assertTrue(stats.any { it.kind == StatisticKind.FAVORITE && it.value == 262L })
        assertTrue(stats.any { it.kind == StatisticKind.LOCATION && it.text == "江苏" })

        val videoFeedJson = """
        {
          "code": 0,
          "success": true,
          "data": [{
            "id": "000000000000000000000002",
            "type": "video",
            "display_title": "城市骑行延时摄影",
            "desc": "晚风很舒服 #骑行[话题]#",
            "time": 1774930000,
            "video_info_v2": { "capa": { "duration": 95 } },
            "cover": { "url_default": "http://sns-na-i6.xhscdn.com/vcover.jpg" },
            "images_list": [{ "url": "http://sns-na-i6.xhscdn.com/vcover.jpg" }],
            "user": { "nickname": "骑行博主", "image": "https://sns-avatar-qc.xhscdn.com/a2.jpg" },
            "interact_info": { "liked_count": "88", "collected_count": "12", "comment_count": "5" }
          }, {
            "id": "000000000000000000000099",
            "type": "video",
            "title": "未滑到的预加载视频不应记录",
            "desc": "preload",
            "time": 1774930001
          }]
        }
        """.trimIndent()

        val videoNote = parse(videoFeedUrl, videoFeedJson).records.single()
        assertEquals("video_note", videoNote.recordType)
        assertEquals("xiaohongshu_note_000000000000000000000002", videoNote.platformId)
        assertEquals("#骑行 · 1:35", recordContext(videoNote))
        assertEquals("https://sns-na-i6.xhscdn.com/vcover.jpg", recordHeaderPresentation(videoNote).titleImage)
        assertTrue(recordBodyPresentation(videoNote).images.isEmpty())
        val videoMeta = PlatformMetadataAdapters(videoNote.extraMetadata, videoNote.platform).xiaohongshu!!
        assertEquals(95L, videoMeta.durationSeconds)

        val commentsJson = """
        {
          "code": 0,
          "success": true,
          "data": {
            "comment_count": 2,
            "comments": [{
              "id": "0000000000000000000000a1",
              "note_id": "000000000000000000000001",
              "content": "图一对比很明显",
              "time": 1774973448,
              "like_count": 229,
              "sub_comment_count": 1,
              "ip_location": "浙江",
              "user": { "nickname": "评论者A", "images": "https://sns-avatar-qc.xhscdn.com/c1.jpg" },
              "sub_comments": [{
                "id": "0000000000000000000000b2",
                "note_id": "000000000000000000000001",
                "content": "确实漂亮了很多",
                "time": 1775008148,
                "like_count": 441,
                "ip_location": "湖北",
                "user": { "nickname": "回复者B", "images": "https://sns-avatar-qc.xhscdn.com/c2.jpg" },
                "target_comment": { "id": "0000000000000000000000a1" }
              }]
            }]
          }
        }
        """.trimIndent()

        val parsedComments = parse(commentUrl, commentsJson).records
        assertEquals(2, parsedComments.size)
        val rootComment = parsedComments[0]
        val subComment = parsedComments[1]
        assertEquals("xiaohongshu_comment_000000000000000000000001_0000000000000000000000a1", rootComment.platformId)
        assertEquals("xiaohongshu_note_000000000000000000000001", rootComment.parentId)
        assertEquals(RecordIdentityKind.COMMENT, rootComment.identity.kind)
        assertEquals(RecordRelation.ReplyTo(imageNote.identity), rootComment.directRelation())

        assertEquals("xiaohongshu_comment_000000000000000000000001_0000000000000000000000b2", subComment.platformId)
        assertEquals(rootComment.platformId, subComment.parentId)
        assertEquals(RecordRelation.ReplyTo(rootComment.identity), subComment.directRelation())

        val noteObj: XiaohongshuNote = imageNote.xiaohongshuNote()!!
        val foreignComment = UniversalRecord(
            platform = "xiaohongshu",
            platformId = "xiaohongshu_comment_otherNote_c999",
            parentId = "xiaohongshu_note_otherNote",
            recordType = "comment",
            extraMetadata = """{"note_id":"otherNote"}"""
        )
        val selectedForNote = selectXiaohongshuComments(imageNote, noteObj, parsedComments + foreignComment)
        assertEquals(2, selectedForNote.size)
        val selectedForRoot = selectXiaohongshuComments(rootComment, noteObj, parsedComments + foreignComment)
        assertEquals(listOf(subComment.platformId), selectedForRoot.map { it.platformId })
    }

    @Test
    fun parsesLiveImageFeedEnvelopeAndSubCommentsEndpoint() {
        val liveImageFeedJson = """
        {
          "code": 0,
          "success": true,
          "data": [{
            "user": {
              "userid": "u99",
              "nickname": "外层作者",
              "image": "http://sns-avatar-qc.xhscdn.com/avatar/outer.jpg"
            },
            "note_list": [{
              "id": "000000000000000000000003",
              "type": "normal",
              "title": "实机结构校验",
              "desc": "正文内容 #漫画[话题]#",
              "time": 1796206147,
              "liked_count": 312,
              "collected_count": 56,
              "comments_count": 25,
              "shared_count": 7,
              "ip_location": "北京",
              "hash_tag": [{"name": "漫画"}, {"name": "二次元"}],
              "images_list": [
                {"original": "http://sns-na-i6.xhscdn.com/orig1.webp", "url": "http://sns-na-i6.xhscdn.com/small1.webp"}
              ]
            }]
          }]
        }
        """.trimIndent()

        val note = parse(imageFeedUrl, liveImageFeedJson).records.single()
        assertEquals("u99", note.authorId)
        assertEquals("外层作者", note.authorName)
        assertEquals("https://sns-avatar-qc.xhscdn.com/avatar/outer.jpg", note.authorAvatar)
        assertEquals("正文内容 #漫画", note.content)
        assertEquals(listOf("https://sns-na-i6.xhscdn.com/orig1.webp"), recordBodyPresentation(note).images)
        assertEquals("#漫画 · #二次元", recordContext(note))

        val subCommentUrl = "https://edith.xiaohongshu.com/api/sns/v3/note/comment/sub_comments?note_id=000000000000000000000003"
        val subCommentsJson = """
        {
          "code": 0,
          "success": true,
          "data": {
            "comments": [{
              "id": "0000000000000000000000c1",
              "note_id": "000000000000000000000003",
              "content": "二级回复内容",
              "time": 1796207000,
              "like_count": 11,
              "user": { "userid": "u88", "nickname": "楼中楼用户", "image": "http://sns-avatar-qc.xhscdn.com/avatar/c.jpg" },
              "target_comment": { "id": "0000000000000000000000a1" }
            }]
          }
        }
        """.trimIndent()
        val sub = parse(subCommentUrl, subCommentsJson).records.single()
        assertEquals("xiaohongshu_comment_000000000000000000000003_0000000000000000000000c1", sub.platformId)
        assertEquals("xiaohongshu_comment_000000000000000000000003_0000000000000000000000a1", sub.parentId)
        assertEquals("https://sns-avatar-qc.xhscdn.com/avatar/c.jpg", sub.authorAvatar)
    }

    @Test
    fun handlesIgnoredAndMalformedPayloads() {
        assertTrue(parse(imageFeedUrl, "{}", "other.pkg") is ParseResult.Ignored)
        assertTrue(parse("https://edith.xiaohongshu.com/api/sns/v1/note/uncollect", "{}") is ParseResult.Ignored)
        assertTrue(parse(imageFeedUrl, """{"code":-1,"success":false}""") is ParseResult.Ignored)
        assertTrue(parse(imageFeedUrl, "{broken") is ParseResult.Failure)
        assertTrue(parse(commentUrl, """{"code":0,"success":true,"data":{}}""") is ParseResult.Failure)
    }
}
