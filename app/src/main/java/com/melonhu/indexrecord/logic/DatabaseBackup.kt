package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.PendingRecordSnapshot
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.RedditPendingRecord
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.decodeSnapshotRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.legacySnapshotKey
import com.melonhu.indexrecord.data.model.recordSnapshot
import com.melonhu.indexrecord.logic.export.BackupArchiveFormat
import com.melonhu.indexrecord.logic.export.BackupManifest
import com.melonhu.indexrecord.logic.export.ExportRawData
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.logic.export.ExportSource
import com.melonhu.indexrecord.logic.export.IncrementalArchiveWriter
import com.melonhu.indexrecord.parser.zhihu.ZhihuQuestionParser
import com.melonhu.indexrecord.parser.zhihu.ZhihuRelations
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal const val BACKUP_FORMAT = BackupArchiveFormat.ARCHIVE_FORMAT
internal const val BACKUP_VERSION = BackupArchiveFormat.ARCHIVE_VERSION

private const val IMPORT_CHUNK_SIZE = 500
private const val STREAM_BUFFER_BYTES = 64 * 1024

internal enum class BackupErrorReason {
    INVALID_ARCHIVE,
    UNSUPPORTED_VERSION,
    CORRUPT_DATA
}

internal class BackupException(
    val reason: BackupErrorReason,
    message: String,
    cause: Throwable? = null
) : IllegalArgumentException(message, cause)

internal data class DatabaseOverview(
    val recordCount: Long,
    val snapshotCount: Long,
    val rawDataCount: Long,
    val fileBytes: Long? = null
)

internal data class DatabaseExportResult(
    val recordCount: Long,
    val snapshotCount: Long,
    val rawDataCount: Long
)

internal data class DatabaseClearResult(
    val recordCount: Long,
    val snapshotCount: Long,
    val rawDataCount: Long
)

internal data class DatabaseImportResult(
    val recordsInserted: Int,
    val recordsMerged: Int,
    val recordsSkipped: Int,
    val snapshotsInserted: Int,
    val snapshotsSkipped: Int,
    val rawDataInserted: Int,
    val rawDataSkipped: Int
)

internal interface DatabaseBackupStorage {
    val repository: RecordRepository
    val history: RecordSnapshotStorage
    fun <T> readTx(block: () -> T): T
    fun <T> writeTx(block: () -> T): T
    fun countRecords(): Long
    fun countSnapshots(): Long
    fun countRawData(): Long
    fun streamRecords(consumer: (UniversalRecord) -> Unit)
    fun streamSnapshots(consumer: (RecordSnapshot) -> Unit)
    fun streamRawData(consumer: (RawData) -> Unit)
    fun hasMatchingRawData(raw: RawData): Boolean
    fun insertRawData(raw: RawData)
    fun clearAll()

    fun putRecords(records: List<UniversalRecord>) {
        for (record in records) repository.put(record)
    }

    fun findSnapshotsByKeys(keys: List<String>): Map<String, RecordSnapshot> {
        if (keys.isEmpty()) return emptyMap()
        val result = HashMap<String, RecordSnapshot>(keys.size)
        for (key in keys) {
            if (key !in result) {
                history.findByKey(key)?.let { result[key] = it }
            }
        }
        return result
    }

    fun findSnapshotIdentities(identities: List<RecordIdentity>): Set<RecordIdentity> {
        if (identities.isEmpty()) return emptySet()
        return identities.filterTo(HashSet()) { history.hasIdentity(it) }
    }

    fun appendSnapshots(snapshots: List<RecordSnapshot>) {
        for (snapshot in snapshots) history.append(snapshot)
    }

    fun insertRawDataBatch(items: List<RawData>) {
        for (item in items) insertRawData(item)
    }

    fun findDoubanInterests(): List<UniversalRecord>? = null

    fun findTwitterComments(): List<UniversalRecord>? = null
}

internal class ObjectBoxBackupStorage(
    private val store: BoxStore = ObjectBox.store
) : DatabaseBackupStorage {
    private val recordBox = store.boxFor(UniversalRecord::class.java)
    private val snapshotBox = store.boxFor(RecordSnapshot::class.java)
    private val rawBox = store.boxFor(RawData::class.java)
    private val pendingSnapshotBox = store.boxFor(PendingRecordSnapshot::class.java)
    private val redditPendingBox = store.boxFor(RedditPendingRecord::class.java)

    private val objectBoxRepository = ObjectBoxRecordRepository(recordBox)
    override val repository: RecordRepository = objectBoxRepository
    override val history: RecordSnapshotStorage = objectBoxRepository.history

    override fun <T> readTx(block: () -> T): T = store.callInReadTx(Callable { block() })

    override fun <T> writeTx(block: () -> T): T = store.callInTx(Callable { block() })

    override fun countRecords(): Long = recordBox.count()

    override fun countSnapshots(): Long = snapshotBox.count()

    override fun countRawData(): Long = rawBox.count()

    override fun streamRecords(consumer: (UniversalRecord) -> Unit) =
        recordBox.streamById(UniversalRecord_.id, { it.id }, consumer)

    override fun streamSnapshots(consumer: (RecordSnapshot) -> Unit) =
        snapshotBox.streamById(RecordSnapshot_.id, { it.id }, consumer)

    override fun streamRawData(consumer: (RawData) -> Unit) =
        rawBox.streamById(RawData_.id, { it.id }, consumer)

    override fun putRecords(records: List<UniversalRecord>) {
        objectBoxRepository.putRawBatch(records)
    }

    override fun findSnapshotsByKeys(keys: List<String>): Map<String, RecordSnapshot> {
        if (keys.isEmpty()) return emptyMap()
        val unique = keys.distinct()
        val query = snapshotBox.query()
            .`in`(RecordSnapshot_.key, unique.toTypedArray(), CASE_SENSITIVE)
            .build()
        return try {
            query.find().associateBy { it.key }
        } finally {
            query.close()
        }
    }

    override fun findSnapshotIdentities(identities: List<RecordIdentity>): Set<RecordIdentity> {
        if (identities.isEmpty()) return emptySet()
        val wanted = identities.toHashSet()
        val contentIds = wanted.map { it.contentId }.distinct()
        val query = snapshotBox.query()
            .`in`(RecordSnapshot_.identityId, contentIds.toTypedArray(), CASE_SENSITIVE)
            .build()
        return try {
            val found = HashSet<RecordIdentity>()
            for (snapshot in query.find()) {
                val id = RecordIdentity(snapshot.platform, snapshot.identityId)
                if (id in wanted) found.add(id)
            }
            found
        } finally {
            query.close()
        }
    }

    override fun appendSnapshots(snapshots: List<RecordSnapshot>) {
        if (snapshots.isEmpty()) return
        snapshotBox.put(snapshots)
        objectBoxRepository.collectImportedSnapshots(snapshots)
    }

    override fun insertRawDataBatch(items: List<RawData>) {
        if (items.isEmpty()) return
        rawBox.put(items.map { it.copy(id = 0L) })
    }

    override fun findDoubanInterests(): List<UniversalRecord> {
        val query = recordBox.query()
            .equal(UniversalRecord_.platform, "douban", CASE_SENSITIVE)
            .equal(UniversalRecord_.recordType, "interest", CASE_SENSITIVE)
            .build()
        return try {
            query.find()
        } finally {
            query.close()
        }
    }

    override fun findTwitterComments(): List<UniversalRecord> {
        val query = recordBox.query()
            .equal(UniversalRecord_.platform, "twitter", CASE_SENSITIVE)
            .equal(UniversalRecord_.recordType, "comment", CASE_SENSITIVE)
            .build()
        return try {
            query.find()
        } finally {
            query.close()
        }
    }

    override fun hasMatchingRawData(raw: RawData): Boolean {
        val query = rawBox.query()
            .equal(RawData_.timestamp, raw.timestamp)
            .equal(RawData_.hostApp, raw.hostApp, CASE_SENSITIVE)
            .equal(RawData_.url, raw.url, CASE_SENSITIVE)
            .build()
        return try {
            query.find().any { it.json == raw.json }
        } finally {
            query.close()
        }
    }

    override fun insertRawData(raw: RawData) {
        rawBox.put(raw.copy(id = 0L))
    }

    override fun clearAll() {
        recordBox.removeAll()
        snapshotBox.removeAll()
        rawBox.removeAll()
        pendingSnapshotBox.removeAll()
        redditPendingBox.removeAll()
    }
}

internal class DatabaseBackupManager(
    private val storage: DatabaseBackupStorage = ObjectBoxBackupStorage()
) {
    fun overview(): DatabaseOverview = storage.readTx {
        DatabaseOverview(
            recordCount = storage.countRecords(),
            snapshotCount = storage.countSnapshots(),
            rawDataCount = storage.countRawData()
        )
    }

    fun clearDatabase(): DatabaseClearResult = storage.writeTx {
        val cleared = DatabaseClearResult(
            recordCount = storage.countRecords(),
            snapshotCount = storage.countSnapshots(),
            rawDataCount = storage.countRawData()
        )
        storage.clearAll()
        cleared
    }.also {
        if (storage is ObjectBoxBackupStorage) {
            RecordStorageEvents.notifyDatabaseCleared()
        }
    }

    fun exportZip(
        outputStream: OutputStream,
        includeRawData: Boolean,
        appVersionName: String,
        appVersionCode: Int,
        now: Long = System.currentTimeMillis(),
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): DatabaseExportResult {
        val result = IncrementalArchiveWriter(storage.asExportSource()).write(
            outputStream = outputStream,
            base = null,
            includeRawData = includeRawData,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            now = now,
            onProgress = onProgress
        )
        return DatabaseExportResult(
            recordCount = result.recordsWritten.toLong(),
            snapshotCount = result.snapshotsWritten.toLong(),
            rawDataCount = result.rawDataWritten.toLong()
        )
    }

    fun importZip(
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> },
        openInputStream: () -> InputStream
    ): DatabaseImportResult {
        val manifest = validateArchive(openInputStream)
        return executeImport(manifest, onProgress) { session ->
            openInputStream().use { input ->
                ZipInputStream(BufferedInputStream(input, STREAM_BUFFER_BYTES)).use { zip ->
                    val reader = BufferedReader(InputStreamReader(zip, Charsets.UTF_8), STREAM_BUFFER_BYTES)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        try {
                            if (BackupArchiveFormat.isDataEntry(entry.name)) {
                                session.importEntry(entry.name, reader)
                            }
                        } catch (e: BackupException) {
                            throw e
                        } catch (e: Exception) {
                            throw BackupException(
                                BackupErrorReason.CORRUPT_DATA,
                                "Failed to parse ${entry.name}: ${e.message}",
                                e
                            )
                        } finally {
                            zip.closeEntry()
                        }
                    }
                }
            }
        }
    }

    fun importZipFile(
        file: File,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): DatabaseImportResult {
        val zip = try {
            ZipFile(file)
        } catch (e: ZipException) {
            throw BackupException(BackupErrorReason.INVALID_ARCHIVE, "Invalid backup archive", e)
        } catch (e: Exception) {
            throw BackupException(BackupErrorReason.INVALID_ARCHIVE, "Unable to open backup archive", e)
        }

        return zip.use { archive ->
            val manifestEntry = archive.getEntry(BackupArchiveFormat.ENTRY_MANIFEST)
            val hasDataEntry = archive.getEntry(BackupArchiveFormat.ENTRY_RECORDS) != null ||
                archive.getEntry(BackupArchiveFormat.ENTRY_SNAPSHOTS) != null ||
                archive.getEntry(BackupArchiveFormat.ENTRY_RAW_DATA) != null
            if (manifestEntry == null || !hasDataEntry) {
                throw BackupException(
                    BackupErrorReason.INVALID_ARCHIVE,
                    "Missing backup manifest or data entries"
                )
            }
            val manifestText = archive.getInputStream(manifestEntry).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
            }
            val manifest = validateManifest(manifestText)

            executeImport(manifest, onProgress) { session ->
                val orderedEntries = listOf(
                    BackupArchiveFormat.ENTRY_RECORDS,
                    BackupArchiveFormat.ENTRY_SNAPSHOTS,
                    BackupArchiveFormat.ENTRY_RAW_DATA
                )
                for (entryName in orderedEntries) {
                    val entry = archive.getEntry(entryName) ?: continue
                    try {
                        archive.getInputStream(entry).use { rawStream ->
                            val reader = BufferedReader(
                                InputStreamReader(BufferedInputStream(rawStream, STREAM_BUFFER_BYTES), Charsets.UTF_8),
                                STREAM_BUFFER_BYTES
                            )
                            session.importEntry(entryName, reader)
                        }
                    } catch (e: BackupException) {
                        throw e
                    } catch (e: Exception) {
                        throw BackupException(
                            BackupErrorReason.CORRUPT_DATA,
                            "Failed to parse $entryName: ${e.message}",
                            e
                        )
                    }
                }
            }
        }
    }

    private fun executeImport(
        manifest: BackupManifest,
        onProgress: (processed: Int, total: Int) -> Unit,
        runEntries: (ImportSession) -> Unit
    ): DatabaseImportResult {
        val total = (manifest.recordsCount + manifest.snapshotsCount + manifest.rawDataCount)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        onProgress(0, total)

        return storage.writeTx {
            val session = ImportSession(storage, total) { processed, totalItems ->
                onProgress(processed, totalItems)
            }
            runEntries(session)
            session.finish(onProgress)
        }.also {
            val repo = storage.repository
            if (repo is ObjectBoxRecordRepository) {
                RecordStorageEvents.notifyRecordsPersisted(repo.drainPersisted(), repo.drainSnapshotIds())
            }
        }
    }

    private fun validateArchive(openInputStream: () -> InputStream): BackupManifest {
        var manifest: BackupManifest? = null
        var hasDataEntry = false
        openInputStream().use { input ->
            ZipInputStream(BufferedInputStream(input, STREAM_BUFFER_BYTES)).use { zip ->
                val reader = BufferedReader(InputStreamReader(zip, Charsets.UTF_8), STREAM_BUFFER_BYTES)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    try {
                        when {
                            entry.name == BackupArchiveFormat.ENTRY_MANIFEST -> {
                                manifest = validateManifest(reader.readText())
                            }
                            BackupArchiveFormat.isDataEntry(entry.name) -> hasDataEntry = true
                        }
                    } finally {
                        zip.closeEntry()
                    }
                }
            }
        }
        val resolvedManifest = manifest
        if (resolvedManifest == null || !hasDataEntry) {
            throw BackupException(BackupErrorReason.INVALID_ARCHIVE, "Missing backup manifest or data entries")
        }
        return resolvedManifest
    }

    private fun validateManifest(text: String): BackupManifest {
        val manifest = try {
            BackupArchiveFormat.parseManifest(text)
        } catch (e: Exception) {
            throw BackupException(BackupErrorReason.INVALID_ARCHIVE, "Invalid backup manifest JSON", e)
        }
        if (manifest.format != BackupArchiveFormat.ARCHIVE_FORMAT) {
            throw BackupException(BackupErrorReason.INVALID_ARCHIVE, "Unsupported backup format")
        }
        if (manifest.version != BackupArchiveFormat.ARCHIVE_VERSION) {
            throw BackupException(
                BackupErrorReason.UNSUPPORTED_VERSION,
                "Unsupported backup version: ${manifest.version}"
            )
        }
        return manifest
    }

    private fun DatabaseBackupStorage.asExportSource(): ExportSource = object : ExportSource {
        override fun <T> readTx(block: () -> T): T = this@asExportSource.readTx(block)
        override fun forEachRecord(consumer: (ExportRecord) -> Unit) =
            streamRecords { consumer(it.toExportRecord()) }
        override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) =
            streamSnapshots { consumer(it.toExportSnapshot()) }
        override fun forEachRawData(consumer: (ExportRawData) -> Unit) =
            streamRawData { consumer(it.toExportRawData()) }
        override fun countRecords(): Long = this@asExportSource.countRecords()
        override fun countSnapshots(): Long = this@asExportSource.countSnapshots()
        override fun countRawData(): Long = this@asExportSource.countRawData()
    }
}

private data class RawDataBucketKey(
    val timestamp: Long,
    val hostAppHash: Int,
    val urlHash: Int,
    val jsonHash: Int
)

private class ImportSession(
    private val storage: DatabaseBackupStorage,
    private val expectedTotal: Int,
    private val onProgress: (Int, Int) -> Unit
) {
    private var recordsInserted = 0
    private var recordsMerged = 0
    private var recordsSkipped = 0
    private var snapshotsInserted = 0
    private var snapshotsSkipped = 0
    private var rawDataInserted = 0
    private var rawDataSkipped = 0
    private var processed = 0

    private val newlyInsertedIdentities = HashSet<RecordIdentity>()
    private val knownSnapshotIdentities = HashSet<RecordIdentity>()

    private var unboundZhihuAnswersCache: LinkedHashMap<String, UniversalRecord>? = null
    private var doubanInterestsByParent: HashMap<String, MutableSet<String>>? = null
    private var twitterCommentsByParent: HashMap<String, MutableSet<String>>? = null

    private var existingRawBuckets: HashSet<RawDataBucketKey>? = null

    fun importEntry(entryName: String, reader: BufferedReader) {
        when (entryName) {
            BackupArchiveFormat.ENTRY_RECORDS -> importRecords(reader)
            BackupArchiveFormat.ENTRY_SNAPSHOTS -> importSnapshots(reader)
            BackupArchiveFormat.ENTRY_RAW_DATA -> importRawData(reader)
        }
    }

    fun finish(onProgress: (Int, Int) -> Unit): DatabaseImportResult {
        onProgress(processed, maxOf(expectedTotal, processed))
        return DatabaseImportResult(
            recordsInserted = recordsInserted,
            recordsMerged = recordsMerged,
            recordsSkipped = recordsSkipped,
            snapshotsInserted = snapshotsInserted,
            snapshotsSkipped = snapshotsSkipped,
            rawDataInserted = rawDataInserted,
            rawDataSkipped = rawDataSkipped
        )
    }

    private fun importRecords(reader: BufferedReader) {
        val chunk = ArrayList<UniversalRecord>(IMPORT_CHUNK_SIZE)
        forEachJsonLine(reader) { line ->
            chunk.add(decodeValidatedRecord(line))
            if (chunk.size >= IMPORT_CHUNK_SIZE) {
                processRecordChunk(chunk)
                chunk.clear()
            }
        }
        if (chunk.isNotEmpty()) {
            processRecordChunk(chunk)
            chunk.clear()
        }
    }

    private fun processRecordChunk(chunk: List<UniversalRecord>) {
        val prefetchIds = LinkedHashSet<String>(chunk.size * 2)
        val chunkIdentities = LinkedHashSet<RecordIdentity>(chunk.size)
        for (record in chunk) {
            val identity = record.identity
            chunkIdentities.add(identity)
            prefetchIds.addAll(identity.storageIds())
            collectRelatedPrefetchIds(record, prefetchIds)
        }

        val chunkCache = HashMap<String, UniversalRecord?>(prefetchIds.size * 2)
        val preChunkOriginals = HashMap<String, UniversalRecord>(chunk.size)
        for (id in prefetchIds) {
            chunkCache[id] = null
        }
        for (found in storage.repository.findIds(prefetchIds.toList())) {
            chunkCache[found.platformId] = found
            preChunkOriginals[found.platformId] = found.copy()
        }

        val unknownIdentities = chunkIdentities.filter { it !in knownSnapshotIdentities }
        if (unknownIdentities.isNotEmpty()) {
            knownSnapshotIdentities.addAll(storage.findSnapshotIdentities(unknownIdentities))
        }

        val dirtyPuts = LinkedHashMap<String, UniversalRecord>()
        val chunkRepo = ChunkRecordRepository(chunkCache, preChunkOriginals, dirtyPuts)
        val persistence = RecordPersistence(chunkRepo)

        for (record in chunk) {
            val hadIdentityBefore = record.identity.storageIds().any { id ->
                chunkCache[id]?.identity == record.identity
            }
            when (persistence.mergeImportedRecord(record)) {
                ImportRecordOutcome.INSERTED -> {
                    if (!hadIdentityBefore) newlyInsertedIdentities.add(record.identity)
                    recordsInserted++
                }
                ImportRecordOutcome.MERGED -> recordsMerged++
                ImportRecordOutcome.UNCHANGED -> recordsSkipped++
            }
            processed++
            onProgress(processed, maxOf(expectedTotal, processed))
        }

        if (dirtyPuts.isNotEmpty()) {
            val legacySnapshots = collectLegacySnapshotsForDirty(dirtyPuts.values, preChunkOriginals, chunkRepo)
            if (legacySnapshots.isNotEmpty()) {
                storage.appendSnapshots(legacySnapshots)
            }
            storage.putRecords(dirtyPuts.values.toList())
        }
    }

    private fun collectRelatedPrefetchIds(record: UniversalRecord, out: MutableSet<String>) {
        when (record.platform) {
            "zhihu" -> when (record.recordType) {
                "answer" -> if (record.parentId.isBlank()) {
                    val qid = runCatching {
                        JsonParser.parseString(record.extraMetadata).asJsonObject.get("question_id")?.asString
                    }.getOrNull()
                    if (!qid.isNullOrBlank()) out.add("zhihu_question_$qid")
                }
                "question" -> {
                    val answerIds = runCatching {
                        ZhihuRelations.extractAnswerIdsFromQuestionExtra(record.extraMetadata)
                    }.getOrDefault(emptyList())
                    for (id in answerIds) out.add("zhihu_answer_$id")
                }
            }
            "twitter" -> if (record.recordType == "comment" && record.parentId.isNotBlank()) {
                out.add(record.parentId)
                when {
                    record.parentId.startsWith("twitter_comment_") -> {
                        val suffix = record.parentId.removePrefix("twitter_comment_")
                        if (suffix.isNotBlank()) out.add("twitter_tweet_$suffix")
                    }
                    record.parentId.startsWith("twitter_tweet_") -> {
                        val suffix = record.parentId.removePrefix("twitter_tweet_")
                        if (suffix.isNotBlank()) out.add("twitter_comment_$suffix")
                    }
                }
            }
            "douban" -> if (record.recordType == "interest") {
                runCatching {
                    val meta = JsonParser.parseString(record.extraMetadata).asJsonObject
                    val subjectId = meta.get("subject_id")?.asString.orEmpty()
                    val subjectType = meta.get("subject_type")?.asString.orEmpty()
                    if (subjectId.isNotBlank() && subjectType.isNotBlank()) {
                        out.add("douban_${subjectType}_$subjectId")
                    }
                }
            }
        }
    }

    private fun collectLegacySnapshotsForDirty(
        dirtyRecords: Collection<UniversalRecord>,
        preChunkOriginals: Map<String, UniversalRecord>,
        chunkRepo: ChunkRecordRepository
    ): List<RecordSnapshot> {
        val candidates = ArrayList<Pair<RecordIdentity, RecordSnapshot>>()
        val seenKeys = HashSet<String>()
        val checkedIdentities = HashSet<RecordIdentity>()
        for (dirty in dirtyRecords) {
            val identity = dirty.identity
            if (identity in knownSnapshotIdentities || !checkedIdentities.add(identity)) continue
            for (storageId in identity.storageIds()) {
                val old = preChunkOriginals[storageId] ?: chunkRepo.findPreChunk(storageId) ?: continue
                if (old.identity != identity || ZhihuQuestionParser.isAuxiliaryQuestion(old)) continue
                val key = legacySnapshotKey(old)
                if (seenKeys.add(key)) {
                    candidates.add(identity to recordSnapshot(key, old, legacy = true))
                }
            }
        }
        if (candidates.isEmpty()) return emptyList()
        val existingByKey = storage.findSnapshotsByKeys(candidates.map { it.second.key })
        val result = ArrayList<RecordSnapshot>(candidates.size)
        for ((identity, snapshot) in candidates) {
            knownSnapshotIdentities.add(identity)
            if (snapshot.key !in existingByKey) {
                result.add(snapshot)
            }
        }
        return result
    }

    private fun importSnapshots(reader: BufferedReader) {
        val chunk = ArrayList<RecordSnapshot>(IMPORT_CHUNK_SIZE)
        forEachJsonLine(reader) { line ->
            chunk.add(decodeBackupSnapshot(line))
            if (chunk.size >= IMPORT_CHUNK_SIZE) {
                processSnapshotChunk(chunk)
                chunk.clear()
            }
        }
        if (chunk.isNotEmpty()) {
            processSnapshotChunk(chunk)
            chunk.clear()
        }
    }

    private fun processSnapshotChunk(chunk: List<RecordSnapshot>) {
        val identitiesToCheck = LinkedHashSet<RecordIdentity>()
        for (snapshot in chunk) {
            val identity = RecordIdentity(snapshot.platform, snapshot.identityId)
            if (identity !in newlyInsertedIdentities && identity !in knownSnapshotIdentities) {
                identitiesToCheck.add(identity)
            }
        }

        val pendingToAppend = ArrayList<RecordSnapshot>(chunk.size)
        val pendingByKey = HashMap<String, RecordSnapshot>(chunk.size)

        if (identitiesToCheck.isNotEmpty()) {
            val existingIdentities = storage.findSnapshotIdentities(identitiesToCheck.toList())
            knownSnapshotIdentities.addAll(existingIdentities)
            val missingIdentities = identitiesToCheck.filter { it !in existingIdentities }
            if (missingIdentities.isNotEmpty()) {
                val storageIds = missingIdentities.flatMap { it.storageIds() }.distinct()
                val oldRecords = storage.repository.findIds(storageIds)
                val legacyCandidates = ArrayList<RecordSnapshot>()
                val seenKeys = HashSet<String>()
                for (old in oldRecords) {
                    if (ZhihuQuestionParser.isAuxiliaryQuestion(old)) continue
                    val id = old.identity
                    if (id !in missingIdentities) continue
                    val key = legacySnapshotKey(old)
                    if (seenKeys.add(key)) {
                        legacyCandidates.add(recordSnapshot(key, old, legacy = true))
                    }
                }
                if (legacyCandidates.isNotEmpty()) {
                    val existingLegacy = storage.findSnapshotsByKeys(legacyCandidates.map { it.key })
                    for (legacySnap in legacyCandidates) {
                        if (legacySnap.key !in existingLegacy) {
                            pendingToAppend.add(legacySnap)
                            pendingByKey[legacySnap.key] = legacySnap
                        }
                    }
                }
                knownSnapshotIdentities.addAll(missingIdentities)
            }
        }

        val existingByKey = storage.findSnapshotsByKeys(chunk.map { it.key })
        for (incoming in chunk) {
            val identity = RecordIdentity(incoming.platform, incoming.identityId)
            knownSnapshotIdentities.add(identity)
            val existing = pendingByKey[incoming.key] ?: existingByKey[incoming.key]
            if (existing == null) {
                val inserted = incoming.copy(id = 0L)
                pendingToAppend.add(inserted)
                pendingByKey[inserted.key] = inserted
                snapshotsInserted++
            } else if (sameSnapshotContent(existing, incoming)) {
                snapshotsSkipped++
            } else {
                val baseKey = disambiguatedSnapshotKey(incoming)
                var candidateKey = baseKey
                var suffix = 2
                while (true) {
                    val collision = pendingByKey[candidateKey]
                        ?: existingByKey[candidateKey]
                        ?: storage.history.findByKey(candidateKey)
                    if (collision == null) {
                        val inserted = incoming.copy(id = 0L, key = candidateKey)
                        pendingToAppend.add(inserted)
                        pendingByKey[candidateKey] = inserted
                        snapshotsInserted++
                        break
                    }
                    if (sameSnapshotContent(collision, incoming)) {
                        snapshotsSkipped++
                        break
                    }
                    candidateKey = "$baseKey:$suffix"
                    suffix++
                }
            }
            processed++
            onProgress(processed, maxOf(expectedTotal, processed))
        }

        if (pendingToAppend.isNotEmpty()) {
            storage.appendSnapshots(pendingToAppend)
        }
    }

    private fun importRawData(reader: BufferedReader) {
        val chunk = ArrayList<RawData>(IMPORT_CHUNK_SIZE)
        forEachJsonLine(reader) { line ->
            chunk.add(decodeBackupRawData(line))
            if (chunk.size >= IMPORT_CHUNK_SIZE) {
                processRawDataChunk(chunk)
                chunk.clear()
            }
        }
        if (chunk.isNotEmpty()) {
            processRawDataChunk(chunk)
            chunk.clear()
        }
    }

    private fun processRawDataChunk(chunk: List<RawData>) {
        val buckets = existingRawBuckets ?: HashSet<RawDataBucketKey>().also { set ->
            if (storage.countRawData() > 0L) {
                storage.streamRawData { existing ->
                    set.add(rawBucketKey(existing))
                }
            }
            existingRawBuckets = set
        }

        val batchToInsert = ArrayList<RawData>(chunk.size)
        val pendingByBucket = HashMap<RawDataBucketKey, MutableList<RawData>>()
        for (raw in chunk) {
            val key = rawBucketKey(raw)
            val isDuplicate = if (buckets.add(key)) {
                false
            } else {
                pendingByBucket[key]?.any { sameRawData(it, raw) } == true ||
                    storage.hasMatchingRawData(raw)
            }
            if (isDuplicate) {
                rawDataSkipped++
            } else {
                batchToInsert.add(raw)
                pendingByBucket.getOrPut(key) { ArrayList(1) }.add(raw)
                rawDataInserted++
            }
            processed++
            onProgress(processed, maxOf(expectedTotal, processed))
        }

        if (batchToInsert.isNotEmpty()) {
            storage.insertRawDataBatch(batchToInsert)
        }
    }

    private inner class ChunkRecordRepository(
        private val chunkCache: HashMap<String, UniversalRecord?>,
        private val preChunkOriginals: HashMap<String, UniversalRecord>,
        private val dirtyPuts: LinkedHashMap<String, UniversalRecord>
    ) : RecordRepository {
        override val history: RecordSnapshotStorage = storage.history

        fun findPreChunk(platformId: String): UniversalRecord? = preChunkOriginals[platformId]

        override fun find(platformId: String): UniversalRecord? {
            if (platformId in chunkCache) return chunkCache[platformId]?.copy()
            val found = storage.repository.find(platformId)
            chunkCache[platformId] = found
            if (found != null && platformId !in dirtyPuts && platformId !in preChunkOriginals) {
                preChunkOriginals[platformId] = found.copy()
            }
            return found?.copy()
        }

        override fun findIds(platformIds: List<String>): List<UniversalRecord> {
            if (platformIds.isEmpty()) return emptyList()
            val missing = platformIds.filter { it !in chunkCache }
            if (missing.isNotEmpty()) {
                for (id in missing) chunkCache[id] = null
                for (found in storage.repository.findIds(missing)) {
                    chunkCache[found.platformId] = found
                    if (found.platformId !in dirtyPuts && found.platformId !in preChunkOriginals) {
                        preChunkOriginals[found.platformId] = found.copy()
                    }
                }
            }
            return platformIds.distinct().mapNotNull { chunkCache[it]?.copy() }
        }

        override fun children(parentId: String): List<UniversalRecord> {
            if (parentId.startsWith("douban_")) {
                val index = ensureDoubanInterestsByParent()
                if (index != null) {
                    val childIds = index[parentId] ?: return emptyList()
                    return findIds(childIds.toList()).filter { it.parentId == parentId }
                }
            } else if (parentId.startsWith("twitter_comment_")) {
                val index = ensureTwitterCommentsByParent()
                if (index != null) {
                    val childIds = index[parentId] ?: return emptyList()
                    return findIds(childIds.toList()).filter { it.parentId == parentId }
                }
            }
            return overlayDirtyChildren(parentId, storage.repository.children(parentId))
        }

        override fun firstChild(parentId: String): UniversalRecord? =
            children(parentId).firstOrNull()

        override fun unboundZhihuAnswers(): List<UniversalRecord> {
            val cache = unboundZhihuAnswersCache ?: LinkedHashMap<String, UniversalRecord>().also { map ->
                for (answer in storage.repository.unboundZhihuAnswers()) {
                    map[answer.platformId] = answer
                    if (answer.platformId !in dirtyPuts && answer.platformId !in preChunkOriginals) {
                        preChunkOriginals[answer.platformId] = answer.copy()
                    }
                }
                unboundZhihuAnswersCache = map
            }
            return cache.values.map { it.copy() }
        }

        override fun put(record: UniversalRecord) {
            val copy = record.copy()
            chunkCache[copy.platformId] = copy
            dirtyPuts[copy.platformId] = copy
            updateRelationCaches(copy)
        }

        private fun overlayDirtyChildren(parentId: String, dbChildren: List<UniversalRecord>): List<UniversalRecord> {
            for (item in dbChildren) {
                if (item.platformId !in dirtyPuts && item.platformId !in preChunkOriginals) {
                    preChunkOriginals[item.platformId] = item.copy()
                }
            }
            if (dirtyPuts.isEmpty()) return dbChildren
            val merged = LinkedHashMap<String, UniversalRecord>(dbChildren.size)
            for (item in dbChildren) {
                if (item.platformId !in dirtyPuts) merged[item.platformId] = item
            }
            for (dirty in dirtyPuts.values) {
                if (dirty.parentId == parentId) merged[dirty.platformId] = dirty.copy()
            }
            return merged.values.toList()
        }

        private fun ensureDoubanInterestsByParent(): HashMap<String, MutableSet<String>>? {
            doubanInterestsByParent?.let { return it }
            val loaded = storage.findDoubanInterests() ?: return null
            val index = HashMap<String, MutableSet<String>>()
            for (item in loaded) {
                if (item.parentId.isNotBlank()) {
                    index.getOrPut(item.parentId) { LinkedHashSet(2) }.add(item.platformId)
                }
            }
            for (dirty in dirtyPuts.values) {
                if (dirty.platform == "douban" && dirty.recordType == "interest" && dirty.parentId.isNotBlank()) {
                    index.getOrPut(dirty.parentId) { LinkedHashSet(2) }.add(dirty.platformId)
                }
            }
            doubanInterestsByParent = index
            return index
        }

        private fun ensureTwitterCommentsByParent(): HashMap<String, MutableSet<String>>? {
            twitterCommentsByParent?.let { return it }
            val loaded = storage.findTwitterComments() ?: return null
            val index = HashMap<String, MutableSet<String>>()
            for (item in loaded) {
                if (item.parentId.isNotBlank()) {
                    index.getOrPut(item.parentId) { LinkedHashSet(2) }.add(item.platformId)
                }
            }
            for (dirty in dirtyPuts.values) {
                if (dirty.platform == "twitter" && dirty.recordType == "comment" && dirty.parentId.isNotBlank()) {
                    index.getOrPut(dirty.parentId) { LinkedHashSet(2) }.add(dirty.platformId)
                }
            }
            twitterCommentsByParent = index
            return index
        }

        private fun updateRelationCaches(record: UniversalRecord) {
            if (record.platform == "zhihu" && record.recordType == "answer") {
                unboundZhihuAnswersCache?.let { cache ->
                    if (record.parentId.isBlank()) cache[record.platformId] = record else cache.remove(record.platformId)
                }
            } else if (record.platform == "douban" && record.recordType == "interest" && record.parentId.isNotBlank()) {
                doubanInterestsByParent?.getOrPut(record.parentId) { LinkedHashSet(2) }?.add(record.platformId)
            } else if (record.platform == "twitter" && record.recordType == "comment" && record.parentId.isNotBlank()) {
                twitterCommentsByParent?.getOrPut(record.parentId) { LinkedHashSet(2) }?.add(record.platformId)
            }
        }
    }

    private fun forEachJsonLine(reader: BufferedReader, consumer: (String) -> Unit) {
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isNotBlank()) consumer(line)
        }
    }

    private fun decodeValidatedRecord(line: String): UniversalRecord {
        val record = decodeSnapshotRecord(line)
        require(record.platform.isNotBlank() && record.platformId.isNotBlank()) {
            "Record missing platform or platformId"
        }
        RecordBodyFormat.fromStorage(record.contentFormat)
        return record
    }

    private fun decodeBackupSnapshot(line: String): RecordSnapshot {
        val json = JsonParser.parseString(line).asJsonObject
        require(json.get("version")?.asInt == 1) { "Unsupported backup snapshot version" }
        val key = json.get("key").asString
        val platform = json.get("platform").asString
        val identityId = json.get("identityId").asString
        val recordJson = json.get("recordJson").asString
        require(key.isNotBlank() && platform.isNotBlank() && identityId.isNotBlank()) {
            "Snapshot missing key fields"
        }
        BackupArchiveFormat.validateSnapshotRecordJson(recordJson)
        return RecordSnapshot(
            key = key,
            platform = platform,
            identityId = identityId,
            captureTime = json.get("captureTime").asLong,
            legacy = json.get("legacy").asBoolean,
            recordJson = recordJson
        )
    }

    private fun decodeBackupRawData(line: String): RawData {
        val json = JsonParser.parseString(line).asJsonObject
        require(json.get("version")?.asInt == 1) { "Unsupported backup raw data version" }
        val url = json.get("url").asString
        val payload = json.get("json").asString
        require(url.isNotBlank() || payload.isNotBlank()) { "RawData missing url and payload" }
        return RawData(
            url = url,
            json = payload,
            hostApp = json.get("hostApp").asString,
            timestamp = json.get("timestamp").asLong,
            isParsed = json.get("isParsed").asBoolean
        )
    }

    private fun sameSnapshotContent(a: RecordSnapshot, b: RecordSnapshot): Boolean =
        a.platform == b.platform &&
            a.identityId == b.identityId &&
            a.captureTime == b.captureTime &&
            a.legacy == b.legacy &&
            a.recordJson == b.recordJson

    private fun disambiguatedSnapshotKey(snapshot: RecordSnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(snapshot.platform.toByteArray(Charsets.UTF_8))
            update(0)
            update(snapshot.identityId.toByteArray(Charsets.UTF_8))
            update(0)
            update(snapshot.captureTime.toString().toByteArray(Charsets.UTF_8))
            update(0)
            update(snapshot.legacy.toString().toByteArray(Charsets.UTF_8))
            update(0)
            update(snapshot.recordJson.toByteArray(Charsets.UTF_8))
        }.digest()
        val hex = digest.take(6).joinToString("") { "%02x".format(it.toInt() and 255) }
        return "import:$hex:${snapshot.key}"
    }

    private fun rawBucketKey(raw: RawData): RawDataBucketKey = RawDataBucketKey(
        timestamp = raw.timestamp,
        hostAppHash = raw.hostApp.hashCode(),
        urlHash = raw.url.hashCode(),
        jsonHash = raw.json.hashCode()
    )

    private fun sameRawData(a: RawData, b: RawData): Boolean =
        a.timestamp == b.timestamp && a.hostApp == b.hostApp && a.url == b.url && a.json == b.json
}
