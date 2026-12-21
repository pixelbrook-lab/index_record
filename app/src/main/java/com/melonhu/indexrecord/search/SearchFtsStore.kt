package com.melonhu.indexrecord.search

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.security.MessageDigest

internal object IndexStatus {
    const val PENDING = 0
    const val DONE = 1
    const val FAILED = 2
}

internal data class FtsHit(
    val recordId: Long,
    val bm25Score: Double
)

internal data class MatchedOcrImage(
    val imageId: Long = 0L,
    val imageUrl: String,
    val ocrText: String
)

internal data class OcrFtsHit(
    val recordId: Long,
    val bm25Score: Double,
    val matchedImages: List<MatchedOcrImage> = emptyList()
) {
    constructor(recordId: Long, bm25Score: Double, ocrText: String, imageUrl: String) : this(
        recordId = recordId,
        bm25Score = bm25Score,
        matchedImages = if (imageUrl.isNotBlank() || ocrText.isNotBlank()) {
            listOf(MatchedOcrImage(0L, imageUrl, ocrText))
        } else emptyList()
    )

    val ocrText: String get() = matchedImages.firstOrNull()?.ocrText.orEmpty()
    val imageUrl: String get() = matchedImages.firstOrNull()?.imageUrl.orEmpty()
}

internal data class PendingImageTask(
    val imageId: Long,
    val recordId: Long,
    val imageUrl: String,
    val downloadStatus: Int,
    val ocrStatus: Int,
    val vecStatus: Int
)

internal data class IndexedImageInfo(
    val imageId: Long,
    val recordId: Long,
    val imageUrl: String,
    val ocrText: String
)

internal data class PendingTextChunk(
    val chunkId: Long,
    val recordId: Long,
    val chunkIndex: Int,
    val charStart: Int,
    val charEnd: Int,
    val vecStatus: Int
)

internal data class TextChunkInfo(
    val chunkId: Long,
    val recordId: Long,
    val chunkIndex: Int,
    val charStart: Int,
    val charEnd: Int
)

internal data class RemoveRecordsOutcome(
    val staleVectorKeys: List<Long>,
    val deletedAny: Boolean
)

internal data class IndexingCounts(
    val pendingText: Int,
    val doneText: Int,
    val failedText: Int,
    val pendingDownload: Int,
    val doneDownload: Int,
    val failedDownload: Int,
    val pendingOcr: Int,
    val doneOcr: Int,
    val pendingImageVec: Int,
    val doneImageVec: Int,
    val failedImageVec: Int
) {
    val totalText: Int get() = pendingText + doneText + failedText
    val totalImages: Int get() = pendingDownload + doneDownload + failedDownload
    val totalPending: Int get() = pendingText + pendingDownload + pendingImageVec
}

internal data class RecordTextInput(
    val recordId: Long,
    val title: String,
    val author: String,
    val bodyText: String,
    val imageUrls: List<String>,
    val captureTime: Long = 0L,
    val platform: String = "",
    val recordType: String = "",
    val sourceApp: String = "",
    val authorId: String = ""
)

internal data class RecordMetadataUpdate(
    val recordId: Long,
    val captureTime: Long,
    val platform: String,
    val recordType: String,
    val sourceApp: String,
    val author: String = "",
    val authorId: String = ""
)

internal class SearchFtsStore(
    private val dbPath: String,
    private val driver: SQLiteDriver = BundledSQLiteDriver()
) : AutoCloseable {

    private val lock = Any()
    private val isInMemory: Boolean = (dbPath == ":memory:")
    private var _connection: SQLiteConnection? = null

    private val connection: SQLiteConnection
        get() = ensureConnectionLocked()

    private val isClearedOnDiskLocked: Boolean
        get() = _connection == null && !isInMemory && !File(dbPath).exists()

    init {
        synchronized(lock) {
            ensureConnectionLocked()
        }
    }

    private fun ensureConnectionLocked(): SQLiteConnection {
        _connection?.let { return it }
        if (!isInMemory) {
            File(dbPath).parentFile?.mkdirs()
        }
        val opened = driver.open(dbPath)
        _connection = opened
        initSchemaLocked(opened)
        return opened
    }

    private fun initSchemaLocked(conn: SQLiteConnection) {
        conn.exec("PRAGMA journal_mode=WAL;")
        conn.exec("PRAGMA synchronous=NORMAL;")
        conn.exec("PRAGMA busy_timeout=5000;")

        connection.exec(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS records_fts USING fts5(
                title_tokens,
                author_tokens,
                body_tokens,
                ocr_tokens,
                tokenize='unicode61'
            );
            """.trimIndent()
        )
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS record_index_state (
                record_id INTEGER PRIMARY KEY,
                text_hash TEXT NOT NULL,
                text_vec_status INTEGER NOT NULL DEFAULT 0,
                capture_time INTEGER NOT NULL DEFAULT 0,
                platform TEXT NOT NULL DEFAULT '',
                record_type TEXT NOT NULL DEFAULT '',
                source_app TEXT NOT NULL DEFAULT '',
                author_name TEXT,
                author_id TEXT,
                has_images INTEGER,
                updated_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS image_index_state (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                record_id INTEGER NOT NULL,
                image_url TEXT NOT NULL,
                ocr_text TEXT NOT NULL DEFAULT '',
                download_status INTEGER NOT NULL DEFAULT 0,
                ocr_status INTEGER NOT NULL DEFAULT 0,
                vec_status INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                UNIQUE(record_id, image_url)
            );
            """.trimIndent()
        )

        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS text_chunk_index_state (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                record_id INTEGER NOT NULL,
                chunk_index INTEGER NOT NULL,
                char_start INTEGER NOT NULL,
                char_end INTEGER NOT NULL,
                vec_status INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                UNIQUE(record_id, chunk_index)
            );
            """.trimIndent()
        )
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS index_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            """.trimIndent()
        )

        ensureRecordMetadataColumns()
        ensureDownloadStatusColumn()

        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_vec_status ON record_index_state(text_vec_status);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_meta_time ON record_index_state(capture_time);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_meta_app ON record_index_state(source_app, platform, record_type);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_record_id ON image_index_state(record_id);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_download_ocr ON image_index_state(download_status, ocr_status);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_vec ON image_index_state(vec_status, download_status);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_text_chunk_record_id ON text_chunk_index_state(record_id);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_text_chunk_vec_status ON text_chunk_index_state(vec_status, record_id);")

        initTextChunkMigrationFlagIfFresh()
    }

    private fun initTextChunkMigrationFlagIfFresh() {
        val current = queryMeta(META_TEXT_CHUNK_MIGRATION)
        if (current != null) return
        val hasLegacyDone = connection.prepare(
            "SELECT EXISTS(SELECT 1 FROM record_index_state WHERE text_vec_status = ${IndexStatus.DONE})"
        ).use { stmt ->
            stmt.step() && stmt.getLong(0) != 0L
        }
        if (!hasLegacyDone) {
            setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
        }
    }

    private fun queryMeta(key: String): String? =
        connection.prepare("SELECT value FROM index_meta WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            if (stmt.step()) stmt.getText(0) else null
        }

    private fun setMeta(key: String, value: String) {
        connection.prepare("INSERT OR REPLACE INTO index_meta(key, value) VALUES (?, ?)").use { stmt ->
            stmt.bindText(1, key)
            stmt.bindText(2, value)
            stmt.step()
        }
    }

    private fun ensureRecordMetadataColumns() {
        val existingCols = HashSet<String>()
        connection.prepare("PRAGMA table_info(record_index_state)").use { stmt ->
            while (stmt.step()) {
                existingCols.add(stmt.getText(1))
            }
        }
        if ("capture_time" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN capture_time INTEGER NOT NULL DEFAULT 0;")
        }
        if ("platform" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN platform TEXT NOT NULL DEFAULT '';")
        }
        if ("record_type" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN record_type TEXT NOT NULL DEFAULT '';")
        }
        if ("source_app" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN source_app TEXT NOT NULL DEFAULT '';")
        }
        // Existing indexes need metadata backfill, not another OCR/vector pass.
        if ("author_name" !in existingCols) connection.exec("ALTER TABLE record_index_state ADD COLUMN author_name TEXT;")
        if ("author_id" !in existingCols) connection.exec("ALTER TABLE record_index_state ADD COLUMN author_id TEXT;")
        if ("has_images" !in existingCols) connection.exec("ALTER TABLE record_index_state ADD COLUMN has_images INTEGER;")
    }

    private fun ensureDownloadStatusColumn() {
        var hasDownloadStatus = false
        connection.prepare("PRAGMA table_info(image_index_state)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "download_status") {
                    hasDownloadStatus = true
                    break
                }
            }
        }
        if (!hasDownloadStatus) {
            connection.exec(
                "ALTER TABLE image_index_state ADD COLUMN download_status INTEGER NOT NULL DEFAULT 0;"
            )
            connection.exec(
                "UPDATE image_index_state SET download_status = CASE WHEN ocr_status = 1 OR vec_status = 1 THEN 1 WHEN ocr_status = 2 AND vec_status = 2 THEN 2 ELSE 0 END;"
            )
        }
    }

    fun recordIdsNeedingMetadata(limit: Int): List<Long> = synchronized(lock) {
        val ids = ArrayList<Long>(limit)
        connection.prepare(
            "SELECT record_id FROM record_index_state WHERE platform = '' OR author_name IS NULL OR author_id IS NULL LIMIT ?"
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                ids.add(stmt.getLong(0))
            }
        }
        ids
    }

    fun updateRecordMetadataBatch(updates: List<RecordMetadataUpdate>) {
        if (updates.isEmpty()) return
        synchronized(lock) {
            inTx {
                connection.prepare(
                    """
                    UPDATE record_index_state
                    SET capture_time = ?, platform = ?, record_type = ?, source_app = ?, author_name = ?, author_id = ?
                    WHERE record_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    for (u in updates) {
                        stmt.reset()
                        stmt.bindLong(1, u.captureTime)
                        stmt.bindText(2, u.platform)
                        stmt.bindText(3, u.recordType)
                        stmt.bindText(4, u.sourceApp)
                        stmt.bindText(5, u.author)
                        stmt.bindText(6, u.authorId)
                        stmt.bindLong(7, u.recordId)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun getAllIndexedRecordIds(): HashSet<Long> = synchronized(lock) {
        if (isClearedOnDiskLocked) return HashSet()
        val ids = HashSet<Long>()
        connection.prepare("SELECT record_id FROM record_index_state").use { stmt ->
            while (stmt.step()) {
                ids.add(stmt.getLong(0))
            }
        }
        ids
    }

    fun upsertRecordsLight(items: List<RecordTextInput>, now: Long = System.currentTimeMillis()): List<Long> {
        if (items.isEmpty()) return emptyList()
        val staleVectorKeys = ArrayList<Long>()
        synchronized(lock) {
            inTx {
                for (item in items) {
                    upsertSingleInternal(item, now, staleVectorKeys)
                }
            }
        }
        return staleVectorKeys
    }

    fun upsertRecordLight(item: RecordTextInput, now: Long = System.currentTimeMillis()): List<Long> {
        val staleVectorKeys = ArrayList<Long>()
        synchronized(lock) {
            inTx {
                upsertSingleInternal(item, now, staleVectorKeys)
            }
        }
        return staleVectorKeys
    }

    private fun upsertSingleInternal(
        item: RecordTextInput,
        now: Long,
        staleVectorKeys: MutableList<Long>
    ) {
        val hash = sha256("${item.title}\u0000${item.author}\u0000${item.bodyText}")
        val existingHash = querySingleText(
            "SELECT text_hash FROM record_index_state WHERE record_id = ?",
            item.recordId
        )

        if (existingHash != hash) {
            if (existingHash != null) {
                staleVectorKeys.add(VectorIndexStore.textKey(item.recordId))
                connection.prepare("SELECT id FROM text_chunk_index_state WHERE record_id = ?").use { stmt ->
                    stmt.bindLong(1, item.recordId)
                    while (stmt.step()) {
                        staleVectorKeys.add(VectorIndexStore.textChunkKey(stmt.getLong(0)))
                    }
                }
                connection.prepare("DELETE FROM text_chunk_index_state WHERE record_id = ?").use { stmt ->
                    stmt.bindLong(1, item.recordId)
                    stmt.step()
                }
            }

            val titleTokens = SearchTokenizer.tokenizeForIndex(item.title)
            val authorTokens = SearchTokenizer.tokenizeForIndex(item.author)
            val bodyTokens = SearchTokenizer.tokenizeForIndex(item.bodyText)
            val ocrTokens = loadAggregatedOcrTokens(item.recordId)

            replaceFtsRow(item.recordId, titleTokens, authorTokens, bodyTokens, ocrTokens)

            connection.prepare(
                """
                INSERT INTO record_index_state(
                    record_id, text_hash, text_vec_status, capture_time, platform, record_type, source_app,
                    updated_at, author_name, author_id, has_images
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(record_id) DO UPDATE SET
                    text_hash = excluded.text_hash,
                    text_vec_status = excluded.text_vec_status,
                    capture_time = excluded.capture_time,
                    platform = excluded.platform,
                    record_type = excluded.record_type,
                    source_app = excluded.source_app,
                    author_name = excluded.author_name,
                    author_id = excluded.author_id,
                    has_images = excluded.has_images,
                    updated_at = excluded.updated_at
                """.trimIndent()
            ).use { stmt ->
                stmt.bindLong(1, item.recordId)
                stmt.bindText(2, hash)
                stmt.bindLong(3, IndexStatus.PENDING.toLong())
                stmt.bindLong(4, item.captureTime)
                stmt.bindText(5, item.platform)
                stmt.bindText(6, item.recordType)
                stmt.bindText(7, item.sourceApp)
                stmt.bindLong(8, now)
                stmt.bindText(9, item.author)
                stmt.bindText(10, item.authorId)
                stmt.bindLong(11, if (item.imageUrls.any { it.isNotBlank() }) 1L else 0L)
                stmt.step()
            }
        } else if (item.platform.isNotEmpty()) {
            connection.prepare(
                """
                UPDATE record_index_state
                SET capture_time = ?, platform = ?, record_type = ?, source_app = ?,
                    author_name = ?, author_id = ?, has_images = ?
                WHERE record_id = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.bindLong(1, item.captureTime)
                stmt.bindText(2, item.platform)
                stmt.bindText(3, item.recordType)
                stmt.bindText(4, item.sourceApp)
                stmt.bindText(5, item.author)
                stmt.bindText(6, item.authorId)
                stmt.bindLong(7, if (item.imageUrls.any { it.isNotBlank() }) 1L else 0L)
                stmt.bindLong(8, item.recordId)
                stmt.step()
            }
        }

        for (rawUrl in item.imageUrls) {
            val url = rawUrl.trim()
            if (url.isEmpty()) continue
            connection.prepare(
                """
                INSERT OR IGNORE INTO image_index_state(
                    record_id, image_url, ocr_text, download_status, ocr_status, vec_status, updated_at
                ) VALUES (?, ?, '', 0, 0, 0, ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.bindLong(1, item.recordId)
                stmt.bindText(2, url)
                stmt.bindLong(3, now)
                stmt.step()
            }
        }
    }

    fun updateTextVectorStatus(recordId: Long, status: Int, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            connection.prepare(
                "UPDATE record_index_state SET text_vec_status = ?, updated_at = ? WHERE record_id = ?"
            ).use { stmt ->
                stmt.bindLong(1, status.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, recordId)
                stmt.step()
            }
        }
    }

    fun hasRecord(recordId: Long): Boolean {
        if (recordId <= 0L) return false
        return synchronized(lock) {
            if (isClearedOnDiskLocked) return@synchronized false
            hasRecordInternal(recordId)
        }
    }

    fun hasTextChunk(chunkId: Long): Boolean {
        if (chunkId <= 0L) return false
        return synchronized(lock) {
            if (isClearedOnDiskLocked) return@synchronized false
            connection.prepare("SELECT 1 FROM text_chunk_index_state WHERE id = ? LIMIT 1").use { stmt ->
                stmt.bindLong(1, chunkId)
                stmt.step()
            }
        }
    }

    fun hasImage(imageId: Long): Boolean {
        if (imageId <= 0L) return false
        return synchronized(lock) {
            if (isClearedOnDiskLocked) return@synchronized false
            connection.prepare("SELECT 1 FROM image_index_state WHERE id = ? LIMIT 1").use { stmt ->
                stmt.bindLong(1, imageId)
                stmt.step()
            }
        }
    }

    private fun hasRecordInternal(recordId: Long): Boolean =
        connection.prepare("SELECT 1 FROM record_index_state WHERE record_id = ? LIMIT 1").use { stmt ->
            stmt.bindLong(1, recordId)
            stmt.step()
        }

    fun ensureTextChunks(
        recordId: Long,
        chunks: List<TextChunk>,
        now: Long = System.currentTimeMillis()
    ): List<PendingTextChunk> = synchronized(lock) {
        inTx {
            if (!hasRecordInternal(recordId)) {
                return@inTx emptyList()
            }
            val existing = loadTextChunksForRecordInternal(recordId)
            if (existing.isNotEmpty()) {
                return@inTx existing
            }
            connection.prepare(
                """
                INSERT INTO text_chunk_index_state(
                    record_id, chunk_index, char_start, char_end, vec_status, updated_at
                ) VALUES (?, ?, ?, ?, 0, ?)
                """.trimIndent()
            ).use { stmt ->
                for (chunk in chunks) {
                    stmt.reset()
                    stmt.bindLong(1, recordId)
                    stmt.bindLong(2, chunk.index.toLong())
                    stmt.bindLong(3, chunk.charStart.toLong())
                    stmt.bindLong(4, chunk.charEnd.toLong())
                    stmt.bindLong(5, now)
                    stmt.step()
                }
            }
            loadTextChunksForRecordInternal(recordId)
        }
    }

    private fun loadTextChunksForRecordInternal(recordId: Long): List<PendingTextChunk> {
        val result = ArrayList<PendingTextChunk>()
        connection.prepare(
            """
            SELECT id, record_id, chunk_index, char_start, char_end, vec_status
            FROM text_chunk_index_state
            WHERE record_id = ?
            ORDER BY chunk_index ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                result.add(
                    PendingTextChunk(
                        chunkId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        chunkIndex = stmt.getLong(2).toInt(),
                        charStart = stmt.getLong(3).toInt(),
                        charEnd = stmt.getLong(4).toInt(),
                        vecStatus = stmt.getLong(5).toInt()
                    )
                )
            }
        }
        return result
    }

    fun markTextChunkVectorStatus(
        chunkId: Long,
        vecStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            connection.prepare(
                "UPDATE text_chunk_index_state SET vec_status = ?, updated_at = ? WHERE id = ?"
            ).use { stmt ->
                stmt.bindLong(1, vecStatus.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, chunkId)
                stmt.step()
            }
        }
    }

    /**
     * Recomputes `record_index_state.text_vec_status` from its chunks.
     * Returns true iff all chunks are DONE (so any legacy single-record vector can be removed).
     */
    fun finalizeRecordTextVectorStatus(
        recordId: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        var total = 0
        var pending = 0
        var failed = 0
        connection.prepare(
            "SELECT vec_status FROM text_chunk_index_state WHERE record_id = ?"
        ).use { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                total++
                when (stmt.getLong(0).toInt()) {
                    IndexStatus.PENDING -> pending++
                    IndexStatus.FAILED -> failed++
                }
            }
        }
        val nextStatus = when {
            total == 0 || failed > 0 -> IndexStatus.FAILED
            pending > 0 -> IndexStatus.PENDING
            else -> IndexStatus.DONE
        }
        connection.prepare(
            "UPDATE record_index_state SET text_vec_status = ?, updated_at = ? WHERE record_id = ?"
        ).use { stmt ->
            stmt.bindLong(1, nextStatus.toLong())
            stmt.bindLong(2, now)
            stmt.bindLong(3, recordId)
            stmt.step()
        }
        nextStatus == IndexStatus.DONE
    }

    fun isTextChunkMigrationDone(): Boolean = synchronized(lock) {
        queryMeta(META_TEXT_CHUNK_MIGRATION) == META_DONE
    }

    fun markTextChunkMigrationDone() = synchronized(lock) {
        setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
    }

    fun nextLegacyDoneTextRecordIds(afterRecordId: Long, limit: Int): List<Long> = synchronized(lock) {
        val result = ArrayList<Long>(limit)
        connection.prepare(
            """
            SELECT r.record_id
            FROM record_index_state r
            WHERE r.text_vec_status = ${IndexStatus.DONE}
              AND r.record_id > ?
              AND NOT EXISTS (
                  SELECT 1 FROM text_chunk_index_state c WHERE c.record_id = r.record_id
              )
            ORDER BY r.record_id ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, afterRecordId)
            stmt.bindLong(2, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.getLong(0))
            }
        }
        result
    }

    fun resetRecordsToPendingForChunking(
        recordIds: List<Long>,
        now: Long = System.currentTimeMillis()
    ) {
        if (recordIds.isEmpty()) return
        synchronized(lock) {
            inTx {
                connection.prepare(
                    "UPDATE record_index_state SET text_vec_status = 0, updated_at = ? WHERE record_id = ?"
                ).use { stmt ->
                    for (id in recordIds) {
                        stmt.reset()
                        stmt.bindLong(1, now)
                        stmt.bindLong(2, id)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun markImageDownloaded(
        imageId: Long,
        downloadStatus: Int,
        markDownstreamFailedIfDownloadFailed: Boolean = true,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            if (downloadStatus == IndexStatus.FAILED && markDownstreamFailedIfDownloadFailed) {
                connection.prepare(
                    """
                    UPDATE image_index_state
                    SET download_status = 2,
                        ocr_status = CASE WHEN ocr_status = 0 THEN 2 ELSE ocr_status END,
                        vec_status = CASE WHEN vec_status = 0 THEN 2 ELSE vec_status END,
                        updated_at = ?
                    WHERE id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.bindLong(1, now)
                    stmt.bindLong(2, imageId)
                    stmt.step()
                }
            } else {
                connection.prepare(
                    "UPDATE image_index_state SET download_status = ?, updated_at = ? WHERE id = ?"
                ).use { stmt ->
                    stmt.bindLong(1, downloadStatus.toLong())
                    stmt.bindLong(2, now)
                    stmt.bindLong(3, imageId)
                    stmt.step()
                }
            }
        }
    }

    fun markImageOcrResult(
        imageId: Long,
        recordId: Long,
        ocrText: String?,
        ocrStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            inTx {
                if (ocrText != null) {
                    connection.prepare(
                        """
                        UPDATE image_index_state
                        SET ocr_text = ?, ocr_status = ?, updated_at = ?
                        WHERE id = ?
                        """.trimIndent()
                    ).use { stmt ->
                        stmt.bindText(1, ocrText)
                        stmt.bindLong(2, ocrStatus.toLong())
                        stmt.bindLong(3, now)
                        stmt.bindLong(4, imageId)
                        stmt.step()
                    }
                    refreshFtsOcrColumn(recordId)
                } else {
                    connection.prepare(
                        "UPDATE image_index_state SET ocr_status = ?, updated_at = ? WHERE id = ?"
                    ).use { stmt ->
                        stmt.bindLong(1, ocrStatus.toLong())
                        stmt.bindLong(2, now)
                        stmt.bindLong(3, imageId)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun markImageVectorResult(
        imageId: Long,
        vecStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            connection.prepare(
                "UPDATE image_index_state SET vec_status = ?, updated_at = ? WHERE id = ?"
            ).use { stmt ->
                stmt.bindLong(1, vecStatus.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, imageId)
                stmt.step()
            }
        }
    }

    fun nextPendingTextRecordIds(limit: Int): List<Long> = synchronized(lock) {
        if (isClearedOnDiskLocked) return emptyList()
        val result = ArrayList<Long>(limit)
        connection.prepare(
            "SELECT record_id FROM record_index_state WHERE text_vec_status = 0 ORDER BY record_id DESC LIMIT ?"
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.getLong(0))
            }
        }
        result
    }

    fun nextPendingDownloadOrOcrImages(limit: Int): List<PendingImageTask> = synchronized(lock) {
        if (isClearedOnDiskLocked) return emptyList()
        val result = ArrayList<PendingImageTask>(limit)
        connection.prepare(
            """
            SELECT id, record_id, image_url, download_status, ocr_status, vec_status
            FROM image_index_state
            WHERE download_status = 0 OR (download_status = 1 AND ocr_status = 0)
            ORDER BY record_id DESC, id ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.readImageTask())
            }
        }
        result
    }

    fun nextPendingVectorImages(limit: Int): List<PendingImageTask> = synchronized(lock) {
        if (isClearedOnDiskLocked) return emptyList()
        val result = ArrayList<PendingImageTask>(limit)
        connection.prepare(
            """
            SELECT id, record_id, image_url, download_status, ocr_status, vec_status
            FROM image_index_state
            WHERE vec_status = 0 AND download_status != 2
            ORDER BY CASE WHEN download_status = 1 THEN 0 ELSE 1 END, record_id DESC, id ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.readImageTask())
            }
        }
        result
    }

    private fun SQLiteStatement.readImageTask() = PendingImageTask(
        imageId = getLong(0),
        recordId = getLong(1),
        imageUrl = getText(2),
        downloadStatus = getLong(3).toInt(),
        ocrStatus = getLong(4).toInt(),
        vecStatus = getLong(5).toInt()
    )

    fun getIndexingCounts(): IndexingCounts = synchronized(lock) {
        if (isClearedOnDiskLocked) {
            return IndexingCounts(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        }
        var pendingText = 0
        var doneText = 0
        var failedText = 0
        connection.prepare(
            "SELECT text_vec_status, COUNT(*) FROM record_index_state GROUP BY text_vec_status"
        ).use { stmt ->
            while (stmt.step()) {
                val status = stmt.getLong(0).toInt()
                val count = stmt.getLong(1).toInt()
                when (status) {
                    IndexStatus.PENDING -> pendingText = count
                    IndexStatus.DONE -> doneText = count
                    IndexStatus.FAILED -> failedText = count
                }
            }
        }

        var pendingDownload = 0
        var doneDownload = 0
        var failedDownload = 0
        var pendingOcr = 0
        var doneOcr = 0
        var pendingImageVec = 0
        var doneImageVec = 0
        var failedImageVec = 0
        connection.prepare(
            """
            SELECT
                SUM(CASE WHEN download_status = 0 THEN 1 ELSE 0 END),
                SUM(CASE WHEN download_status = 1 THEN 1 ELSE 0 END),
                SUM(CASE WHEN download_status = 2 THEN 1 ELSE 0 END),
                SUM(CASE WHEN ocr_status = 0 THEN 1 ELSE 0 END),
                SUM(CASE WHEN ocr_status = 1 THEN 1 ELSE 0 END),
                SUM(CASE WHEN vec_status = 0 THEN 1 ELSE 0 END),
                SUM(CASE WHEN vec_status = 1 THEN 1 ELSE 0 END),
                SUM(CASE WHEN vec_status = 2 THEN 1 ELSE 0 END)
            FROM image_index_state
            """.trimIndent()
        ).use { stmt ->
            if (stmt.step()) {
                pendingDownload = stmt.getIntOrZero(0)
                doneDownload = stmt.getIntOrZero(1)
                failedDownload = stmt.getIntOrZero(2)
                pendingOcr = stmt.getIntOrZero(3)
                doneOcr = stmt.getIntOrZero(4)
                pendingImageVec = stmt.getIntOrZero(5)
                doneImageVec = stmt.getIntOrZero(6)
                failedImageVec = stmt.getIntOrZero(7)
            }
        }

        IndexingCounts(
            pendingText = pendingText,
            doneText = doneText,
            failedText = failedText,
            pendingDownload = pendingDownload,
            doneDownload = doneDownload,
            failedDownload = failedDownload,
            pendingOcr = pendingOcr,
            doneOcr = doneOcr,
            pendingImageVec = pendingImageVec,
            doneImageVec = doneImageVec,
            failedImageVec = failedImageVec
        )
    }

    private fun SQLiteStatement.getIntOrZero(index: Int): Int =
        if (isNull(index)) 0 else getLong(index).toInt()

    fun searchTextExact(
        query: String,
        limit: Int = 50,
        filter: SearchFilter = SearchFilter()
    ): List<FtsHit> {
        val ftsQuery = SearchTokenizer.buildTextColumnQuery(query) ?: return emptyList()
        return synchronized(lock) {
            if (isClearedOnDiskLocked) return@synchronized emptyList()
            val hits = ArrayList<FtsHit>(limit)
            val metaClause = buildMetadataClause(filter, alias = "s")
            val sql = if (metaClause == null) {
                """
                SELECT rowid, bm25(records_fts, 3.0, 2.0, 1.0, 0.0) AS score
                FROM records_fts
                WHERE records_fts MATCH ?
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            } else {
                """
                SELECT records_fts.rowid, bm25(records_fts, 3.0, 2.0, 1.0, 0.0) AS score
                FROM records_fts
                JOIN record_index_state s ON s.record_id = records_fts.rowid
                WHERE records_fts MATCH ? AND ${metaClause.sql}
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            }
            connection.prepare(sql).use { stmt ->
                var bindIdx = 1
                stmt.bindText(bindIdx++, ftsQuery)
                if (metaClause != null) {
                    bindIdx = metaClause.bindArgs(stmt, bindIdx)
                }
                stmt.bindLong(bindIdx, limit.toLong())
                while (stmt.step()) {
                    hits.add(FtsHit(recordId = stmt.getLong(0), bm25Score = stmt.getDouble(1)))
                }
            }
            hits
        }
    }

    fun searchOcrExact(
        query: String,
        limit: Int = 50,
        filter: SearchFilter = SearchFilter()
    ): List<OcrFtsHit> {
        val ftsQuery = SearchTokenizer.buildOcrColumnQuery(query) ?: return emptyList()
        return synchronized(lock) {
            if (isClearedOnDiskLocked) return@synchronized emptyList()
            val hits = ArrayList<FtsHit>(limit)
            val metaClause = buildMetadataClause(filter, alias = "s")
            val sql = if (metaClause == null) {
                """
                SELECT rowid, bm25(records_fts, 0.0, 0.0, 0.0, 1.0) AS score
                FROM records_fts
                WHERE records_fts MATCH ?
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            } else {
                """
                SELECT records_fts.rowid, bm25(records_fts, 0.0, 0.0, 0.0, 1.0) AS score
                FROM records_fts
                JOIN record_index_state s ON s.record_id = records_fts.rowid
                WHERE records_fts MATCH ? AND ${metaClause.sql}
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            }
            connection.prepare(sql).use { stmt ->
                var bindIdx = 1
                stmt.bindText(bindIdx++, ftsQuery)
                if (metaClause != null) {
                    bindIdx = metaClause.bindArgs(stmt, bindIdx)
                }
                stmt.bindLong(bindIdx, limit.toLong())
                while (stmt.step()) {
                    hits.add(FtsHit(recordId = stmt.getLong(0), bm25Score = stmt.getDouble(1)))
                }
            }
            if (hits.isEmpty()) return@synchronized emptyList()

            val ocrByRecord = loadOcrTextsInternal(hits.map { it.recordId })
            val terms = SearchTokenizer.extractHighlightTerms(query)
            hits.map { hit ->
                val images = ocrByRecord[hit.recordId].orEmpty()
                val matched = images.filter { info ->
                    terms.any { term -> info.ocrText.contains(term, ignoreCase = true) }
                }.ifEmpty {
                    images.take(1)
                }
                OcrFtsHit(
                    recordId = hit.recordId,
                    bm25Score = hit.bm25Score,
                    matchedImages = matched.map { MatchedOcrImage(it.imageId, it.imageUrl, it.ocrText) }
                )
            }
        }
    }

    fun filterRecordIds(recordIds: List<Long>, filter: SearchFilter): Set<Long> {
        if (recordIds.isEmpty()) return emptySet()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return recordIds.toSet()
        val distinctIds = recordIds.distinct()
        return synchronized(lock) {
            val placeholders = distinctIds.joinToString(",") { "?" }
            val matched = HashSet<Long>(distinctIds.size)
            connection.prepare(
                "SELECT s.record_id FROM record_index_state s WHERE s.record_id IN ($placeholders) AND ${metaClause.sql}"
            ).use { stmt ->
                var bindIdx = 1
                for (id in distinctIds) {
                    stmt.bindLong(bindIdx++, id)
                }
                metaClause.bindArgs(stmt, bindIdx)
                while (stmt.step()) {
                    matched.add(stmt.getLong(0))
                }
            }
            matched
        }
    }

    fun getMatchingTextVectorKeys(
        filter: SearchFilter,
        maxRecords: Int = 5000,
        maxChunkKeys: Int = 25000
    ): LongArray {
        if (!filter.hasMetadataFilter) return LongArray(0)
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return LongArray(0)
        return synchronized(lock) {
            val keys = ArrayList<Long>()
            connection.prepare(
                """
                SELECT c.id
                FROM text_chunk_index_state c
                JOIN record_index_state s ON c.record_id = s.record_id
                WHERE c.vec_status = ${IndexStatus.DONE} AND ${metaClause.sql}
                ORDER BY s.capture_time DESC, c.chunk_index ASC
                LIMIT $maxChunkKeys
                """.trimIndent()
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    keys.add(VectorIndexStore.textChunkKey(stmt.getLong(0)))
                }
            }
            connection.prepare(
                """
                SELECT s.record_id
                FROM record_index_state s
                WHERE s.text_vec_status = ${IndexStatus.DONE}
                  AND ${metaClause.sql}
                  AND NOT EXISTS (
                      SELECT 1 FROM text_chunk_index_state c WHERE c.record_id = s.record_id
                  )
                ORDER BY s.capture_time DESC
                LIMIT $maxRecords
                """.trimIndent()
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    keys.add(VectorIndexStore.textKey(stmt.getLong(0)))
                }
            }
            keys.toLongArray()
        }
    }

    fun getTextChunkInfoByIds(chunkIds: List<Long>): Map<Long, TextChunkInfo> {
        if (chunkIds.isEmpty()) return emptyMap()
        return synchronized(lock) {
            val distinct = chunkIds.distinct()
            val placeholders = distinct.joinToString(",") { "?" }
            val result = LinkedHashMap<Long, TextChunkInfo>(distinct.size)
            connection.prepare(
                """
                SELECT id, record_id, chunk_index, char_start, char_end
                FROM text_chunk_index_state
                WHERE id IN ($placeholders)
                """.trimIndent()
            ).use { stmt ->
                distinct.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                while (stmt.step()) {
                    val info = TextChunkInfo(
                        chunkId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        chunkIndex = stmt.getLong(2).toInt(),
                        charStart = stmt.getLong(3).toInt(),
                        charEnd = stmt.getLong(4).toInt()
                    )
                    result[info.chunkId] = info
                }
            }
            result
        }
    }

    fun getMatchingRecordIds(filter: SearchFilter, limit: Int = 5000): List<Long> {
        if (!filter.hasMetadataFilter) return emptyList()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return emptyList()
        return synchronized(lock) {
            val result = ArrayList<Long>()
            connection.prepare(
                "SELECT s.record_id FROM record_index_state s WHERE s.text_vec_status = ${IndexStatus.DONE} AND ${metaClause.sql} ORDER BY s.capture_time DESC LIMIT $limit"
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    result.add(stmt.getLong(0))
                }
            }
            result
        }
    }

    fun getMatchingImageIds(filter: SearchFilter, limit: Int = 5000): List<Long> {
        if (!filter.hasMetadataFilter) return emptyList()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return emptyList()
        return synchronized(lock) {
            val result = ArrayList<Long>()
            connection.prepare(
                "SELECT i.id FROM image_index_state i JOIN record_index_state s ON i.record_id = s.record_id WHERE i.vec_status = ${IndexStatus.DONE} AND ${metaClause.sql} ORDER BY s.capture_time DESC LIMIT $limit"
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    result.add(stmt.getLong(0))
                }
            }
            result
        }
    }

    private class MetadataSqlClause(
        val sql: String,
        val bindArgs: (SQLiteStatement, Int) -> Int
    )

    private fun buildMetadataClause(filter: SearchFilter, alias: String): MetadataSqlClause? {
        if (!filter.hasMetadataFilter) return null
        val conditions = ArrayList<String>(4)
        val binders = ArrayList<(SQLiteStatement, Int) -> Int>()

        filter.startMillis?.let { start ->
            conditions.add("$alias.capture_time >= ?")
            binders.add { stmt, idx -> stmt.bindLong(idx, start); idx + 1 }
        }
        filter.endMillis?.let { end ->
            conditions.add("$alias.capture_time <= ?")
            binders.add { stmt, idx -> stmt.bindLong(idx, end); idx + 1 }
        }
        if (filter.platforms.isNotEmpty()) {
            val placeholders = filter.platforms.joinToString(",") { "?" }
            conditions.add("$alias.platform IN ($placeholders)")
            val platformList = filter.platforms.toList()
            binders.add { stmt, startIdx ->
                var idx = startIdx
                for (platform in platformList) stmt.bindText(idx++, platform)
                idx
            }
        }
        if (filter.onlyPrimary && filter.scopedTypes.isEmpty()) {
            conditions.add("0")
        } else if (filter.scopedTypes.isNotEmpty()) {
            val pairs = filter.scopedTypes.mapNotNull { key ->
                if (':' !in key) null else key.substringBefore(':') to key.substringAfter(':')
            }
            if (pairs.isNotEmpty()) {
                val orExpr = pairs.joinToString(" OR ") { "($alias.platform = ? AND $alias.record_type = ?)" }
                conditions.add("($orExpr)")
                binders.add { stmt, startIdx ->
                    var idx = startIdx
                    for ((plat, type) in pairs) {
                        stmt.bindText(idx++, plat)
                        stmt.bindText(idx++, type)
                    }
                    idx
                }
            }
        }
        if (filter.author.isNotBlank()) {
            val author = filter.author.trim()
            conditions.add("(instr(lower($alias.author_name), lower(?)) > 0 OR lower($alias.author_id) = lower(?))")
            binders.add { stmt, start ->
                stmt.bindText(start, author)
                stmt.bindText(start + 1, author)
                start + 2
            }
        }
        if (filter.onlyWithImages) {
            conditions.add("coalesce($alias.has_images, EXISTS (SELECT 1 FROM image_index_state img WHERE img.record_id = $alias.record_id)) = 1")
        }
        if (conditions.isEmpty()) return null
        val joined = conditions.joinToString(" AND ")
        return MetadataSqlClause(joined) { stmt, startIdx ->
            var idx = startIdx
            for (binder in binders) {
                idx = binder(stmt, idx)
            }
            idx
        }
    }

    fun getImageInfoByIds(imageIds: List<Long>): Map<Long, IndexedImageInfo> {
        if (imageIds.isEmpty()) return emptyMap()
        return synchronized(lock) {
            val placeholders = imageIds.joinToString(",") { "?" }
            val result = LinkedHashMap<Long, IndexedImageInfo>(imageIds.size)
            connection.prepare(
                "SELECT id, record_id, image_url, ocr_text FROM image_index_state WHERE id IN ($placeholders)"
            ).use { stmt ->
                imageIds.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                while (stmt.step()) {
                    val info = IndexedImageInfo(
                        imageId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        imageUrl = stmt.getText(2),
                        ocrText = stmt.getText(3)
                    )
                    result[info.imageId] = info
                }
            }
            result
        }
    }

    fun resetFailedToPending() = synchronized(lock) {
        inTx {
            connection.exec("UPDATE record_index_state SET text_vec_status = 0 WHERE text_vec_status = 2;")
            connection.exec("UPDATE text_chunk_index_state SET vec_status = 0 WHERE vec_status = 2;")
            connection.exec("UPDATE image_index_state SET download_status = 0 WHERE download_status = 2;")
            connection.exec("UPDATE image_index_state SET ocr_status = 0 WHERE ocr_status = 2;")
            connection.exec("UPDATE image_index_state SET vec_status = 0 WHERE vec_status = 2;")
        }
    }

    /**
     * Batch-deletes all FTS5 rows and index state entries belonging to [recordIds].
     * Returns all stale vector keys (legacy text, text chunks, and images) so the caller can evict them from VectorIndexStore.
     */
    fun removeRecords(
        recordIds: Collection<Long>,
        reclaimSpace: Boolean = false
    ): List<Long> = removeRecordsReturningOutcome(recordIds, reclaimSpace = reclaimSpace).staleVectorKeys

    internal fun removeRecordsReturningOutcome(
        recordIds: Collection<Long>,
        reclaimSpace: Boolean = false
    ): RemoveRecordsOutcome {
        val distinctIds = recordIds.asSequence().filter { it > 0L }.distinct().toList()
        if (distinctIds.isEmpty()) return RemoveRecordsOutcome(emptyList(), deletedAny = false)

        val staleVectorKeys = ArrayList<Long>()
        var anyDeleted = false
        synchronized(lock) {
            inTx {
                for (batch in distinctIds.chunked(DELETE_BATCH_SIZE)) {
                    val placeholders = batch.joinToString(",") { "?" }

                    connection.prepare(
                        "SELECT record_id FROM record_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        while (stmt.step()) {
                            staleVectorKeys.add(VectorIndexStore.textKey(stmt.getLong(0)))
                            anyDeleted = true
                        }
                    }

                    connection.prepare(
                        "SELECT id FROM text_chunk_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        while (stmt.step()) {
                            staleVectorKeys.add(VectorIndexStore.textChunkKey(stmt.getLong(0)))
                            anyDeleted = true
                        }
                    }

                    connection.prepare(
                        "SELECT id FROM image_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        while (stmt.step()) {
                            staleVectorKeys.add(VectorIndexStore.imageKey(stmt.getLong(0)))
                            anyDeleted = true
                        }
                    }

                    if (!anyDeleted) {
                        connection.prepare(
                            "SELECT rowid FROM records_fts WHERE rowid IN ($placeholders) LIMIT 1"
                        ).use { stmt ->
                            batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                            if (stmt.step()) {
                                anyDeleted = true
                            }
                        }
                    }

                    connection.prepare(
                        "DELETE FROM records_fts WHERE rowid IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        stmt.step()
                    }
                    connection.prepare(
                        "DELETE FROM text_chunk_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        stmt.step()
                    }
                    connection.prepare(
                        "DELETE FROM image_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        stmt.step()
                    }
                    connection.prepare(
                        "DELETE FROM record_index_state WHERE record_id IN ($placeholders)"
                    ).use { stmt ->
                        batch.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                        stmt.step()
                    }
                }
            }

            if (reclaimSpace && anyDeleted) {
                reclaimSpaceInternal()
            }
        }
        return RemoveRecordsOutcome(staleVectorKeys = staleVectorKeys, deletedAny = anyDeleted)
    }

    fun reclaimSpace() {
        synchronized(lock) {
            reclaimSpaceInternal()
        }
    }

    private fun reclaimSpaceInternal() {
        runCatching {
            connection.exec("INSERT INTO records_fts(records_fts) VALUES('optimize');")
            if (!isInMemory) {
                connection.exec("VACUUM;")
                connection.exec("PRAGMA wal_checkpoint(TRUNCATE);")
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            if (isClearedOnDiskLocked) return
            inTx {
                connection.exec("DELETE FROM records_fts;")
                connection.exec("DELETE FROM record_index_state;")
                connection.exec("DELETE FROM text_chunk_index_state;")
                connection.exec("DELETE FROM image_index_state;")
                setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
            }
        }
    }

    /**
     * Safely checkpoints WAL, closes the live SQLite connection while holding [lock], and deletes
     * the database plus `-wal`/`-shm` files on disk so no open handle is ever unlinked concurrently.
     * Subsequent write operations lazily reopen and recreate schema on demand.
     */
    fun clearAndDeleteFiles() {
        synchronized(lock) {
            val active = _connection
            if (active != null) {
                if (!isInMemory) {
                    runCatching { active.exec("PRAGMA wal_checkpoint(TRUNCATE);") }
                }
                runCatching { active.close() }
                _connection = null
            }
            if (!isInMemory) {
                val dbFile = File(dbPath)
                runCatching { if (dbFile.exists()) dbFile.delete() }
                runCatching { File("${dbFile.absolutePath}-wal").let { if (it.exists()) it.delete() } }
                runCatching { File("${dbFile.absolutePath}-shm").let { if (it.exists()) it.delete() } }
            } else {
                ensureConnectionLocked()
            }
        }
    }

    /**
     * Resets only vector indexing state columns to PENDING while preserving all FTS5 text & OCR rows.
     * Used when the user clears only the local vector index without touching local FTS offline search.
     */
    fun resetVectorStatusesOnly(now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (isClearedOnDiskLocked) return
            inTx {
                connection.prepare("UPDATE record_index_state SET text_vec_status = 0, updated_at = ?").use {
                    it.bindLong(1, now)
                    it.step()
                }
                connection.prepare("UPDATE text_chunk_index_state SET vec_status = 0, updated_at = ?").use {
                    it.bindLong(1, now)
                    it.step()
                }
                connection.prepare("UPDATE image_index_state SET vec_status = 0, updated_at = ?").use {
                    it.bindLong(1, now)
                    it.step()
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            val active = _connection ?: return
            _connection = null
            runCatching { active.close() }
        }
    }

    private fun refreshFtsOcrColumn(recordId: Long) {
        var titleTokens = ""
        var authorTokens = ""
        var bodyTokens = ""
        var found = false
        connection.prepare(
            "SELECT title_tokens, author_tokens, body_tokens FROM records_fts WHERE rowid = ?"
        ).use { stmt ->
            stmt.bindLong(1, recordId)
            if (stmt.step()) {
                found = true
                titleTokens = stmt.getText(0)
                authorTokens = stmt.getText(1)
                bodyTokens = stmt.getText(2)
            }
        }
        if (!found) return
        val ocrTokens = loadAggregatedOcrTokens(recordId)
        replaceFtsRow(recordId, titleTokens, authorTokens, bodyTokens, ocrTokens)
    }

    private fun replaceFtsRow(
        recordId: Long,
        titleTokens: String,
        authorTokens: String,
        bodyTokens: String,
        ocrTokens: String
    ) {
        connection.prepare("DELETE FROM records_fts WHERE rowid = ?").use { stmt ->
            stmt.bindLong(1, recordId)
            stmt.step()
        }
        connection.prepare(
            """
            INSERT INTO records_fts(rowid, title_tokens, author_tokens, body_tokens, ocr_tokens)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, recordId)
            stmt.bindText(2, titleTokens)
            stmt.bindText(3, authorTokens)
            stmt.bindText(4, bodyTokens)
            stmt.bindText(5, ocrTokens)
            stmt.step()
        }
    }

    private fun loadAggregatedOcrTokens(recordId: Long): String {
        val parts = ArrayList<String>()
        connection.prepare(
            "SELECT ocr_text FROM image_index_state WHERE record_id = ? AND ocr_text != ''"
        ).use { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                val text = stmt.getText(0)
                if (text.isNotBlank()) parts.add(text)
            }
        }
        if (parts.isEmpty()) return ""
        return SearchTokenizer.tokenizeForIndex(parts.joinToString("\n"))
    }

    private fun loadOcrTextsInternal(recordIds: List<Long>): Map<Long, List<IndexedImageInfo>> {
        if (recordIds.isEmpty()) return emptyMap()
        val placeholders = recordIds.joinToString(",") { "?" }
        val result = LinkedHashMap<Long, MutableList<IndexedImageInfo>>()
        connection.prepare(
            """
            SELECT id, record_id, image_url, ocr_text
            FROM image_index_state
            WHERE record_id IN ($placeholders) AND ocr_text != ''
            """.trimIndent()
        ).use { stmt ->
            recordIds.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
            while (stmt.step()) {
                val info = IndexedImageInfo(
                    imageId = stmt.getLong(0),
                    recordId = stmt.getLong(1),
                    imageUrl = stmt.getText(2),
                    ocrText = stmt.getText(3)
                )
                result.getOrPut(info.recordId) { ArrayList() }.add(info)
            }
        }
        return result
    }

    private fun querySingleText(sql: String, arg: Long): String? =
        connection.prepare(sql).use { stmt ->
            stmt.bindLong(1, arg)
            if (stmt.step()) stmt.getText(0) else null
        }

    private inline fun <R> inTx(block: () -> R): R {
        connection.exec("BEGIN IMMEDIATE;")
        try {
            val result = block()
            connection.exec("COMMIT;")
            return result
        } catch (t: Throwable) {
            runCatching { connection.exec("ROLLBACK;") }
            throw t
        }
    }

    private fun SQLiteConnection.exec(sql: String) {
        prepare(sql).use { it.step() }
    }

    private inline fun <R> SQLiteStatement.use(block: (SQLiteStatement) -> R): R {
        try {
            return block(this)
        } finally {
            close()
        }
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }

    companion object {
        private const val DELETE_BATCH_SIZE = 400
        private const val META_TEXT_CHUNK_MIGRATION = "text_chunk_migration_v1"
        private const val META_DONE = "done"
    }
}
