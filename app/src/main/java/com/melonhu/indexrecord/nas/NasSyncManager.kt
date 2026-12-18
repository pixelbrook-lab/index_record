package com.melonhu.indexrecord.nas

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.logic.RecordStorageEvents
import com.melonhu.indexrecord.logic.RecordStorageObserver
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.logic.toExportRecord
import com.melonhu.indexrecord.logic.toExportSnapshot
import com.melonhu.indexrecord.search.SearchRuntime
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.Property
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal data class NasSyncStatus(
    val syncing: Boolean = false,
    val lastSyncAt: Long = 0L,
    val ackedRecordCount: Int = 0,
    val lastBatchSummary: String = "",
    val lastError: String? = null
)

internal data class NasDashboardState(
    val loading: Boolean = false,
    val online: Boolean = false,
    val localTotalRecords: Long = 0L,
    val pendingLocalRecords: Long = 0L,
    val remoteStatus: NasRemoteStatus? = null,
    val lastCheckedAt: Long = 0L,
    val probeError: String? = null
)

internal data class NasPruneResult(
    val prunedCount: Int,
    val skippedReason: String? = null,
    val prunedSnapshotCount: Int = 0
)

internal data class PruneCandidate(
    val id: Long,
    val platform: String,
    val platformId: String,
    val captureTime: Long
)

/**
 * Isolated NAS incremental sync observer & two-phase cold record pruner.
 * Listens to RecordStorageEvents after committed ObjectBox writes and never blocks the main thread or parsers.
 */
internal object NasSyncManager {
    private const val TAG = "NasSyncManager"
    private const val SYNC_STREAM_PAGE_SIZE = 150L
    private const val PUSH_BATCH_SIZE = 150
    private const val PUSH_BATCH_MAX_BYTES = 3 * 1024 * 1024
    private const val CURSOR_FLUSH_INTERVAL = 450
    private const val MAX_BATCH_RETRIES = 5
    private const val INCREMENTAL_BATCH_RETRIES = 2
    private const val INCREMENTAL_DEBOUNCE_MS = 1_500L
    private const val CURSOR_PERSIST_DEBOUNCE_MS = 5_000L
    private const val MAX_PENDING_INCREMENTAL_BUFFER = 2_000
    private const val MAX_INCREMENTAL_RETRY_ROUNDS = 3
    private const val SNAPSHOT_QUERY_BATCH_SIZE = 200
    private const val VERIFY_SAMPLE_SIZE = 20
    private const val DASHBOARD_MIN_REFRESH_MS = 20_000L
    private const val AUTO_PRUNE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val autoPruneGuardLock = Any()
    private val incrementalBufferLock = Any()
    private val cursorFlushLock = Any()

    @Volatile
    private var autoPruneScheduled = false

    @Volatile
    private var networkCallbackRegistered = false

    @Volatile
    private var lastKnownWifiState: Boolean? = null

    private val pendingIncrementalRecords = LinkedHashMap<String, ExportRecord>()
    private val pendingIncrementalIdentities = HashSet<RecordIdentity>()
    private var incrementalFlushJob: Job? = null
    private var incrementalRetryRound: Int = 0
    private var cursorFlushJob: Job? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var stateStore: NasSyncStateStore? = null

    @Volatile
    private var cursorLoadedDeferred: CompletableDeferred<NasSyncCursorState>? = null

    @Volatile
    internal var resolver: NasEndpointResolver = NasEndpointResolver()
        private set

    @Volatile
    internal var apiClient: NasApiClient = NasApiClient(resolver)
        private set

    private val _syncStatus = MutableStateFlow(NasSyncStatus())
    val syncStatus: StateFlow<NasSyncStatus> = _syncStatus.asStateFlow()

    private val _dashboardState = MutableStateFlow(NasDashboardState())
    val dashboardState: StateFlow<NasDashboardState> = _dashboardState.asStateFlow()

    private val observer = object : RecordStorageObserver {
        override fun onRecordsPersisted(records: List<UniversalRecord>) {
            if (records.isEmpty()) return
            val cfg = NasSettings.current()
            if (!cfg.isConfigured || !cfg.autoSyncEnabled) return
            val exportRecords = records.map { it.toExportRecord() }
            val touchedIdentities = records.asSequence()
                .map { it.identity }
                .filter { it.platform.isNotBlank() && it.contentId.isNotBlank() }
                .toHashSet()
            enqueueIncrementalRecords(exportRecords, touchedIdentities)
        }

        override fun onDatabaseCleared() {
            synchronized(incrementalBufferLock) {
                pendingIncrementalRecords.clear()
                pendingIncrementalIdentities.clear()
                incrementalFlushJob?.cancel()
                incrementalFlushJob = null
                incrementalRetryRound = 0
            }
            cancelScheduledCursorFlush()
            stateStore?.clear()
            _syncStatus.value = NasSyncStatus()
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext ?: context
        appContext = ctx
        NasSettings.init(ctx)
        resolver = NasEndpointResolver(isWifiProvider = { isWifiConnected(ctx) })
        apiClient = NasApiClient(resolver)
        val store = NasSyncStateStore(File(ctx.filesDir, "nas_sync_cursor.json"))
        stateStore = store
        val loadDeferred = CompletableDeferred<NasSyncCursorState>()
        cursorLoadedDeferred = loadDeferred

        RecordStorageEvents.registerObserver(observer)
        registerNetworkCallback(ctx)

        // Never parse potentially ~10MB nas_sync_cursor.json synchronously on Application.onCreate() main thread
        scope.launch {
            val loaded = runCatching { store.load() }.getOrElse { NasSyncCursorState() }
            _syncStatus.value = _syncStatus.value.copy(
                lastSyncAt = loaded.lastSyncAt,
                ackedRecordCount = loaded.ackedRecords.size
            )
            loadDeferred.complete(loaded)
            maybeTriggerWeeklyAutoPruneAsync()
        }
    }

    private suspend fun awaitCursorLoaded(cursorStore: NasSyncStateStore): NasSyncCursorState {
        val deferred = cursorLoadedDeferred
        if (deferred != null && !deferred.isCompleted) {
            runCatching { deferred.await() }
        }
        return cursorStore.load()
    }

    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        lastKnownWifiState = isWifiConnected(context)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handleNetworkTransition(context, networkAvailable = true)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val wifiNow = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    if (lastKnownWifiState != wifiNow) {
                        lastKnownWifiState = wifiNow
                        handleNetworkTransition(context, networkAvailable = true)
                    }
                }

                override fun onLost(network: Network) {
                    lastKnownWifiState = isWifiConnected(context)
                    resolver.invalidateCache()
                }
            })
            networkCallbackRegistered = true
        }.onFailure { t ->
            runCatching { Log.w(TAG, "Failed to register NAS sync network callback", t) }
        }
    }

    private fun handleNetworkTransition(context: Context, networkAvailable: Boolean) {
        lastKnownWifiState = isWifiConnected(context)
        resolver.invalidateCache()
        if (!networkAvailable) return
        val hasPending = synchronized(incrementalBufferLock) {
            if (pendingIncrementalRecords.isNotEmpty()) {
                incrementalRetryRound = 0
                true
            } else {
                false
            }
        }
        if (hasPending) {
            scheduleIncrementalFlush(delayMs = 500L)
        }
    }

    private fun enqueueIncrementalRecords(
        exportRecords: List<ExportRecord>,
        touchedIdentities: Set<RecordIdentity>
    ) {
        val flushImmediately = synchronized(incrementalBufferLock) {
            for (rec in exportRecords) {
                val key = NasSyncCursorState.recordKey(rec.platform, rec.platformId)
                pendingIncrementalRecords[key] = rec
            }
            while (pendingIncrementalRecords.size > MAX_PENDING_INCREMENTAL_BUFFER) {
                val oldestKey = pendingIncrementalRecords.keys.firstOrNull() ?: break
                pendingIncrementalRecords.remove(oldestKey)
            }
            pendingIncrementalIdentities.addAll(touchedIdentities)
            incrementalRetryRound = 0
            pendingIncrementalRecords.size >= PUSH_BATCH_SIZE
        }
        scheduleIncrementalFlush(delayMs = if (flushImmediately) 0L else INCREMENTAL_DEBOUNCE_MS)
    }

    private fun scheduleIncrementalFlush(delayMs: Long) {
        synchronized(incrementalBufferLock) {
            incrementalFlushJob?.cancel()
            incrementalFlushJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                drainIncrementalBuffer()
            }
        }
    }

    private suspend fun drainIncrementalBuffer() {
        val drainedRecords: List<ExportRecord>
        val drainedIdentities: Set<RecordIdentity>
        synchronized(incrementalBufferLock) {
            if (pendingIncrementalRecords.isEmpty()) return
            drainedRecords = ArrayList(pendingIncrementalRecords.values)
            drainedIdentities = HashSet(pendingIncrementalIdentities)
            pendingIncrementalRecords.clear()
            pendingIncrementalIdentities.clear()
        }
        pushIncrementalRecords(drainedRecords, drainedIdentities)
    }

    private fun scheduleDebouncedCursorFlush(cursorStore: NasSyncStateStore) {
        synchronized(cursorFlushLock) {
            cursorFlushJob?.cancel()
            cursorFlushJob = scope.launch {
                delay(CURSOR_PERSIST_DEBOUNCE_MS)
                runCatching { cursorStore.flush() }
            }
        }
    }

    private fun cancelScheduledCursorFlush() {
        synchronized(cursorFlushLock) {
            cursorFlushJob?.cancel()
            cursorFlushJob = null
        }
    }

    fun onConfigChanged() {
        resolver.invalidateCache()
        NasDetailFallback.clearCache()
        _dashboardState.value = _dashboardState.value.copy(lastCheckedAt = 0L, probeError = null)
        val hasPending = synchronized(incrementalBufferLock) { pendingIncrementalRecords.isNotEmpty() }
        if (hasPending) {
            scheduleIncrementalFlush(delayMs = 300L)
        }
    }

    fun refreshDashboardStatusAsync(force: Boolean = false) {
        scope.launch {
            refreshDashboardStatus(force = force)
        }
    }

    internal fun computeLocalSyncCounts(
        localRecords: Sequence<UniversalRecord>,
        cursor: NasSyncCursorState
    ): Pair<Long, Long> {
        var total = 0L
        var pending = 0L
        for (rec in localRecords) {
            total += 1L
            if (cursor.needsSync(rec)) {
                pending += 1L
            }
        }
        return total to pending
    }

    private suspend fun countLocalTotalAndPending(
        store: BoxStore,
        cursor: NasSyncCursorState
    ): Pair<Long, Long> {
        val recordBox = store.boxFor(UniversalRecord::class.java)
        var total = 0L
        var pending = 0L
        streamBoxPagesById(recordBox, UniversalRecord_.id, { it.id }, SYNC_STREAM_PAGE_SIZE) { rec ->
            total += 1L
            if (cursor.needsSync(rec)) {
                pending += 1L
            }
        }
        return total to pending
    }

    suspend fun refreshDashboardStatus(
        force: Boolean = false,
        store: BoxStore = ObjectBox.store
    ): NasDashboardState {
        val cfg = NasSettings.current()
        val now = System.currentTimeMillis()
        val prev = _dashboardState.value
        val cursor = stateStore?.let { awaitCursorLoaded(it) } ?: NasSyncCursorState()
        val (localCount, pendingCount) = runCatching {
            countLocalTotalAndPending(store, cursor)
        }.getOrElse {
            val fallbackTotal = runCatching { store.boxFor(UniversalRecord::class.java).count() }
                .getOrDefault(prev.localTotalRecords)
            fallbackTotal to prev.pendingLocalRecords.coerceAtMost(fallbackTotal)
        }

        if (!cfg.isConfigured) {
            val empty = NasDashboardState(
                loading = false,
                online = false,
                localTotalRecords = localCount,
                pendingLocalRecords = pendingCount,
                remoteStatus = null,
                lastCheckedAt = now,
                probeError = null
            )
            _dashboardState.value = empty
            return empty
        }
        if (!force && prev.loading) {
            return prev
        }
        if (!force && prev.lastCheckedAt > 0L && (now - prev.lastCheckedAt) < DASHBOARD_MIN_REFRESH_MS) {
            val refreshedCounts = prev.copy(localTotalRecords = localCount, pendingLocalRecords = pendingCount)
            _dashboardState.value = refreshedCounts
            return refreshedCounts
        }

        _dashboardState.value = prev.copy(
            loading = true,
            localTotalRecords = localCount,
            pendingLocalRecords = pendingCount
        )

        val remoteRes = runCatching { apiClient.fetchSyncStatus(cfg, forceRefresh = force) }
        remoteRes.exceptionOrNull()?.let { if (it is CancellationException) throw it }

        val updated = remoteRes.fold(
            onSuccess = { remote ->
                NasDashboardState(
                    loading = false,
                    online = true,
                    localTotalRecords = localCount,
                    pendingLocalRecords = pendingCount,
                    remoteStatus = remote,
                    lastCheckedAt = System.currentTimeMillis(),
                    probeError = null
                )
            },
            onFailure = { err ->
                NasDashboardState(
                    loading = false,
                    online = false,
                    localTotalRecords = localCount,
                    pendingLocalRecords = pendingCount,
                    remoteStatus = prev.remoteStatus,
                    lastCheckedAt = System.currentTimeMillis(),
                    probeError = err.message ?: err.javaClass.simpleName
                )
            }
        )
        _dashboardState.value = updated
        return updated
    }

    suspend fun retryNasFailedQueues(queue: String = "all"): Result<NasRetryQueuesResponse> {
        val result = runCatching {
            val cfg = NasSettings.current()
            if (!cfg.isConfigured) error("NAS 协同未开启或配置不完整")
            val res = apiClient.retryFailedQueues(cfg, queue = queue)
            refreshDashboardStatus(force = true)
            res
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    internal fun shouldRunWeeklyAutoPrune(
        cfg: NasConfigSnapshot,
        nowMillis: Long,
        isWifi: Boolean,
        isCharging: Boolean,
        isSyncing: Boolean
    ): Boolean {
        if (!cfg.isConfigured || !cfg.autoPruneEnabled) return false
        if (isSyncing) return false
        if (!isWifi || !isCharging) return false
        if (cfg.lastAutoPruneAt > 0L && (nowMillis - cfg.lastAutoPruneAt) < AUTO_PRUNE_INTERVAL_MS) return false
        return true
    }

    fun maybeTriggerWeeklyAutoPruneAsync() {
        val ctx = appContext ?: return
        val cfg = NasSettings.current()
        val now = System.currentTimeMillis()
        if (!shouldRunWeeklyAutoPrune(cfg, now, isWifiConnected(ctx), isCharging(ctx), _syncStatus.value.syncing)) {
            return
        }
        synchronized(autoPruneGuardLock) {
            if (autoPruneScheduled) return
            autoPruneScheduled = true
        }
        scope.launch {
            try {
                val res = pruneColdRecords(cfg.pruneRetentionDays)
                if (res.skippedReason == null || res.prunedCount > 0) {
                    NasSettings.update { it.copy(lastAutoPruneAt = System.currentTimeMillis()) }
                    val snapMsg = if (res.prunedSnapshotCount > 0) "、${res.prunedSnapshotCount} 份快照" else ""
                    _syncStatus.value = _syncStatus.value.copy(
                        lastBatchSummary = "每周自动瘦身完成：已释放 ${res.prunedCount} 条已归档冷记录$snapMsg"
                    )
                    refreshDashboardStatus(force = true)
                }
            } finally {
                synchronized(autoPruneGuardLock) {
                    autoPruneScheduled = false
                }
            }
        }
    }

    internal fun formatPrimarySettingsSubtitle(
        cfg: NasConfigSnapshot,
        sync: NasSyncStatus,
        dashboard: NasDashboardState,
        defaultDesc: String
    ): String {
        if (!cfg.enabled) return defaultDesc
        if (!cfg.isConfigured) return "已开启 · 待完成地址与令牌配置"
        if (sync.syncing) {
            val total = dashboard.localTotalRecords
            return if (total > 0L) {
                "同步中 · 已入库 ${sync.ackedRecordCount} / $total 条"
            } else {
                "同步中 · 已入库 ${sync.ackedRecordCount} 条"
            }
        }
        val remote = dashboard.remoteStatus
        if (dashboard.online && remote != null) {
            val pending = dashboard.pendingLocalRecords
            val shadowTag = if (remote.shadowActive) " · 显卡建库中" else ""
            return if (pending == 0L) {
                "在线 · 已全部同步（NAS ${remote.recordsCount} 条）$shadowTag"
            } else {
                "在线 · 剩余 $pending 条待同步$shadowTag"
            }
        }
        if (dashboard.probeError != null || sync.lastError != null) {
            return "连接异常 · 已入库 ${sync.ackedRecordCount} 条"
        }
        return if (dashboard.pendingLocalRecords > 0L) {
            "已就绪 · 待同步 ${dashboard.pendingLocalRecords} 条"
        } else {
            "已就绪 · 已入库 ${sync.ackedRecordCount} 条"
        }
    }

    suspend fun testConnection(): Result<NasCapabilities> {
        val result = runCatching {
            val cfg = NasSettings.current()
            if (cfg.bearerToken.isBlank()) error("请先填写 Bearer Token")
            if (cfg.lanBaseUrl.isBlank() && cfg.wanBaseUrl.isBlank()) error("请先填写局域网或外网 NAS 地址")
            apiClient.fetchCapabilities(cfg, forceRefresh = true)
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    fun triggerFullCatchupSyncAsync() {
        _syncStatus.value = _syncStatus.value.copy(lastError = null)
        scope.launch {
            syncAllPending(forceBypassConditions = true)
        }
    }

    internal suspend fun pushBatchWithRetry(
        cfg: NasConfigSnapshot,
        records: List<ExportRecord>,
        snapshots: List<ExportSnapshot>,
        deviceName: String,
        maxRetries: Int = MAX_BATCH_RETRIES,
        backoffMs: LongArray = longArrayOf(1_000L, 2_000L, 4_000L, 6_000L, 10_000L),
        publishRetryNotice: Boolean = true,
        pushAction: (NasConfigSnapshot, List<ExportRecord>, List<ExportSnapshot>, String) -> NasPushResponse = { c, r, s, d ->
            apiClient.pushBatch(c, r, s, deviceName = d)
        },
        onInvalidateRoute: () -> Unit = { resolver.invalidateCache() }
    ): NasPushResponse {
        var lastErr: Throwable? = null
        for (attempt in 0..maxRetries) {
            try {
                return pushAction(cfg, records, snapshots, deviceName)
            } catch (err: Throwable) {
                if (err is CancellationException) throw err
                val msg = err.message.orEmpty()
                val isAuthOrClientErr = msg.contains("HTTP 401") ||
                    msg.contains("HTTP 403") ||
                    msg.contains("HTTP 400") ||
                    msg.contains("HTTP 422")
                if (isAuthOrClientErr || attempt >= maxRetries) {
                    throw err
                }
                lastErr = err
                onInvalidateRoute()
                val waitMs = backoffMs[attempt.coerceAtMost(backoffMs.lastIndex)]
                if (publishRetryNotice) {
                    _syncStatus.value = _syncStatus.value.copy(
                        lastBatchSummary = "网络短暂波动，${(waitMs / 1000).coerceAtLeast(1)}秒后自动重试 (${attempt + 1}/$maxRetries)…",
                        lastError = null
                    )
                }
                delay(waitMs)
            }
        }
        throw lastErr ?: IllegalStateException("同步推送失败")
    }

    suspend fun syncAllPending(
        forceBypassConditions: Boolean = false,
        store: BoxStore = ObjectBox.store
    ): Result<String> = syncMutex.withLock {
        val cfg = NasSettings.current()
        if (!cfg.isConfigured) return@withLock Result.failure(IllegalStateException("NAS 协同未开启或配置不完整"))
        if (!forceBypassConditions && !checkSyncConditions(cfg)) {
            return@withLock Result.success("当前不满足 Wi-Fi/充电同步策略，已暂缓")
        }
        val cursorStore = stateStore ?: return@withLock Result.failure(IllegalStateException("同步游标未初始化"))
        val initialCursor = awaitCursorLoaded(cursorStore)
        cancelScheduledCursorFlush()
        _syncStatus.value = _syncStatus.value.copy(
            syncing = true,
            lastBatchSummary = "正在扫描待同步记录…",
            lastError = null
        )

        return@withLock try {
            val result = runCatching {
                val recordBox = store.boxFor(UniversalRecord::class.java)
                val snapshotBox = store.boxFor(RecordSnapshot::class.java)
                val totalLocalRecords = recordBox.count()
                val totalLocalSnapshots = snapshotBox.count()

                var scannedRecords = 0L
                var scannedSnapshots = 0L
                var totalInserted = 0
                var totalMerged = 0
                var totalSnaps = 0
                var pushedRecords = 0
                var pushedSnapshots = 0
                var unsavedSinceFlush = 0
                val device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"

                val recordBatch = ArrayList<ExportRecord>(PUSH_BATCH_SIZE)
                var recordBatchBytes = 0L

                suspend fun flushRecordBatch() {
                    if (recordBatch.isEmpty()) return
                    val resp = pushBatchWithRetry(cfg, recordBatch, emptyList(), deviceName = device)
                    val maxCap = recordBatch.maxOfOrNull { it.captureTime } ?: 0L
                    val captureMap = HashMap<String, Long>(recordBatch.size)
                    val sigMap = HashMap<String, String>(recordBatch.size)
                    for (r in recordBatch) {
                        val key = NasSyncCursorState.recordKey(r.platform, r.platformId)
                        captureMap[key] = r.captureTime
                        sigMap[key] = NasSyncCursorState.computeExportRecordSignature(r)
                    }
                    unsavedSinceFlush += resp.ackedRecordKeys.size
                    val shouldPersist = unsavedSinceFlush >= CURSOR_FLUSH_INTERVAL
                    if (shouldPersist) unsavedSinceFlush = 0
                    val updated = cursorStore.recordAcked(
                        ackedRecordKeys = resp.ackedRecordKeys,
                        ackedSnapshotKeys = emptyList(),
                        maxCaptureTime = maxCap,
                        persistNow = shouldPersist,
                        recordCaptureTimes = captureMap,
                        recordSignatures = sigMap
                    )
                    totalInserted += resp.recordsInserted
                    totalMerged += resp.recordsMerged
                    pushedRecords += recordBatch.size
                    recordBatch.clear()
                    recordBatchBytes = 0L
                    _syncStatus.value = _syncStatus.value.copy(
                        lastSyncAt = updated.lastSyncAt,
                        ackedRecordCount = updated.ackedRecords.size,
                        lastBatchSummary = "正在同步记录：已扫描 $scannedRecords/$totalLocalRecords，已推送 $pushedRecords 条"
                    )
                    _dashboardState.value = _dashboardState.value.copy(
                        localTotalRecords = totalLocalRecords,
                        pendingLocalRecords = (_dashboardState.value.pendingLocalRecords - resp.ackedRecordKeys.size.toLong()).coerceAtLeast(0L)
                    )
                }

                streamBoxPagesById(recordBox, UniversalRecord_.id, { it.id }, SYNC_STREAM_PAGE_SIZE) { rec ->
                    scannedRecords += 1L
                    if (initialCursor.needsSync(rec)) {
                        val exported = rec.toExportRecord()
                        val itemBytes = estimateRecordBytes(exported)
                        if (recordBatch.isNotEmpty() && (recordBatch.size >= PUSH_BATCH_SIZE || recordBatchBytes + itemBytes > PUSH_BATCH_MAX_BYTES)) {
                            flushRecordBatch()
                        }
                        recordBatch.add(exported)
                        recordBatchBytes += itemBytes
                        if (recordBatch.size >= PUSH_BATCH_SIZE || recordBatchBytes >= PUSH_BATCH_MAX_BYTES) {
                            flushRecordBatch()
                        }
                    }
                }
                flushRecordBatch()

                val snapshotBatch = ArrayList<ExportSnapshot>(PUSH_BATCH_SIZE)
                var snapshotBatchBytes = 0L

                suspend fun flushSnapshotBatch() {
                    if (snapshotBatch.isEmpty()) return
                    val resp = pushBatchWithRetry(cfg, emptyList(), snapshotBatch, deviceName = device)
                    unsavedSinceFlush += resp.ackedSnapshotKeys.size
                    val shouldPersist = unsavedSinceFlush >= CURSOR_FLUSH_INTERVAL
                    if (shouldPersist) unsavedSinceFlush = 0
                    val updated = cursorStore.recordAcked(
                        ackedRecordKeys = emptyList(),
                        ackedSnapshotKeys = resp.ackedSnapshotKeys,
                        maxCaptureTime = 0L,
                        persistNow = shouldPersist
                    )
                    totalSnaps += resp.snapshotsInserted
                    pushedSnapshots += snapshotBatch.size
                    snapshotBatch.clear()
                    snapshotBatchBytes = 0L
                    _syncStatus.value = _syncStatus.value.copy(
                        lastSyncAt = updated.lastSyncAt,
                        ackedRecordCount = updated.ackedRecords.size,
                        lastBatchSummary = "正在同步快照：已扫描 $scannedSnapshots/$totalLocalSnapshots，已推送 $pushedSnapshots 份"
                    )
                }

                streamBoxPagesById(snapshotBox, RecordSnapshot_.id, { it.id }, SYNC_STREAM_PAGE_SIZE) { snap ->
                    scannedSnapshots += 1L
                    if (snap.key.isNotBlank() && snap.key !in initialCursor.ackedSnapshotKeys) {
                        val exported = snap.toExportSnapshot()
                        val itemBytes = estimateSnapshotBytes(exported)
                        if (snapshotBatch.isNotEmpty() && (snapshotBatch.size >= PUSH_BATCH_SIZE || snapshotBatchBytes + itemBytes > PUSH_BATCH_MAX_BYTES)) {
                            flushSnapshotBatch()
                        }
                        snapshotBatch.add(exported)
                        snapshotBatchBytes += itemBytes
                        if (snapshotBatch.size >= PUSH_BATCH_SIZE || snapshotBatchBytes >= PUSH_BATCH_MAX_BYTES) {
                            flushSnapshotBatch()
                        }
                    }
                }
                flushSnapshotBatch()

                if (pushedRecords == 0 && pushedSnapshots == 0) {
                    val summary = "所有记录与快照均已同步至 NAS"
                    _syncStatus.value = _syncStatus.value.copy(
                        syncing = false,
                        lastBatchSummary = summary,
                        lastError = null
                    )
                    return@runCatching summary
                }

                val summary = "同步完成：新增 $totalInserted、合并 $totalMerged、快照 $totalSnaps"
                _syncStatus.value = _syncStatus.value.copy(
                    syncing = false,
                    lastBatchSummary = summary,
                    lastError = null
                )
                runCatching { refreshDashboardStatus(force = true, store = store) }
                summary
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            result.onFailure { err ->
                runCatching { Log.w(TAG, "NAS catchup sync failed", err) }
                val savedAcked = _syncStatus.value.ackedRecordCount
                _syncStatus.value = _syncStatus.value.copy(
                    syncing = false,
                    lastBatchSummary = if (savedAcked > 0) "同步已中断，断点已保存（已入库 $savedAcked 条）" else "",
                    lastError = err.message ?: err.javaClass.simpleName
                )
            }
        } finally {
            runCatching { cursorStore.flush() }
        }
    }

    internal fun estimateRecordBytes(r: ExportRecord): Long =
        (r.title.length.toLong() + r.content.length + r.extraMetadata.length + r.sourceUrl.length + r.authorName.length) * 2L + 512L

    internal fun estimateSnapshotBytes(s: ExportSnapshot): Long =
        (s.recordJson.length.toLong() + s.key.length) * 2L + 256L

    internal fun <T> chunkItemsByCountAndBytes(
        items: List<T>,
        maxCount: Int = PUSH_BATCH_SIZE,
        maxBytes: Long = PUSH_BATCH_MAX_BYTES.toLong(),
        sizeOf: (T) -> Long
    ): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        val out = ArrayList<List<T>>()
        var cur = ArrayList<T>()
        var curBytes = 0L
        for (item in items) {
            val sz = sizeOf(item).coerceAtLeast(1L)
            if (cur.isNotEmpty() && (cur.size >= maxCount || curBytes + sz > maxBytes)) {
                out.add(cur)
                cur = ArrayList()
                curBytes = 0L
            }
            cur.add(item)
            curBytes += sz
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    private suspend inline fun <T> streamBoxPagesById(
        box: Box<T>,
        idProp: Property<T>,
        idOf: (T) -> Long,
        pageSize: Long = SYNC_STREAM_PAGE_SIZE,
        consumer: suspend (T) -> Unit
    ) {
        val query = box.query().greater(idProp, 0L).order(idProp).build()
        try {
            var lastId = 0L
            while (true) {
                query.setParameter(idProp, lastId)
                val page = query.find(0L, pageSize)
                if (page.isEmpty()) break
                for (item in page) consumer(item)
                lastId = idOf(page.last())
            }
        } finally {
            query.close()
        }
    }

    internal fun isRelatedUnackedSnapshot(
        snapshot: RecordSnapshot,
        touchedIdentities: Set<RecordIdentity>,
        ackedSnapshotKeys: Set<String>
    ): Boolean {
        if (snapshot.key.isBlank() || snapshot.platform.isBlank() || snapshot.identityId.isBlank()) return false
        if (snapshot.key in ackedSnapshotKeys) return false
        return RecordIdentity.of(snapshot.platform, snapshot.identityId) in touchedIdentities
    }

    internal fun collectRelatedUnackedSnapshots(
        records: List<UniversalRecord>,
        snapshots: Iterable<RecordSnapshot>,
        ackedSnapshotKeys: Set<String>
    ): List<RecordSnapshot> {
        if (records.isEmpty()) return emptyList()
        val touchedIdentities = records.asSequence()
            .map { it.identity }
            .filter { it.platform.isNotBlank() && it.contentId.isNotBlank() }
            .toHashSet()
        if (touchedIdentities.isEmpty()) return emptyList()
        return snapshots.filter { snap ->
            isRelatedUnackedSnapshot(snap, touchedIdentities, ackedSnapshotKeys)
        }
    }

    private fun queryRelatedUnackedSnapshots(
        touchedIdentities: Set<RecordIdentity>,
        ackedSnapshotKeys: Set<String>
    ): List<ExportSnapshot> {
        if (touchedIdentities.isEmpty()) return emptyList()
        val snapshotBox = ObjectBox.store.boxFor(RecordSnapshot::class.java)
        val seenKeys = HashSet<String>()
        val out = ArrayList<ExportSnapshot>()
        val byPlatform = touchedIdentities.groupBy { it.platform }
        for ((platform, identities) in byPlatform) {
            val lookupIds = LinkedHashSet<String>()
            for (identity in identities) {
                lookupIds.add(identity.contentId)
                lookupIds.addAll(identity.storageIds())
            }
            for (batch in lookupIds.chunked(SNAPSHOT_QUERY_BATCH_SIZE)) {
                val query = snapshotBox.query()
                    .equal(RecordSnapshot_.platform, platform, StringOrder.CASE_SENSITIVE)
                    .`in`(RecordSnapshot_.identityId, batch.toTypedArray(), StringOrder.CASE_SENSITIVE)
                    .build()
                try {
                    for (snap in query.find()) {
                        if (isRelatedUnackedSnapshot(snap, touchedIdentities, ackedSnapshotKeys) && seenKeys.add(snap.key)) {
                            out.add(snap.toExportSnapshot())
                        }
                    }
                } finally {
                    query.close()
                }
            }
        }
        return out
    }

    private suspend fun pushIncrementalRecords(
        records: List<ExportRecord>,
        touchedIdentities: Set<RecordIdentity> = records.asSequence()
            .map { RecordIdentity.of(it.platform, it.platformId) }
            .filter { it.platform.isNotBlank() && it.contentId.isNotBlank() }
            .toHashSet()
    ) = syncMutex.withLock {
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.autoSyncEnabled) return@withLock
        if (!checkSyncConditions(cfg)) {
            // Re-buffer so records captured off-Wi-Fi/off-charger are not silently dropped
            requeueFailedIncrementalRecords(records, touchedIdentities, scheduleRetry = false)
            return@withLock
        }
        val cursorStore = stateStore ?: return@withLock
        val device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"

        _syncStatus.value = _syncStatus.value.copy(syncing = true, lastError = null)
        val ackedKeysSoFar = HashSet<String>()
        val pushResult = runCatching {
            val cursor = awaitCursorLoaded(cursorStore)
            val relatedSnapshots = runCatching {
                queryRelatedUnackedSnapshots(touchedIdentities, cursor.ackedSnapshotKeys)
            }.getOrDefault(emptyList())

            var totalAckedRecords = 0
            var latestState = cursor
            val incrementalBackoff = longArrayOf(800L, 2_000L)

            val totalRecordsBytes = records.sumOf { estimateRecordBytes(it) }
            val totalSnapshotsBytes = relatedSnapshots.sumOf { estimateSnapshotBytes(it) }
            val canSendCombined = records.size + relatedSnapshots.size <= PUSH_BATCH_SIZE &&
                totalRecordsBytes + totalSnapshotsBytes <= PUSH_BATCH_MAX_BYTES

            if (canSendCombined) {
                val resp = pushBatchWithRetry(
                    cfg = cfg,
                    records = records,
                    snapshots = relatedSnapshots,
                    deviceName = device,
                    maxRetries = INCREMENTAL_BATCH_RETRIES,
                    backoffMs = incrementalBackoff,
                    publishRetryNotice = false
                )
                val maxCap = records.maxOfOrNull { it.captureTime } ?: 0L
                val captureMap = HashMap<String, Long>(records.size)
                val sigMap = HashMap<String, String>(records.size)
                for (r in records) {
                    val key = NasSyncCursorState.recordKey(r.platform, r.platformId)
                    captureMap[key] = r.captureTime
                    sigMap[key] = NasSyncCursorState.computeExportRecordSignature(r)
                }
                latestState = cursorStore.recordAcked(
                    ackedRecordKeys = resp.ackedRecordKeys,
                    ackedSnapshotKeys = resp.ackedSnapshotKeys,
                    maxCaptureTime = maxCap,
                    persistNow = false,
                    recordCaptureTimes = captureMap,
                    recordSignatures = sigMap
                )
                ackedKeysSoFar.addAll(resp.ackedRecordKeys)
                totalAckedRecords += resp.ackedRecordKeys.size
            } else {
                for (chunk in chunkItemsByCountAndBytes(records, sizeOf = ::estimateRecordBytes)) {
                    val resp = pushBatchWithRetry(
                        cfg = cfg,
                        records = chunk,
                        snapshots = emptyList(),
                        deviceName = device,
                        maxRetries = INCREMENTAL_BATCH_RETRIES,
                        backoffMs = incrementalBackoff,
                        publishRetryNotice = false
                    )
                    val maxCap = chunk.maxOfOrNull { it.captureTime } ?: 0L
                    val captureMap = HashMap<String, Long>(chunk.size)
                    val sigMap = HashMap<String, String>(chunk.size)
                    for (r in chunk) {
                        val key = NasSyncCursorState.recordKey(r.platform, r.platformId)
                        captureMap[key] = r.captureTime
                        sigMap[key] = NasSyncCursorState.computeExportRecordSignature(r)
                    }
                    latestState = cursorStore.recordAcked(
                        ackedRecordKeys = resp.ackedRecordKeys,
                        ackedSnapshotKeys = emptyList(),
                        maxCaptureTime = maxCap,
                        persistNow = false,
                        recordCaptureTimes = captureMap,
                        recordSignatures = sigMap
                    )
                    ackedKeysSoFar.addAll(resp.ackedRecordKeys)
                    totalAckedRecords += resp.ackedRecordKeys.size
                    _syncStatus.value = _syncStatus.value.copy(
                        lastSyncAt = latestState.lastSyncAt,
                        ackedRecordCount = latestState.ackedRecords.size
                    )
                }
                for (snapChunk in chunkItemsByCountAndBytes(relatedSnapshots, sizeOf = ::estimateSnapshotBytes)) {
                    val resp = pushBatchWithRetry(
                        cfg = cfg,
                        records = emptyList(),
                        snapshots = snapChunk,
                        deviceName = device,
                        maxRetries = INCREMENTAL_BATCH_RETRIES,
                        backoffMs = incrementalBackoff,
                        publishRetryNotice = false
                    )
                    latestState = cursorStore.recordAcked(
                        ackedRecordKeys = emptyList(),
                        ackedSnapshotKeys = resp.ackedSnapshotKeys,
                        maxCaptureTime = 0L,
                        persistNow = false
                    )
                }
            }

            // Debounced single disk flush instead of 2x 10MB fsync per captured record
            scheduleDebouncedCursorFlush(cursorStore)

            synchronized(incrementalBufferLock) {
                incrementalRetryRound = 0
            }
            _syncStatus.value = _syncStatus.value.copy(
                syncing = false,
                lastSyncAt = latestState.lastSyncAt,
                ackedRecordCount = latestState.ackedRecords.size,
                lastBatchSummary = "实时同步 +$totalAckedRecords 条",
                lastError = null
            )
            maybeTriggerWeeklyAutoPruneAsync()
        }

        pushResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        pushResult.onFailure { err ->
            resolver.invalidateCache()
            runCatching { Log.w(TAG, "Incremental NAS push failed; scheduling backoff retry", err) }
            val unackedRecords = records.filter {
                NasSyncCursorState.recordKey(it.platform, it.platformId) !in ackedKeysSoFar
            }
            if (ackedKeysSoFar.isNotEmpty()) {
                scheduleDebouncedCursorFlush(cursorStore)
            }
            val msg = err.message.orEmpty()
            val isAuthOrClientErr = msg.contains("HTTP 401") ||
                msg.contains("HTTP 403") ||
                msg.contains("HTTP 400") ||
                msg.contains("HTTP 422")
            if (unackedRecords.isNotEmpty() && !isAuthOrClientErr) {
                val unackedIds = unackedRecords.mapTo(HashSet()) { RecordIdentity.of(it.platform, it.platformId) }
                requeueFailedIncrementalRecords(unackedRecords, unackedIds, scheduleRetry = true)
            }
            _syncStatus.value = _syncStatus.value.copy(
                syncing = false,
                lastBatchSummary = "",
                lastError = err.message ?: err.javaClass.simpleName
            )
        }
    }

    private fun requeueFailedIncrementalRecords(
        records: List<ExportRecord>,
        identities: Set<RecordIdentity>,
        scheduleRetry: Boolean
    ) {
        val retryDelayMs: Long? = synchronized(incrementalBufferLock) {
            for (r in records) {
                val key = NasSyncCursorState.recordKey(r.platform, r.platformId)
                // Preserve any newer version that arrived while the failed request was in flight
                if (key !in pendingIncrementalRecords) {
                    pendingIncrementalRecords[key] = r
                }
            }
            while (pendingIncrementalRecords.size > MAX_PENDING_INCREMENTAL_BUFFER) {
                val oldestKey = pendingIncrementalRecords.keys.firstOrNull() ?: break
                pendingIncrementalRecords.remove(oldestKey)
            }
            pendingIncrementalIdentities.addAll(identities)
            if (!scheduleRetry) {
                null
            } else if (incrementalRetryRound < MAX_INCREMENTAL_RETRY_ROUNDS) {
                val delays = longArrayOf(8_000L, 20_000L, 45_000L)
                val wait = delays[incrementalRetryRound.coerceAtMost(delays.lastIndex)]
                incrementalRetryRound++
                wait
            } else {
                null
            }
        }
        if (retryDelayMs != null) {
            scheduleIncrementalFlush(retryDelayMs)
        }
    }

    /**
     * Pure helper for P1-4: selects ONLY confirmed-acked RecordSnapshots belonging to deleted cold records
     * whose canonical RecordIdentity has ZERO remaining live UniversalRecords locally.
     */
    internal fun selectPrunableAckedSnapshots(
        prunedCandidates: List<PruneCandidate>,
        remainingLocalIdentities: Set<RecordIdentity>,
        candidateSnapshots: Iterable<RecordSnapshot>,
        ackedSnapshotKeys: Set<String>
    ): List<RecordSnapshot> {
        if (prunedCandidates.isEmpty() || ackedSnapshotKeys.isEmpty()) return emptyList()
        val evictedIdentities = prunedCandidates.asSequence()
            .map { RecordIdentity.of(it.platform, it.platformId) }
            .filter { it.platform.isNotBlank() && it.contentId.isNotBlank() && it !in remainingLocalIdentities }
            .toHashSet()
        if (evictedIdentities.isEmpty()) return emptyList()
        val seenKeys = HashSet<String>()
        val result = ArrayList<RecordSnapshot>()
        for (snap in candidateSnapshots) {
            if (snap.key.isBlank() || snap.platform.isBlank() || snap.identityId.isBlank()) continue
            if (snap.key !in ackedSnapshotKeys) continue
            val snapIdentity = RecordIdentity.of(snap.platform, snap.identityId)
            if (snapIdentity in evictedIdentities && seenKeys.add(snap.key)) {
                result.add(snap)
            }
        }
        return result
    }

    private fun deleteAckedSnapshotsForEvictedRecords(
        store: BoxStore,
        prunedCandidates: List<PruneCandidate>,
        ackedSnapshotKeys: Set<String>
    ): List<String> {
        if (prunedCandidates.isEmpty() || ackedSnapshotKeys.isEmpty()) return emptyList()
        val recordBox = store.boxFor(UniversalRecord::class.java)
        val snapshotBox = store.boxFor(RecordSnapshot::class.java)

        val candidateIdentities = prunedCandidates.asSequence()
            .map { RecordIdentity.of(it.platform, it.platformId) }
            .filter { it.platform.isNotBlank() && it.contentId.isNotBlank() }
            .toHashSet()
        if (candidateIdentities.isEmpty()) return emptyList()

        // Verify which identities still have a live sibling role locally (e.g. twitter tweet/comment or coolapk feed/rating)
        val remainingLocalIdentities = HashSet<RecordIdentity>()
        for ((platform, identities) in candidateIdentities.groupBy { it.platform }) {
            val lookupStorageIds = LinkedHashSet<String>()
            for (identity in identities) {
                lookupStorageIds.addAll(identity.storageIds())
            }
            for (batch in lookupStorageIds.chunked(SNAPSHOT_QUERY_BATCH_SIZE)) {
                val q = recordBox.query()
                    .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                    .`in`(UniversalRecord_.platformId, batch.toTypedArray(), StringOrder.CASE_SENSITIVE)
                    .build()
                try {
                    for (alive in q.find()) {
                        remainingLocalIdentities.add(alive.identity)
                    }
                } finally {
                    q.close()
                }
            }
        }

        val evictedIdentities = candidateIdentities - remainingLocalIdentities
        if (evictedIdentities.isEmpty()) return emptyList()

        val matchedSnapshots = ArrayList<RecordSnapshot>()
        for ((platform, identities) in evictedIdentities.groupBy { it.platform }) {
            val lookupIds = LinkedHashSet<String>()
            for (identity in identities) {
                lookupIds.add(identity.contentId)
                lookupIds.addAll(identity.storageIds())
            }
            for (batch in lookupIds.chunked(SNAPSHOT_QUERY_BATCH_SIZE)) {
                val q = snapshotBox.query()
                    .equal(RecordSnapshot_.platform, platform, StringOrder.CASE_SENSITIVE)
                    .`in`(RecordSnapshot_.identityId, batch.toTypedArray(), StringOrder.CASE_SENSITIVE)
                    .build()
                try {
                    matchedSnapshots.addAll(q.find())
                } finally {
                    q.close()
                }
            }
        }

        val toDelete = selectPrunableAckedSnapshots(
            prunedCandidates = prunedCandidates,
            remainingLocalIdentities = remainingLocalIdentities,
            candidateSnapshots = matchedSnapshots,
            ackedSnapshotKeys = ackedSnapshotKeys
        )
        if (toDelete.isEmpty()) return emptyList()

        snapshotBox.removeByIds(toDelete.map { it.id })
        return toDelete.map { it.key }
    }

    /**
     * Two-phase safety pruner (eliminates Bug #1 — accidental deletion of unarchived data):
     * 1. Streams local records via `streamById` (never `box.all`, preventing mobile OOM).
     * 2. Filters strictly to rows confirmed synced (`cursorState.isRecordSynced(rec)`) AND `captureTime < cutoff`.
     * 3. Probes NAS liveness first; aborts immediately if offline.
     * 4. Stratifies verification samples across head/middle/tail and calls `/api/v1/sync/verify`.
     * 5. Only deletes verified local rows if 100% of sampled items exist on NAS, then purges corresponding
     *    confirmed-acked RecordSnapshots, local FTS5 & vector indexes, and trims evicted record & snapshot keys from cursor ledger.
     */
    suspend fun pruneColdRecords(
        retentionDays: Int,
        store: BoxStore = ObjectBox.store,
        nowMillis: Long = System.currentTimeMillis(),
        onLocalRecordsRemoved: suspend (List<Long>) -> Unit = { ids ->
            SearchRuntime.removeRecords(ids, reclaimSpace = true)
        }
    ): NasPruneResult = syncMutex.withLock {
        val cfg = NasSettings.current()
        val cursorStore = stateStore ?: return@withLock NasPruneResult(0, "同步状态未初始化")
        val cursorState = awaitCursorLoaded(cursorStore)
        cancelScheduledCursorFlush()
        cursorStore.flush()

        val recordBox = store.boxFor(UniversalRecord::class.java)
        val safeDays = retentionDays.coerceAtLeast(1)
        val cutoffMillis = nowMillis - safeDays * 24L * 60L * 60L * 1000L

        val eligibleCandidates = ArrayList<PruneCandidate>()
        streamBoxPagesById(recordBox, UniversalRecord_.id, { it.id }, SYNC_STREAM_PAGE_SIZE) { rec ->
            if (cursorState.isRecordSynced(rec) && rec.captureTime > 0L && rec.captureTime < cutoffMillis) {
                eligibleCandidates.add(
                    PruneCandidate(
                        id = rec.id,
                        platform = rec.platform,
                        platformId = rec.platformId,
                        captureTime = rec.captureTime
                    )
                )
            }
        }

        return@withLock executePruneColdRecords(
            config = cfg,
            candidates = eligibleCandidates,
            retentionDays = safeDays,
            probeCapabilities = { apiClient.fetchCapabilities(it, forceRefresh = true) },
            verifySample = { c, sample -> apiClient.verifyArchived(c, sample) },
            deleteLocalIds = { ids -> recordBox.removeByIds(ids) },
            onLocalRecordsRemoved = onLocalRecordsRemoved,
            deleteLocalSnapshots = { prunedCandidates ->
                deleteAckedSnapshotsForEvictedRecords(
                    store = store,
                    prunedCandidates = prunedCandidates,
                    ackedSnapshotKeys = cursorState.ackedSnapshotKeys
                )
            },
            onPrunedKeysTrimmed = { prunedKeys ->
                val updated = cursorStore.removeRecordKeys(prunedKeys)
                _syncStatus.value = _syncStatus.value.copy(ackedRecordCount = updated.ackedRecords.size)
            },
            onPrunedRecordsAndSnapshotsTrimmed = { prunedRecordKeys, prunedSnapshotKeys ->
                val updated = cursorStore.removeKeys(prunedRecordKeys, prunedSnapshotKeys)
                _syncStatus.value = _syncStatus.value.copy(ackedRecordCount = updated.ackedRecords.size)
            }
        )
    }

    internal suspend fun executePruneColdRecords(
        config: NasConfigSnapshot,
        candidates: List<PruneCandidate>,
        retentionDays: Int,
        probeCapabilities: (NasConfigSnapshot) -> NasCapabilities,
        verifySample: (NasConfigSnapshot, List<Pair<String, String>>) -> NasVerifyResponse,
        deleteLocalIds: (List<Long>) -> Unit,
        onLocalRecordsRemoved: suspend (List<Long>) -> Unit = {},
        onPrunedKeysTrimmed: (List<String>) -> Unit = {},
        deleteLocalSnapshots: ((List<PruneCandidate>) -> List<String>)? = null,
        onPrunedRecordsAndSnapshotsTrimmed: ((List<String>, List<String>) -> Unit)? = null
    ): NasPruneResult {
        val deletedIds = ArrayList<Long>()
        val result = evaluateAndPruneCandidates(
            config = config,
            candidates = candidates,
            retentionDays = retentionDays,
            probeCapabilities = probeCapabilities,
            verifySample = verifySample,
            deleteLocalIds = { ids ->
                deleteLocalIds(ids)
                deletedIds.addAll(ids)
            }
        )
        if (result.prunedCount > 0 && deletedIds.isNotEmpty()) {
            val deletedIdSet = deletedIds.toHashSet()
            val deletedCandidates = candidates.filter { it.id in deletedIdSet }

            val prunedSnapshotKeys = if (deleteLocalSnapshots != null) {
                runCatching { deleteLocalSnapshots(deletedCandidates) }
                    .onFailure { err ->
                        runCatching {
                            Log.w(TAG, "Failed to delete acked snapshots for ${deletedCandidates.size} pruned records", err)
                        }
                    }
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            }

            runCatching { onLocalRecordsRemoved(deletedIds) }
                .onFailure { err ->
                    runCatching {
                        Log.w(TAG, "Failed to clean local FTS5/vector indexes for ${deletedIds.size} pruned records", err)
                    }
                }

            val prunedRecordKeys = deletedCandidates.map {
                NasSyncCursorState.recordKey(it.platform, it.platformId)
            }
            if (prunedRecordKeys.isNotEmpty() || prunedSnapshotKeys.isNotEmpty()) {
                if (onPrunedRecordsAndSnapshotsTrimmed != null) {
                    onPrunedRecordsAndSnapshotsTrimmed(prunedRecordKeys, prunedSnapshotKeys)
                } else if (prunedRecordKeys.isNotEmpty()) {
                    onPrunedKeysTrimmed(prunedRecordKeys)
                }
            }
            return result.copy(prunedSnapshotCount = prunedSnapshotKeys.size)
        }
        return result
    }

    internal fun evaluateAndPruneColdRecords(
        config: NasConfigSnapshot,
        cursorState: NasSyncCursorState,
        localRecords: List<UniversalRecord>,
        retentionDays: Int,
        nowMillis: Long,
        probeCapabilities: (NasConfigSnapshot) -> NasCapabilities,
        verifySample: (NasConfigSnapshot, List<Pair<String, String>>) -> NasVerifyResponse,
        deleteLocalIds: (List<Long>) -> Unit,
        onLocalIndexesRemoved: (List<Long>) -> Unit = {}
    ): NasPruneResult {
        val safeDays = retentionDays.coerceAtLeast(1)
        val cutoffMillis = nowMillis - safeDays * 24L * 60L * 60L * 1000L
        val candidates = localRecords.mapNotNull { rec ->
            if (cursorState.isRecordSynced(rec) && rec.captureTime > 0L && rec.captureTime < cutoffMillis) {
                PruneCandidate(rec.id, rec.platform, rec.platformId, rec.captureTime)
            } else {
                null
            }
        }
        return evaluateAndPruneCandidates(
            config = config,
            candidates = candidates,
            retentionDays = safeDays,
            probeCapabilities = probeCapabilities,
            verifySample = verifySample,
            deleteLocalIds = { ids ->
                deleteLocalIds(ids)
                if (ids.isNotEmpty()) {
                    onLocalIndexesRemoved(ids)
                }
            }
        )
    }

    internal fun selectStratifiedSample(
        candidates: List<PruneCandidate>,
        maxSamples: Int = VERIFY_SAMPLE_SIZE
    ): List<Pair<String, String>> {
        if (candidates.size <= maxSamples) {
            return candidates.map { it.platform to it.platformId }
        }
        val pickedIndices = LinkedHashSet<Int>(maxSamples)
        pickedIndices.add(0)
        pickedIndices.add(candidates.lastIndex)
        val step = (candidates.size - 1).toDouble() / (maxSamples - 1).coerceAtLeast(1)
        for (i in 1 until maxSamples - 1) {
            pickedIndices.add((i * step).toInt().coerceIn(0, candidates.lastIndex))
        }
        return pickedIndices.map { idx -> candidates[idx].platform to candidates[idx].platformId }
    }

    private fun evaluateAndPruneCandidates(
        config: NasConfigSnapshot,
        candidates: List<PruneCandidate>,
        retentionDays: Int,
        probeCapabilities: (NasConfigSnapshot) -> NasCapabilities,
        verifySample: (NasConfigSnapshot, List<Pair<String, String>>) -> NasVerifyResponse,
        deleteLocalIds: (List<Long>) -> Unit
    ): NasPruneResult {
        if (!config.isConfigured) {
            return NasPruneResult(0, "NAS 未启用或配置不完整，已跳过清理")
        }
        if (candidates.isEmpty()) {
            return NasPruneResult(0, "没有满足「已确认入库且超过 $retentionDays 天」的可瘦身冷记录")
        }

        // Step 1: NAS liveness probe
        val probe = runCatching { probeCapabilities(config) }
        if (probe.isFailure) {
            return NasPruneResult(0, "NAS 探活失败，为防止数据丢失已中止瘦身：${probe.exceptionOrNull()?.message}")
        }

        // Step 2: Stratified head/middle/tail remote readability verification
        val samplePairs = selectStratifiedSample(candidates, VERIFY_SAMPLE_SIZE)
        val verify = runCatching { verifySample(config, samplePairs) }.getOrNull()
        if (verify == null || !verify.allPresent) {
            val missingCount = verify?.missing?.size ?: samplePairs.size
            return NasPruneResult(0, "远端抽样核验未通过（缺失 $missingCount 条），已安全跳过瘦身")
        }

        // Step 3: Safe local eviction (NAS retains full archive + cold detail fallback)
        val deleteAttempt = runCatching { deleteLocalIds(candidates.map { it.id }) }
        if (deleteAttempt.isFailure) {
            val reason = deleteAttempt.exceptionOrNull()?.message ?: deleteAttempt.exceptionOrNull()?.javaClass?.simpleName
            return NasPruneResult(0, "本地冷记录删除失败，已中止瘦身：$reason")
        }
        return NasPruneResult(candidates.size, null)
    }

    private fun checkSyncConditions(cfg: NasConfigSnapshot): Boolean {
        val ctx = appContext ?: return true
        if (cfg.syncWifiOnly && !isWifiConnected(ctx)) return false
        if (cfg.syncChargingOnly && !isCharging(ctx)) return false
        return true
    }

    private fun isWifiConnected(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    private fun isCharging(context: Context): Boolean = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        if (plugged != 0) return true
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }.getOrDefault(false)
}
