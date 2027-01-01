package com.melonhu.indexrecord.ui.search

import com.google.gson.JsonParser
import com.melonhu.indexrecord.search.SearchMatchSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveLookupTest {
    @Test fun longSnapshotsPreserveTextAndSurrogatePairs() {
        val answer = "答".repeat(1499) + "🛠" + "文".repeat(930) + "\n" + "末".repeat(620)
        val blocks = versionBlocks(answer)
        assertFalse(blocks.any { it.last().isHighSurrogate() })
        assertEquals(answer, blocks.joinToString(""))
        assertTrue(blocks[1].endsWith('\n'))
    }

    @Test fun identifiesTheAnswerNotItsQuestionAndRemovesQuerySecrets() {
        val link = requireNotNull(PublicLink.from("回答 https://www.zhihu.com/question/1/answer/52?utm_source=x&token=private#saved。"))
        assertEquals("zhihu_answer_52", link.id)
        assertEquals("https://www.zhihu.com/question/1/answer/52", link.url)
        assertEquals("zhihu_question_1", PublicLink.from("https://www.zhihu.com/question/1")?.id)
        assertEquals("zhihu_article_32", PublicLink.from("https://zhuanlan.zhihu.com/p/32")?.id)
        assertNull(PublicLink.from("https://www.zhihu.com.example.org/question/1")?.id)
    }

    @Test fun forumThreadAndPostLinksKeepOnlyPublicIdentifiers() {
        assertEquals("stage1st_post_8", PublicLink.from("https://bbs.saraba1st.com/2b/thread-8-3-10.html")?.id)
        val link = requireNotNull(PublicLink.from(
            "https://bbs.saraba1st.com/2b/forum.php?ptid=8&pid=13&mod=redirect&auth=hidden"
        ))
        assertEquals("stage1st_comment_8_13", link.id)
        assertTrue(link.url.endsWith("mod=redirect&pid=13&ptid=8"))
        assertEquals("tieba_post_45", PublicLink.from("https://tieba.baidu.com/p/24?pid=45")?.id)
        assertEquals("nga_post_38", PublicLink.from("https://bbs.nga.cn/read.php?tid=38")?.id)
        assertEquals("nga_comment_81", PublicLink.from("https://bbs.nga.cn/read.php?pid=81&tid=38")?.id)
        assertNull(PublicLink.from("https://user:secret@example.org/note"))
        assertEquals("项目 https://github.com/org/example", safeLookupText("项目 https://github.com/org/example?token=hidden"))
    }

    @Test fun xhsKeepsItsExistingPreviewAndLookupGetsOnlyTheNoteId() {
        val note = "60abcdef1234567890abcd34"
        val link = requireNotNull(PublicLink.from("https://www.xiaohongshu.com/explore/$note?xsec_token=private"))
        assertEquals("xiaohongshu_note_$note", link.id)
        assertFalse("private" in link.url)
    }

    @Test fun cluesAreEditableLinesRatherThanTheWholePrivateScreenshot() {
        val lines = lookupLines("12\n标题示例\n标题示例\n上海咖啡店\n\nhttps://example.org/note?token=secret")
        assertEquals(listOf("标题示例", "上海咖啡店", "https://example.org/note"), lines)
        assertTrue(lookupLines((1..100).joinToString("\n") { "标题示例$it" }).size <= 8)
        assertEquals(256, safeLookupText("原帖".repeat(300)).length)
    }

    @Test fun xAndBilibiliAliasesDoNotRequireLiveRedirects() {
        assertEquals("twitter_status_85", PublicLink.from("https://x.com/name/status/85/photo/1")?.id)
        assertEquals("twitter_status_85", PublicLink.from("https://twitter.com/i/web/status/85")?.id)
        assertEquals("bilibili_video_55", PublicLink.from("https://www.bilibili.com/video/av55")?.id)
        assertEquals("https://www.bilibili.com/video/BV1234567890",
            PublicLink.from("https://m.bilibili.com/video/BV1234567890?p=3&share_source=copy")?.url)
    }

    @Test fun githubRootCollectsSubpathsWithoutMatchingNeighborNames() {
        val repo = requireNotNull(PublicLink.from("https://github.com/org/demo.git"))
        assertTrue(repo.refersToRepo("原因见 https://github.com/ORG/Demo/issues/23。"))
        assertFalse(repo.refersToRepo("类似 https://github.com/org/demo-more"))
        assertFalse(repo.refersToRepo("https://other.example/github.com/org/demo"))
        assertNull(PublicLink.from("https://github.com/org/demo/issues/23")?.repo)
    }

    @Test fun noModelHintOutsideActiveRemoteModelModes() {
        val all = SearchMatchSource.entries.toSet()
        val onlyExact = setOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.OCR_EXACT)
        assertTrue(warmSources(all, null, localOnly = true, remote = true, supported = true).isEmpty())
        assertTrue(warmSources(all, null, localOnly = false, remote = false, supported = true).isEmpty())
        assertTrue(warmSources(all, null, localOnly = false, remote = true, supported = false).isEmpty())
        assertTrue(warmSources(all, null, localOnly = false, remote = true, supported = true, foregroundOnline = false).isEmpty())
        assertTrue(warmSources(onlyExact, null, localOnly = false, remote = true, supported = true).isEmpty())
        assertEquals(listOf("IMAGE_VISUAL"), warmSources(all, setOf("IMAGE_VISUAL"), false, true, true))
    }

    @Test fun picturesOnlyExposeTheStrongestVerifiedSourceAndUseStableIds() {
        val data = JsonParser.parseString(
            """{"items":[
             {"kind":"exact","sources":[{"platform":"nga","platformId":"nga_post_1","recordId":318,"title":"同图"}]},
             {"kind":"near","sources":[{"platform":"nga","platformId":"nga_post_1","title":"相近"}]},
             {"kind":"visual","sources":[{"platform":"tieba","platformId":"tieba_post_1","title":"另一篇"}]},
             {"kind":"near","sources":[{"platform":"tieba","recordId":18}]}
           ]}"""
        ).asJsonObject
        val result = parseLookupPage(data, LookupMode.IMAGE)
        assertEquals(2, result.rows.size)
        assertEquals("同图", result.rows[0].title)
        assertEquals("tieba_post_1", result.rows[1].platformId)
        assertEquals("相似画面", result.rows[1].label)
    }

    @Test fun distinctVersionsOfOneAnswerDoNotCollapseToLatest() {
        val data = JsonParser.parseString(
            """{"more":true,"items":[
             {"id":89,"platform":"zhihu","platformId":"zhihu_answer_3","digest":"first","title":"旧版"},
             {"id":102,"platform":"zhihu","platformId":"zhihu_answer_3","digest":"second","title":"新版"}
            ]}"""
        ).asJsonObject
        val result = parseLookupPage(data, LookupMode.VERSIONS)
        assertTrue(result.more)
        assertEquals(listOf(89L, 102L), result.rows.map { it.history?.id })
        assertEquals("first", result.rows.first().history?.key)
    }
}
