package com.melonhu.indexrecord.search

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.recordDisplayTitle
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendMode
import io.objectbox.BoxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class SearchIndexingState(
    val isPaused: Boolean = false,
    val autoIndexMode: SemanticAutoIndexMode = SemanticAutoIndexMode.OFF,
    val isCharging: Boolean = false,
    val isScreenOff: Boolean = false,
    val isManualSemanticIndexing: Boolean = false,
    val imageAutoIndexMode: ImageAutoIndexMode = ImageAutoIndexMode.OFF,
    val isWifiConnected: Boolean = false,
    val isManualImageIndexing: Boolean = false,
    val isModelInitializing: Boolean = false,
    val isTextRunning: Boolean = false,
    val isDownloadRunning: Boolean = false,
    val isImageVecRunning: Boolean = false,
    val isBackfilling: Boolean = false,
    val activeBackend: String = EmbeddingModelManager.BACKEND_UNINITIALIZED,

    // 1. 文本语义
    val pendingTextCount: Int = 0,
    val doneTextCount: Int = 0,
    val failedTextCount: Int = 0,
    val totalTextCount: Int = 0,

    // 2. 图片下载 + OCR
    val pendingDownloadCount: Int = 0,
    val doneDownloadCount: Int = 0,
    val failedDownloadCount: Int = 0,
    val totalDownloadCount: Int = 0,
    val doneOcrCount: Int = 0,
    val pendingOcrCount: Int = 0,

    // 3. 图片语义（等文本语义跑完后再跑）
    val pendingImageVecCount: Int = 0,
    val doneImageVecCount: Int = 0,
    val failedImageVecCount: Int = 0,
    val totalImageVecCount: Int = 0,

    val imageCacheSizeBytes: Long = 0L,
    val modelDownloadState: ModelDownloadState = ModelDownloadState(),
    val lastError: String? = null
) {
    val isModelReady: Boolean
        get() = modelDownloadState.status == ModelDownloadStatus.READY

    val isModelDownloading: Boolean
        get() = modelDownloadState.status == ModelDownloadStatus.DOWNLOADING ||
            modelDownloadState.status == ModelDownloadStatus.VERIFYING

    val isRunning: Boolean
        get() = (!isPaused && (isTextRunning || isDownloadRunning || isImageVecRunning || isBackfilling || isModelInitializing)) ||
            isModelDownloading

    val textProgress: Float
        get() = if (totalTextCount == 0) 1f else ((doneTextCount + failedTextCount).toFloat() / totalTextCount).coerceIn(0f, 1f)

    val downloadProgress: Float
        get() = if (totalDownloadCount == 0) 1f else ((doneDownloadCount + failedDownloadCount).toFloat() / totalDownloadCount).coerceIn(0f, 1f)

    val imageVecProgress: Float
        get() = if (totalImageVecCount == 0) 1f else ((doneImageVecCount + failedImageVecCount).toFloat() / totalImageVecCount).coerceIn(0f, 1f)

    val pendingTotalCount: Int
        get() = if (isModelReady) {
            pendingTextCount + pendingDownloadCount + pendingImageVecCount
        } else {
            pendingDownloadCount
        }

    val overallProgressPercent: Float
        get() {
            if (!isModelReady) {
                if (isModelDownloading) {
                    return (modelDownloadState.progress * 100f).coerceIn(0f, 100f)
                }
                return if (totalDownloadCount == 0) 100f else (downloadProgress * 100f).coerceIn(0f, 100f)
            }
            val total = totalTextCount + totalDownloadCount + totalImageVecCount
            if (total == 0) return 100f
            val completed = (doneTextCount + failedTextCount) +
                (doneDownloadCount + failedDownloadCount) +
                (doneImageVecCount + failedImageVecCount)
            return (completed.toFloat() * 100f / total.toFloat()).coerceIn(0f, 100f)
        }

    val isWaitingForTextBeforeImageVec: Boolean
        get() = isModelReady && pendingTextCount > 0 && pendingImageVecCount > 0 && !isImageVecRunning

    val isSemanticAutoAllowed: Boolean
        get() = autoIndexMode.allowsAutoIndexing(isCharging = isCharging, isScreenOff = isScreenOff)

    val canRunSemanticNow: Boolean
        get() = !isPaused && (isSemanticAutoAllowed || isManualSemanticIndexing)

    val hasPendingSemanticWork: Boolean
        get() = isModelReady && (pendingTextCount > 0 || pendingImageVecCount > 0)

    val isSemanticWaitingForPolicy: Boolean
        get() = hasPendingSemanticWork && !isPaused && !isSemanticAutoAllowed && !isManualSemanticIndexing

    val isImageAutoAllowed: Boolean
        get() = imageAutoIndexMode.allowsAutoIndexing(isWifiConnected = isWifiConnected, isScreenOff = isScreenOff)

    val canRunImageNow: Boolean
        get() = !isPaused && (isImageAutoAllowed || isManualImageIndexing)

    val hasPendingImageWork: Boolean
        get() = pendingDownloadCount > 0 || pendingOcrCount > 0

    val isImageWaitingForPolicy: Boolean
        get() = hasPendingImageWork && !isPaused && !isImageAutoAllowed && !isManualImageIndexing

    val isAnyWaitingForPolicy: Boolean
        get() = isSemanticWaitingForPolicy || isImageWaitingForPolicy

    val shouldRunScreenOffKeepAlive: Boolean
        get() = isScreenOff && !isPaused && (
            (autoIndexMode.requiresScreenOff && isSemanticAutoAllowed && (hasPendingSemanticWork || isTextRunning || isImageVecRunning || isModelInitializing)) ||
                (imageAutoIndexMode.requiresScreenOff && isImageAutoAllowed && (hasPendingImageWork || isDownloadRunning))
            )
}

internal class SearchIndexingCoordinator(
    context: Context,
    private val store: BoxStore = ObjectBox.store,
    internal val ftsStore: SearchFtsStore,
    internal val vectorStore: VectorIndexStore,
    internal val modelManager: EmbeddingModelManager,
    internal val imageProcessor: ImageSearchProcessor,
    private val autoIndexModeFlow: StateFlow<SemanticAutoIndexMode> = RecordSettings.semanticAutoIndexMode,
    private val isChargingFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val isScreenOffFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val imageAutoIndexModeFlow: StateFlow<ImageAutoIndexMode> = RecordSettings.imageAutoIndexMode,
    private val isWifiConnectedFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val backendModeFlow: StateFlow<SemanticBackendMode> = RecordSettings.semanticBackendMode,
    private val imageCacheLimitBytesFlow: StateFlow<Long> = RecordSettings.imageCacheLimitBytes,
    private val isScreenOffNow: () -> Boolean = { isScreenOffFlow.value }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val backfillChannel = Channel<Unit>(Channel.CONFLATED)
    private val gpuWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val downloadWakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val _isPaused = MutableStateFlow(false)
    private val _manualSemanticIndexing = MutableStateFlow(false)
    private val _manualImageIndexing = MutableStateFlow(false)
    private val _state = MutableStateFlow(SearchIndexingState())
    val state: StateFlow<SearchIndexingState> = _state.asStateFlow()

    private val isBackfillingFlag = AtomicBoolean(false)
    private val isTextRunningFlag = AtomicBoolean(false)
    private val isImageVecRunningFlag = AtomicBoolean(false)
    private val isDownloadRunningFlag = AtomicBoolean(false)

    private val downloadSemaphore = Semaphore(DOWNLOAD_CONCURRENCY)
    private val ocrSemaphore = Semaphore(OCR_CONCURRENCY)
    private val indexWriteLock = Any()
    private val maintenanceMutex = Mutex()
    private val evictedRecordIds = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    init {
        refreshCounts()
        scope.launch {
            modelManager.activeBackendFlow.collect { backend ->
                _state.update { it.copy(activeBackend = backend) }
            }
        }
        scope.launch {
            modelManager.downloadState.collect { dlState ->
                _state.update {
                    it.copy(
                        modelDownloadState = dlState,
                        activeBackend = modelManager.activeBackend
                    )
                }
                if (dlState.status == ModelDownloadStatus.READY && canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            autoIndexModeFlow.drop(1).collect {
                _manualSemanticIndexing.value = false
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isChargingFlow.drop(1).collect { charging ->
                if (!charging && (
                        autoIndexModeFlow.value == SemanticAutoIndexMode.CHARGING_ONLY ||
                            autoIndexModeFlow.value == SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING
                        )
                ) {
                    _manualSemanticIndexing.value = false
                }
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isScreenOffFlow.drop(1).collect { screenOff ->
                if (!screenOff) {
                    if (autoIndexModeFlow.value.requiresScreenOff) {
                        _manualSemanticIndexing.value = false
                    }
                    if (imageAutoIndexModeFlow.value.requiresScreenOff) {
                        _manualImageIndexing.value = false
                    }
                }
                refreshCounts()
                wakeWorkersIfAllowed()
            }
        }
        scope.launch {
            imageAutoIndexModeFlow.drop(1).collect {
                _manualImageIndexing.value = false
                refreshCounts()
                if (canRunImageDownloadAndOcr()) {
                    downloadWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isWifiConnectedFlow.drop(1).collect { wifi ->
                if (!wifi && (
                        imageAutoIndexModeFlow.value == ImageAutoIndexMode.WIFI_ONLY ||
                            imageAutoIndexModeFlow.value == ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY
                        )
                ) {
                    _manualImageIndexing.value = false
                }
                refreshCounts()
                if (canRunImageDownloadAndOcr()) {
                    downloadWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            backendModeFlow.drop(1).collect {
                modelManager.resetIfBackendMismatch()
                refreshCounts()
            }
        }
        scope.launch {
            imageCacheLimitBytesFlow.drop(1).collect {
                imageProcessor.trimCacheIfNeeded()
                refreshCounts()
            }
        }
        scope.launch {
            for (signal in backfillChannel) {
                runBackfill()
            }
        }
        scope.launch {
            for (signal in gpuWakeChannel) {
                runGpuLoop()
            }
        }
        scope.launch {
            for (signal in downloadWakeChannel) {
                runDownloadAndOcrLoop()
            }
        }
    }

    private fun canRunSemanticIndexing(): Boolean {
        if (_isPaused.value) return false
        return autoIndexModeFlow.value.allowsAutoIndexing(
            isCharging = isChargingFlow.value,
            isScreenOff = isScreenOffNow()
        ) || _manualSemanticIndexing.value
    }

    private fun canRunImageDownloadAndOcr(): Boolean {
        if (_isPaused.value) return false
        return imageAutoIndexModeFlow.value.allowsAutoIndexing(
            isWifiConnected = isWifiConnectedFlow.value,
            isScreenOff = isScreenOffNow()
        ) || _manualImageIndexing.value
    }

    private fun wakeWorkersIfAllowed() {
        if (_isPaused.value) return
        if (canRunSemanticIndexing()) {
            gpuWakeChannel.trySend(Unit)
        }
        if (canRunImageDownloadAndOcr()) {
            downloadWakeChannel.trySend(Unit)
        }
    }

    fun start() {
        scope.launch {
            imageProcessor.trimCacheIfNeeded()
            refreshCounts()
        }
        backfillChannel.trySend(Unit)
        wakeWorkersIfAllowed()
    }

    /** Called when user enters Search tab: ensures allowed pipelines are awake immediately. */
    fun boostForSearchScreen() {
        wakeWorkersIfAllowed()
    }

    fun pause() {
        _isPaused.value = true
        _manualSemanticIndexing.value = false
        _manualImageIndexing.value = false
        refreshCounts()
    }

    fun resume() {
        _isPaused.value = false
        val counts = ftsStore.getIndexingCounts()
        if (!autoIndexModeFlow.value.allowsAutoIndexing(isCharging = isChargingFlow.value, isScreenOff = isScreenOffFlow.value) &&
            modelManager.isModelDownloaded() &&
            (counts.pendingText > 0 || counts.pendingImageVec > 0)
        ) {
            _manualSemanticIndexing.value = true
        }
        if (!imageAutoIndexModeFlow.value.allowsAutoIndexing(isWifiConnected = isWifiConnectedFlow.value, isScreenOff = isScreenOffFlow.value) &&
            (counts.pendingDownload > 0 || counts.pendingOcr > 0)
        ) {
            _manualImageIndexing.value = true
        }
        refreshCounts()
        wakeWorkersIfAllowed()
        backfillChannel.trySend(Unit)
    }

    fun retryFailed() {
        scope.launch {
            ftsStore.resetFailedToPending()
            refreshCounts()
            wakeWorkersIfAllowed()
        }
    }

    fun clearImageCache() {
        scope.launch {
            clearImageCacheSync()
        }
    }

    suspend fun clearImageCacheSync() = maintenanceMutex.withLock {
        imageProcessor.clearCache()
        refreshCounts()
    }

    fun startModelDownload() {
        modelManager.startDownload {
            if (canRunSemanticIndexing()) {
                gpuWakeChannel.trySend(Unit)
            }
        }
    }

    fun pauseModelDownload() {
        modelManager.pauseDownload()
    }

    fun cancelModelDownload() {
        modelManager.cancelDownload()
    }

    fun deleteDownloadedModel() {
        scope.launch {
            deleteDownloadedModelSync()
        }
    }

    suspend fun deleteDownloadedModelSync() = maintenanceMutex.withLock {
        _manualSemanticIndexing.value = false
        modelManager.deleteDownloadedModel()
        refreshCounts()
    }

    private suspend fun pauseAndAwaitWorkersIdle(timeoutMs: Long = 3_000L) {
        _isPaused.value = true
        _manualSemanticIndexing.value = false
        _manualImageIndexing.value = false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val busy = isBackfillingFlag.get() ||
                isTextRunningFlag.get() ||
                isImageVecRunningFlag.get() ||
                isDownloadRunningFlag.get()
            if (!busy) break
            delay(30L)
        }
    }

    suspend fun clearVectorIndexOnlySync() = maintenanceMutex.withLock {
        val wasPaused = _isPaused.value
        pauseAndAwaitWorkersIdle()
        try {
            synchronized(indexWriteLock) {
                vectorStore.clearAndReleaseDisk()
                ftsStore.resetVectorStatusesOnly()
            }
        } finally {
            if (!wasPaused) {
                _isPaused.value = false
            }
            refreshCounts()
        }
    }

    suspend fun clearFtsIndexOnlySync(keepPaused: Boolean = false) = maintenanceMutex.withLock {
        val wasPaused = _isPaused.value
        pauseAndAwaitWorkersIdle()
        try {
            synchronized(indexWriteLock) {
                evictedRecordIds.clear()
                ftsStore.clearAndDeleteFiles()
            }
        } finally {
            if (!keepPaused && !wasPaused) {
                _isPaused.value = false
            }
            refreshCounts()
        }
    }

    suspend fun clearAllIndexesSync(keepPaused: Boolean = false) = maintenanceMutex.withLock {
        pauseAndAwaitWorkersIdle()
        try {
            synchronized(indexWriteLock) {
                evictedRecordIds.clear()
                vectorStore.clearAndReleaseDisk()
                ftsStore.clearAndDeleteFiles()
            }
            imageProcessor.clearCache()
        } finally {
            if (!keepPaused) {
                _isPaused.value = false
            }
            refreshCounts()
        }
    }

    fun clearAllIndexes() {
        _isPaused.value = true
        _manualSemanticIndexing.value = false
        _manualImageIndexing.value = false
        scope.launch {
            clearAllIndexesSync(keepPaused = false)
        }
    }

    /**
     * Batch-removes FTS5 rows, index state entries, and associated text/chunk/image vectors for [recordIds].
     * Coordinates with concurrent backfill and GPU workers via [indexWriteLock] so removed records cannot be
     * resurrected as orphan FTS rows or vectors, then reclaims SQLite disk space outside the mutation lock.
     */
    fun removeRecords(recordIds: Collection<Long>, reclaimSpace: Boolean = true): Int {
        val validIds = recordIds.asSequence().filter { it > 0L }.distinct().toList()
        if (validIds.isEmpty()) return 0
        var deletedAny = false
        val removedVectors = synchronized(indexWriteLock) {
            evictedRecordIds.addAll(validIds)
            val outcome = ftsStore.removeRecordsReturningOutcome(validIds, reclaimSpace = false)
            deletedAny = outcome.deletedAny
            if (outcome.staleVectorKeys.isEmpty()) {
                0
            } else {
                val removed = vectorStore.removeRawKeys(outcome.staleVectorKeys.toLongArray())
                if (removed > 0) {
                    vectorStore.flushIfDirty()
                }
                removed
            }
        }
        if (reclaimSpace && deletedAny) {
            ftsStore.reclaimSpace()
        }
        refreshCounts()
        return removedVectors
    }

    /**
     * Lightweight incremental write on the caller's ingestion path:
     * writes FTS5 inverted index immediately and wakes async vector/download+OCR workers.
     */
    fun onRecordsPersisted(records: List<UniversalRecord>) {
        if (records.isEmpty()) return
        val inputs = records.mapNotNull { record ->
            if (record.id <= 0L) return@mapNotNull null
            toTextInput(record)
        }
        if (inputs.isEmpty()) return
        synchronized(indexWriteLock) {
            for (item in inputs) {
                evictedRecordIds.remove(item.recordId)
            }
            val staleKeys = ftsStore.upsertRecordsLight(inputs)
            if (staleKeys.isNotEmpty()) {
                vectorStore.removeRawKeys(staleKeys.toLongArray())
            }
        }
        refreshCounts()
        wakeWorkersIfAllowed()
    }

    private suspend fun awaitIfPaused() {
        if (!_isPaused.value) return
        vectorStore.flushIfDirty()
        refreshCounts()
        _isPaused.filter { !it }.first()
    }

    private suspend fun runBackfill() {
        isBackfillingFlag.set(true)
        refreshCounts()
        try {
            val recordBox = store.boxFor(UniversalRecord::class.java)

            // Fast metadata backfill for rows created before metadata columns existed.
            while (true) {
                awaitIfPaused()
                val needMetaIds = ftsStore.recordIdsNeedingMetadata(METADATA_BACKFILL_BATCH)
                if (needMetaIds.isEmpty()) break
                val records = recordBox.get(needMetaIds)
                val byId = records.associateBy { it.id }
                val updates = needMetaIds.map { id ->
                    val r = byId[id]
                    if (r != null) {
                        RecordMetadataUpdate(
                            recordId = id,
                            captureTime = r.captureTime,
                            platform = r.platform.ifBlank { "unknown" },
                            recordType = r.recordType,
                            sourceApp = RecordContentPolicy.sourceApp(r),
                            author = r.authorName,
                            authorId = r.authorId
                        )
                    } else {
                        RecordMetadataUpdate(
                            recordId = id,
                            captureTime = 0L,
                            platform = "deleted",
                            recordType = "",
                            sourceApp = ""
                        )
                    }
                }
                ftsStore.updateRecordMetadataBatch(updates)
            }

            val existingIds = ftsStore.getAllIndexedRecordIds()
            val query = recordBox.query().orderDesc(UniversalRecord_.id).build()
            try {
                var offset = 0L
                while (true) {
                    awaitIfPaused()
                    val chunk = query.find(offset, BACKFILL_CHUNK_SIZE)
                    if (chunk.isEmpty()) break
                    val missing = ArrayList<RecordTextInput>(chunk.size)
                    for (record in chunk) {
                        if (record.id !in existingIds) {
                            missing.add(toTextInput(record))
                            existingIds.add(record.id)
                        }
                    }
                    if (missing.isNotEmpty()) {
                        val upserted = synchronized(indexWriteLock) {
                            val candidateIds = missing
                                .asSequence()
                                .map { it.recordId }
                                .filter { it !in evictedRecordIds }
                                .toList()
                            if (candidateIds.isEmpty()) {
                                false
                            } else {
                                val stillAlive = recordBox.get(candidateIds).mapTo(HashSet()) { it.id }
                                val liveMissing = missing.filter { it.recordId in stillAlive && it.recordId !in evictedRecordIds }
                                if (liveMissing.isEmpty()) {
                                    false
                                } else {
                                    val staleKeys = ftsStore.upsertRecordsLight(liveMissing)
                                    SearchRuntime.onTextBackfilled(liveMissing)
                                    if (staleKeys.isNotEmpty()) {
                                        vectorStore.removeRawKeys(staleKeys.toLongArray())
                                    }
                                    true
                                }
                            }
                        }
                        if (upserted) {
                            refreshCounts()
                            wakeWorkersIfAllowed()
                        }
                    }
                    offset += chunk.size
                }
            } finally {
                query.close()
            }

            val specialRecords = recordBox.query(
                UniversalRecord_.recordType.equal("question")
                    .or(UniversalRecord_.recordType.equal("subject"))
            ).build().find()
            if (specialRecords.isNotEmpty()) {
                synchronized(indexWriteLock) {
                    val liveSpecialIds = recordBox.get(specialRecords.map { it.id }).mapTo(HashSet()) { it.id }
                    val liveSpecial = specialRecords.filter { it.id in liveSpecialIds && it.id !in evictedRecordIds }
                    if (liveSpecial.isNotEmpty()) {
                        val staleKeys = ftsStore.upsertRecordsLight(liveSpecial.map { toTextInput(it) })
                        if (staleKeys.isNotEmpty()) {
                            vectorStore.removeRawKeys(staleKeys.toLongArray())
                        }
                    }
                }
            }

            if (!ftsStore.isTextChunkMigrationDone()) {
                migrateLegacyLongTextRecords(recordBox)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Backfill failed", t)
        } finally {
            isBackfillingFlag.set(false)
            refreshCounts()
        }
    }

    private suspend fun migrateLegacyLongTextRecords(recordBox: io.objectbox.Box<UniversalRecord>) {
        var afterRecordId = 0L
        while (true) {
            awaitIfPaused()
            val batchIds = ftsStore.nextLegacyDoneTextRecordIds(afterRecordId, BACKFILL_CHUNK_SIZE.toInt())
            if (batchIds.isEmpty()) break
            afterRecordId = batchIds.last()

            val recordsById = recordBox.get(batchIds).associateBy { it.id }
            val toReindex = ArrayList<Long>()
            for (recordId in batchIds) {
                val record = recordsById[recordId] ?: continue
                if (buildSearchableBody(record).length > TextChunker.CHUNK_SIZE) {
                    toReindex.add(recordId)
                }
            }
            if (toReindex.isNotEmpty()) {
                ftsStore.resetRecordsToPendingForChunking(toReindex)
                refreshCounts()
                wakeWorkersIfAllowed()
            }
        }
        ftsStore.markTextChunkMigrationDone()
    }

    /**
     * Dedicated GPU inference worker:
     * 1. Runs text semantic embeddings first without waiting for any image download or OCR.
     * 2. Once all pending text records are embedded, runs image visual embeddings from cached files.
     */
    private suspend fun runGpuLoop() {
        try {
            if (!canRunSemanticIndexing()) {
                return
            }
            if (!modelManager.isModelDownloaded()) {
                _manualSemanticIndexing.value = false
                return
            }
            val counts = ftsStore.getIndexingCounts()
            if (counts.pendingText == 0 && counts.pendingImageVec == 0) {
                _manualSemanticIndexing.value = false
                return
            }

            _state.update { it.copy(isModelInitializing = true) }
            val modelReady = modelManager.ensureInitialized()
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    activeBackend = modelManager.activeBackend,
                    lastError = if (!modelReady) modelManager.lastInitError else null
                )
            }
            if (!modelReady || !canRunSemanticIndexing()) return

            val recordBox = store.boxFor(UniversalRecord::class.java)
            var dirtyCount = 0

            while (canRunSemanticIndexing()) {
                // Phase 1 (Strict Priority): Text semantic embeddings
                val pendingTextIds = ftsStore.nextPendingTextRecordIds(TEXT_BATCH_SIZE)
                if (pendingTextIds.isNotEmpty()) {
                    isTextRunningFlag.set(true)
                    isImageVecRunningFlag.set(false)
                    refreshCounts()

                    val records = recordBox.get(pendingTextIds)
                    val byId = records.associateBy { it.id }

                    for ((idx, recordId) in pendingTextIds.withIndex()) {
                        if (!canRunSemanticIndexing()) break
                        val record = byId[recordId]
                        if (record == null) {
                            ftsStore.updateTextVectorStatus(recordId, IndexStatus.FAILED)
                            continue
                        }
                        val title = recordDisplayTitle(record)
                        val body = buildSearchableBody(record)
                        if (title.isBlank() && body.isBlank()) {
                            ftsStore.updateTextVectorStatus(recordId, IndexStatus.FAILED)
                            continue
                        }

                        val chunks = ftsStore.ensureTextChunks(recordId, TextChunker.chunk(body))
                        if (chunks.isEmpty()) {
                            continue
                        }
                        var interrupted = false
                        var recordRemoved = false
                        for (chunk in chunks) {
                            if (chunk.vecStatus != IndexStatus.PENDING) continue
                            if (!canRunSemanticIndexing()) {
                                interrupted = true
                                break
                            }
                            val safeStart = chunk.charStart.coerceIn(0, body.length)
                            val safeEnd = chunk.charEnd.coerceIn(safeStart, body.length)
                            val chunkText = body.substring(safeStart, safeEnd)
                            val vector = modelManager.embedDocumentChunk(title, chunkText)
                            val committed = synchronized(indexWriteLock) {
                                commitChunkVectorIfPresent(
                                    ftsStore = ftsStore,
                                    chunkId = chunk.chunkId,
                                    vector = vector,
                                    upsertChunkVector = { id, vec -> vectorStore.upsertTextChunkVector(id, vec) }
                                )
                            }
                            if (!committed) {
                                recordRemoved = true
                                break
                            }
                            if (vector != null) {
                                dirtyCount++
                            }
                            if (dirtyCount >= FLUSH_EVERY_N) {
                                vectorStore.flushIfDirty()
                                dirtyCount = 0
                            }
                        }

                        if (interrupted || recordRemoved) {
                            if (interrupted) break
                            continue
                        }

                        val removedLegacy = synchronized(indexWriteLock) {
                            if (!ftsStore.hasRecord(recordId)) {
                                false
                            } else {
                                val allDone = ftsStore.finalizeRecordTextVectorStatus(recordId)
                                allDone && vectorStore.removeTextVector(recordId)
                            }
                        }
                        if (removedLegacy) {
                            dirtyCount++
                        }
                        if (dirtyCount >= FLUSH_EVERY_N) {
                            vectorStore.flushIfDirty()
                            dirtyCount = 0
                        }
                        if ((idx + 1) % UI_REFRESH_EVERY_N == 0) {
                            refreshCounts()
                        }
                    }
                    refreshCounts()
                    continue
                }

                isTextRunningFlag.set(false)

                // Phase 2: Image visual embeddings (only runs after all pending text is done)
                val readyImages = ftsStore.nextPendingVectorImages(IMAGE_VEC_BATCH_SIZE)
                    .filter { it.downloadStatus == IndexStatus.DONE }
                if (readyImages.isEmpty()) {
                    // Either all image vectors are done, or remaining images are still downloading in Pool A.
                    break
                }

                isImageVecRunningFlag.set(true)
                refreshCounts()

                for (task in readyImages) {
                    if (!canRunSemanticIndexing()) break
                    // Yield back immediately if new text records arrived while embedding images.
                    if (ftsStore.nextPendingTextRecordIds(1).isNotEmpty()) {
                        break
                    }

                    val cachedFile = imageProcessor.cachedFileFor(task.imageUrl)
                    val fileToEmbed = if (cachedFile.exists() && cachedFile.length() > 0L) {
                        cachedFile
                    } else {
                        // User cleared cache before image was vectorized; re-download on demand.
                        imageProcessor.downloadAndPrepare(task.imageUrl)
                    }

                    if (fileToEmbed == null) {
                        ftsStore.markImageVectorResult(task.imageId, IndexStatus.FAILED)
                        continue
                    }

                    val visionBytes = imageProcessor.encodeVisionBytes(fileToEmbed)
                    val imgVector = if (visionBytes != null) {
                        modelManager.embedImage(visionBytes)
                    } else {
                        null
                    }

                    val committedImage = synchronized(indexWriteLock) {
                        commitImageVectorIfPresent(
                            ftsStore = ftsStore,
                            imageId = task.imageId,
                            vector = imgVector,
                            upsertImageVector = { id, vec -> vectorStore.upsertImageVector(id, vec) }
                        )
                    }
                    if (committedImage && imgVector != null) {
                        dirtyCount++
                    }

                    if (dirtyCount >= FLUSH_EVERY_N) {
                        vectorStore.flushIfDirty()
                        dirtyCount = 0
                    }
                    refreshCounts()
                }
            }

            vectorStore.flushIfDirty()
            if (canRunSemanticIndexing()) {
                val remaining = ftsStore.getIndexingCounts()
                if (remaining.pendingText == 0 && remaining.pendingImageVec == 0) {
                    _manualSemanticIndexing.value = false
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "GPU indexing worker error", t)
            runCatching { vectorStore.flushIfDirty() }
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    lastError = t.message ?: t.javaClass.simpleName
                )
            }
        } finally {
            isTextRunningFlag.set(false)
            isImageVecRunningFlag.set(false)
            refreshCounts()
        }
    }

    /**
     * Independent concurrent image download + ML Kit OCR pool:
     * - 5 concurrent HTTP downloads -> writes to cache immediately
     * - 2 concurrent ML Kit OCR workers -> writes OCR text immediately to FTS5
     * - Wakes GPU worker as images become ready on disk.
     */
    private suspend fun runDownloadAndOcrLoop() {
        if (!canRunImageDownloadAndOcr()) {
            return
        }
        isDownloadRunningFlag.set(true)
        refreshCounts()
        try {
            while (canRunImageDownloadAndOcr()) {
                val batch = ftsStore.nextPendingDownloadOrOcrImages(DOWNLOAD_BATCH_SIZE)
                if (batch.isEmpty()) break

                coroutineScope {
                    batch.map { task ->
                        async(Dispatchers.IO) {
                            if (!canRunImageDownloadAndOcr()) return@async

                            val cachedFile = if (task.downloadStatus == IndexStatus.DONE) {
                                val existing = imageProcessor.cachedFileFor(task.imageUrl)
                                if (existing.exists() && existing.length() > 0L) existing else null
                            } else {
                                null
                            } ?: downloadSemaphore.withPermit {
                                if (!canRunImageDownloadAndOcr()) return@withPermit null
                                val downloaded = imageProcessor.downloadAndPrepare(task.imageUrl)
                                if (downloaded != null) {
                                    ftsStore.markImageDownloaded(task.imageId, IndexStatus.DONE)
                                    refreshCounts()
                                    if (canRunSemanticIndexing()) {
                                        gpuWakeChannel.trySend(Unit)
                                    }
                                    downloaded
                                } else {
                                    ftsStore.markImageDownloaded(task.imageId, IndexStatus.FAILED)
                                    refreshCounts()
                                    null
                                }
                            }

                            if (cachedFile != null && task.ocrStatus == IndexStatus.PENDING && canRunImageDownloadAndOcr()) {
                                ocrSemaphore.withPermit {
                                    if (!canRunImageDownloadAndOcr()) return@withPermit
                                    val ocrText = imageProcessor.extractOcrText(cachedFile)
                                    if (ocrText != null) {
                                        ftsStore.markImageOcrResult(
                                            imageId = task.imageId,
                                            recordId = task.recordId,
                                            ocrText = ocrText,
                                            ocrStatus = IndexStatus.DONE
                                        )
                                    } else {
                                        ftsStore.markImageOcrResult(
                                            imageId = task.imageId,
                                            recordId = task.recordId,
                                            ocrText = null,
                                            ocrStatus = IndexStatus.FAILED
                                        )
                                    }
                                    refreshCounts()
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Image download/OCR pool error", t)
            _state.update {
                it.copy(lastError = t.message ?: t.javaClass.simpleName)
            }
        } finally {
            isDownloadRunningFlag.set(false)
            val counts = ftsStore.getIndexingCounts()
            if (_manualImageIndexing.value && counts.pendingDownload == 0 && counts.pendingOcr == 0) {
                _manualImageIndexing.value = false
            }
            if (_manualSemanticIndexing.value && counts.pendingText == 0 && counts.pendingImageVec == 0) {
                _manualSemanticIndexing.value = false
            }
            refreshCounts()
        }
    }

    private fun refreshCounts() {
        val counts = ftsStore.getIndexingCounts()
        val semanticAllowed = canRunSemanticIndexing()
        val imageAllowed = canRunImageDownloadAndOcr()
        _state.update {
            it.copy(
                isPaused = _isPaused.value,
                autoIndexMode = autoIndexModeFlow.value,
                isCharging = isChargingFlow.value,
                isScreenOff = isScreenOffNow(),
                isManualSemanticIndexing = _manualSemanticIndexing.value,
                imageAutoIndexMode = imageAutoIndexModeFlow.value,
                isWifiConnected = isWifiConnectedFlow.value,
                isManualImageIndexing = _manualImageIndexing.value,
                isTextRunning = semanticAllowed && isTextRunningFlag.get(),
                isDownloadRunning = imageAllowed && isDownloadRunningFlag.get(),
                isImageVecRunning = semanticAllowed && isImageVecRunningFlag.get(),
                isBackfilling = !_isPaused.value && isBackfillingFlag.get(),
                activeBackend = modelManager.activeBackend,
                pendingTextCount = counts.pendingText,
                doneTextCount = counts.doneText,
                failedTextCount = counts.failedText,
                totalTextCount = counts.totalText,
                pendingDownloadCount = counts.pendingDownload,
                doneDownloadCount = counts.doneDownload,
                failedDownloadCount = counts.failedDownload,
                totalDownloadCount = counts.totalImages,
                doneOcrCount = counts.doneOcr,
                pendingOcrCount = counts.pendingOcr,
                pendingImageVecCount = counts.pendingImageVec,
                doneImageVecCount = counts.doneImageVec,
                failedImageVecCount = counts.failedImageVec,
                totalImageVecCount = counts.totalImages,
                imageCacheSizeBytes = imageProcessor.getCacheSizeBytes(),
                modelDownloadState = modelManager.downloadState.value
            )
        }
    }

    private fun toTextInput(record: UniversalRecord): RecordTextInput = RecordTextInput(
        recordId = record.id,
        title = recordDisplayTitle(record),
        author = record.authorName,
        authorId = record.authorId,
        bodyText = buildSearchableBody(record),
        imageUrls = ImageSearchProcessor.extractImageUrls(record),
        captureTime = record.captureTime,
        platform = record.platform.ifBlank { "unknown" },
        recordType = record.recordType,
        sourceApp = RecordContentPolicy.sourceApp(record)
    )

    companion object {
        private const val TAG = "SearchIndexing"
        private const val BACKFILL_CHUNK_SIZE = 200L
        private const val METADATA_BACKFILL_BATCH = 500
        private const val TEXT_BATCH_SIZE = 25
        private const val IMAGE_VEC_BATCH_SIZE = 12
        private const val DOWNLOAD_BATCH_SIZE = 18
        private const val DOWNLOAD_CONCURRENCY = 3
        private const val OCR_CONCURRENCY = 2
        private const val FLUSH_EVERY_N = 20
        private const val UI_REFRESH_EVERY_N = 5

        internal fun removeRecordsFromStores(
            recordIds: Collection<Long>,
            ftsStore: SearchFtsStore,
            reclaimSpace: Boolean = true,
            removeVectorKeys: (LongArray) -> Int,
            flushVectors: () -> Unit
        ): Int {
            val outcome = ftsStore.removeRecordsReturningOutcome(recordIds, reclaimSpace = false)
            val removed = if (outcome.staleVectorKeys.isEmpty()) {
                0
            } else {
                val count = removeVectorKeys(outcome.staleVectorKeys.toLongArray())
                if (count > 0) {
                    flushVectors()
                }
                count
            }
            if (reclaimSpace && outcome.deletedAny) {
                ftsStore.reclaimSpace()
            }
            return removed
        }

        /**
         * Guards GPU text-chunk writeback against concurrent cold-record pruning:
         * returns false and discards [vector] if the chunk row was already evicted.
         */
        internal fun commitChunkVectorIfPresent(
            ftsStore: SearchFtsStore,
            chunkId: Long,
            vector: FloatArray?,
            upsertChunkVector: (Long, FloatArray) -> Unit
        ): Boolean {
            if (!ftsStore.hasTextChunk(chunkId)) return false
            if (vector != null) {
                upsertChunkVector(chunkId, vector)
                ftsStore.markTextChunkVectorStatus(chunkId, IndexStatus.DONE)
            } else {
                ftsStore.markTextChunkVectorStatus(chunkId, IndexStatus.FAILED)
            }
            return true
        }

        /**
         * Guards GPU image-vector writeback against concurrent cold-record pruning:
         * returns false and discards [vector] if the image state row was already evicted.
         */
        internal fun commitImageVectorIfPresent(
            ftsStore: SearchFtsStore,
            imageId: Long,
            vector: FloatArray?,
            upsertImageVector: (Long, FloatArray) -> Unit
        ): Boolean {
            if (!ftsStore.hasImage(imageId)) return false
            if (vector != null) {
                upsertImageVector(imageId, vector)
                ftsStore.markImageVectorResult(imageId, IndexStatus.DONE)
            } else {
                ftsStore.markImageVectorResult(imageId, IndexStatus.FAILED)
            }
            return true
        }

        fun create(
            context: Context,
            store: BoxStore = ObjectBox.store,
            autoIndexModeFlow: StateFlow<SemanticAutoIndexMode> = RecordSettings.semanticAutoIndexMode,
            isChargingFlow: StateFlow<Boolean> = MutableStateFlow(false),
            isScreenOffFlow: StateFlow<Boolean> = MutableStateFlow(false),
            imageAutoIndexModeFlow: StateFlow<ImageAutoIndexMode> = RecordSettings.imageAutoIndexMode,
            isWifiConnectedFlow: StateFlow<Boolean> = MutableStateFlow(false),
            backendModeFlow: StateFlow<SemanticBackendMode> = RecordSettings.semanticBackendMode,
            imageCacheLimitBytesFlow: StateFlow<Long> = RecordSettings.imageCacheLimitBytes,
            isScreenOffNow: () -> Boolean = { isScreenOffFlow.value }
        ): SearchIndexingCoordinator {
            val appCtx = context.applicationContext
            val ftsDbFile = File(appCtx.filesDir, "search_index.db")
            val vectorFile = File(appCtx.filesDir, VectorIndexStore.VECTOR_INDEX_FILENAME)
            return SearchIndexingCoordinator(
                context = appCtx,
                store = store,
                ftsStore = SearchFtsStore(ftsDbFile.absolutePath),
                vectorStore = VectorIndexStore(vectorFile),
                modelManager = EmbeddingModelManager(appCtx, backendModeFlow),
                imageProcessor = ImageSearchProcessor(appCtx) { imageCacheLimitBytesFlow.value },
                autoIndexModeFlow = autoIndexModeFlow,
                isChargingFlow = isChargingFlow,
                isScreenOffFlow = isScreenOffFlow,
                imageAutoIndexModeFlow = imageAutoIndexModeFlow,
                isWifiConnectedFlow = isWifiConnectedFlow,
                backendModeFlow = backendModeFlow,
                imageCacheLimitBytesFlow = imageCacheLimitBytesFlow,
                isScreenOffNow = isScreenOffNow
            )
        }
    }
}
