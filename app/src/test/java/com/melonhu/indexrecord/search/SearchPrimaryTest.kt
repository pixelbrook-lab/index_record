package com.melonhu.indexrecord.search

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.nas.NasApiClient
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchGateway
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.settings.RecordSettings
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SearchPrimaryTest {
    private val filter = SearchFilter(onlyPrimary = true, sources = setOf(SearchMatchSource.TEXT_EXACT))
    private val post = UniversalRecord(id = 1, platform = "twitter", recordType = "tweet",
        platformId = "twitter_tweet_9", content = "匹配正文")
    private val reply = post.copy(id = 2, platformId = "twitter_comment_9", recordType = "comment")

    @Test fun rememberedShortcutMigratesOldPreferencesAndResetRetainsSources() {
        val old = RecordSettings.decodeSavedSearchFilter("""{"platforms":["twitter"],"types":["twitter:comment"]}""")
        val initial = SearchFilter.fromSavedFilter(old)
        assertFalse(initial.onlyPrimary)
        val active = initial.copy(author = "temporary", startMillis = 10L).withPrimary(true)
        assertTrue(active.hasMetadataFilter)
        assertTrue(active.types.isEmpty())
        assertEquals(setOf("twitter:tweet"), active.scopedTypes)
        val encoded = RecordSettings.encodeSavedSearchFilter(active.toSavedFilter())
        assertFalse(encoded.contains("temporary"))
        val restored = SearchFilter.fromSavedFilter(RecordSettings.decodeSavedSearchFilter(encoded))
        assertTrue(restored.onlyPrimary)
        assertNull(restored.startMillis)
        assertEquals(SearchFilter(sources = filter.sources), filter.clearMetadata())
        assertFalse(filter.clearMetadata().hasMetadataFilter)
    }

    @Test fun everySupportedRoleUsesTheSharedPolicyIncludingLegacyUnknownAndForumRows() {
        for (platform in PlatformCatalog.platforms) {
            val types = RecordContentPolicy.statsRecordTypes(platform.id, true) + listOf("reply", "other", "unknown")
            for (type in types) {
                val record = post.copy(platform = platform.id, recordType = type)
                assertEquals("${platform.id}:$type", RecordContentPolicy.isPrimaryContent(record), filter.acceptsRole(record))
            }
        }
        assertTrue(filter.copy(platforms = setOf("unknown")).scopedTypes.isEmpty())
        assertFalse(filter.acceptsRole(reply))
        val recent = RecentSearchWindow()
        recent.remember(listOf(post, reply))
        assertEquals(post, recent.search(listOf("匹配"), filter, 1) { listOf(reply, post) }.single().record)
        val combined = SearchResultItem(reply, .5, filter.sources, alternateRoles = listOf(post))
        val selected = filter.selectedHits(listOf(combined)).single()
        assertEquals(post, selected.record)
        assertTrue(selected.alternateRoles.isEmpty())
    }

    @Test fun primaryIsAppliedBeforeTextOcrAndBothVectorBudgets() {
        SearchFtsStore(":memory:").use { fts ->
            val input = (1L..210L).map { id ->
                RecordTextInput(id, "相同内容", "作者", "匹配正文", listOf("https://example.org/$id"),
                    220L - id, "tieba", if (id == 210L) "lou" else "floor")
            }
            fts.upsertRecordsLight(input)
            input.forEach { fts.updateTextVectorStatus(it.recordId, IndexStatus.DONE) }
            val images = fts.nextPendingDownloadOrOcrImages(500)
            for (image in images) {
                fts.markImageOcrResult(image.imageId, image.recordId, "匹配正文", IndexStatus.DONE)
                fts.markImageVectorResult(image.imageId, IndexStatus.DONE)
            }
            val filtered = filter.copy(platforms = setOf("tieba"), author = "作者", onlyWithImages = true)
            val image = images.single { it.recordId == 210L }
            assertEquals(210L, fts.searchTextExact("匹配", 1, filtered).single().recordId)
            assertEquals(210L, fts.searchOcrExact("匹配", 1, filtered).single().recordId)
            assertEquals(listOf(image.imageId), fts.getMatchingImageIds(filtered, 1))
            assertEquals(listOf(VectorIndexStore.textKey(210)), fts.getMatchingTextVectorKeys(filtered, 1).toList())
            assertTrue(fts.searchTextExact("匹配", 1, filtered.copy(types = setOf("tieba:floor"))).isEmpty())
            assertTrue(fts.searchTextExact("匹配", 1, filtered.copy(platforms = setOf("unknown"))).isEmpty())
        }
    }

    @Test fun nasReceivesOnlyPrimaryAndQualifiedTypesAndOldResponsesCannotLeakSecondaryRoles() = runBlocking {
        val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://archive.example.org", bearerToken = "fixture")
        val payloads = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            payloads += Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
            val json = """{"query":"word","results":[
                {"record":{"platform":"twitter","platformId":"twitter_comment_9","recordType":"comment"}},
                {"record":{"platform":"twitter","platformId":"twitter_tweet_10","recordType":"tweet"}},
                {"record":{"platform":"bilibili","platformId":"bilibili_video_11","recordType":"video"}}]}"""
            Response.Builder().protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .request(request).body(json.toResponseBody()).build()
        }.build()
        try {
            val api = NasApiClient(searchClient = client)
            val selected = filter.copy(platforms = setOf("twitter"))
            suspend fun execute(config: NasConfigSnapshot) = NasSearchGateway.searchWithProviders(
                "word", selected, 60, config,
                localSearch = { q, _, _ ->
                    HybridSearchOutput(q, listOf(q), listOf(SearchResultItem(post, .1, filter.sources)), false)
                },
                remoteSearch = { q, f, limit -> api.searchDetailed(cfg, q, f, limit).output }
            ).last().output.results
            assertEquals(listOf(post), execute(NasConfigSnapshot()).map { it.record })
            assertTrue(payloads.isEmpty())
            assertEquals(listOf("twitter_tweet_9", "twitter_tweet_10"), execute(cfg).map { it.record.platformId })
            val payload = JsonParser.parseString(payloads.single()).asJsonObject
            assertTrue(payload["onlyPrimary"].asBoolean)
            assertTrue(payload["includeThreadContext"].asBoolean)
            assertEquals(listOf("twitter:tweet"), payload.getAsJsonArray("types").map { it.asString })
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }
}
