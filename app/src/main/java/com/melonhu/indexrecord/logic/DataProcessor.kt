package com.melonhu.indexrecord.logic

import android.util.Log
import com.google.gson.JsonObject
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.reactive.DataSubscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.parser.zhihu.ZhihuFeedParser
import com.melonhu.indexrecord.parser.zhihu.ZhihuItemV2Parser

object DataProcessor {

    private const val TAG = "DataProcessor"
    private const val CHUNK_SIZE = 25L

    data class SyncProgress(
        val isRunning: Boolean,
        val total: Int,
        val processed: Int
    )

    private val _syncProgress = MutableStateFlow(SyncProgress(isRunning = false, total = 0, processed = 0))
    val syncProgress: StateFlow<SyncProgress> = _syncProgress

    // Completion state has process lifetime, not run lifetime; parsers remain stateless.
    private val persistenceContext = RecordPersistenceContext()
    private val processingRequests = Channel<Unit>(Channel.CONFLATED)
    private val processingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subscriptionLock = Any()
    private var observedStore: BoxStore? = null
    private var rawSubscription: DataSubscription? = null

    @Volatile
    private var lastObservedMaxRawId: Long = 0L
    @Volatile
    private var lastCompletedScanMaxId: Long = 0L
    private val pendingRetryRetained = AtomicBoolean(false)

    init {
        processingScope.launch {
            for (request in processingRequests) {
                val retryRetained = pendingRetryRetained.getAndSet(false)
                try {
                    processPendingData(retryRetained = retryRetained)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to process pending raw data; queued data is retained", e)
                }
            }
        }
    }

    /** Subscribes to newly inserted RawData so ingress providers need not depend on DataProcessor. */
    fun start(store: BoxStore = ObjectBox.store) {
        synchronized(subscriptionLock) {
            if (observedStore === store && rawSubscription != null) return
            rawSubscription?.cancel()
            observedStore = store
            lastObservedMaxRawId = 0L
            lastCompletedScanMaxId = 0L
            rawSubscription = store.subscribe(RawData::class.java).observer {
                onRawDataChanged(store)
            }
        }
        onRawDataChanged(store)
    }

    private fun onRawDataChanged(store: BoxStore) {
        val rawBox = store.boxFor(RawData::class.java)
        val maxId = latestActiveRawId(rawBox)
        if (maxId == 0L) {
            lastObservedMaxRawId = 0L
            lastCompletedScanMaxId = 0L
            return
        }
        if (maxId > lastObservedMaxRawId) {
            lastObservedMaxRawId = maxId
            requestProcessing(retryRetained = false)
        }
    }

    private fun latestActiveRawId(rawBox: Box<RawData>): Long {
        val query = rawBox.query(RawData_.isParsed.equal(false)).orderDesc(RawData_.id).build()
        return try {
            query.findFirst()?.id ?: 0L
        } finally {
            query.close()
        }
    }

    // 请求属于进程而非页面生命周期；合并突发请求，并保留处理结束前到达的唤醒。
    fun requestProcessing(retryRetained: Boolean = true) {
        if (retryRetained) pendingRetryRetained.set(true)
        processingRequests.trySend(Unit)
    }

    @Synchronized
    fun dismissPendingRawData(): Long {
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        val query = rawBox.query(RawData_.isParsed.equal(false)).build()
        val items = try {
            query.find()
        } finally {
            query.close()
        }
        if (items.isNotEmpty()) {
            items.forEach { it.isParsed = true }
            ObjectBox.store.runInTx {
                rawBox.put(items)
            }
        }
        lastObservedMaxRawId = 0L
        lastCompletedScanMaxId = 0L
        pendingRetryRetained.set(false)
        _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        return items.size.toLong()
    }

    @Synchronized
    fun clearFailedRawData(): Long {
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        val count = rawBox.count()
        if (count > 0L) rawBox.removeAll()
        lastObservedMaxRawId = 0L
        lastCompletedScanMaxId = 0L
        pendingRetryRetained.set(false)
        _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        return count
    }

    @Synchronized
    fun processPendingData() = processPendingData(retryRetained = true)

    @Synchronized
    fun processPendingData(retryRetained: Boolean) {
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        val recordBox = ObjectBox.store.boxFor(UniversalRecord::class.java)

        val queryBuilder = rawBox.query(
            if (retryRetained || lastCompletedScanMaxId == 0L) {
                RawData_.isParsed.equal(false)
            } else {
                RawData_.isParsed.equal(false).and(RawData_.id.greater(lastCompletedScanMaxId))
            }
        ).order(RawData_.id)
        val query = queryBuilder.build()
        var retainedOffset = 0L
        var processed = 0
        try {
            val initialCount = query.count().toInt()
            if (initialCount == 0) {
                if (latestActiveRawId(rawBox) == 0L) {
                    lastObservedMaxRawId = 0L
                    lastCompletedScanMaxId = 0L
                }
                _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
                return
            }

            Log.i(TAG, "Found $initialCount raw records. Starting chunked process (retryRetained=$retryRetained)...")

            var total = initialCount
            _syncProgress.value = SyncProgress(isRunning = true, total = total, processed = 0)

            val processing = objectBoxCaptureProcessing(CHUNK_SIZE)
            val recordRepository = ObjectBoxRecordRepository(recordBox)
            val persistence = RecordPersistence(recordRepository, persistenceContext)

            processing.prepare()
            while (true) {
                // 每次仅提取最多 CHUNK_SIZE 条，避免一次性加载所有巨型 JSON/HTML 导致 OOM
                // Failed/partial raws stay in ObjectBox. Skip them for this run, rather than
                // repeatedly selecting the first bad chunk and starving later captures.
                val chunk = query.find(retainedOffset, CHUNK_SIZE)
                if (chunk.isEmpty()) break

                val chunkMaxId = chunk.maxOf { it.id }
                if (chunkMaxId > lastObservedMaxRawId) {
                    lastObservedMaxRawId = chunkMaxId
                }
                if (chunkMaxId > lastCompletedScanMaxId) {
                    lastCompletedScanMaxId = chunkMaxId
                }

                val parsedItems = chunk.map { raw ->
                    processing.parse(raw, persistence) { e -> Log.e(TAG, "Failed to process raw ID: ${raw.id}", e) }
                        .also { capture -> raw.recordDiagnostic(capture) }
                }

                // 同一事务中写入有效记录，仅删除成功或主动忽略的 RawData。
                ObjectBox.store.runInTx {
                    val processedRawIds = processing.persist(parsedItems, persistence)
                    if (processedRawIds.isNotEmpty()) rawBox.remove(*processedRawIds)
                }
                val persisted = recordRepository.drainPersisted()
                RecordStorageEvents.notifyRecordsPersisted(persisted, recordRepository.drainSnapshotIds())
                // 入库量按平台汇总：漏斗最后一段必须是真实写进数据库的条数。
                persisted.groupBy { it.platform }.forEach { (platform, records) ->
                    DiagnosticsRecorder.recordWritten(platform, records.size)
                }
                retainedOffset += parsedItems.count { !it.result.consumeRaw }
                parsedItems.filter { !it.result.consumeRaw }.forEach { item ->
                    val raw = chunk.firstOrNull { it.id == item.rawId }
                    Log.w(TAG, "Retained raw ID ${item.rawId}: ${item.result.javaClass.simpleName}; diagnostics=${item.result.diagnostics.map { "${it.stage}: ${it.message}" }}; url=${raw?.url}")
                }

                processed += chunk.size
                total = maxOf(total, processed + query.count().toInt() - retainedOffset.toInt())
                _syncProgress.value = SyncProgress(isRunning = true, total = total, processed = processed.coerceAtMost(total))
            }
        } finally {
            query.close()
            _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        }
        Log.i(TAG, "Completed processing raw data. Processed count: $processed")
    }

    // --- 兼容旧版调用与单测门面 ---
    internal fun parseZhihuItemV2(itemObj: JsonObject, raw: RawData, defaultType: String? = null): UniversalRecord? {
        return ZhihuItemV2Parser.parse(itemObj, raw, defaultType)
    }

    internal fun parseZhihuNextRender(raw: RawData, cleanUrl: String): List<UniversalRecord> {
        return ZhihuFeedParser.parse(raw, cleanUrl)
    }
}
