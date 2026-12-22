package com.melonhu.indexrecord.search

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.nas.*
import com.melonhu.indexrecord.viewmodel.searchText
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class FederatedSearchTest {
    @get:Rule val temp = TemporaryFolder()
    private val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://archive.example.org", bearerToken = "test")
    private val exact = SearchMatchSource.TEXT_EXACT
    private val ocr = SearchMatchSource.OCR_EXACT
    private val semantic = SearchMatchSource.TEXT_SEMANTIC
    private val visual = SearchMatchSource.IMAGE_VISUAL
    private val phone = UniversalRecord(
        id = 1, platform = "zhihu", platformId = "zhihu_answer_20", recordType = "answer",
        content = "手机独有", title = "问题", captureTime = 200L
    )
    private val remote = phone.copy(id = -1, platform = "bilibili", platformId = "bilibili_video_55",
        recordType = "video", title = "只在归档库里")
    private fun hit(row: UniversalRecord, kind: SearchMatchSource = exact) =
        SearchResultItem(row, .2, setOf(kind))
    private fun result(vararg hits: SearchResultItem) = HybridSearchOutput("词", listOf("词"), hits.toList(), false)

    @Test fun successEmptyOtherAndDuplicateNeverHideLocal() = runBlocking {
        val options = listOf(result(), result(hit(remote)), result(hit(phone.copy(id = -91L))))
        val expected = listOf(1,2,1)
        for ((index, response) in options.withIndex()) {
            val updates = NasSearchGateway.searchWithProviders(
                "词", SearchFilter(sources = setOf(exact)), 20, cfg,
                localSearch = { _, _, _ -> result(hit(phone)) },
                remoteSearch = { _, _, _ -> delay(50); response }
            ).toList()
            assertTrue(updates.first().pending)
            assertEquals(phone, updates.first().output.results.single().record)
            val final = updates.last()
            assertNull(final.issue)
            assertFalse(final.pending)
            assertEquals(expected[index], final.output.results.size)
            assertEquals(1L, final.output.results.first().record.id)
            if (index == 1) {
                val optionsFromHits = SearchFacets.fromHits(final.output.results)
                assertTrue("bilibili" in optionsFromHits.platforms)
                assertTrue("bilibili:video" in optionsFromHits.types)
            }
        }
    }

    @Test fun stageDeliversHitsBeforeSlowModelAndRunsEachRemoteSourceOnce() = runBlocking {
        val stages = CopyOnWriteArrayList<Set<SearchMatchSource>>()
        val first = CompletableDeferred<Unit>()
        val updates = withTimeout(3000) {
            val values = ArrayList<SearchProgress>()
            NasSearchGateway.searchWithProviders(
                "词", SearchFilter(), 20, cfg,
                localSearch = { _, f, _ ->
                    assertEquals(setOf(exact,ocr), f.sources)
                    result(hit(phone))
                },
                remoteSearch = { _, f, _ ->
                    stages += f.sources
                    if (semantic in f.sources) {
                        first.await()
                        result(hit(remote.copy(id=-9), semantic).copy(textSemanticSnippet = "语义"))
                    } else result(hit(remote, ocr).copy(matchedOcrItems = listOf(MatchedOcrItem("img", "OCR"))))
                }
            ).collect { update ->
                values.add(update)
                if (update.output.results.size == 2) first.complete(Unit)
            }
            values
        }
        assertEquals(setOf(setOf(exact,ocr), setOf(semantic,visual)), stages.toSet())
        assertEquals(2, stages.size)
        assertEquals(listOf(phone.identity,remote.identity), updates.last().output.results.map { it.record.identity })
        val combined = updates.last().output.results.last()
        assertEquals(setOf(ocr, semantic), combined.sources)
        assertEquals("OCR", combined.matchedOcrSnippet)
        assertEquals("语义", combined.textSemanticSnippet)
    }

    @Test fun modelTimeoutCannotDropNorBlockExactAndVisualOnlyNeverRequestsText() = runBlocking {
        val updates = NasSearchGateway.searchWithProviders(
            "词", SearchFilter(), 20, cfg, modelTimeout = 60,
            localSearch = { _, _, _ -> result(hit(phone)) },
            remoteSearch = { _, f, _ ->
                if (semantic in f.sources) delay(5000)
                result(hit(remote))
            }
        ).toList()
        assertEquals(SearchIssue.TIMEOUT, updates.last().issue)
        assertEquals(2, updates.last().output.results.size)
        val locals = AtomicInteger()
        val only = NasSearchGateway.searchWithProviders(
            "词", SearchFilter(sources = setOf(visual)), 20, cfg,
            localSearch = { _, _, _ -> locals.incrementAndGet(); result(hit(phone)) },
            remoteSearch = { _, f, _ -> assertEquals(setOf(visual),f.sources); throw ConnectException() }
        ).last()
        assertEquals(0, locals.get())
        assertEquals(SearchIssue.OFFLINE, only.issue)
        assertTrue(only.output.results.isEmpty())
    }

    @Test fun cloudRevocationDropsPriorExternalHitsAndPreservesLocal() = runBlocking {
        for (status in listOf(401,403,409)) {
            val x = NasSearchGateway.searchWithProviders(
                "词",SearchFilter(),20,cfg,
                localSearch = { _, _, _ -> result(hit(phone)) },
                remoteSearch = { _, f, _ ->
                    if (semantic in f.sources) {
                        delay(60)
                        throw NasHttpFailure(status)
                    }
                    result(hit(remote))
                }
            ).last()
            assertEquals(listOf(phone), x.groups.flatMap { it.hits }.map { it.record })
            assertEquals(groupSearchHits(x.output.results), x.groups)
            assertEquals(if(status == 409) SearchIssue.LIBRARY_CHANGED else SearchIssue.PAIRING,x.issue)
            assertEquals(listOf(phone),x.output.results.map { it.record })
        }
        assertEquals(SearchIssue.BUSY,searchIssue(NasHttpFailure(503)))
        assertEquals(SearchIssue.TIMEOUT,searchIssue(SocketTimeoutException()))
    }

    @Test fun disabledRemoteOrLocalOnlyNeverSendsQueryOrSilentlyChangesSource() = runBlocking {
        val filters = CopyOnWriteArrayList<Set<SearchMatchSource>>()
        val contacted = AtomicInteger()
        for (offline in listOf(NasConfigSnapshot(),cfg.copy(remoteSearchEnabled=false))) {
            val final = NasSearchGateway.searchWithProviders(
                "词",SearchFilter(sources=setOf(semantic)),20,offline,
                localSearch = { _, f, _ -> filters.add(f.sources); result(hit(phone,semantic)) },
                remoteSearch = { _, _, _ -> contacted.incrementAndGet(); result() }
            ).last()
            assertEquals(phone, final.output.results.single().record)
        }
        assertTrue(filters.all { it == setOf(semantic) })
        assertEquals(0,contacted.get())
        assertEquals("https://archive.example.org/path", searchText("https://archive.example.org/path?key=secret#section"))
    }

    @Test fun identityAndAliasesUseStableKeysAndMergeEvidenceWithoutCombiningScores() {
        val tweet = phone.copy(platform="twitter",platformId="twitter_tweet_78",recordType="tweet")
        val reply = tweet.copy(id=-65,platformId="twitter_comment_78",recordType="comment",
            parentId="twitter_tweet_212",captureTime=390,content="new")
        val items = mergeSearchHits(
            listOf(hit(tweet).copy(textExactSnippet="本机正文",matchedOcrItems=listOf(MatchedOcrItem("a","甲")))),
            listOf(hit(reply,visual).copy(rrfScore=65.0,matchedOcrItems=listOf(MatchedOcrItem("a","甲"),MatchedOcrItem("b","乙"))),
                hit(phone.copy(id=-65)))
        )
        assertEquals(2,items.size)
        val one = items.first()
        assertEquals(1L,one.record.id)
        assertEquals("tweet",one.record.recordType)
        assertEquals("new",one.record.content)
        assertEquals("comment",one.alternateRoles.single().recordType)
        assertEquals("twitter_tweet_212",one.alternateRoles.single().parentId)
        assertEquals(.2,one.rrfScore,0.0)
        assertEquals(2,one.matchedOcrItems.size)
        assertEquals(setOf(exact,visual),one.sources)
        assertEquals(2,items.map { it.record.identity.searchKey() }.distinct().size)
    }

    @Test fun localAndRemoteContextsPreserveQuestionBoundariesAndActualFloorHits() {
        val one=phone.copy(parentId="zhihu_question_1")
        val two=one.copy(platformId="zhihu_answer_21")
        val root=one.copy(recordType="comment",platformId="zhihu_comment_1",parentId=one.platformId)
        val child=root.copy(platformId="zhihu_comment_2",parentId=root.platformId)
        val s1=phone.copy(platform="stage1st",recordType="comment",platformId="stage1st_comment_7_8",parentId="stage1st_comment_7_3")
        val remoteHit=s1.copy(id=-1,platformId="stage1st_comment_7_9")
        val hits=resolveSearchThreads(listOf(hit(child),hit(one),hit(two),hit(s1),
            hit(remoteHit).copy(thread=SearchThread(RecordIdentity.of("stage1st","stage1st_post_7"),"楼主标题")))) { ids ->
            listOf(root).filter { it.identity in ids }
        }
        val groups=groupSearchHits(hits)
        assertEquals(3,groups.size)
        assertEquals(one.identity,groups[0].thread.id)
        assertEquals(listOf(child,one),groups[0].hits.map { it.record })
        assertEquals(two.identity,groups[1].thread.id)
        assertEquals("楼主标题",groups[2].thread.title)
        assertEquals(listOf(s1.platformId,remoteHit.platformId),groups[2].hits.map { it.record.platformId })
    }

    @Test fun facetShapesAndSearchContextDecodeAcrossReleases() {
        val old = parseSearchFacets(JsonParser.parseString(
            """{"platforms":[{"platform":"bilibili"}],"types":[{"key":"bilibili:video"}]}"""
        ).asJsonObject)
        val modern = parseSearchFacets(JsonParser.parseString(
            """{"platforms":["bilibili"],"types":["bilibili:video","unqualified"]}"""
        ).asJsonObject)
        assertEquals(old,modern)
        assertEquals(setOf("bilibili:video","zhihu:answer"),(old + SearchFacets.fromHits(listOf(hit(phone)))).types)
        val response = NasApiClient.parseSearchResponse("""
            {"query":"示例","results":[{"record":{"platform":"stage1st","platformId":"stage1st_comment_17_4","recordType":"comment","id":25},
             "context":{"platform":"stage1st","platformId":"stage1st_comment_17_4","threadId":"stage1st_post_17","threadTitle":"主题"},
             "sources":["TEXT_EXACT"]}]}
        """)
        assertEquals("stage1st_post_17", response.results.single().thread?.id?.contentId)
        assertEquals("主题",response.results.single().thread?.title)
    }

    @Test fun unindexedWindowIsBoundedHonorsMetadataAndEvictsIndexedItems() {
        val rows=(1L..5L).map { phone.copy(id=it,platformId="zhihu_answer_$it", authorName="作者 $it") }
        val recent=RecentSearchWindow(2)
        recent.remember(rows)
        val lookup:(List<Long>)->List<UniversalRecord> = { ids -> rows.filter { it.id in ids } }
        assertEquals(2,recent.search(listOf("手机"),SearchFilter(),20,lookup).size)
        assertEquals(1,recent.search(listOf("手机"),SearchFilter(author="作者 4"),20,lookup).size)
        assertTrue(recent.search(listOf("手机"),SearchFilter(sources=setOf(ocr)),20,lookup).isEmpty())
        assertTrue(recent.search(listOf("手机"),SearchFilter(platforms=setOf("tieba")),20,lookup).isEmpty())
        recent.indexed(listOf(rows.last().copy(captureTime=100L)))
        assertEquals(2,recent.search(listOf("手机"),SearchFilter(),20,lookup).size)
        recent.indexed(rows)
        assertTrue(recent.search(listOf("手机"), SearchFilter(),20,lookup).isEmpty())
    }

    @Test fun startupBridgeOnlyLoadsNewestUnindexedRecordsAndNeverResurrectsRemovedRows() {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val records = (1..130).map {
                phone.copy(id = 0L, platformId = "zhihu_answer_$it", captureTime = it.toLong())
            }
            box.put(records)
            SearchFtsStore(":memory:").use { fts ->
                val last = records.last()
                fts.upsertRecordLight(RecordTextInput(last.id, "题", "", "手机", emptyList(), last.captureTime))
                val recent = RecentSearchWindow(4)
                recent.seed(box, fts)
                val hits = recent.search(listOf("手机"), SearchFilter(), 20) { box.get(it) }
                assertEquals(listOf(129L,128L,127L), hits.map { it.record.captureTime })
                box.remove(hits.first().record.id)
                assertEquals(2,recent.search(listOf("手机"), SearchFilter(), 20) { box.get(it) }.size)
                recent.backfilled(hits.map {
                    RecordTextInput(it.record.id, "", "", "", emptyList(), it.record.captureTime)
                })
                assertTrue(recent.search(listOf("手机"), SearchFilter(), 20) { error("no lookup") }.isEmpty())
            }
        }
    }

    @Test fun ftsFiltersAuthorsBeforeTheResultLimitAndUsesCurrentImageMembership() {
        SearchFtsStore(":memory:").use { fts ->
            val rows = (1..160).map { i ->
                RecordTextInput(i.toLong(),"相同标题",if (i==160) "甲%_乙" else "其他",
                    "相同内容", if (i==160) listOf("https://example.org/image") else emptyList(),
                    i.toLong(), "zhihu","answer",authorId = "u-$i")
            }
            fts.upsertRecordsLight(rows)
            val input = SearchFilter(author="%_",onlyWithImages=true)
            assertEquals(160L,fts.searchTextExact("相同",1,input).single().recordId)
            assertEquals(160L,fts.searchTextExact("相同",1,input.copy(author="U-160")).single().recordId)
            assertTrue(fts.searchTextExact("相同",1,input.copy(author="U-16")).isEmpty())
            fts.upsertRecordLight(rows.last().copy(imageUrls = emptyList()))
            assertTrue(fts.searchTextExact("相同",1,input).isEmpty())
        }
    }
}
