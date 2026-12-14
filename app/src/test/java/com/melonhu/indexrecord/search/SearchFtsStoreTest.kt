package com.melonhu.indexrecord.search

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SearchFtsStoreTest {

    private lateinit var store: SearchFtsStore

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        store = SearchFtsStore(":memory:")
    }

    @After
    fun tearDown() {
        store.close()
    }

    @Test
    fun fts5SupportsCjkUnigramBigramAndSeparateOcrWriteback() {
        store.upsertRecordsLight(
            listOf(
                RecordTextInput(
                    recordId = 10L,
                    title = "本地搜索架构",
                    author = "张三",
                    bodyText = "使用向量检索与倒排索引优化百万字记录",
                    imageUrls = listOf("https://example.com/a.jpg")
                ),
                RecordTextInput(
                    recordId = 20L,
                    title = "周末旅行随拍",
                    author = "李四",
                    bodyText = "天气很好",
                    imageUrls = listOf("https://example.com/b.jpg")
                )
            )
        )

        val textHits = store.searchTextExact("向量检索")
        assertEquals(listOf(10L), textHits.map { it.recordId })
        assertEquals(listOf(10L), store.searchTextExact("张").map { it.recordId })
        assertTrue(store.searchOcrExact("咖啡馆菜单").isEmpty())

        val pending = store.nextPendingDownloadOrOcrImages(10)
        assertEquals(2, pending.size)
        val img20 = pending.first { it.recordId == 20L }

        // Independent download -> immediate OCR writeback -> later vector result
        store.markImageDownloaded(img20.imageId, IndexStatus.DONE)
        store.markImageOcrResult(
            imageId = img20.imageId,
            recordId = 20L,
            ocrText = "手冲咖啡馆菜单 美式 拿铁",
            ocrStatus = IndexStatus.DONE
        )
        store.markImageVectorResult(img20.imageId, IndexStatus.DONE)

        val ocrHits = store.searchOcrExact("咖啡馆")
        assertEquals(1, ocrHits.size)
        assertEquals(20L, ocrHits[0].recordId)
        assertEquals("https://example.com/b.jpg", ocrHits[0].imageUrl)
        assertTrue(ocrHits[0].ocrText.contains("咖啡馆"))

        assertTrue(store.searchTextExact("咖啡馆").isEmpty())
        assertEquals(listOf(20L), store.searchTextExact("周末旅行").map { it.recordId })
    }

    @Test
    fun metadataFilteringWorksForTextOcrAndCandidateIds() {
        store.upsertRecordsLight(
            listOf(
                RecordTextInput(
                    recordId = 101L,
                    title = "AI 进展",
                    author = "A",
                    bodyText = "大模型推理优化",
                    imageUrls = emptyList(),
                    captureTime = 1000L,
                    platform = "zhihu",
                    recordType = "answer",
                    sourceApp = "com.zhihu.android"
                ),
                RecordTextInput(
                    recordId = 102L,
                    title = "AI 开源",
                    author = "B",
                    bodyText = "大模型本地部署",
                    imageUrls = emptyList(),
                    captureTime = 2000L,
                    platform = "twitter",
                    recordType = "tweet",
                    sourceApp = "com.twitter.android"
                ),
                RecordTextInput(
                    recordId = 103L,
                    title = "AI 评论",
                    author = "C",
                    bodyText = "大模型测试",
                    imageUrls = emptyList(),
                    captureTime = 3000L,
                    platform = "zhihu",
                    recordType = "comment",
                    sourceApp = "com.zhihu.android"
                ),
                RecordTextInput(
                    recordId = 104L,
                    title = "B站国内版大模型",
                    author = "作者D",
                    bodyText = "国内版正文",
                    imageUrls = emptyList(),
                    captureTime = 4000L,
                    platform = "bilibili",
                    recordType = "video",
                    sourceApp = "tv.danmaku.bili"
                ),
                RecordTextInput(
                    recordId = 105L,
                    title = "B站国际版大模型",
                    author = "作者E",
                    bodyText = "国际版正文",
                    imageUrls = emptyList(),
                    captureTime = 5000L,
                    platform = "bilibili",
                    recordType = "video",
                    sourceApp = "com.bilibili.app.in"
                )
            )
        )

        val bilibiliFiltered = store.searchTextExact(
            query = "大模型",
            filter = SearchFilter(platforms = setOf("bilibili"))
        )
        assertEquals(setOf(104L, 105L), bilibiliFiltered.map { it.recordId }.toSet())

        val timeFiltered = store.searchTextExact(
            query = "大模型",
            filter = SearchFilter(startMillis = 1500L, endMillis = 2500L)
        )
        assertEquals(listOf(102L), timeFiltered.map { it.recordId })

        val platformAndTypeFiltered = store.searchTextExact(
            query = "大模型",
            filter = SearchFilter(
                platforms = setOf("zhihu"),
                types = setOf("zhihu:answer")
            )
        )
        assertEquals(listOf(101L), platformAndTypeFiltered.map { it.recordId })

        val filteredIds = store.filterRecordIds(
            recordIds = listOf(101L, 102L, 103L),
            filter = SearchFilter(platforms = setOf("zhihu"), startMillis = 2000L)
        )
        assertEquals(setOf(103L), filteredIds)

        // Mark 101 and 103 as text_vec_status = DONE
        store.updateTextVectorStatus(101L, IndexStatus.DONE)
        store.updateTextVectorStatus(103L, IndexStatus.DONE)

        val candidateRecordIds = store.getMatchingRecordIds(
            SearchFilter(
                platforms = setOf("zhihu"),
                types = setOf("zhihu:comment")
            )
        )
        assertEquals(listOf(103L), candidateRecordIds)
    }

    @Test
    fun countsAndFailedRetryTransitionsWorkCleanly() {
        store.upsertRecordLight(
            RecordTextInput(
                recordId = 1L,
                title = "测试",
                author = "作者",
                bodyText = "正文",
                imageUrls = listOf("https://example.com/1.png")
            )
        )

        val initial = store.getIndexingCounts()
        assertEquals(1, initial.pendingText)
        assertEquals(1, initial.pendingDownload)
        assertEquals(1, initial.pendingImageVec)
        assertEquals(3, initial.totalPending)

        store.updateTextVectorStatus(1L, IndexStatus.FAILED)
        val img = store.nextPendingDownloadOrOcrImages(1).single()
        store.markImageDownloaded(img.imageId, IndexStatus.FAILED)

        val failed = store.getIndexingCounts()
        assertEquals(0, failed.totalPending)
        assertEquals(1, failed.failedText)
        assertEquals(1, failed.failedDownload)
        assertEquals(1, failed.failedImageVec)

        store.resetFailedToPending()
        val reset = store.getIndexingCounts()
        assertEquals(1, reset.pendingText)
        assertEquals(1, reset.pendingDownload)
        assertEquals(1, reset.pendingImageVec)
    }

    @Test
    fun chunkLifecycleSupportsPartialRetryStaleCleanupAndFilteredLookup() {
        store.upsertRecordLight(
            RecordTextInput(
                recordId = 10L,
                title = "长文章",
                author = "作者",
                bodyText = "正文".repeat(600),
                imageUrls = emptyList(),
                captureTime = 1000L,
                platform = "zhihu",
                recordType = "article",
                sourceApp = "com.zhihu.android"
            )
        )

        val inputChunks = listOf(
            TextChunk(0, 0, 500, "a"),
            TextChunk(1, 420, 920, "b"),
            TextChunk(2, 840, 1200, "c")
        )
        val chunks = store.ensureTextChunks(10L, inputChunks)
        assertEquals(3, chunks.size)

        // Two chunks succeed, one fails -> record marked FAILED while DONE chunks remain intact
        store.markTextChunkVectorStatus(chunks[0].chunkId, IndexStatus.DONE)
        store.markTextChunkVectorStatus(chunks[1].chunkId, IndexStatus.FAILED)
        store.markTextChunkVectorStatus(chunks[2].chunkId, IndexStatus.DONE)
        assertFalse(store.finalizeRecordTextVectorStatus(10L))
        assertEquals(1, store.getIndexingCounts().failedText)

        // Retry resets only the failed chunk
        store.resetFailedToPending()
        val afterReset = store.ensureTextChunks(10L, inputChunks)
        assertEquals(IndexStatus.DONE, afterReset[0].vecStatus)
        assertEquals(IndexStatus.PENDING, afterReset[1].vecStatus)
        assertEquals(IndexStatus.DONE, afterReset[2].vecStatus)

        store.markTextChunkVectorStatus(afterReset[1].chunkId, IndexStatus.DONE)
        assertTrue(store.finalizeRecordTextVectorStatus(10L))
        assertEquals(1, store.getIndexingCounts().doneText)

        val filteredKeys = store.getMatchingTextVectorKeys(SearchFilter(platforms = setOf("zhihu")))
        assertEquals(
            setOf(
                VectorIndexStore.textChunkKey(chunks[0].chunkId),
                VectorIndexStore.textChunkKey(chunks[1].chunkId),
                VectorIndexStore.textChunkKey(chunks[2].chunkId)
            ),
            filteredKeys.toSet()
        )

        // Updating text returns stale legacy + chunk keys and resets chunks
        val staleKeys = store.upsertRecordLight(
            RecordTextInput(
                recordId = 10L,
                title = "长文章（修订版）",
                author = "作者",
                bodyText = "新正文",
                imageUrls = emptyList(),
                captureTime = 1000L,
                platform = "zhihu",
                recordType = "article",
                sourceApp = "com.zhihu.android"
            )
        )
        assertTrue(VectorIndexStore.textKey(10L) in staleKeys)
        chunks.forEach { assertTrue(VectorIndexStore.textChunkKey(it.chunkId) in staleKeys) }
        assertEquals(1, store.getIndexingCounts().pendingText)
        assertTrue(store.getTextChunkInfoByIds(chunks.map { it.chunkId }).isEmpty())
    }

    @Test
    fun legacyDatabaseUpgradePreservesShortDoneKeysAndQueuesMigration() {
        val dbFile = File(tempFolder.root, "legacy_search.db")
        val driver = BundledSQLiteDriver()
        val conn = driver.open(dbFile.absolutePath)
        conn.prepare(
            """
            CREATE TABLE record_index_state (
                record_id INTEGER PRIMARY KEY,
                text_hash TEXT NOT NULL,
                text_vec_status INTEGER NOT NULL DEFAULT 0,
                capture_time INTEGER NOT NULL DEFAULT 0,
                platform TEXT NOT NULL DEFAULT '',
                record_type TEXT NOT NULL DEFAULT '',
                source_app TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            );
            """.trimIndent()
        ).use { it.step() }
        conn.prepare(
            """
            INSERT INTO record_index_state(record_id, text_hash, text_vec_status, capture_time, platform, record_type, source_app, updated_at)
            VALUES (1, 'h1', 1, 100, 'twitter', 'tweet', 'com.twitter.android', 100),
                   (2, 'h2', 1, 200, 'zhihu', 'article', 'com.zhihu.android', 200);
            """.trimIndent()
        ).use { it.step() }
        conn.close()

        val migratedStore = SearchFtsStore(dbFile.absolutePath)
        try {
            assertFalse(migratedStore.isTextChunkMigrationDone())

            val batch = migratedStore.nextLegacyDoneTextRecordIds(0L, 10)
            assertEquals(listOf(1L, 2L), batch)

            // Simulate record 2 being > 500 chars and reset to PENDING, while record 1 stays legacy DONE
            migratedStore.resetRecordsToPendingForChunking(listOf(2L))
            migratedStore.markTextChunkMigrationDone()
            assertTrue(migratedStore.isTextChunkMigrationDone())

            val shortKeys = migratedStore.getMatchingTextVectorKeys(SearchFilter(platforms = setOf("twitter")))
            assertEquals(listOf(VectorIndexStore.textKey(1L)), shortKeys.toList())
        } finally {
            migratedStore.close()
        }
    }
}
