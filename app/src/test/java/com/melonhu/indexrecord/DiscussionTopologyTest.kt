package com.melonhu.indexrecord

import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.data.repository.*
import com.melonhu.indexrecord.nas.NasRemoteDetail
import com.melonhu.indexrecord.nas.discussionUrl
import com.melonhu.indexrecord.nas.parseDiscussionPage
import com.melonhu.indexrecord.parser.nga.NgaParser
import com.melonhu.indexrecord.viewmodel.DetailNavigationViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiscussionTopologyTest {
    @Test fun keepShortQuestionAboveDirectory() {
        assertFalse(shouldFoldDescription(""))
        assertFalse(shouldFoldDescription("想知道哪条路更近。"))
        assertFalse(shouldFoldDescription("甲".repeat(90)))
        assertTrue(shouldFoldDescription("甲".repeat(91)))
        assertTrue(shouldFoldDescription("第一段\n第二段\n第三段\n第四段"))
    }

    @Test fun foldIllustratedQuestionEvenWithShortText() {
        assertTrue(shouldFoldDescription("<IMG src='sample.jpg'>"))
        assertTrue(shouldFoldDescription("![说明](sample.jpg)"))
        assertTrue(shouldFoldDescription("<figure>示意图</figure>"))
        assertTrue(shouldFoldDescription("<video></video>"))
    }

    @get:Rule val temp = TemporaryFolder()
    private val q = DetailRecord(platform = "zhihu", platformId = "zhihu_question_52",
        recordType = "question", title = "同一道题", content = "题目描述")
    private val first = q.copy(platformId = "zhihu_answer_1", recordType = "answer", parentId = q.platformId,
        authorName = "甲", content = "现有回答一", captureTime = 9, publishTime = 7, extraMetadata = """{"voteup_count":42}""")
    private val second = first.copy(platformId = "zhihu_answer_2", authorName = "乙", content = "回答二",
        title = "题目标题已经更新", captureTime = 13, publishTime = 10, extraMetadata = """{"voteup_count":1}""")
    private val comment = first.copy(platformId = "zhihu_comment_20", recordType = "comment", parentId = first.platformId,
        content = "讨论一", extraMetadata = "{}")
    private val reply = comment.copy(platformId = "zhihu_comment_21", parentId = comment.platformId, content = "嵌套回复")
    private val unrelated = comment.copy(platformId = "zhihu_comment_22", parentId = second.platformId)
    private fun assemble(seed: DetailRecord, vararg records: DetailRecord): LocalDiscussion {
        val rows = listOf(seed, *records)
        return assembleLocalDiscussion(seed, { id -> rows.find { it.platformId == id } },
            { rows }, { ids -> rows.filter { it.parentId in ids } })
    }

    @Test fun reconstructsQuestionWithoutWritingAFakeQuestion() {
        val contradictory = second.copy(platformId = "zhihu_answer_8", parentId = "zhihu_question_99", title = first.title)
        val wrongPlatform = first.copy(platform = "other", platformId = "zhihu_answer_77")
        val local = assemble(first, second, contradictory, wrongPlatform, comment, reply, unrelated)
        val page = local.overview
        assertNull(page.topic)
        assertEquals(q.platformId, page.topicId)
        assertEquals(second.title, page.title)
        assertEquals(listOf(first.platformId, second.platformId), page.items.map { it.id })
        assertEquals(listOf(2, 1), page.items.map { it.replies })
        assertEquals(listOf(comment.platformId, reply.platformId), local.page(DiscussionView.REPLIES).items.map { it.id })
        assertEquals(listOf(first.platformId, second.platformId), assemble(q, first, second).overview.items.map { it.id })
        assertTrue(assemble(q, first, second, comment, reply).page(DiscussionView.REPLIES).items.isEmpty())
    }

    @Test fun preservesStoredAnswersAndOnlyKeepsRealFeedReferencesAsSummaries() {
        val page = q.copy(extraMetadata = """{"answer_refs":[{"id":"1","excerpt":"摘要一"},{"id":"1"},{"id":"3","excerpt":"<b>只有摘要</b>"}]}""")
        val local = assemble(page, first, second).overview
        assertEquals(3, local.items.size)
        assertEquals("现有回答一", local.items.first { it.id == first.platformId }.excerpt)
        val stub = local.items.single { it.record == null }
        assertFalse(stub.canOpen)
        assertEquals("只有摘要", stub.excerpt)
        assertEquals(RelatedTargetState.REFERENCE_ONLY, stub.state)
    }

    @Test fun commentToAnswerToQuestionWorksWithoutLoadingSiblingReplies() {
        val context = assemble(reply, comment, first, second, unrelated, q).overview
        assertEquals(q.platformId, context.topic?.id)
        assertEquals(first.platformId, context.branch?.id)
        assertEquals(listOf(comment.platformId), context.ancestors.map { it.id })
        assertFalse(context.partial)
        val child = comment.copy(extraMetadata = """{"reply_root_comment_id":"21"}""", parentId = "zhihu_comment_999")
        val missing = assemble(child, unrelated, second).overview
        assertTrue(missing.partial)
        assertNull(missing.topicId)
        assertTrue(missing.items.isEmpty())
        val orphan = child.copy(sourceUrl = "https://api.zhihu.com/comment_v5/answers/1/root_comment?offset=0")
        val recovered = assemble(orphan, first, second).overview
        assertTrue(recovered.partial)
        assertEquals(first.platformId, recovered.branch?.id)
        assertTrue(recovered.ancestors.isEmpty())
        assertEquals("zhihu_comment_999", recovered.target?.record?.parentId)
        val conflict = orphan.copy(extraMetadata = """{"reply_root_comment_id":"22"}""")
        assertNull(assemble(conflict, first, second, unrelated).overview.topicId)
        val cycle = assemble(reply, comment.copy(parentId = reply.platformId), second).overview
        assertTrue(cycle.partial)
        assertTrue(cycle.items.isEmpty())
    }

    @Test fun legacyAnswerCanUseQuestionMetadataButExplicitParentWins() {
        val legacy = first.copy(parentId = "", extraMetadata = """{"question_id":52}""")
        assertEquals(q.platformId, legacy.topicId())
        assertEquals(q.identity, legacy.directRelation()?.target)
        assertEquals(2, assemble(legacy, second).overview.items.size)
        val wrong = legacy.copy(parentId = "zhihu_question_53")
        assertEquals(1, assemble(wrong, second).overview.items.size)
        assertNull(legacy.copy(extraMetadata = """{"question_id":0}""").topicId())
    }

    @Test fun objectBoxReverseLookupAndLateQuestionDoNotCreateAnyRecords() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val legacy = second.copy(parentId = "", extraMetadata = """{"question_id":"52"}""")
            val foreign = second.copy(platformId = "zhihu_answer_9", parentId = "zhihu_question_3")
            box.put(listOf(first, legacy, foreign, comment, reply, unrelated).map { it.toEntity() })
            val repo = DiscussionRepository(store)
            val snapshot = repo.observe(reply).first().getOrThrow()
            assertEquals(first.platformId, snapshot.overview.branch?.id)
            assertEquals(setOf(first.platformId,second.platformId),snapshot.overview.items.map { it.id }.toSet())
            assertEquals(6L,box.count())
            assertNull(snapshot.overview.topic)
            box.put(q.copy(extraMetadata = """{"answer_refs":[{"id":"3","excerpt":"摘要"},{"id":"9"}]}""").toEntity())
            val later = repo.observe(first).first().getOrThrow()
            assertEquals(q.title, later.overview.title)
            assertEquals(3, later.overview.items.size)
            assertEquals("zhihu_answer_3", later.overview.items.single { !it.canOpen }.id)
            assertEquals(7L,box.count())
            assertEquals(0L,store.boxFor(RecordSnapshot::class.java).count())
        }
    }

    private fun floor(pid: Int, number: Int, content: String = "") = DetailRecord(
        platform = "stage1st", platformId = "stage1st_comment_100_$pid", parentId = "stage1st_post_100",
        recordType = "comment", content = content, contentFormat = "html",
        extraMetadata = """{"tid":"100","floor":$number}"""
    )

    @Test fun oldS1MarkupRecoversOrderedDistinctSameThreadQuotesAndBacklinks() {
        val firstFloor = floor(111, 2)
        val secondFloor = floor(112, 3)
        val quoting = floor(113, 4, """
            <blockquote>
            <a href="forum.php?mod=redirect&amp;goto=findpost&amp;pid=111&amp;ptid=100">甲</a>
            <a href="https://bbs.saraba1st.com/2b/forum.php?ptid=100&amp;pid=112&amp;goto=findpost">乙</a>
            <a href="?goto=findpost&amp;pid=111&amp;ptid=100">重复</a>
            <a href="?goto=findpost&amp;pid=111&amp;ptid=900">不同主题</a>
            <a href="?goto=findpost&amp;pid=113&amp;ptid=100">自引用</a>
            <a href="https://example.com/?goto=findpost&amp;pid=114&amp;ptid=100">外站</a>
            <a href="?goto=findpost&amp;pid=115">无主题</a>
            <a href="?goto=findpost&amp;pid=116&amp;ptid=100">未采集</a>
            </blockquote><a href="?goto=findpost&amp;pid=117&amp;ptid=100">普通外链</a>
        """.trimIndent())
        val directory = assemble(quoting, firstFloor, secondFloor)
        val citations = directory.page(DiscussionView.REFERENCES)
        assertEquals(listOf(firstFloor.platformId, secondFloor.platformId, "stage1st_comment_100_116"), citations.items.map { it.id })
        assertFalse(citations.items.last().canOpen)
        val cited = assemble(firstFloor, secondFloor, quoting)
        assertEquals(1, cited.overview.target?.backlinks)
        assertEquals(quoting.platformId, cited.page(DiscussionView.BACKLINKS).items.single().id)
        assertTrue(cited.page(DiscussionView.REPLIES).items.isEmpty())
        val old = quoting.copy(parentId = firstFloor.platformId, content = "旧版已解析的引用")
        assertEquals(listOf(firstFloor.platformId), old.discussionReferences())
        assertEquals("stage1st_post_100", old.replyTarget()?.contentId)
        assertEquals(firstFloor.platformId, old.parentId)
    }

    @Test fun ngaSeparatesDirectReplyFromAdditionalQuotesAndRejectsOtherThreads() {
        val url = "https://ngabbs.com/app_api.php?__lib=post&__act=list&tid=10"
        val captured = NgaParser.parse(RawData(hostApp = "gov.pianzong.androidnga", url = url, json = """
            {"result":[{"tid":10,"pid":90,"lou":4,"comment_to_id":31,
             "content":"[quote][pid=32,10,1]a[/pid][/quote][quote][pid=44,11,1]b[/pid][/quote][quote][pid=33,10,1]c[/pid][/quote]"}]}
        """), url).single().toDetailRecord()
        assertEquals("nga_comment_31", captured.parentId)
        assertEquals(listOf("nga_comment_32","nga_comment_33"), captured.discussionReferences())
        val thread = captured.copy(recordType = "post", platformId = "nga_post_10", parentId = "", extraMetadata = "{}")
        assertEquals(thread.platformId, captured.topicId())
        val info = assemble(captured, thread).overview
        assertTrue(info.partial)
        assertEquals(thread.platformId, info.topic?.id)
    }

    @Test fun tiebaSubfloorOwnershipUsesTheFloorIdNotTheMentionedAuthor() {
        val post = DetailRecord(platform = "tieba", platformId = "tieba_thread_101", recordType = "lou")
        val layer = post.copy(platformId = "tieba_post_2", parentId = post.platformId, recordType = "floor",
            extraMetadata = """{"thread_id":"101","floor":2}""")
        val unrelated = layer.copy(platformId = "tieba_post_3", extraMetadata = """{"thread_id":"101","floor":3}""")
        val sub = layer.copy(platformId = "tieba_post_4", recordType = "comment", parentId = layer.platformId,
            extraMetadata = """{"thread_id":"101","floor":2,"reply_to_id":"3"}""")
        val info = assemble(sub, post, layer, unrelated).overview
        assertEquals(layer.platformId, info.branch?.id)
        assertEquals(post.platformId, info.topicId)
        assertTrue(sub.discussionReferences().isEmpty())
        assertEquals(listOf(1,0), info.items.map { it.replies })
        val merge = mergeTiebaDetails(
            TiebaDetailSnapshot(post, post, post),
            listOf(NasRemoteDetail(post.toEntity(), null, listOf(layer.toEntity(), unrelated.toEntity(), sub.toEntity())))
        )
        assertEquals(2, merge.floors.size)
        assertEquals(sub.platformId, merge.repliesByParent[layer.platformId]?.single()?.platformId)
    }

    @Test fun typedFloorFilterMatchesTheExactFloorLocallyAndRemotely() {
        val seed = floor(412, 12)
        val info = assemble(seed, floor(1121, 121)).overview
        val filter = DiscussionFilter(query = "#12")
        assertEquals(seed.platformId, mergeDiscussion(info, null, filter).items.single().id)
        val url = discussionUrl("https://example.org", seed.identity, filter, 0)
        assertEquals("12", url.queryParameter("floor"))
        assertNull(url.queryParameter("query"))
        assertNull(DiscussionFilter(query = "#-1").floor)
    }

    @Test fun chineseKeyboardFloorTokensKeepLocalAndNasResultsAligned() {
        val target = floor(981, 55)
        val info = assemble(target, floor(982, 551)).overview
        for (text in listOf("#55", "＃55", "＃５５", "  ＃55  ")) {
            val selection = DiscussionFilter(query = text)
            assertEquals(target.platformId, mergeDiscussion(info, null, selection).items.single().id)
            for (platform in listOf("stage1st", "tieba", "nga")) {
                val url = discussionUrl("https://example.org", RecordIdentity.of(platform, "test"), selection, 0)
                assertEquals("55", url.queryParameter("floor"))
                assertNull(url.queryParameter("query"))
            }
        }
        for (text in listOf("＃", "＃-1", "＃55楼", "问题＃55", "＃2147483648")) {
            assertNull(DiscussionFilter(query = text).floor)
        }
        val plain = discussionUrl("https://example.org", first.identity, DiscussionFilter(query = "＃55"), 0)
        assertEquals("＃55", plain.queryParameter("query"))
        assertNull(plain.queryParameter("floor"))
    }

    @Test fun olderNasReturningQuestionMembersCannotMixAnswersIntoReplies() {
        val replyToQuestion = comment.copy(platformId = "zhihu_comment_81", parentId = q.platformId)
        val rows = mergeLocalAndRemoteComments(q.toEntity(), emptyList(),
            listOf(first.toEntity(),second.toEntity(),replyToQuestion.toEntity(),comment.toEntity(),reply.toEntity()))
        assertEquals(listOf(replyToQuestion.platformId), rows.map { it.platformId })
    }

    @Test fun deepDiscussionCountsAllDescendantsWithoutRecursionOrSiblingLeak() {
        val chain = List(320) { index ->
            comment.copy(platformId = "zhihu_comment_$index", parentId =
                if (index == 0) first.platformId else "zhihu_comment_${index-1}")
        }
        val view = assemble(first, *chain.toTypedArray()).page(DiscussionView.REPLIES)
        assertEquals(320, view.target?.replies)
        assertEquals(319, view.items.first().replies)
        assertEquals(0, view.items.last().replies)
        assertEquals(320, view.items.size)
    }

    @Test fun navKeepsTheDirectoryAndOriginSeparate() {
        val nav = DetailNavigationViewModel()
        nav.push(first.toEntity())
        val original = nav.entries.last()
        nav.pushDiscussion(first.toEntity(), DiscussionView.MEMBERS)
        val directory = nav.entries.last()
        nav.pushDiscussion(first.toEntity(), DiscussionView.MEMBERS)
        assertEquals(2, nav.entries.size)
        nav.openFromDirectory(directory, second.toEntity())
        nav.openFromDirectory(directory, first.toEntity())
        assertEquals(second.platformId, nav.entries.last().record.platformId)
        assertTrue(nav.pop())
        assertSame(directory, nav.entries.last())
        nav.openFromDirectory(directory, first.toEntity())
        assertSame(original, nav.entries.last())
        nav.push(q.toEntity())
        assertEquals(DiscussionView.MEMBERS, nav.entries.last().directory)
    }

    @Test fun nasDirectoryRecognizesStoredSummaryMissingAndRejectsIdentityDrift() {
        val json = """
        {
          "topic":{"platform":"zhihu","platformId":"zhihu_question_52","title":"示例","record":null},
          "target":{"platform":"zhihu","platformId":"zhihu_answer_1","state":"stored"},
          "branch":null,"ancestors":[],"items":[
            {"platform":"zhihu","platformId":"zhihu_answer_1","state":"stored","voteCount":4,
             "record":{"platform":"zhihu","platformId":"zhihu_answer_1","content":"","plainText":"这是远端预览"}},
            {"platform":"zhihu","platformId":"zhihu_answer_2","state":"summary","excerpt":"摘要"},
            {"platform":"zhihu","platformId":"zhihu_answer_3","state":"missing"}
          ],"page":0,"size":3,"total":5,"partial":true
        }
        """.trimIndent()
        val parsed = parseDiscussionPage(json, first.identity, 0)
        assertEquals(1,parsed.nextPage)
        assertTrue(parsed.items.first().canOpen)
        assertNull(parsed.items.first().record)
        assertEquals("这是远端预览",parsed.items.first().excerpt)
        assertEquals(RelatedTargetState.REFERENCE_ONLY,parsed.items[1].state)
        assertFalse(parsed.items.last().canOpen)
        assertThrows(IllegalArgumentException::class.java) { parseDiscussionPage(json, first.identity, 2) }
        assertThrows(IllegalArgumentException::class.java) { parseDiscussionPage(json, second.identity, 0) }
        assertThrows(IllegalArgumentException::class.java) { parseDiscussionPage(json.replace("zhihu", "nga"), first.identity, 0) }
    }

    @Test fun nasPagingMergesLocalAndRemoteRecordsWithoutDuplicateRowsOrReplacingBodyWithExcerpt() {
        val local = assemble(first, second).overview
        val known = local.items.first()
        val item = DiscussionNode("zhihu_answer_7", RelatedTargetState.RECORDED, captured = 60, excerpt = "远程")
        val remote = local.copy(items = listOf(known.copy(state = RelatedTargetState.REFERENCE_ONLY, record = null), item), nextPage = 1)
        val more = appendDiscussionPage(remote, remote.copy(items = listOf(item), nextPage = null))
        val merged = mergeDiscussion(local, more, DiscussionFilter(order = DiscussionOrder.CAPTURED))
        assertNull(merged.nextPage)
        assertEquals(listOf(item.id, second.platformId, first.platformId), merged.items.map { it.id })
        assertEquals(first, merged.items.last().record)
        assertEquals(second.platformId, mergeDiscussion(local, null, DiscussionFilter(query = "乙")).items.single().id)
        assertThrows(IllegalArgumentException::class.java) {
            mergeDiscussion(local, remote.copy(topicId = "zhihu_question_99"), DiscussionFilter())
        }
    }

    @Test fun queryParametersAreEscapedAndPrefixedBasePathIsPreserved() {
        val url = discussionUrl("https://example.org/archive", first.identity,
            DiscussionFilter(DiscussionView.MEMBERS, DiscussionOrder.VOTES, "图 & 证据 =", "user+1"), 3)
        assertEquals("/archive/api/v1/library/topic",url.encodedPath)
        assertEquals("true",url.queryParameter("brief"))
        assertEquals("zhihu_answer_1",url.queryParameter("platformId"))
        assertEquals("图 & 证据 =",url.queryParameter("query"))
        assertEquals("user+1",url.queryParameter("authorId"))
        assertEquals("votes",url.queryParameter("sort"))
        assertEquals("3",url.queryParameter("page"))
    }
}
