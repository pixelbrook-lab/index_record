package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.nas.NasApiClient
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchGateway
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.nas.SearchIssue
import com.melonhu.indexrecord.nas.SearchWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SearchWindowTest {
    private val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://archive.example.org", bearerToken = "fixture")
    private val exact = SearchFilter(sources = setOf(SearchMatchSource.TEXT_EXACT))
    private fun hit(number: Int, topic: Int = number): SearchResultItem {
        val post = UniversalRecord(platform = "stage1st", platformId = "stage1st_comment_${topic}_$number",
            recordType = "comment", title = "回复", content = "命中 $number")
        return SearchResultItem(post, .4, exact.sources,
            thread = SearchThread(RecordIdentity.of("stage1st", "stage1st_post_$topic"), "讨论 $topic"))
    }
    private fun output(rows: List<SearchResultItem>) = HybridSearchOutput("命中", listOf("命中"), rows, false)

    @Test fun saturatedDiscussionExpandsOnlyFullExactLaneUntilCapAndKeepsOrder() = runBlocking {
        val calls = CopyOnWriteArrayList<Int>()
        val remote = CopyOnWriteArrayList<Set<SearchMatchSource>>()
        val final = withTimeout(5_000) {
            NasSearchGateway.searchWithProviders("命中", SearchFilter(), 60, cfg, window = MutableStateFlow(SearchWindow(true)),
                localSearch = { _, _, size ->
                    calls += size
                    val hits = (1..size).map { hit(it, if (it <= 190) 1 else it) }
                    output(if (size == 60) hits else hits.reversed())
                },
                remoteSearch = { _, filter, _ -> remote += filter.sources; output(emptyList()) }
            ).last()
        }
        assertEquals(listOf(60, 120, 200), calls.toList())
        assertEquals(2, remote.size)
        assertTrue(final.atCap)
        assertFalse(final.canLoadMore)
        assertEquals((1..60).map { hit(it, 1).record.identity }, final.output.results.take(60).map { it.record.identity })
        val groups = final.groups
        assertEquals(groupSearchHits(final.output.results), groups)
        assertEquals(11, groups.size)
        val page = searchPage(final.output.results, groups, true, 60, listOf(groups.first().thread.id.searchKey()))
        assertEquals(0, page.hidden)
        assertEquals(201, page.rows.size)
        assertEquals(190, groups.first().hits.size)
        assertEquals(44, page.locate(hit(44, 1).record.identity.searchKey()))
        assertEquals(page.rows.size, page.rows.map { it.key }.distinct().size)
    }

    @Test fun repeatedEmptyStagePreservesGroupsAndEnrichmentReplacesPartialTitle() = runBlocking {
        val local = hit(1, 3)
        val updates = mutableListOf<com.melonhu.indexrecord.nas.SearchProgress>()
        val displayed = CompletableDeferred<Unit>()
        withTimeout(5_000) {
            NasSearchGateway.searchWithProviders("命中", exact, 60, cfg,
                localSearch = { _, _, _ -> output(listOf(local)) },
                remoteSearch = { _, _, _ -> displayed.await(); output(emptyList()) }
            ).onEach {
                updates.add(it)
                displayed.complete(Unit)
            }.last()
        }
        assertEquals(2, updates.size)
        assertSame(updates.first().groups, updates.last().groups)
        val changed = NasSearchGateway.searchWithProviders("命中", exact, 60, cfg,
            localSearch = { _, _, _ -> output(listOf(local.copy(thread = null))) },
            remoteSearch = { _, _, _ -> output(listOf(local, hit(2, 3))) }
        ).last()
        assertEquals("讨论 3", changed.groups.single().thread.title)
        assertEquals(listOf(1, 2).map { hit(it, 3).record.identity },
            changed.groups.single().hits.map { it.record.identity })
    }

    @Test fun switchingViewDoesNotRepeatModelsAndExplicitMoreContinuesAfterFullWindow() = runBlocking {
        val window = MutableStateFlow(SearchWindow(false))
        val calls = CopyOnWriteArrayList<Int>()
        var switched = false
        val result = withTimeout(5_000) {
            NasSearchGateway.searchWithProviders("命中", SearchFilter(sources = setOf(SearchMatchSource.TEXT_SEMANTIC)),
                60, cfg, window = window,
                localSearch = { _, _, _ -> error("Unexpected local inference") },
                remoteSearch = { _, _, size ->
                    calls += size
                    output((1..minOf(61, size)).map { hit(it, 1) })
                }
            ).onEach { progress ->
                if (!progress.pending && progress.canLoadMore && !switched) {
                    switched = true
                    window.value = SearchWindow(true)
                    kotlinx.coroutines.delay(75)
                    assertEquals(listOf(60), calls.toList())
                    window.value = SearchWindow(true, 1)
                }
            }.last()
        }
        assertEquals(listOf(60, 120), calls.toList())
        assertEquals(61, result.output.results.size)
        assertFalse(result.atCap)
    }

    @Test fun enoughDistinctTopicsNeverAutomaticallyWidenAndManualRequestIsStillAvailable() = runBlocking {
        val window = MutableStateFlow(SearchWindow(true))
        val calls = CopyOnWriteArrayList<Int>()
        withTimeout(5_000) {
            NasSearchGateway.searchWithProviders("命中", exact, 60, NasConfigSnapshot(), window = window,
                localSearch = { _, _, size -> calls += size; output((1..size).map { hit(it) }) },
                remoteSearch = { _, _, _ -> error("local only") }
            ).first { progress ->
                if (progress.pending) false else {
                    assertTrue(progress.canLoadMore)
                    kotlinx.coroutines.delay(75)
                    assertEquals(listOf(60), calls.toList())
                    true
                }
            }
        }
        assertEquals(listOf(60), calls.toList())
    }

    @Test fun changingLibraryDuringExpansionDiscardsEveryPreviouslyReturnedRemoteResult() = runBlocking {
        val final = withTimeout(5_000) {
            NasSearchGateway.searchWithProviders("命中", exact, 60, cfg, window = MutableStateFlow(SearchWindow(true)),
                localSearch = { _, _, _ -> output(listOf(hit(202))) },
                remoteSearch = { _, _, size ->
                    if (size > 60) throw NasHttpFailure(409)
                    output((1..60).map { hit(it, 1) })
                }
            ).last()
        }
        assertEquals(SearchIssue.LIBRARY_CHANGED, final.issue)
        assertEquals(listOf(hit(202).record.identity), final.output.results.map { it.record.identity })
    }

    @Test fun incompleteUnverifiedContextsAndCyclesRemainSeparateEvenWithEqualTitles() {
        fun broken(id: String, parent: String) = hit(1).copy(record = UniversalRecord(
            platform = "zhihu", recordType = "comment", platformId = id, parentId = parent, title = "重复标题"
        ), thread = SearchThread(RecordIdentity.of("zhihu", "zhihu_comment_999"), "重复标题", partial = true))
        val rows = listOf(broken("zhihu_comment_1","zhihu_comment_2"), broken("zhihu_comment_2","zhihu_comment_1"),
            broken("zhihu_comment_3","unknown"), broken("zhihu_comment_4","unknown"))
        assertEquals(4, groupSearchHits(rows).size)
        val resolved = resolveSearchThreads(rows)
        assertEquals(4, groupSearchHits(resolved).size)
        assertTrue(groupSearchHits(resolved).all { it.thread.partial })
    }

    @Test fun verifiedVideoScopeOverridesWrongParentEvenWithoutLegacyTopicMetadata() {
        val response = NasApiClient.parseSearchResponse("""{"results":[
            {"record":{"platform":"bilibili","platformId":"bilibili_comment_1_12_100","recordType":"comment",
            "parentId":"bilibili_video_45"},"context":{"platform":"bilibili","platformId":"bilibili_comment_1_12_100",
            "threadId":"bilibili_video_45","threadTitle":"错误视频","partial":true}},
            {"record":{"platform":"bilibili","platformId":"bilibili_comment_1_12_101","recordType":"comment"},
            "context":{"platform":"bilibili","platformId":"bilibili_comment_1_12_101","threadId":"bilibili_video_12",
            "threadTitle":"真实视频","partial":false}}]}""")
        val group = groupSearchHits(resolveSearchThreads(response.results)).single()
        assertEquals("bilibili_video_12", group.thread.id.contentId)
        assertEquals("真实视频", group.thread.title)
        assertEquals(2, group.hits.size)
    }

    @Test fun answerUsesQuestionTitleButNeverMergesWithAnotherAnswerToTheSameQuestion() {
        val question = UniversalRecord(platform = "zhihu", recordType = "question", platformId = "zhihu_question_1", title = "真实问题")
        val answers = (1..2).map { i -> hit(i).copy(record = question.copy(
            platformId = "zhihu_answer_$i", recordType = "answer", parentId = question.platformId, title = "知乎回答 $i"), thread = null) }
        val roots = groupSearchHits(resolveSearchThreads(answers) { listOf(question) })
        assertEquals(listOf("真实问题", "真实问题"), roots.map { it.thread.title })
        assertEquals(2, roots.size)
    }

    @Test fun stableMemberPositionIsComputedAfterFoldingAndRoleMerging() {
        val results = listOf(hit(1, 1), hit(2, 1), hit(3, 2), hit(4, 3))
        val groups = groupSearchHits(results)
        val selected = results[2].record.identity.searchKey()
        val page = searchPage(results, groups, true, 2, listOf(groups[1].thread.id.searchKey()))
        assertEquals(1, page.hidden)
        assertEquals(2, page.locate(selected))
        assertEquals(-1, searchPage(results, groups, true, 2, emptyList()).locate(selected))
        assertEquals(2, searchPage(results, groups, false, 2, emptyList()).hidden)
        assertEquals(2, searchPage(results, groups, false, 200, emptyList()).locate(selected))
    }
}
