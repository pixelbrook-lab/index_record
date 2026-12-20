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

            // The existing metadata loop also repairs pre-author indexes without resetting vectors.
            assertEquals(setOf(1L, 2L), migratedStore.recordIdsNeedingMetadata(50).toSet())
            migratedStore.updateRecordMetadataBatch(listOf(
                RecordMetadataUpdate(1, 100, "twitter", "tweet", "com.twitter.android", "用户甲", "U-1"),
                RecordMetadataUpdate(2, 200, "zhihu", "article", "com.zhihu.android", "用户乙", "U-2")
            ))
            assertTrue(migratedStore.recordIdsNeedingMetadata(50).isEmpty())
            assertEquals(listOf(2L), migratedStore.getMatchingRecordIds(SearchFilter(author = "u-2")))
            assertEquals(listOf(1L), migratedStore.getMatchingRecordIds(SearchFilter(author = "甲")))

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

    @Test
    fun removeRecordsDeletesAllFtsStateTablesAndReturnsAllStaleVectorKeys() {
        store.upsertRecordsLight(
            listOf(
                RecordTextInput(
                    recordId = 10L,
                    title = "待瘦身冷记录",
                    author = "作者甲",
                    bodyText = "冷数据正文包含独特关键词量子冷库",
                    imageUrls = listOf("https://example.com/cold1.jpg", "https://example.com/cold2.jpg"),
                    captureTime = 1000L,
                    platform = "zhihu",
                    recordType = "answer"
                ),
                RecordTextInput(
                    recordId = 20L,
                    title = "保留热记录",
                    author = "作者乙",
                    bodyText = "热数据正文包含独特关键词常驻内存",
                    imageUrls = listOf("https://example.com/hot1.jpg"),
                    captureTime = 2000L,
                    platform = "douban",
                    recordType = "review"
                )
            )
        )

        val coldChunks = store.ensureTextChunks(
            10L,
            listOf(TextChunk(0, 0, 10, "a"), TextChunk(1, 5, 16, "b"))
        )
        val hotChunks = store.ensureTextChunks(
            20L,
            listOf(TextChunk(0, 0, 10, "c"))
        )
        val pendingImages = store.nextPendingDownloadOrOcrImages(10)
        val coldImages = pendingImages.filter { it.recordId == 10L }
        val hotImage = pendingImages.single { it.recordId == 20L }
        assertEquals(2, coldImages.size)

        store.markImageDownloaded(coldImages[0].imageId, IndexStatus.DONE)
        store.markImageOcrResult(coldImages[0].imageId, 10L, "冷图识字发票编号9527", IndexStatus.DONE)
        store.markImageDownloaded(hotImage.imageId, IndexStatus.DONE)
        store.markImageOcrResult(hotImage.imageId, 20L, "热图识字咖啡配方", IndexStatus.DONE)

        assertEquals(listOf(10L), store.searchTextExact("量子冷库").map { it.recordId })
        assertEquals(listOf(10L), store.searchOcrExact("发票编号9527").map { it.recordId })

        val staleKeys = store.removeRecords(listOf(10L, 10L, 999L, -5L), reclaimSpace = false)
        val expectedKeys = buildSet {
            add(VectorIndexStore.textKey(10L))
            coldChunks.forEach { add(VectorIndexStore.textChunkKey(it.chunkId)) }
            coldImages.forEach { add(VectorIndexStore.imageKey(it.imageId)) }
        }
        assertEquals(expectedKeys, staleKeys.toSet())
        assertFalse(VectorIndexStore.textKey(20L) in staleKeys)
        assertFalse(VectorIndexStore.textChunkKey(hotChunks.single().chunkId) in staleKeys)
        assertFalse(VectorIndexStore.imageKey(hotImage.imageId) in staleKeys)

        // Record 10L completely purged across all 4 tables
        assertTrue(store.searchTextExact("量子冷库").isEmpty())
        assertTrue(store.searchOcrExact("发票编号9527").isEmpty())
        assertEquals(setOf(20L), store.getAllIndexedRecordIds())
        assertTrue(store.getTextChunkInfoByIds(coldChunks.map { it.chunkId }).isEmpty())
        assertTrue(store.getImageInfoByIds(coldImages.map { it.imageId }).isEmpty())

        // Record 20L remains completely intact
        assertEquals(listOf(20L), store.searchTextExact("常驻内存").map { it.recordId })
        assertEquals(listOf(20L), store.searchOcrExact("咖啡配方").map { it.recordId })
        assertEquals(1, store.getTextChunkInfoByIds(hotChunks.map { it.chunkId }).size)
        assertEquals(1, store.getImageInfoByIds(listOf(hotImage.imageId)).size)
        val counts = store.getIndexingCounts()
        assertEquals(1, counts.totalText)
        assertEquals(1, counts.totalImages)
    }

    @Test
    fun removeRecordsHandlesLargeBatchBeyondChunkLimitAndReclaimsDiskSpace() {
        val dbFile = File(tempFolder.root, "prune_reclaim.db")
        val diskStore = SearchFtsStore(dbFile.absolutePath)
        try {
            val total = 450
            val inputs = (1..total).map { idx ->
                RecordTextInput(
                    recordId = idx.toLong(),
                    title = "批量归档标题编号$idx",
                    author = "作者$idx",
                    bodyText = "正文内容段落重复填充测试磁盘回收体积大小编号$idx ".repeat(18),
                    imageUrls = listOf("https://example.com/img_$idx.jpg"),
                    captureTime = 1000L + idx,
                    platform = "zhihu",
                    recordType = "answer"
                )
            }
            diskStore.upsertRecordsLight(inputs)
            val sizeBefore = dbFile.length() +
                File(dbFile.parentFile, "${dbFile.name}-wal").takeIf { it.exists() }?.length().orZero()

            val toRemove = (1..430).map { it.toLong() }
            val staleKeys = diskStore.removeRecords(toRemove, reclaimSpace = true)
            // 430 text keys + 430 image keys
            assertEquals(860, staleKeys.size)
            assertEquals(20, diskStore.getAllIndexedRecordIds().size)
            assertTrue(diskStore.searchTextExact("批量归档标题编号10").isEmpty())
            assertEquals(listOf(445L), diskStore.searchTextExact("批量归档标题编号445").map { it.recordId })

            val sizeAfter = dbFile.length() +
                File(dbFile.parentFile, "${dbFile.name}-wal").takeIf { it.exists() }?.length().orZero()
            assertTrue(
                "Expected SQLite index size to shrink after VACUUM+truncate (before=$sizeBefore, after=$sizeAfter)",
                sizeAfter < sizeBefore
            )
        } finally {
            diskStore.close()
        }
    }

    @Test
    fun coordinatorRemoveRecordsFromStoresEvictsVectorsAndFlushesOnlyWhenRemoved() {
        store.upsertRecordLight(
            RecordTextInput(
                recordId = 77L,
                title = "协同测试",
                author = "作者",
                bodyText = "测试向量联动清理",
                imageUrls = listOf("https://example.com/77.jpg")
            )
        )
        val chunks = store.ensureTextChunks(77L, listOf(TextChunk(0, 0, 8, "测试向量联动清理")))
        val img = store.nextPendingDownloadOrOcrImages(1).single()

        var capturedKeys = LongArray(0)
        var flushCalls = 0
        val removed = SearchIndexingCoordinator.removeRecordsFromStores(
            recordIds = listOf(77L),
            ftsStore = store,
            reclaimSpace = false,
            removeVectorKeys = { keys ->
                capturedKeys = keys
                keys.size
            },
            flushVectors = { flushCalls++ }
        )
        assertEquals(3, removed)
        assertEquals(1, flushCalls)
        assertEquals(
            setOf(
                VectorIndexStore.textKey(77L),
                VectorIndexStore.textChunkKey(chunks.single().chunkId),
                VectorIndexStore.imageKey(img.imageId)
            ),
            capturedKeys.toSet()
        )

        // Record exists in FTS but no vectors present yet -> removeVectorKeys returns 0 -> no redundant flush
        store.upsertRecordLight(
            RecordTextInput(
                recordId = 88L,
                title = "无向量记录",
                author = "作者",
                bodyText = "仅FTS无向量",
                imageUrls = emptyList()
            )
        )
        var flushCallsZero = 0
        val removedZero = SearchIndexingCoordinator.removeRecordsFromStores(
            recordIds = listOf(88L),
            ftsStore = store,
            reclaimSpace = false,
            removeVectorKeys = { 0 },
            flushVectors = { flushCallsZero++ }
        )
        assertEquals(0, removedZero)
        assertEquals(0, flushCallsZero)
        assertTrue(store.getAllIndexedRecordIds().isEmpty())
    }

    @Test
    fun ensureTextChunksSkipsDeletedRecordAndConcurrentGpuWritebackDiscardsEvictedVectors() {
        store.upsertRecordsLight(
            listOf(
                RecordTextInput(
                    recordId = 55L,
                    title = "即将被瘦身的冷记录",
                    author = "作者",
                    bodyText = "正文内容用于并发向量写入防复活测试",
                    imageUrls = listOf("https://example.com/55.jpg")
                ),
                RecordTextInput(
                    recordId = 66L,
                    title = "保留热记录",
                    author = "作者",
                    bodyText = "热记录正文内容正常向量化",
                    imageUrls = listOf("https://example.com/66.jpg")
                )
            )
        )
        val coldChunk = store.ensureTextChunks(55L, listOf(TextChunk(0, 0, 12, "正文内容"))).single()
        val hotChunk = store.ensureTextChunks(66L, listOf(TextChunk(0, 0, 10, "热记录正文"))).single()
        val pendingImages = store.nextPendingDownloadOrOcrImages(10)
        val coldImg = pendingImages.single { it.recordId == 55L }
        val hotImg = pendingImages.single { it.recordId == 66L }

        // Simulate cold-record pruning while GPU inference was in-flight for record 55L
        store.removeRecords(listOf(55L), reclaimSpace = false)
        assertFalse(store.hasRecord(55L))
        assertFalse(store.hasTextChunk(coldChunk.chunkId))
        assertFalse(store.hasImage(coldImg.imageId))

        // ensureTextChunks on evicted record must be a strict no-op (never resurrect orphan chunk rows)
        assertTrue(store.ensureTextChunks(55L, listOf(TextChunk(0, 0, 5, "幽灵"))).isEmpty())

        // In-flight GPU writebacks for evicted chunk/image must be discarded without touching vectorStore
        var evictedUpsertCount = 0
        assertFalse(
            SearchIndexingCoordinator.commitChunkVectorIfPresent(
                ftsStore = store,
                chunkId = coldChunk.chunkId,
                vector = floatArrayOf(1f, 0f),
                upsertChunkVector = { _, _ -> evictedUpsertCount++ }
            )
        )
        assertFalse(
            SearchIndexingCoordinator.commitImageVectorIfPresent(
                ftsStore = store,
                imageId = coldImg.imageId,
                vector = floatArrayOf(0f, 1f),
                upsertImageVector = { _, _ -> evictedUpsertCount++ }
            )
        )
        assertEquals(0, evictedUpsertCount)

        // Meanwhile intact hot record 66L commits normally
        val committedIds = ArrayList<Long>()
        assertTrue(
            SearchIndexingCoordinator.commitChunkVectorIfPresent(
                ftsStore = store,
                chunkId = hotChunk.chunkId,
                vector = floatArrayOf(1f, 0f),
                upsertChunkVector = { id, _ -> committedIds.add(id) }
            )
        )
        assertTrue(
            SearchIndexingCoordinator.commitImageVectorIfPresent(
                ftsStore = store,
                imageId = hotImg.imageId,
                vector = floatArrayOf(0f, 1f),
                upsertImageVector = { id, _ -> committedIds.add(id) }
            )
        )
        assertEquals(listOf(hotChunk.chunkId, hotImg.imageId), committedIds)
        assertTrue(store.finalizeRecordTextVectorStatus(66L))
        assertEquals(1, store.getIndexingCounts().doneText)
        assertEquals(1, store.getIndexingCounts().doneImageVec)
    }

    @Test
    fun clearAndDeleteFilesSafelyClosesWalWithoutRecreatingOnReadsAndReopensOnWrite() {
        val dbFile = File(tempFolder.root, "safe_close_fts.db")
        val diskStore = SearchFtsStore(dbFile.absolutePath)
        try {
            diskStore.upsertRecordLight(
                RecordTextInput(
                    recordId = 101L,
                    title = "安全关库测试",
                    author = "作者",
                    bodyText = "测试 WAL 关闭后再删除磁盘文件",
                    imageUrls = emptyList()
                )
            )
            assertTrue(dbFile.exists())
            assertEquals(listOf(101L), diskStore.searchTextExact("安全关库").map { it.recordId })

            diskStore.clearAndDeleteFiles()
            assertFalse(dbFile.exists())
            assertFalse(File("${dbFile.absolutePath}-wal").exists())
            assertFalse(File("${dbFile.absolutePath}-shm").exists())

            // Read-only queries after deletion must return empty WITHOUT recreating database files on disk
            assertEquals(0, diskStore.getIndexingCounts().totalText)
            assertTrue(diskStore.searchTextExact("安全关库").isEmpty())
            assertFalse(diskStore.hasRecord(101L))
            assertFalse(dbFile.exists())

            // Subsequent write lazily reopens and indexes cleanly
            diskStore.upsertRecordLight(
                RecordTextInput(
                    recordId = 202L,
                    title = "重开后的新记录",
                    author = "作者",
                    bodyText = "延迟重开完全正常",
                    imageUrls = emptyList()
                )
            )
            assertTrue(dbFile.exists())
            assertEquals(listOf(202L), diskStore.searchTextExact("延迟重开").map { it.recordId })
        } finally {
            diskStore.close()
        }
    }

    @Test
    fun resetVectorStatusesOnlyPreservesFtsTextAndOcrRows() {
        store.upsertRecordLight(
            RecordTextInput(
                recordId = 301L,
                title = "离线精确保留测试",
                author = "作者",
                bodyText = "单清向量绝不破坏全文索引",
                imageUrls = listOf("https://example.com/301.jpg")
            )
        )
        val chunk = store.ensureTextChunks(301L, listOf(TextChunk(0, 0, 12, "单清向量绝不破坏全文索引"))).single()
        store.markTextChunkVectorStatus(chunk.chunkId, IndexStatus.DONE)
        store.finalizeRecordTextVectorStatus(301L)
        val img = store.nextPendingDownloadOrOcrImages(10).single()
        store.markImageDownloaded(img.imageId, IndexStatus.DONE)
        store.markImageOcrResult(img.imageId, 301L, "发票保留文字", IndexStatus.DONE)
        store.markImageVectorResult(img.imageId, IndexStatus.DONE)

        assertEquals(1, store.getIndexingCounts().doneText)
        assertEquals(1, store.getIndexingCounts().doneImageVec)

        store.resetVectorStatusesOnly()

        val counts = store.getIndexingCounts()
        assertEquals(1, counts.pendingText)
        assertEquals(0, counts.doneText)
        assertEquals(1, counts.pendingImageVec)
        assertEquals(0, counts.doneImageVec)
        assertEquals(1, counts.doneOcr)
        assertEquals(listOf(301L), store.searchTextExact("全文索引").map { it.recordId })
        assertEquals(listOf(301L), store.searchOcrExact("发票保留").map { it.recordId })
    }

    private fun Long?.orZero(): Long = this ?: 0L
}
