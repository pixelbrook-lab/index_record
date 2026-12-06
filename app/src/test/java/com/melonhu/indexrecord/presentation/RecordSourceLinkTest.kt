package com.melonhu.indexrecord.presentation

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.repository.assembleRecordDetailSnapshot
import com.melonhu.indexrecord.parser.ParserRegistry
import com.melonhu.indexrecord.parser.weibo.WeiboParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecordSourceLinkTest {

    private fun loadFixture(dir: String, name: String): String {
        val candidates = listOf(
            File("research/$dir", name),
            File("../research/$dir", name),
            File("../../research/$dir", name)
        )
        return candidates.first { it.exists() }.readText(Charsets.UTF_8)
    }

    @Test
    fun doubanUsesAppSchemeAndCommentFallsBackToMainContent() {
        val subject = DetailRecord(
            platform = "douban",
            recordType = "subject",
            platformId = "douban_movie_1292722",
            sourceUrl = "https://frodo.douban.com/api/v2/movie/1292722",
            extraMetadata = """{"app_scheme":"douban://douban.com/movie/1292722","web_url":"https://movie.douban.com/subject/1292722/"}"""
        )
        val subjectLink = resolveRecordSourceLink(subject)!!
        assertEquals(SourceLinkMode.APP_SCHEME, subjectLink.mode)
        assertEquals("douban://douban.com/movie/1292722", subjectLink.url)
        assertEquals("com.douban.frodo", subjectLink.targetPackage)
        assertEquals("https://movie.douban.com/subject/1292722/", subjectLink.fallbackBrowserUrl)

        val legacyTopic = DetailRecord(
            platform = "douban",
            recordType = "topic",
            platformId = "douban_group_topic_505200892",
            sourceUrl = "https://frodo.douban.com/api/v2/group/topic/505200892"
        )
        val topicLink = resolveRecordSourceLink(legacyTopic)!!
        assertEquals(SourceLinkMode.APP_SCHEME, topicLink.mode)
        assertEquals("douban://douban.com/group/topic/505200892", topicLink.url)
        assertEquals("https://www.douban.com/group/topic/505200892/", topicLink.fallbackBrowserUrl)

        val commentWithUriOnly = DetailRecord(
            platform = "douban",
            recordType = "comment",
            platformId = "douban_comment_76528845",
            parentId = "douban_comment_76509791",
            sourceUrl = "https://frodo.douban.com/api/v2/note/comment/76509791/replies",
            extraMetadata = """{"app_scheme":"douban://douban.com/note/878617681/comment/76528845"}"""
        )
        val commentLink = resolveRecordSourceLink(commentWithUriOnly)!!
        assertEquals(SourceLinkMode.APP_SCHEME, commentLink.mode)
        assertEquals("douban://douban.com/note/878617681", commentLink.url)
        assertEquals("https://www.douban.com/note/878617681/", commentLink.fallbackBrowserUrl)

        val legacyComment = DetailRecord(
            platform = "douban",
            recordType = "comment",
            platformId = "douban_comment_1488439",
            parentId = "douban_review_1967305",
            sourceUrl = "https://frodo.douban.com/api/v2/review/1967305/comments"
        )
        val legacyCommentLink = resolveRecordSourceLink(legacyComment)!!
        assertEquals("douban://douban.com/review/1967305", legacyCommentLink.url)
    }

    @Test
    fun doubanParsersExtractUriAndWebUrlFromRealFixtures() {
        val topicUrl = "https://frodo.douban.com/api/v2/group/topic/505200892"
        val topic = ParserRegistry.parse(
            RawData(url = topicUrl, json = loadFixture("douban", "v2_group_topic.json"), hostApp = "com.douban.frodo"),
            topicUrl
        )!!.single()
        val extra = JsonParser.parseString(topic.extraMetadata).asJsonObject
        assertTrue(extra.get("app_scheme").asString.startsWith("douban://douban.com/group/topic/505200892"))
        assertTrue(extra.get("web_url").asString.startsWith("https://www.douban.com/group/topic/505200892/"))
        assertEquals(topicUrl, topic.sourceUrl)

        val commentsUrl = "https://frodo.douban.com/api/v2/note/comment/76509791/replies"
        val reply = ParserRegistry.parse(
            RawData(url = commentsUrl, json = loadFixture("douban", "v2_note_comment_replies.json"), hostApp = "com.douban.frodo"),
            commentsUrl
        )!!.first()
        val replyExtra = JsonParser.parseString(reply.extraMetadata).asJsonObject
        assertEquals("douban://douban.com/note/878617681/comment/76528845", replyExtra.get("app_scheme").asString)
    }

    @Test
    fun weiboUsesAppSchemeAndCommentsFallBackToStatusScheme() {
        val json = """
            {
              "detailInfo": {
                "status": {
                  "idstr": "5363367386809756",
                  "text": "正文",
                  "scheme": "sinaweibo://detail/?mblogid=5363367386809756&id=5363367386809756",
                  "user": { "idstr": "1", "screen_name": "作者" }
                }
              }
            }
        """.trimIndent()
        val status = WeiboParser.parse(
            RawData(url = "https://api.weibo.cn/2/statuses/container_detail", hostApp = "com.weico.international", json = json),
            "https://api.weibo.cn/2/statuses/container_detail"
        ).single()
        val statusLink = resolveRecordSourceLink(status)!!
        assertEquals(SourceLinkMode.APP_SCHEME, statusLink.mode)
        assertEquals("sinaweibo://detail/?mblogid=5363367386809756&id=5363367386809756", statusLink.url)
        assertEquals("com.weico.international", statusLink.targetPackage)
        assertEquals("https://m.weibo.cn/detail/5363367386809756", statusLink.fallbackBrowserUrl)

        val comment = DetailRecord(
            platform = "weibo",
            recordType = "comment",
            sourceApp = "com.sina.weibo",
            platformId = "weibo_comment_999",
            parentId = "weibo_comment_888",
            sourceUrl = "https://m.weibo.cn/detail/5363367386809756?cid=999"
        )
        val commentLink = resolveRecordSourceLink(comment)!!
        assertEquals(SourceLinkMode.APP_SCHEME, commentLink.mode)
        assertEquals("sinaweibo://detail/?mblogid=5363367386809756&id=5363367386809756", commentLink.url)
        assertEquals("com.sina.weibo", commentLink.targetPackage)
        assertEquals("https://m.weibo.cn/detail/5363367386809756?cid=999", commentLink.fallbackBrowserUrl)

        val isolatedCommentWithRoot = DetailRecord(
            platform = "weibo",
            recordType = "comment",
            sourceApp = "com.weico.international",
            platformId = "weibo_comment_777",
            parentId = "weibo_comment_999",
            sourceUrl = "https://m.weibo.cn/comment/777"
        )
        val rootLink = resolveRecordSourceLink(isolatedCommentWithRoot, status)!!
        assertEquals(SourceLinkMode.APP_SCHEME, rootLink.mode)
        assertEquals("sinaweibo://detail/?mblogid=5363367386809756&id=5363367386809756", rootLink.url)
    }

    @Test
    fun bilibiliAndZhihuCommentsFallBackFromInternalUrlsToMainWebUrls() {
        val biliVideo = DetailRecord(
            platform = "bilibili",
            recordType = "video",
            platformId = "bilibili_video_42",
            sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD"
        )
        val biliComment = DetailRecord(
            platform = "bilibili",
            recordType = "comment",
            platformId = "bilibili_comment_1_42_9",
            parentId = "bilibili_video_42",
            sourceUrl = "https://grpc.biliapi.net/bilibili.main.community.reply.v1.Reply/MainList",
            extraMetadata = """{"topic_type":1,"topic_id":"42"}"""
        )
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", resolveRecordSourceLink(biliComment, biliVideo)?.url)
        assertEquals("https://www.bilibili.com/video/av42", resolveRecordSourceLink(biliComment, null)?.url)

        val biliOpusCommentNoParent = DetailRecord(
            platform = "bilibili",
            recordType = "comment",
            platformId = "bilibili_comment_17_42_9",
            parentId = "bilibili_opus_17_42",
            sourceUrl = "https://grpc.biliapi.net/bilibili.main.community.reply.v1.Reply/MainList",
            extraMetadata = """{"topic_type":17,"topic_id":"42"}"""
        )
        assertNull(resolveRecordSourceLink(biliOpusCommentNoParent, null))

        val zhihuAnswer = DetailRecord(
            platform = "zhihu",
            recordType = "answer",
            platformId = "zhihu_answer_3514967325",
            parentId = "zhihu_question_656790296",
            sourceUrl = "https://www.zhihu.com/appview/v2/answer/3514967325?omni=1",
            extraMetadata = """{"question_id":"656790296"}"""
        )
        assertEquals(
            "https://www.zhihu.com/question/656790296/answer/3514967325",
            resolveRecordSourceLink(zhihuAnswer)?.url
        )

        val zhihuComment = DetailRecord(
            platform = "zhihu",
            recordType = "comment",
            platformId = "zhihu_comment_11450096410",
            parentId = "zhihu_comment_11450066807",
            sourceUrl = "https://api.zhihu.com/comment_v5/comment/11450066807/child_comment"
        )
        assertEquals(
            "https://www.zhihu.com/question/656790296/answer/3514967325",
            resolveRecordSourceLink(zhihuComment, zhihuAnswer)?.url
        )
        val zhihuRootComment = DetailRecord(
            platform = "zhihu",
            recordType = "comment",
            platformId = "zhihu_comment_11615615183",
            parentId = "zhihu_pin_2103900882941261531",
            sourceUrl = "https://api.zhihu.com/comment_v5/pins/2103900882941261531/root_comment"
        )
        assertEquals("https://www.zhihu.com/pin/2103900882941261531", resolveRecordSourceLink(zhihuRootComment)?.url)
    }

    @Test
    fun urlOnlyPlatformsOpenInBrowserAndAssembleRootRecordForNestedComments() {
        val xTweet = DetailRecord(
            platform = "twitter",
            recordType = "tweet",
            platformId = "twitter_tweet_1",
            sourceUrl = "https://x.com/user/status/1"
        )
        val xLink = resolveRecordSourceLink(xTweet)!!
        assertEquals(SourceLinkMode.BROWSER, xLink.mode)
        assertEquals("https://x.com/user/status/1", xLink.url)

        val redditCommentMissingUrl = DetailRecord(
            platform = "reddit",
            recordType = "comment",
            platformId = "reddit_comment_c1",
            sourceUrl = "",
            extraMetadata = """{"post_id":"reddit_post_abc"}"""
        )
        assertEquals("https://www.reddit.com/comments/abc/", resolveRecordSourceLink(redditCommentMissingUrl)?.url)

        val neteaseComment = DetailRecord(
            platform = "netease",
            recordType = "comment",
            platformId = "netease_comment_R_SO_4_1973665667_1",
            sourceUrl = "https://music.163.com/#/song?id=1973665667"
        )
        assertEquals("https://music.163.com/#/song?id=1973665667", resolveRecordSourceLink(neteaseComment)?.url)

        val post = UniversalRecord(
            platform = "zhihu",
            recordType = "answer",
            platformId = "zhihu_answer_10",
            parentId = "zhihu_question_20",
            sourceUrl = "https://api.zhihu.com/answers/v2/10",
            extraMetadata = """{"question_id":"20"}"""
        )
        val c1 = UniversalRecord(
            platform = "zhihu",
            recordType = "comment",
            platformId = "zhihu_comment_1",
            parentId = "zhihu_answer_10",
            sourceUrl = "https://api.zhihu.com/comment_v5/answers/10/root_comment"
        )
        val c2 = UniversalRecord(
            platform = "zhihu",
            recordType = "comment",
            platformId = "zhihu_comment_2",
            parentId = "zhihu_comment_1",
            sourceUrl = "https://api.zhihu.com/comment_v5/comment/1/child_comment"
        )
        val db = listOf(post, c1, c2)
        val snapshot = assembleRecordDetailSnapshot(
            c2,
            find = { id: RecordIdentity -> db.firstOrNull { it.identity == id } },
            comments = { emptyList() }
        )
        assertNotNull(snapshot.rootRecord)
        assertEquals("zhihu_answer_10", snapshot.rootRecord?.platformId)
        assertEquals(
            "https://www.zhihu.com/question/20/answer/10",
            resolveRecordSourceLink(snapshot.record, snapshot.rootRecord)?.url
        )
    }

    @Test
    fun xiaohongshuUsesAppSchemeAndCommentInheritsNoteType() {
        val imageNote = DetailRecord(
            platform = "xiaohongshu",
            recordType = "image_note",
            platformId = "xiaohongshu_note_69cb363d00000000220276cd",
            sourceUrl = "https://www.xiaohongshu.com/explore/69cb363d00000000220276cd",
            extraMetadata = """{"note_id":"69cb363d00000000220276cd"}"""
        )
        val imageLink = resolveRecordSourceLink(imageNote)!!
        assertEquals(SourceLinkMode.APP_SCHEME, imageLink.mode)
        assertEquals("xhsdiscover://item/69cb363d00000000220276cd?type=normal", imageLink.url)
        assertEquals("com.xingin.xhs", imageLink.targetPackage)
        assertEquals("https://www.xiaohongshu.com/explore/69cb363d00000000220276cd", imageLink.fallbackBrowserUrl)

        val videoNote = UniversalRecord(
            platform = "xiaohongshu",
            recordType = "video_note",
            platformId = "xiaohongshu_note_69cb363d00000000220276ce",
            sourceUrl = "https://www.xiaohongshu.com/explore/69cb363d00000000220276ce",
            extraMetadata = """{"note_id":"69cb363d00000000220276ce"}"""
        )
        val subComment = UniversalRecord(
            platform = "xiaohongshu",
            recordType = "comment",
            platformId = "xiaohongshu_comment_69cb363d00000000220276ce_c2",
            parentId = "xiaohongshu_comment_69cb363d00000000220276ce_c1",
            sourceUrl = "https://www.xiaohongshu.com/explore/69cb363d00000000220276ce",
            extraMetadata = """{"note_id":"69cb363d00000000220276ce"}"""
        )
        val snapshot = assembleRecordDetailSnapshot(
            subComment,
            find = { id: RecordIdentity -> listOf(videoNote, subComment).firstOrNull { it.identity == id } },
            comments = { emptyList() }
        )
        assertEquals(videoNote.platformId, snapshot.rootRecord?.platformId)
        val videoCommentLink = resolveRecordSourceLink(snapshot.record, snapshot.rootRecord)!!
        assertEquals(SourceLinkMode.APP_SCHEME, videoCommentLink.mode)
        assertEquals("xhsdiscover://item/69cb363d00000000220276ce?type=video", videoCommentLink.url)
        assertEquals("com.xingin.xhs", videoCommentLink.targetPackage)

        val orphanComment = DetailRecord(
            platform = "xiaohongshu",
            recordType = "comment",
            platformId = "xiaohongshu_comment_69cb363d00000000220276cf_c9",
            parentId = "xiaohongshu_comment_69cb363d00000000220276cf_c1",
            sourceUrl = ""
        )
        val orphanLink = resolveRecordSourceLink(orphanComment, null)!!
        assertEquals(SourceLinkMode.APP_SCHEME, orphanLink.mode)
        assertEquals("xhsdiscover://item/69cb363d00000000220276cf", orphanLink.url)
        assertEquals("https://www.xiaohongshu.com/explore/69cb363d00000000220276cf", orphanLink.fallbackBrowserUrl)
    }

    @Test
    fun stage1stOpensInS1NextAndFallsBackToThreadUrl() {
        val thread = UniversalRecord(
            platform = "stage1st",
            recordType = "post",
            platformId = "stage1st_post_2201234",
            sourceUrl = "https://bbs.saraba1st.com/2b/thread-2201234-1-1.html",
            extraMetadata = """{"tid":"2201234"}"""
        )
        val threadLink = resolveRecordSourceLink(thread)!!
        assertEquals(SourceLinkMode.APP_SCHEME, threadLink.mode)
        assertEquals("https://bbs.saraba1st.com/2b/thread-2201234-1-1.html", threadLink.url)
        assertEquals("me.ykrank.s1next", threadLink.targetPackage)
        assertEquals("https://bbs.saraba1st.com/2b/thread-2201234-1-1.html", threadLink.fallbackBrowserUrl)

        val reply = UniversalRecord(
            platform = "stage1st",
            recordType = "comment",
            platformId = "stage1st_comment_2201234_665544",
            parentId = "stage1st_comment_2201234_665500",
            sourceUrl = "https://bbs.saraba1st.com/2b/forum.php?mod=redirect&goto=findpost&ptid=2201234&pid=665544",
            extraMetadata = """{"tid":"2201234"}"""
        )
        val snapshot = assembleRecordDetailSnapshot(
            reply,
            find = { id: RecordIdentity -> listOf(thread, reply).firstOrNull { it.identity == id } },
            comments = { emptyList() }
        )
        assertEquals(thread.platformId, snapshot.rootRecord?.platformId)
        val replyLink = resolveRecordSourceLink(snapshot.record, snapshot.rootRecord)!!
        assertEquals(SourceLinkMode.APP_SCHEME, replyLink.mode)
        assertEquals(
            "https://bbs.saraba1st.com/2b/forum.php?mod=redirect&goto=findpost&ptid=2201234&pid=665544",
            replyLink.url
        )
        assertEquals("me.ykrank.s1next", replyLink.targetPackage)

        val replyMissingUrl = DetailRecord(
            platform = "stage1st",
            recordType = "comment",
            platformId = "stage1st_comment_2201234_665545",
            parentId = "stage1st_post_2201234",
            sourceUrl = ""
        )
        val fallbackLink = resolveRecordSourceLink(replyMissingUrl, null)!!
        assertEquals(SourceLinkMode.APP_SCHEME, fallbackLink.mode)
        assertEquals("https://bbs.saraba1st.com/2b/thread-2201234-1-1.html", fallbackLink.url)
        assertEquals("me.ykrank.s1next", fallbackLink.targetPackage)
    }
}
