package com.melonhu.indexrecord.nas

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.recordSnapshot
import com.melonhu.indexrecord.data.repository.assembleMergedDetailSnapshot
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.provider.HookDataProvider
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.IndexStatus
import com.melonhu.indexrecord.search.RecordTextInput
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchFtsStore
import com.melonhu.indexrecord.search.SearchIndexingCoordinator
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.TextChunk
import com.melonhu.indexrecord.search.VectorIndexStore
import com.melonhu.indexrecord.viewmodel.SearchQuerySignal
import com.melonhu.indexrecord.viewmodel.SearchUiState
import com.melonhu.indexrecord.viewmodel.SearchViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class NasCompanionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsePairingStringSupportsUriAndJson() {
        val uri = "indexrecord-nas://pair?lan=http%3A%2F%2F192.168.1.50%3A8787%2F&wan=https%3A%2F%2Fnas.example.com%2F&token=irnas_abc123"
        val p1 = NasSettings.parsePairingString(uri)
        assertNotNull(p1)
        assertEquals("http://192.168.1.50:8787", p1!!.lanBaseUrl)
        assertEquals("https://nas.example.com", p1.wanBaseUrl)
        assertEquals("irnas_abc123", p1.bearerToken)

        val json = """{"lan":"http://10.0.0.8:8787/","wan":"https://vault.example.org","token":"irnas_xyz"}"""
        val p2 = NasSettings.parsePairingString(json)
        assertNotNull(p2)
        assertEquals("http://10.0.0.8:8787", p2!!.lanBaseUrl)
        assertEquals("https://vault.example.org", p2.wanBaseUrl)
        assertEquals("irnas_xyz", p2.bearerToken)

        assertNull(NasSettings.parsePairingString("not-a-pairing-link"))
    }

    @Test
    fun imageProxyModeDefaultsToFallbackOn404WhenUnset() {
        assertEquals(NasImageProxyMode.FALLBACK_ON_404, NasImageProxyMode.fromStored(null))
        assertEquals(NasImageProxyMode.FALLBACK_ON_404, NasImageProxyMode.fromStored(""))
        assertEquals(NasImageProxyMode.OFF, NasImageProxyMode.fromStored("OFF"))
        assertEquals(NasImageProxyMode.PREFER_NAS_THUMB, NasImageProxyMode.fromStored("PREFER_NAS_THUMB"))
    }

    @Test
    fun endpointValidatorAllowsPrivateHttpAndPublicHttpsButBlocksPublicHttp() {
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://192.168.10.20:8787"))
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://10.0.0.5:8787"))
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://172.16.2.4:8787"))
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://fnos.local:8787"))
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("https://nas.example.com"))

        // Public cleartext HTTP MUST be blocked to protect the Bearer Token (including fc*/fd* domains that must NOT match IPv6 ULA!)
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("http://nas.example.com"))
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("http://fc2.com:8787"))
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("http://fdic.gov:8787"))
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("http://fe80.example.com"))
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("http://8.8.8.8:8787"))
        assertFalse(NasEndpointResolver.isEndpointUrlPermitted("file:///etc/passwd"))
        // Real IPv6 ULA & loopback literals remain allowed
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://[::1]:8787"))
        assertTrue(NasEndpointResolver.isEndpointUrlPermitted("http://[fd00::1]:8787"))
    }

    @Test
    fun parseSearchResponseAssignsUniqueNegativeIdsForColdRecordsAndPreservesLocalIds() {
        val rawJson = """
            {
              "query": "离线检索",
              "highlight_terms": ["离线检索"],
              "used_vector_search": true,
              "results": [
                {
                  "record": {
                    "id": 101,
                    "platform": "zhihu",
                    "recordType": "answer",
                    "platformId": "zh_local",
                    "title": "本地仍在的记录",
                    "content": "正文1",
                    "contentFormat": "markdown",
                    "authorId": "a1",
                    "authorName": "作者A",
                    "authorAvatar": "",
                    "sourceUrl": "https://zhihu.com/1",
                    "parentId": "",
                    "publishTime": 1700000000000,
                    "captureTime": 1700000005000,
                    "extraMetadata": "{}"
                  },
                  "rrfScore": 0.042,
                  "sources": ["TEXT_EXACT", "TEXT_SEMANTIC"],
                  "textExactSnippet": "命中正文1",
                  "textSimilarity": 0.87,
                  "matchedOcrItems": [],
                  "matchedVisualItems": []
                },
                {
                  "record": {
                    "id": 202,
                    "platform": "xiaohongshu",
                    "recordType": "image_note",
                    "platformId": "xhs_cold_1",
                    "title": "手机已瘦身的冷记录1",
                    "content": "正文2",
                    "contentFormat": "plain_text",
                    "authorId": "a2",
                    "authorName": "作者B",
                    "authorAvatar": "",
                    "sourceUrl": "",
                    "parentId": "",
                    "publishTime": 1700000000000,
                    "captureTime": 1700000001000,
                    "extraMetadata": "{}"
                  },
                  "rrfScore": 0.031,
                  "sources": ["OCR_EXACT", "IMAGE_VISUAL"],
                  "matchedOcrItems": [{"image_url": "https://sns.xhscdn.com/1.jpg", "snippet": "图中文字"}],
                  "matchedVisualItems": [{"image_url": "https://sns.xhscdn.com/1.jpg", "similarity": 0.81}]
                },
                {
                  "record": {
                    "id": 303,
                    "platform": "douban",
                    "recordType": "review",
                    "platformId": "db_cold_2",
                    "title": "手机已瘦身的冷记录2",
                    "content": "正文3",
                    "contentFormat": "plain_text",
                    "authorId": "a3",
                    "authorName": "作者C",
                    "authorAvatar": "",
                    "sourceUrl": "",
                    "parentId": "",
                    "publishTime": 1700000000000,
                    "captureTime": 1700000002000,
                    "extraMetadata": "{}"
                  },
                  "rrfScore": 0.025,
                  "sources": ["TEXT_SEMANTIC"],
                  "matchedOcrItems": [],
                  "matchedVisualItems": []
                }
              ]
            }
        """.trimIndent()

        val output = NasApiClient.parseSearchResponse(rawJson) { platform, pid ->
            if (platform == "zhihu" && pid == "zh_local") 55L else null
        }

        assertTrue(output.usedVectorSearch)
        assertEquals(3, output.results.size)
        assertEquals(55L, output.results[0].record.id)
        assertEquals(-202L, output.results[1].record.id)
        assertEquals(-303L, output.results[2].record.id)
        // Unique keys for Compose LazyColumn
        assertEquals(3, output.results.map { it.record.id }.toSet().size)
        assertTrue(SearchMatchSource.OCR_EXACT in output.results[1].sources)
        assertTrue(SearchMatchSource.IMAGE_VISUAL in output.results[1].sources)
        assertEquals("图中文字", output.results[1].matchedOcrSnippet)
    }

    @Test
    fun searchGatewayGracefullyDegradesToLocalFtsWhenNasOffline() = runBlocking {
        val cfg = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "http://192.168.1.99:8787",
            bearerToken = "irnas_token",
            remoteSearchEnabled = true
        )
        var observedLocalFilter: SearchFilter? = null
        val out = NasSearchGateway.searchWithProviders(
            query = "架构设计",
            filter = SearchFilter(sources = SearchMatchSource.entries.toSet()),
            limit = 40,
            config = cfg,
            remoteSearch = { _, _, _ -> throw IOException("SocketTimeoutException") },
            localSearch = { q, f, _ ->
                observedLocalFilter = f
                HybridSearchOutput(
                    query = q,
                    highlightTerms = listOf(q),
                    results = emptyList(),
                    usedVectorSearch = false
                )
            }
        )

        assertEquals("架构设计", out.query)
        assertNotNull(observedLocalFilter)
        // Local fallback strips heavy semantic/visual sources so offline exact FTS5 always responds instantly
        assertEquals(setOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.OCR_EXACT), observedLocalFilter!!.sources)
        assertTrue(NasSearchGateway.lastSearchNotice.value.orEmpty().contains("降级"))
    }

    @Test
    fun syncStateStorePersistsAckedRecordsAndSnapshotsAcrossReload() {
        val cursorFile = File(tempFolder.root, "nas_sync_cursor.json")
        val store1 = NasSyncStateStore(cursorFile)
        store1.recordAcked(
            ackedRecordKeys = listOf("zhihu:zh_1", "douban:db_2"),
            ackedSnapshotKeys = listOf("capture:s1"),
            maxCaptureTime = 1700005000000L,
            nowMillis = 1700006000000L
        )

        val store2 = NasSyncStateStore(cursorFile)
        val loaded = store2.load()
        assertEquals(1700006000000L, loaded.lastSyncAt)
        assertEquals(1700005000000L, loaded.lastAckedCaptureTime)
        assertTrue(loaded.isRecordAcked("zhihu", "zh_1"))
        assertTrue(loaded.isRecordAcked("douban", "db_2"))
        assertFalse(loaded.isRecordAcked("zhihu", "zh_unacked"))
        assertTrue("capture:s1" in loaded.ackedSnapshotKeys)
    }

    @Test
    fun coldRecordPrunerEnforcesAckRetentionProbeAndSampleVerifyInvariants() {
        val now = 1_750_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L
        val cfg = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "http://192.168.1.9:8787",
            bearerToken = "irnas_ok"
        )
        val oldAcked = UniversalRecord(id = 1, platform = "zhihu", platformId = "old_acked", captureTime = now - 45 * dayMs)
        val oldUnacked = UniversalRecord(id = 2, platform = "zhihu", platformId = "old_unacked", captureTime = now - 60 * dayMs)
        val recentAcked = UniversalRecord(id = 3, platform = "zhihu", platformId = "recent_acked", captureTime = now - 5 * dayMs)

        val cursor = NasSyncCursorState(
            ackedRecords = mapOf(
                "zhihu:old_acked" to (now - 40 * dayMs),
                "zhihu:recent_acked" to (now - 4 * dayMs)
            )
        )
        val dummyCap = NasCapabilities("1.0.0", 1, 1, setOf("TEXT_EXACT"), true, false, NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 5L)

        // 1. Probe failure MUST skip deletion
        var deletedIds = emptyList<Long>()
        val probeFail = NasSyncManager.evaluateAndPruneColdRecords(
            config = cfg,
            cursorState = cursor,
            localRecords = listOf(oldAcked, oldUnacked, recentAcked),
            retentionDays = 30,
            nowMillis = now,
            probeCapabilities = { throw IOException("NAS offline") },
            verifyBatch = { _, _ -> NasVerifyResponse(true, emptyList(), emptyList()) },
            deleteLocalIds = { deletedIds = it }
        )
        assertEquals(0, probeFail.prunedCount)
        assertTrue(deletedIds.isEmpty())

        // 2. Sample verification missing item MUST skip deletion
        val verifyFail = NasSyncManager.evaluateAndPruneColdRecords(
            config = cfg,
            cursorState = cursor,
            localRecords = listOf(oldAcked, oldUnacked, recentAcked),
            retentionDays = 30,
            nowMillis = now,
            probeCapabilities = { dummyCap },
            verifyBatch = { _, _ -> NasVerifyResponse(false, emptyList(), listOf("zhihu:old_acked")) },
            deleteLocalIds = { deletedIds = it }
        )
        assertEquals(0, verifyFail.prunedCount)
        assertTrue(deletedIds.isEmpty())

        // 3. Probe + verify succeed -> deletes ONLY old_acked (id=1), never old_unacked or recent_acked
        val ok = NasSyncManager.evaluateAndPruneColdRecords(
            config = cfg,
            cursorState = cursor,
            localRecords = listOf(oldAcked, oldUnacked, recentAcked),
            retentionDays = 30,
            nowMillis = now,
            probeCapabilities = { dummyCap },
            verifyBatch = { _, sample ->
                assertEquals(listOf("zhihu" to "old_acked"), sample.map { it.platform to it.platformId })
                NasVerifyResponse(true, listOf("zhihu:old_acked"), emptyList())
            },
            deleteLocalIds = { deletedIds = it }
        )
        assertEquals(1, ok.prunedCount)
        assertNull(ok.skippedReason)
        assertEquals(listOf(1L), deletedIds)
    }

    @Test
    fun coldRecordPrunerCleansLocalFtsAndVectorIndexesOnlyWhenPruneSucceeds() {
        val now = 1_750_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L
        val cfg = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "http://192.168.1.9:8787",
            bearerToken = "irnas_ok"
        )
        val oldAcked = UniversalRecord(id = 1L, platform = "zhihu", platformId = "old_acked", title = "旧冷数据", content = "归档冷正文", captureTime = now - 45 * dayMs)
        val oldUnacked = UniversalRecord(id = 2L, platform = "zhihu", platformId = "old_unacked", title = "未同步旧数据", content = "绝不能删除", captureTime = now - 60 * dayMs)
        val recentAcked = UniversalRecord(id = 3L, platform = "zhihu", platformId = "recent_acked", title = "近期热数据", content = "热正文保留", captureTime = now - 5 * dayMs)
        val cursor = NasSyncCursorState(
            ackedRecords = mapOf(
                "zhihu:old_acked" to (now - 40 * dayMs),
                "zhihu:recent_acked" to (now - 4 * dayMs)
            )
        )
        val dummyCap = NasCapabilities("1.0.0", 1, 1, setOf("TEXT_EXACT"), true, false, NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 5L)

        val ftsStore = SearchFtsStore(":memory:")
        try {
            ftsStore.upsertRecordsLight(
                listOf(
                    RecordTextInput(1L, oldAcked.title, "A", oldAcked.content, listOf("https://example.com/1.jpg")),
                    RecordTextInput(2L, oldUnacked.title, "B", oldUnacked.content, listOf("https://example.com/2.jpg")),
                    RecordTextInput(3L, recentAcked.title, "C", recentAcked.content, emptyList())
                )
            )
            val oldChunks = ftsStore.ensureTextChunks(1L, listOf(TextChunk(0, 0, 5, "归档冷正文")))
            val img1 = ftsStore.nextPendingDownloadOrOcrImages(10).single { it.recordId == 1L }
            ftsStore.markImageDownloaded(img1.imageId, IndexStatus.DONE)
            ftsStore.markImageOcrResult(img1.imageId, 1L, "冷图OCR票据", IndexStatus.DONE)

            // Failed verify MUST NOT touch FTS/vector indexes
            var indexCleanupCalls = 0
            NasSyncManager.evaluateAndPruneColdRecords(
                config = cfg,
                cursorState = cursor,
                localRecords = listOf(oldAcked, oldUnacked, recentAcked),
                retentionDays = 30,
                nowMillis = now,
                probeCapabilities = { dummyCap },
                verifyBatch = { _, _ -> NasVerifyResponse(false, emptyList(), listOf("zhihu:old_acked")) },
                deleteLocalIds = {},
                onLocalIndexesRemoved = { indexCleanupCalls++ }
            )
            assertEquals(0, indexCleanupCalls)
            assertEquals(setOf(1L, 2L, 3L), ftsStore.getAllIndexedRecordIds())

            // Successful prune deletes local record AND purges its FTS5 + chunk + image vector keys
            var evictedVectorKeys = LongArray(0)
            var flushed = false
            val res = NasSyncManager.evaluateAndPruneColdRecords(
                config = cfg,
                cursorState = cursor,
                localRecords = listOf(oldAcked, oldUnacked, recentAcked),
                retentionDays = 30,
                nowMillis = now,
                probeCapabilities = { dummyCap },
                verifyBatch = { _, _ -> NasVerifyResponse(true, listOf("zhihu:old_acked"), emptyList()) },
                deleteLocalIds = {},
                onLocalIndexesRemoved = { ids ->
                    indexCleanupCalls++
                    SearchIndexingCoordinator.removeRecordsFromStores(
                        recordIds = ids,
                        ftsStore = ftsStore,
                        reclaimSpace = false,
                        removeVectorKeys = { keys ->
                            evictedVectorKeys = keys
                            keys.size
                        },
                        flushVectors = { flushed = true }
                    )
                }
            )
            assertEquals(1, res.prunedCount)
            assertEquals(1, indexCleanupCalls)
            assertTrue(flushed)
            assertEquals(
                setOf(
                    VectorIndexStore.textKey(1L),
                    VectorIndexStore.textChunkKey(oldChunks.single().chunkId),
                    VectorIndexStore.imageKey(img1.imageId)
                ),
                evictedVectorKeys.toSet()
            )
            assertEquals(setOf(2L, 3L), ftsStore.getAllIndexedRecordIds())
            assertTrue(ftsStore.searchTextExact("归档冷正文").isEmpty())
            assertTrue(ftsStore.searchOcrExact("冷图OCR票据").isEmpty())
            assertEquals(listOf(2L), ftsStore.searchTextExact("绝不能删除").map { it.recordId })
            assertEquals(listOf(3L), ftsStore.searchTextExact("热正文保留").map { it.recordId })
        } finally {
            ftsStore.close()
        }
    }

    @Test
    fun incrementalSnapshotMatchingUsesExactRecordIdentityAndPreventsShortIdFalsePositives() {
        val zhihuShort = UniversalRecord(id = 1L, platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_1")
        val twitterTweet = UniversalRecord(id = 2L, platform = "twitter", recordType = "tweet", platformId = "twitter_tweet_12345")
        val coolapkRating = UniversalRecord(id = 3L, platform = "coolapk", recordType = "rating", platformId = "coolapk_rating_88")

        val snapExactZhihu = recordSnapshot("cap:zh1", zhihuShort)
        val snapFalseZhihu21 = recordSnapshot(
            "cap:zh21",
            UniversalRecord(id = 10L, platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_21")
        )
        val snapFalseZhihu101 = recordSnapshot(
            "cap:zh101",
            UniversalRecord(id = 11L, platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_101")
        )
        val snapFalseZhihuArticle1 = recordSnapshot(
            "cap:zhart1",
            UniversalRecord(id = 12L, platform = "zhihu", recordType = "article", platformId = "zhihu_article_1")
        )
        val snapFalseCrossPlatform = RecordSnapshot(
            id = 13L,
            key = "cap:other1",
            platform = "douban",
            identityId = "zhihu_answer_1",
            captureTime = 1L,
            recordJson = "{}"
        )
        val snapTwitterStatus = recordSnapshot(
            "cap:tw12345",
            UniversalRecord(id = 14L, platform = "twitter", recordType = "comment", platformId = "twitter_comment_12345")
        )
        val snapFalseTwitterSuffix = recordSnapshot(
            "cap:tw912345",
            UniversalRecord(id = 15L, platform = "twitter", recordType = "tweet", platformId = "twitter_tweet_912345")
        )
        val snapCoolapkFeed = recordSnapshot(
            "cap:ca88",
            UniversalRecord(id = 16L, platform = "coolapk", recordType = "feed", platformId = "coolapk_feed_88")
        )
        val snapFalseCoolapkSuffix = recordSnapshot(
            "cap:ca188",
            UniversalRecord(id = 17L, platform = "coolapk", recordType = "feed", platformId = "coolapk_feed_188")
        )
        val snapAlreadyAcked = recordSnapshot("cap:acked", zhihuShort)
        val snapBlankKey = recordSnapshot("", zhihuShort)

        val matched = NasSyncManager.collectRelatedUnackedSnapshots(
            records = listOf(zhihuShort, twitterTweet, coolapkRating),
            snapshots = listOf(
                snapExactZhihu,
                snapFalseZhihu21,
                snapFalseZhihu101,
                snapFalseZhihuArticle1,
                snapFalseCrossPlatform,
                snapTwitterStatus,
                snapFalseTwitterSuffix,
                snapCoolapkFeed,
                snapFalseCoolapkSuffix,
                snapAlreadyAcked,
                snapBlankKey
            ),
            ackedSnapshotKeys = setOf("cap:acked")
        )

        assertEquals(
            setOf("cap:zh1", "cap:tw12345", "cap:ca88"),
            matched.map { it.key }.toSet()
        )

        // Blank platform/identityId must never match each other, while non-canonical legacy identityIds still match exact identity
        val blankRecord = UniversalRecord(id = 90L, platform = "", recordType = "post", platformId = "")
        val blankSnap = RecordSnapshot(id = 91L, key = "cap:blank", platform = "", identityId = "", captureTime = 1L, recordJson = "{}")
        val legacyTwitterSnap = RecordSnapshot(
            id = 92L,
            key = "cap:tw_legacy_role",
            platform = "twitter",
            identityId = "twitter_tweet_12345",
            captureTime = 1L,
            recordJson = "{}"
        )
        val edgeMatched = NasSyncManager.collectRelatedUnackedSnapshots(
            records = listOf(blankRecord, twitterTweet),
            snapshots = listOf(blankSnap, legacyTwitterSnap),
            ackedSnapshotKeys = emptySet()
        )
        assertEquals(listOf("cap:tw_legacy_role"), edgeMatched.map { it.key })
    }

    @Test
    fun executePruneColdRecordsProtectsDeleteErrorsAndStillTrimsCursorOnIndexCleanupError() = runBlocking {
        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "tok")
        val dummyCap = NasCapabilities("1.0.0", 1, 1, setOf("TEXT_EXACT"), true, false, NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 5L)
        val candidates = listOf(
            PruneCandidate(id = 11L, platform = "zhihu", platformId = "zh_11", captureTime = 100L),
            PruneCandidate(id = 12L, platform = "douban", platformId = "db_12", captureTime = 200L)
        )

        // 1. If local Box deletion throws, abort safely without touching FTS/vector or cursor keys
        var indexCleanCalled = false
        var trimmedKeys = emptyList<String>()
        val failedDelete = NasSyncManager.executePruneColdRecords(
            config = cfg,
            candidates = candidates,
            retentionDays = 30,
            probeCapabilities = { dummyCap },
            verifyBatch = { _, _ -> NasVerifyResponse(true, listOf("zhihu:zh_11", "douban:db_12"), emptyList()) },
            deleteLocalIds = { throw IllegalStateException("disk I/O error") },
            onLocalRecordsRemoved = { indexCleanCalled = true },
            onPrunedKeysTrimmed = { trimmedKeys = it }
        )
        assertEquals(0, failedDelete.prunedCount)
        assertTrue(failedDelete.skippedReason.orEmpty().contains("本地冷记录删除失败"))
        assertFalse(indexCleanCalled)
        assertTrue(trimmedKeys.isEmpty())

        // 2. If index cleanup throws after Box deletion succeeded, prune still completes and trims cursor keys
        val deletedIds = ArrayList<Long>()
        val okDespiteIndexErr = NasSyncManager.executePruneColdRecords(
            config = cfg,
            candidates = candidates,
            retentionDays = 30,
            probeCapabilities = { dummyCap },
            verifyBatch = { _, _ -> NasVerifyResponse(true, listOf("zhihu:zh_11", "douban:db_12"), emptyList()) },
            deleteLocalIds = { ids -> deletedIds.addAll(ids) },
            onLocalRecordsRemoved = { throw RuntimeException("transient FTS failure") },
            onPrunedKeysTrimmed = { trimmedKeys = it }
        )
        assertEquals(2, okDespiteIndexErr.prunedCount)
        assertEquals(listOf(11L, 12L), deletedIds)
        assertEquals(listOf("zhihu:zh_11", "douban:db_12"), trimmedKeys)
    }

    @Test
    fun searchDebounceAdaptsBetweenLocal180msAndNasRemote350ms() {
        assertEquals(
            NasSearchGateway.LOCAL_SEARCH_DEBOUNCE_MS,
            NasSearchGateway.searchDebounceMillis(NasConfigSnapshot(enabled = false))
        )
        assertEquals(
            180L,
            NasSearchGateway.searchDebounceMillis(
                NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "", remoteSearchEnabled = true)
            )
        )
        assertEquals(
            180L,
            NasSearchGateway.searchDebounceMillis(
                NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "tok", remoteSearchEnabled = false)
            )
        )
        assertEquals(
            350L,
            NasSearchGateway.searchDebounceMillis(
                NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "tok", remoteSearchEnabled = true)
            )
        )
    }

    @Test
    fun searchQueryFlowAppliesAdaptiveDebounceAndEliminatesSubmitOrHistoryRace() = runBlocking {
        var debounceMs = NasSearchGateway.REMOTE_SEARCH_DEBOUNCE_MS
        val signals = MutableStateFlow(SearchQuerySignal("", immediate = true, seq = 0L))
        val emitted = ArrayList<String>()
        val collector = launch {
            SearchViewModel.debouncedQueryFlow(signals) { debounceMs }.collect { sig ->
                emitted.add(sig.text)
            }
        }
        try {
            // Initial blank emits immediately
            delay(50)
            assertEquals(listOf(""), emitted)

            // Remote 350ms typing: rapid updates within 120ms collapse to final query only
            signals.value = SearchQuerySignal("量", immediate = false, seq = 0L)
            delay(120)
            signals.value = SearchQuerySignal("量子", immediate = false, seq = 0L)
            delay(200)
            assertEquals(listOf(""), emitted) // still debouncing at 200ms < 350ms
            delay(250)
            assertEquals(listOf("", "量子"), emitted)

            // Clicking history item / submitSearch MUST emit immediately with ZERO stale query or duplicate 350ms emission
            signals.value = SearchQuerySignal("历史词", immediate = true, seq = 1L)
            delay(80)
            assertEquals(listOf("", "量子", "历史词"), emitted)
            delay(420)
            assertEquals(listOf("", "量子", "历史词"), emitted)

            // Clearing query emits immediately without waiting 350ms
            signals.value = SearchQuerySignal("", immediate = true, seq = 1L)
            delay(80)
            assertEquals(listOf("", "量子", "历史词", ""), emitted)

            // Local 180ms mode emits faster than remote 350ms
            debounceMs = NasSearchGateway.LOCAL_SEARCH_DEBOUNCE_MS
            signals.value = SearchQuerySignal("本地", immediate = false, seq = 1L)
            delay(260)
            assertEquals(listOf("", "量子", "历史词", "", "本地"), emitted)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun imageProxyInterceptorFallsBackToNasOn404AndSkipsOwnNasUrls() {
        val cfg = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "http://192.168.1.9:8787",
            bearerToken = "irnas_img_token",
            imageProxyMode = NasImageProxyMode.FALLBACK_ON_404
        )
        val seenRequests = ArrayList<Request>()
        val chain = FakeChain(
            initialRequest = Request.Builder().url("https://pic.zhimg.com/dead.jpg").build(),
            responder = { req ->
                seenRequests.add(req)
                val code = if (req.url.host == "pic.zhimg.com") 404 else 200
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body("bytes".toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }
        )

        val resp = NasImageProxyInterceptor.intercept(
            chain = chain,
            rewriteOrigin = { it.newBuilder().header("Referer", "https://www.zhihu.com/").build() },
            configProvider = { cfg },
            baseUrlProvider = { cfg.lanBaseUrl }
        )

        assertEquals(200, resp.code)
        assertEquals(2, seenRequests.size)
        assertTrue(seenRequests[1].url.toString().startsWith("http://192.168.1.9:8787/api/v1/media/proxy?url="))
        assertEquals("Bearer irnas_img_token", seenRequests[1].header("Authorization"))
        assertNull(seenRequests[1].header("Referer"))
        assertTrue(NasImageProxyInterceptor.isNasOwnUrl("http://192.168.1.9:8787/api/v1/media/abc", cfg))
        // Strict origin match: must NOT treat another host or port with same prefix as own NAS URL
        assertFalse(NasImageProxyInterceptor.isNasOwnUrl("http://192.168.1.90:8787/api/v1/media/abc", cfg))
        assertFalse(NasImageProxyInterceptor.isNasOwnUrl("https://evil.example/api/v1/media/abc", cfg))
    }

    @Test
    fun pruneDigestPreservesUtf8AndFieldBoundaries() {
        val record = UniversalRecord(platform = "zhihu", platformId = "id", recordType = "answer",
            title = "中文🍃", content = "line1\nline2", contentFormat = "markdown", captureTime = 123)
        val snap = RecordSnapshot(key = "snap", platform = "zhihu", identityId = "id", captureTime = 123, recordJson = "{}")
        assertEquals("59871528021b19fc7e016658fd32cf01ad5e8b6a5188e67ab5e268aab3908f09",
            NasArchiveIntegrity.recordDigest(record))
        assertEquals("1673f7158bb7b98f7459792389caee9ca32cd85060bc8c667864287f17a1fe87",
            NasArchiveIntegrity.snapshotDigest(snap))
    }

    @Test
    fun apiClientEndToEndHttpGzipPushSearchVerifyAndDetailFallback() {
        val capturedPushJson = AtomicReference<String?>(null)
        val capturedAuthHeader = AtomicReference<String?>(null)
        val capturedContentEncoding = AtomicReference<String?>(null)

        val running = AtomicBoolean(true)
        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (running.get()) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                sock.use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val headerBytes = ByteArrayOutputStream()
                    var prev1 = 0
                    var prev2 = 0
                    var prev3 = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) return@use
                        headerBytes.write(b)
                        if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                        prev3 = prev2
                        prev2 = prev1
                        prev1 = b
                    }
                    val headerLines = headerBytes.toString(Charsets.UTF_8.name()).split("\r\n")
                    val reqLine = headerLines.firstOrNull().orEmpty()
                    val pathWithQuery = reqLine.split(" ").getOrNull(1).orEmpty()
                    val path = pathWithQuery.substringBefore('?')
                    val headers = LinkedHashMap<String, String>()
                    for (line in headerLines.drop(1)) {
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var readOff = 0
                    while (readOff < contentLength) {
                        val n = input.read(bodyBytes, readOff, contentLength - readOff)
                        if (n <= 0) break
                        readOff += n
                    }

                    val respJson = when (path) {
                        "/healthz" -> """{"ok":true}"""
                        "/api/v1/capabilities" -> {
                            capturedAuthHeader.set(headers["authorization"])
                            """{"version":"1.0.0","protocolVersion":1,"archiveVersion":1,"searchSources":["TEXT_EXACT","TEXT_SEMANTIC"],"mediaProxyEnabled":true,"vectorReady":true}"""
                        }
                        "/api/v1/sync/push" -> {
                            val enc = headers["content-encoding"]
                            capturedContentEncoding.set(enc)
                            capturedPushJson.set(
                                if (enc == "gzip") {
                                    GZIPInputStream(ByteArrayInputStream(bodyBytes)).bufferedReader(Charsets.UTF_8).readText()
                                } else {
                                    bodyBytes.toString(Charsets.UTF_8)
                                }
                            )
                            """{"ok":true,"recordsInserted":1,"recordsMerged":0,"snapshotsInserted":1,"ackedRecordKeys":["zhihu:zh_e2e"],"ackedSnapshotKeys":["snap_e2e"],"serverTime":1700009999000}"""
                        }
                        "/api/v1/sync/verify" -> """{"ok":true,"allPresent":true,"found":["zhihu:zh_e2e"],"missing":[]}"""
                        "/api/v1/search" -> """{"query":"测试","highlight_terms":["测试"],"used_vector_search":true,"results":[{"record":{"id":77,"platform":"zhihu","recordType":"answer","platformId":"zh_e2e","title":"端到端标题","content":"端到端正文","contentFormat":"markdown","authorId":"u1","authorName":"测试作者","authorAvatar":"","sourceUrl":"https://www.zhihu.com/1","parentId":"","publishTime":1700000000000,"captureTime":1700000001000,"extraMetadata":"{}"},"rrfScore":0.05,"sources":["TEXT_EXACT"],"textExactSnippet":"端到端正文","matchedOcrItems":[],"matchedVisualItems":[]}]}"""
                        "/api/v1/records/by-identity" -> """{"record":{"id":77,"platform":"zhihu","recordType":"answer","platformId":"zh_e2e","title":"冷数据标题","content":"冷数据回源正文","contentFormat":"markdown","authorId":"u1","authorName":"测试作者","authorAvatar":"","sourceUrl":"","parentId":"","publishTime":1700000000000,"captureTime":1700000001000,"extraMetadata":"{}"},"relatedParent":null,"comments":[{"id":78,"platform":"zhihu","recordType":"comment","platformId":"zh_c1","title":"","content":"远端评论1","contentFormat":"plain_text","authorId":"u2","authorName":"评论者","authorAvatar":"","sourceUrl":"","parentId":"zh_e2e","publishTime":1700000002000,"captureTime":1700000003000,"extraMetadata":"{}"}]}"""
                        else -> """{"detail":"not found"}"""
                    }
                    val respBytes = respJson.toByteArray(Charsets.UTF_8)
                    val respHeader = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(respHeader.toByteArray(Charsets.US_ASCII))
                    out.write(respBytes)
                    out.flush()
                }
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
            val cfg = NasConfigSnapshot(
                enabled = true,
                lanBaseUrl = baseUrl,
                bearerToken = "irnas_live_test_token"
            )
            val client = NasApiClient(NasEndpointResolver(isWifiProvider = { true }))

            val caps = client.fetchCapabilities(cfg)
            assertEquals("Bearer irnas_live_test_token", capturedAuthHeader.get())
            assertEquals(NasResolvedEndpoint.Route.LAN, caps.route)
            assertTrue(caps.vectorReady)

            val pushResp = client.pushBatch(
                config = cfg,
                records = listOf(
                    ExportRecord(
                        id = 1L,
                        platform = "zhihu",
                        recordType = "answer",
                        sourceApp = "com.zhihu.android",
                        platformId = "zh_e2e",
                        title = "端到端标题",
                        content = "端到端正文",
                        authorId = "u1",
                        authorName = "测试作者",
                        authorAvatar = "",
                        sourceUrl = "https://www.zhihu.com/1",
                        parentId = "",
                        publishTime = 1700000000000L,
                        captureTime = 1700000001000L,
                        extraMetadata = "{}",
                        contentFormat = "markdown"
                    )
                ),
                snapshots = listOf(
                    ExportSnapshot(
                        id = 1L,
                        key = "snap_e2e",
                        platform = "zhihu",
                        identityId = "zh_e2e",
                        captureTime = 1700000001000L,
                        legacy = false,
                        recordJson = """{"title":"端到端标题"}"""
                    )
                ),
                deviceName = "PixelTest"
            )
            assertEquals("gzip", capturedContentEncoding.get())
            assertNotNull(capturedPushJson.get())
            val pushedObj = JsonParser.parseString(capturedPushJson.get()!!).asJsonObject
            assertEquals(1, pushedObj.get("protocolVersion").asInt)
            assertEquals("zh_e2e", pushedObj.getAsJsonArray("records")[0].asJsonObject.get("platformId").asString)
            assertEquals(listOf("zhihu:zh_e2e"), pushResp.ackedRecordKeys)
            assertEquals(listOf("snap_e2e"), pushResp.ackedSnapshotKeys)

            val verifyResp = client.verifyArchived(cfg, listOf("zhihu" to "zh_e2e"))
            assertTrue(verifyResp.allPresent)

            val searchOut = client.search(cfg, "测试", SearchFilter(), 20)
            assertEquals(1, searchOut.results.size)
            assertEquals(-77L, searchOut.results[0].record.id)

            val detail = client.fetchDetailByIdentity(cfg, "zhihu", "zh_e2e")
            assertNotNull(detail)
            assertEquals("冷数据回源正文", detail!!.record.content)
            assertEquals(1, detail.comments.size)
            assertEquals("远端评论1", detail.comments[0].content)
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1000)
        }
    }

    @Test
    fun chunkItemsByCountAndBytesSplitsSafelyIncludingOversizedItems() {
        val items = listOf("aa", "bb", "cccccc", "d")
        val chunks = NasSyncManager.chunkItemsByCountAndBytes(
            items = items,
            maxCount = 3,
            maxBytes = 4L,
            sizeOf = { it.length.toLong() }
        )
        assertEquals(listOf(listOf("aa", "bb"), listOf("cccccc"), listOf("d")), chunks)
    }

    @Test
    fun syncStateStoreDeferredFlushPersistsAtomically() {
        val cursorFile = File(tempFolder.root, "nas_sync_cursor.json")
        val store = NasSyncStateStore(cursorFile)
        store.recordAcked(listOf("zhihu:1", "zhihu:2"), listOf("snap:1"), 1700000001000L, 1700000002000L, persistNow = false)
        assertFalse(cursorFile.exists())
        store.flush()
        assertTrue(cursorFile.isFile)
        val reloaded = NasSyncStateStore(cursorFile).load()
        assertEquals(2, reloaded.ackedRecords.size)
        assertTrue(reloaded.isRecordAcked("zhihu", "1"))
        assertTrue("snap:1" in reloaded.ackedSnapshotKeys)
    }

    @Test
    fun localStorageCleanerProtectsObjectBoxAndCursorWhileReclaimingSelectedCaches() {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val filesDir = File(tempFolder.root, "files").apply { mkdirs() }

        val imgCache = File(cacheDir, "search_image_cache").apply { mkdirs() }
        File(imgCache, "a.jpg").writeBytes(ByteArray(4096) { 1 })
        val modelsDir = File(filesDir, "models").apply { mkdirs() }
        File(modelsDir, "old.onnx").writeBytes(ByteArray(8192) { 2 })
        val vectorFile = File(filesDir, "record_vectors.usearch").apply { writeBytes(ByteArray(2048) { 3 }) }
        val ftsFile = File(filesDir, "search_index.db").apply { writeBytes(ByteArray(1024) { 4 }) }
        val objectBoxDir = File(filesDir, "objectbox").apply { mkdirs() }
        val dataMdb = File(objectBoxDir, "data.mdb").apply { writeBytes(ByteArray(16384) { 5 }) }
        val cursorFile = File(filesDir, "nas_sync_cursor.json").apply { writeText("""{"v":1}""") }

        val before = NasLocalStorageCleaner.scanDirectories(cacheDir, filesDir)
        assertEquals(4096L, before.imageCacheBytes)
        assertEquals(8192L, before.localModelsBytes)
        assertEquals(2048L, before.localVectorBytes)
        assertEquals(1024L, before.localFtsBytes)
        assertEquals(16384L, before.objectBoxBytes)

        var autoIndexDisabled = false
        val outcome = NasLocalStorageCleaner.cleanDirectories(
            cacheDir = cacheDir,
            filesDir = filesDir,
            options = NasLocalCleanOptions(
                cleanImageCache = true,
                cleanLocalModels = true,
                cleanLocalVector = true,
                cleanLocalFts = false,
                disableLocalAutoIndex = true
            ),
            onDisableLocalAutoIndex = { autoIndexDisabled = true }
        )
        assertTrue(autoIndexDisabled)
        assertEquals(4096L + 8192L + 2048L, outcome.reclaimedBytes)
        assertEquals(0L, outcome.after.imageCacheBytes)
        assertEquals(0L, outcome.after.localModelsBytes)
        assertEquals(0L, outcome.after.localVectorBytes)
        // FTS kept as offline fallback; objectbox & cursor strictly untouched
        assertEquals(1024L, outcome.after.localFtsBytes)
        assertTrue(ftsFile.exists())
        assertTrue(dataMdb.exists())
        assertEquals(16384L, dataMdb.length())
        assertTrue(cursorFile.exists())
        assertFalse(vectorFile.exists())
    }

    @Test
    fun syncStatusParserHandlesFullAndPartialPayloadsSafely() {
        val fullJson = """
            {
              "ok": true,
              "version": "1.0.0",
              "uptimeSeconds": 3660,
              "overallStatus": "busy",
              "recordsCount": 6400,
              "snapshotsCount": 120,
              "media": {"enabled": true, "total": 1476, "done": 1121, "pending": 33, "failed": 2, "gone": 320, "bytes": 421328991},
              "ocr": {"available": true, "enabled": true, "done": 901, "pending": 0, "failed": 1},
              "vector": {"provider": "ollama", "model": "bge-m3", "dimensions": 1024, "activeChunks": 7223, "done": 6400, "pending": 0, "failed": 0, "shadowActive": true, "shadowProcessed": 500, "shadowTotal": 6400},
              "storage": {"totalDataBytes": 527782716, "diskFreeBytes": 3389532405760, "diskTotalBytes": 5582982479872, "diskFreePct": 60.7}
            }
        """.trimIndent()
        val parsed = NasApiClient.parseSyncStatusResponse(fullJson, NasResolvedEndpoint.Route.LAN, "https://index.example.com:8888", 14L)
        assertEquals(6400, parsed.recordsCount)
        assertEquals("bge-m3", parsed.vectorModel)
        assertEquals(1024, parsed.vectorDimensions)
        assertEquals(3, parsed.totalFailedCount)
        assertTrue(parsed.shadowActive)
        assertEquals(500, parsed.shadowProcessed)
        assertEquals(14L, parsed.latencyMs)

        // Minimal / partial JSON must not throw NPE
        val minimal = NasApiClient.parseSyncStatusResponse("{}", NasResolvedEndpoint.Route.WAN, "https://index.example.com:8888", 40L)
        assertEquals("ok", minimal.overallStatus)
        assertEquals(0, minimal.recordsCount)
        assertEquals(0, minimal.totalFailedCount)
    }

    @Test
    fun weeklyAutoPruneRespectsAllSafetyGates() {
        val now = 1_800_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L
        val base = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "https://nas.example.com:8888",
            bearerToken = "irnas_tok",
            autoPruneEnabled = true,
            lastAutoPruneAt = 0L
        )
        assertTrue(NasSyncManager.shouldRunWeeklyAutoPrune(base, now, isWifi = true, isCharging = true, isSyncing = false))
        assertFalse(NasSyncManager.shouldRunWeeklyAutoPrune(base.copy(autoPruneEnabled = false), now, isWifi = true, isCharging = true, isSyncing = false))
        assertFalse(NasSyncManager.shouldRunWeeklyAutoPrune(base, now, isWifi = false, isCharging = true, isSyncing = false))
        assertFalse(NasSyncManager.shouldRunWeeklyAutoPrune(base, now, isWifi = true, isCharging = false, isSyncing = false))
        assertFalse(NasSyncManager.shouldRunWeeklyAutoPrune(base, now, isWifi = true, isCharging = true, isSyncing = true))
        assertFalse(NasSyncManager.shouldRunWeeklyAutoPrune(base.copy(lastAutoPruneAt = now - 3 * dayMs), now, isWifi = true, isCharging = true, isSyncing = false))
        assertTrue(NasSyncManager.shouldRunWeeklyAutoPrune(base.copy(lastAutoPruneAt = now - 8 * dayMs), now, isWifi = true, isCharging = true, isSyncing = false))
    }

    @Test
    fun primarySettingsSubtitleReflectsLiveSyncOnlineAndOfflineStates() {
        val defaultDesc = "连接 NAS 伴生容器"
        val disabled = NasConfigSnapshot(enabled = false)
        assertEquals(defaultDesc, NasSyncManager.formatPrimarySettingsSubtitle(disabled, NasSyncStatus(), NasDashboardState(), defaultDesc))

        val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://nas.example.com:8888", bearerToken = "irnas_tok")
        val syncing = NasSyncStatus(syncing = true, ackedRecordCount = 6400)
        val dash = NasDashboardState(localTotalRecords = 75207L, pendingLocalRecords = 68807L)
        assertTrue(NasSyncManager.formatPrimarySettingsSubtitle(cfg, syncing, dash, defaultDesc).contains("同步中"))

        val remote = NasApiClient.parseSyncStatusResponse("""{"recordsCount":75207}""", NasResolvedEndpoint.Route.LAN, cfg.wanBaseUrl, 12L)
        val onlineDone = NasDashboardState(online = true, localTotalRecords = 75207L, pendingLocalRecords = 0L, remoteStatus = remote)
        assertTrue(NasSyncManager.formatPrimarySettingsSubtitle(cfg, NasSyncStatus(ackedRecordCount = 75207), onlineDone, defaultDesc).contains("已全部同步"))

        val offline = NasDashboardState(online = false, probeError = "timeout")
        assertTrue(NasSyncManager.formatPrimarySettingsSubtitle(cfg, NasSyncStatus(ackedRecordCount = 6400), offline, defaultDesc).contains("连接异常"))
    }

    @Test
    fun searchGatewayEmitsLatencyAndModelBadgeAndDegradesCleanly() = runBlocking {
        val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://nas.example.com:8888", bearerToken = "irnas_tok", remoteSearchEnabled = true)
        val okOut = HybridSearchOutput(query = "语义测试", highlightTerms = listOf("语义"), results = emptyList(), usedVectorSearch = true)
        NasSearchGateway.searchWithProvidersDetailed(
            query = "语义测试",
            filter = SearchFilter(),
            limit = 20,
            config = cfg,
            remoteSearch = { _, _, _ -> NasSearchExecution(okOut, serverLatencyMs = 48L, clientLatencyMs = 62L, embeddingModel = "bge-m3") },
            localSearch = { _, _, _ -> error("should not hit local") }
        )
        assertFalse(NasSearchGateway.lastSearchDegraded.value)
        assertEquals("NAS 语义检索 (bge-m3) · 48ms", NasSearchGateway.lastSearchNotice.value)

        // Offline degradation
        NasSearchGateway.searchWithProvidersDetailed(
            query = "语义测试",
            filter = SearchFilter(),
            limit = 20,
            config = cfg,
            remoteSearch = { _, _, _ -> throw IOException("unreachable") },
            localSearch = { q, _, _ -> HybridSearchOutput(q, emptyList(), emptyList(), false) }
        )
        assertTrue(NasSearchGateway.lastSearchDegraded.value)
        assertTrue(NasSearchGateway.lastSearchNotice.value.orEmpty().contains("降级"))

        // Blank query clears notice
        NasSearchGateway.searchWithProvidersDetailed(
            query = "   ",
            filter = SearchFilter(),
            limit = 20,
            config = cfg,
            remoteSearch = { _, _, _ -> error("unused") },
            localSearch = { _, _, _ -> error("unused") }
        )
        assertNull(NasSearchGateway.lastSearchNotice.value)
        assertFalse(NasSearchGateway.lastSearchDegraded.value)
    }

    @Test
    fun pruneColdRecordsSelectsOnlyAckedSnapshotsOfEvictedIdentitiesAndTrimsCursorLedger() = runBlocking {
        val cursorFile = File(tempFolder.root, "prune_snaps_cursor.json")
        val stateStore = NasSyncStateStore(cursorFile)
        stateStore.recordAcked(
            ackedRecordKeys = listOf("zhihu:zh_cold", "twitter:twitter_tweet_99", "zhihu:zh_hot"),
            ackedSnapshotKeys = listOf("snap_cold_acked", "snap_tw_shared_acked", "snap_hot_acked"),
            maxCaptureTime = 2000L,
            nowMillis = 3000L
        )

        val prunedCandidates = listOf(
            PruneCandidate(id = 1L, platform = "zhihu", platformId = "zh_cold", captureTime = 100L),
            PruneCandidate(id = 2L, platform = "twitter", platformId = "twitter_tweet_99", captureTime = 100L)
        )
        // twitter_comment_99 still survives locally -> shares RecordIdentity("twitter", "twitter_status_99")
        val remainingLocalIdentities = setOf(
            RecordIdentity.of("twitter", "twitter_comment_99"),
            RecordIdentity.of("zhihu", "zh_hot")
        )
        val snapshots = listOf(
            RecordSnapshot(id = 10L, key = "snap_cold_acked", platform = "zhihu", identityId = "zh_cold"),
            RecordSnapshot(id = 11L, key = "snap_cold_unacked", platform = "zhihu", identityId = "zh_cold"),
            RecordSnapshot(id = 12L, key = "snap_tw_shared_acked", platform = "twitter", identityId = "twitter_status_99"),
            RecordSnapshot(id = 13L, key = "snap_hot_acked", platform = "zhihu", identityId = "zh_hot")
        )

        val prunable = NasSyncManager.selectPrunableAckedSnapshots(
            prunedCandidates = prunedCandidates,
            remainingLocalIdentities = remainingLocalIdentities,
            candidateSnapshots = snapshots,
            ackedSnapshotKeys = stateStore.load().ackedSnapshotKeys
        )
        assertEquals(listOf("snap_cold_acked"), prunable.map { it.key })

        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "tok")
        val dummyCap = NasCapabilities("1.0.0", 1, 1, setOf("TEXT_EXACT"), true, false, NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 5L)
        val res = NasSyncManager.executePruneColdRecords(
            config = cfg,
            candidates = prunedCandidates,
            retentionDays = 30,
            probeCapabilities = { dummyCap },
            verifyBatch = { _, _ -> NasVerifyResponse(true, listOf("zhihu:zh_cold", "twitter:twitter_tweet_99"), emptyList()) },
            deleteLocalIds = {},
            deleteLocalSnapshots = { prunable.map { it.key } },
            onPrunedRecordsAndSnapshotsTrimmed = { recKeys, snapKeys ->
                stateStore.removeKeys(recKeys, snapKeys)
            }
        )
        assertEquals(2, res.prunedCount)
        assertEquals(1, res.prunedSnapshotCount)
        val reloaded = NasSyncStateStore(cursorFile).load()
        assertFalse(reloaded.isRecordAcked("zhihu", "zh_cold"))
        assertTrue(reloaded.isRecordAcked("zhihu", "zh_hot"))
        assertFalse("snap_cold_acked" in reloaded.ackedSnapshotKeys)
        assertTrue("snap_tw_shared_acked" in reloaded.ackedSnapshotKeys)
        assertTrue("snap_hot_acked" in reloaded.ackedSnapshotKeys)
    }

    @Test
    fun fallbackOn404DoesNotProbeNasWhenOriginReturns200() {
        val cfg = NasConfigSnapshot(
            enabled = true,
            lanBaseUrl = "http://192.168.1.9:8787",
            bearerToken = "irnas_tok",
            imageProxyMode = NasImageProxyMode.FALLBACK_ON_404
        )
        val baseUrlCalls = AtomicInteger(0)
        val chain = FakeChain(
            initialRequest = Request.Builder().url("https://pic.zhimg.com/ok.jpg").build(),
            responder = { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }
        )
        val resp = NasImageProxyInterceptor.intercept(
            chain = chain,
            rewriteOrigin = { it },
            configProvider = { cfg },
            baseUrlProvider = {
                baseUrlCalls.incrementAndGet()
                cfg.lanBaseUrl
            }
        )
        assertEquals(200, resp.code)
        assertEquals(0, baseUrlCalls.get())
    }

    @Test
    fun endpointResolverCoalescesConcurrentProbesIntoSingleflightRequest() {
        val healthzHits = AtomicInteger(0)
        val running = AtomicBoolean(true)
        val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (running.get()) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    sock.use { s ->
                        healthzHits.incrementAndGet()
                        Thread.sleep(150)
                        val body = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(hdr.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(body)
                        s.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
            val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = baseUrl, wanBaseUrl = "https://nas.example.com", bearerToken = "tok")
            val resolver = NasEndpointResolver(isWifiProvider = { true })
            val startGate = CountDownLatch(1)
            val doneGate = CountDownLatch(8)
            val results = arrayOfNulls<NasResolvedEndpoint>(8)
            for (i in 0 until 8) {
                thread {
                    startGate.await()
                    results[i] = resolver.resolve(cfg)
                    doneGate.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))
            assertEquals(1, healthzHits.get())
            for (ep in results) {
                assertNotNull(ep)
                assertEquals(baseUrl, ep!!.baseUrl)
                assertEquals(NasResolvedEndpoint.Route.LAN, ep.route)
            }
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1000)
        }
    }

    @Test
    fun isPrivateOrLocalHostChecksPureLiteralsWithoutDnsWhenDisabled() {
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("192.168.1.100", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("10.0.0.1", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("172.16.0.9", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("100.64.1.2", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("fnos.local", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("::1", allowDnsLookup = false))
        assertTrue(NasEndpointResolver.isPrivateOrLocalHost("fd00::1", allowDnsLookup = false))
        assertFalse(NasEndpointResolver.isPrivateOrLocalHost("8.8.8.8", allowDnsLookup = false))
        assertFalse(NasEndpointResolver.isPrivateOrLocalHost("nas.example.com", allowDnsLookup = false))
        assertFalse(NasEndpointResolver.isPrivateOrLocalHost("singlelabelhost", allowDnsLookup = false))
    }

    @Test
    fun pushBatchWithRetryInvalidatesRouteCacheAndRecoversOnNetworkSwitch() = runBlocking {
        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.100:8787", wanBaseUrl = "https://nas.example.com", bearerToken = "tok")
        val invalidations = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val resp = NasSyncManager.pushBatchWithRetry(
            cfg = cfg,
            records = emptyList(),
            snapshots = emptyList(),
            deviceName = "test",
            maxRetries = 2,
            backoffMs = longArrayOf(10L, 10L),
            publishRetryNotice = false,
            pushAction = { _, _, _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    throw IOException("Failed to connect to stale LAN 192.168.1.100")
                }
                NasPushResponse(1, 0, 0, listOf("zhihu:1"), emptyList(), 100L)
            },
            onInvalidateRoute = { invalidations.incrementAndGet() }
        )
        assertEquals(2, attempts.get())
        assertEquals(1, invalidations.get())
        assertEquals(listOf("zhihu:1"), resp.ackedRecordKeys)
    }

    @Test
    fun syncStateStoreProtectsCorruptCursorRestoresBackupAndDetectsContentMutation() {
        // 1. Healthy .bak automatically recovers when primary file becomes corrupted
        val dir1 = File(tempFolder.root, "cursor_recover").apply { mkdirs() }
        val file1 = File(dir1, "nas_sync_cursor.json")
        val store1 = NasSyncStateStore(file1)
        val rec = UniversalRecord(id = 1L, platform = "zhihu", platformId = "zh_1", title = "标题1", content = "正文1", captureTime = 1000L)
        val sig1 = NasSyncCursorState.computeRecordSignature(rec)
        store1.recordAcked(
            ackedRecordKeys = listOf("zhihu:zh_1"),
            ackedSnapshotKeys = listOf("snap:1"),
            maxCaptureTime = 1000L,
            nowMillis = 5000L,
            recordCaptureTimes = mapOf("zhihu:zh_1" to 1000L),
            recordSignatures = mapOf("zhihu:zh_1" to sig1)
        )
        // Second write rotates first good file to .bak
        store1.recordAcked(
            ackedRecordKeys = listOf("zhihu:zh_2"),
            ackedSnapshotKeys = emptyList(),
            maxCaptureTime = 2000L,
            nowMillis = 6000L
        )
        assertTrue(File(dir1, "nas_sync_cursor.json.bak").isFile)

        // Corrupt primary file
        file1.writeText("{corrupted_json_truncated")
        val recoveredStore = NasSyncStateStore(file1)
        val recovered = recoveredStore.load()
        assertTrue(recoveredStore.recoveredFromBackup)
        assertFalse(recoveredStore.corruptProtected)
        assertTrue(File(dir1, "nas_sync_cursor.json.corrupt").isFile)
        assertTrue(recovered.isRecordAcked("zhihu", "zh_1"))

        // 2. Content mutation with captureTime <= syncedAt MUST still be detected as needing sync & unsafe to prune
        assertTrue(recovered.isRecordSynced(rec))
        assertFalse(recovered.needsSync(rec))
        val editedSameCaptureTime = rec.copy(content = "正文1（已补充更新）", captureTime = 1000L)
        assertFalse(recovered.isRecordSynced(editedSameCaptureTime))
        assertTrue(recovered.needsSync(editedSameCaptureTime))

        // 3. Corrupt primary with NO .bak MUST enter corruptProtected and NEVER overwrite disk file
        val dir2 = File(tempFolder.root, "cursor_protect").apply { mkdirs() }
        val file2 = File(dir2, "nas_sync_cursor.json").apply { writeText("{{broken") }
        val protectedStore = NasSyncStateStore(file2)
        val loadedBroken = protectedStore.load()
        assertTrue(protectedStore.corruptProtected)
        assertTrue(loadedBroken.ackedRecords.isEmpty())
        assertTrue(File(dir2, "nas_sync_cursor.json.corrupt").isFile)
        protectedStore.recordAcked(listOf("zhihu:new"), emptyList(), 100L, persistNow = true)
        // Original disk file remains untouched (never clobbered with an empty/partial ledger)
        assertEquals("{{broken", file2.readText())
    }

    @Test
    fun pendingLocalCountAfterPruningIsAccurateRegardlessOfRemoteCount() {
        val r1 = UniversalRecord(id = 1L, platform = "zhihu", platformId = "a", content = "unchanged", captureTime = 1000L)
        val r2 = UniversalRecord(id = 2L, platform = "zhihu", platformId = "b", content = "edited", captureTime = 1000L)
        val r3 = UniversalRecord(id = 3L, platform = "zhihu", platformId = "c", content = "brand new", captureTime = 2000L)
        val cursor = NasSyncCursorState(
            ackedRecords = mapOf("zhihu:a" to 1000L, "zhihu:b" to 1000L),
            ackedRecordSignatures = mapOf(
                "zhihu:a" to NasSyncCursorState.computeRecordSignature(r1),
                "zhihu:b" to NasSyncCursorState.computeRecordSignature(r2.copy(content = "old"))
            )
        )
        val (total, pending) = NasSyncManager.computeLocalSyncCounts(sequenceOf(r1, r2, r3), cursor)
        assertEquals(3L, total)
        // r2 (content changed even though captureTime <= syncedAt) + r3 (never acked) = 2 pending
        assertEquals(2L, pending)
    }

    @Test
    fun localStorageCleanerIsolatesCategoriesAndPreservesMediaRelayStagingByDefault() {
        val cacheDir = File(tempFolder.root, "cache_iso").apply { mkdirs() }
        val filesDir = File(tempFolder.root, "files_iso").apply { mkdirs() }

        val imgCache = File(cacheDir, "search_image_cache").apply { mkdirs() }
        File(imgCache, "c.jpg").writeBytes(ByteArray(1000))
        val relayDir = File(cacheDir, NasMediaRelayManager.STAGING_DIR_NAME).apply { mkdirs() }
        val stagedBin = File(relayDir, "m_1.bin").apply { writeBytes(ByteArray(2500)) }
        val vectorFile = File(filesDir, "record_vectors.usearch").apply { writeBytes(ByteArray(3000)) }
        val ftsFile = File(filesDir, "search_index.db").apply { writeBytes(ByteArray(4000)) }
        val ftsWal = File(filesDir, "search_index.db-wal").apply { writeBytes(ByteArray(500)) }
        val cursorBak = File(filesDir, "nas_sync_cursor.json.bak").apply { writeText("{}") }

        val scanned = NasLocalStorageCleaner.scanDirectories(cacheDir, filesDir)
        assertEquals(2500L, scanned.mediaRelayStagingBytes)
        assertEquals(1000L + 3000L, scanned.recommendedReclaimableBytes)

        // 1. Clean ONLY FTS: must NOT call vector or image callbacks and must preserve vector/image/relay files
        var vectorCleared = 0
        var ftsCleared = 0
        var imageCleared = 0
        var relayCleared = 0
        NasLocalStorageCleaner.cleanDirectories(
            cacheDir = cacheDir,
            filesDir = filesDir,
            options = NasLocalCleanOptions(
                cleanImageCache = false,
                cleanLocalModels = false,
                cleanLocalVector = false,
                cleanLocalFts = true,
                cleanMediaRelayStaging = false
            ),
            onClearImageCacheRuntime = { imageCleared++ },
            onClearMediaRelayRuntime = { relayCleared++ },
            onClearVectorIndexRuntime = { vectorCleared++ },
            onClearFtsIndexRuntime = { ftsCleared++ }
        )
        assertEquals(1, ftsCleared)
        assertEquals(0, vectorCleared)
        assertEquals(0, imageCleared)
        assertEquals(0, relayCleared)
        assertFalse(ftsFile.exists())
        assertFalse(ftsWal.exists())
        assertTrue(vectorFile.exists())
        assertTrue(stagedBin.exists())
        assertTrue(cursorBak.exists())

        // 2. Clean image cache + vector only: MUST unload memory vector store, and MUST NOT wipe nas_media_relay
        NasLocalStorageCleaner.cleanDirectories(
            cacheDir = cacheDir,
            filesDir = filesDir,
            options = NasLocalCleanOptions(
                cleanImageCache = true,
                cleanLocalModels = false,
                cleanLocalVector = true,
                cleanLocalFts = false,
                cleanMediaRelayStaging = false
            ),
            onClearImageCacheRuntime = { imageCleared++ },
            onClearMediaRelayRuntime = { relayCleared++ },
            onClearVectorIndexRuntime = { vectorCleared++ },
            onClearFtsIndexRuntime = { ftsCleared++ }
        )
        assertEquals(1, vectorCleared)
        assertEquals(1, imageCleared)
        assertEquals(0, relayCleared)
        assertFalse(vectorFile.exists())
        assertTrue(stagedBin.exists())

        // 3. Explicitly clean media relay staging invokes runtime reset and clears files
        NasLocalStorageCleaner.cleanDirectories(
            cacheDir = cacheDir,
            filesDir = filesDir,
            options = NasLocalCleanOptions(
                cleanImageCache = false,
                cleanLocalModels = false,
                cleanLocalVector = false,
                cleanLocalFts = false,
                cleanMediaRelayStaging = true
            ),
            onClearMediaRelayRuntime = { relayCleared++ }
        )
        assertEquals(1, relayCleared)
        assertFalse(stagedBin.exists())
    }

    @Test
    fun searchGatewayAndViewModelRethrowCancellationAndKeepPreviousResultsDuringTyping() = runBlocking {
        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9:8787", bearerToken = "tok", remoteSearchEnabled = true)
        NasSearchGateway.clearNotice()
        var localCalled = false
        var caughtCancellation = false
        try {
            NasSearchGateway.searchWithProvidersDetailed(
                query = "取消测试",
                filter = SearchFilter(),
                limit = 20,
                config = cfg,
                remoteSearch = { _, _, _ -> throw CancellationException("typed next char") },
                localSearch = { _, _, _ ->
                    localCalled = true
                    HybridSearchOutput("取消测试", emptyList(), emptyList(), false)
                }
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
        assertFalse(localCalled)
        assertFalse(NasSearchGateway.lastSearchDegraded.value)
        assertNull(NasSearchGateway.lastSearchNotice.value)

        // SearchViewModel.buildSearchUiFlow preserves previous results while loading the next query (no blank flash)
        val firstRecord = UniversalRecord(id = 1L, platform = "zhihu", platformId = "p1", title = "结果1")
        val firstItem = com.melonhu.indexrecord.search.SearchResultItem(
            record = firstRecord,
            rrfScore = 1.0,
            sources = setOf(SearchMatchSource.TEXT_EXACT)
        )
        val requests = MutableStateFlow(Triple("第一词", SearchFilter(), 20))
        val stateHolder = MutableStateFlow(SearchUiState())
        val emissions = ArrayList<SearchUiState>()
        val job = launch {
            SearchViewModel.buildSearchUiFlow(
                requests = requests,
                stateHolder = stateHolder,
                executeSearch = { q, _, _ ->
                    delay(40)
                    HybridSearchOutput(q, listOf(q), listOf(firstItem), false)
                }
            ).collect { emissions.add(it) }
        }
        try {
            delay(100)
            requests.value = Triple("第二词", SearchFilter(), 20)
            delay(100)
            val loadingSecond = emissions.first { it.query == "第二词" && it.isSearching }
            assertEquals(1, loadingSecond.results.size)
            assertEquals(1L, loadingSecond.results.single().record.id)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun recordDetailBidirectionalMergeCombinesLocalAndRemoteCommentsWithoutDataLoss() {
        val post = UniversalRecord(id = 10L, platform = "zhihu", recordType = "answer", platformId = "zh_post_1", title = "主帖", captureTime = 1000L)
        val oldPrunedComment = UniversalRecord(id = -50L, platform = "zhihu", recordType = "comment", platformId = "zh_c_old", parentId = "zh_post_1", content = "NAS归档老评论", captureTime = 500L)
        val sharedOldRemote = UniversalRecord(id = -51L, platform = "zhihu", recordType = "comment", platformId = "zh_c_shared", parentId = "zh_post_1", content = "旧版本", captureTime = 800L)
        val sharedNewLocal = UniversalRecord(id = 11L, platform = "zhihu", recordType = "comment", platformId = "zh_c_shared", parentId = "zh_post_1", content = "本地最新更新版本", captureTime = 1500L)
        val freshLocalComment = UniversalRecord(id = 12L, platform = "zhihu", recordType = "comment", platformId = "zh_c_new", parentId = "zh_post_1", content = "本地刚捕获的新评论", captureTime = 2000L)

        val remote = NasRemoteDetail(
            record = post.copy(id = -10L),
            relatedParent = null,
            comments = listOf(oldPrunedComment, sharedOldRemote)
        )

        // Case 1: Main post local, older comment pruned -> merged includes both local & NAS comments
        val merged1 = assembleMergedDetailSnapshot(
            seed = post,
            localFind = { id -> if (id == post.identity) post else null },
            localComments = { listOf(sharedNewLocal, freshLocalComment) },
            remote = remote
        )
        assertEquals(setOf("zh_c_old", "zh_c_shared", "zh_c_new"), merged1.comments.map { it.platformId }.toSet())
        assertEquals("本地最新更新版本", merged1.comments.first { it.platformId == "zh_c_shared" }.content)

        // Case 2: Main post pruned (only on NAS), fresh comment captured locally -> merged keeps both!
        val merged2 = assembleMergedDetailSnapshot(
            seed = post.copy(id = -10L),
            localFind = { null },
            localComments = { listOf(freshLocalComment) },
            remote = remote
        )
        assertEquals("主帖", merged2.record.title)
        assertEquals(setOf("zh_c_old", "zh_c_shared", "zh_c_new"), merged2.comments.map { it.platformId }.toSet())
    }

    @Test
    fun hookDataProviderTokenValidationAndTransportSecurityGuardEnforceBoundaries() {
        assertTrue(HookDataProvider.isSafeToken("m_abc123-XYZ_9"))
        assertFalse(HookDataProvider.isSafeToken(null))
        assertFalse(HookDataProvider.isSafeToken(""))
        assertFalse(HookDataProvider.isSafeToken("../etc/passwd"))
        assertFalse(HookDataProvider.isSafeToken("foo/bar"))
        assertFalse(HookDataProvider.isSafeToken("foo\\bar"))
        assertFalse(HookDataProvider.isSafeToken("token.bin"))
        assertFalse(HookDataProvider.isSafeToken("a".repeat(65)))

        assertNull(NasSettings.validateEndpointInput(""))
        assertNull(NasSettings.validateEndpointInput("http://192.168.1.100:8787"))
        assertNull(NasSettings.validateEndpointInput("https://nas.example.com:8888"))
        assertNotNull(NasSettings.validateEndpointInput("http://nas.example.com:8787"))

        // Network-layer guard blocks cleartext HTTP to public hosts
        var blockedPublic = false
        try {
            NasTransportSecurityInterceptor.intercept(
                FakeChain(Request.Builder().url("http://public.example.com/api/v1/sync/push").build()) {
                    error("should not proceed")
                }
            )
        } catch (_: IOException) {
            blockedPublic = true
        }
        assertTrue(blockedPublic)
    }

    @Test
    fun nasSettingsConcurrentUpdatesDoNotLoseFields() {
        NasSettings.update { NasConfigSnapshot() }
        val latch = CountDownLatch(2)
        val t1 = thread {
            repeat(100) {
                NasSettings.update { it.copy(autoSyncEnabled = !it.autoSyncEnabled) }
            }
            latch.countDown()
        }
        val t2 = thread {
            repeat(100) { i ->
                NasSettings.update { it.copy(pruneRetentionDays = 30 + (i % 5)) }
            }
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        t1.join(1000)
        t2.join(1000)
        // After 100 toggles from default true -> must end back on true; pruneRetentionDays must be 34
        assertTrue(NasSettings.current().autoSyncEnabled)
        assertEquals(34, NasSettings.current().pruneRetentionDays)
    }

    private class FakeChain(
        private val initialRequest: Request,
        private val responder: (Request) -> Response
    ) : Interceptor.Chain {
        override fun request(): Request = initialRequest
        override fun proceed(request: Request): Response = responder(request)
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 1000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 1000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 1000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
