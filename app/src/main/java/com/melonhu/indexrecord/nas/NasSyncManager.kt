package com.melonhu.indexrecord.nas

import android.content.BroadcastReceiver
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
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
    val pendingLocalSnapshots: Long = 0L,
    val countsReliable: Boolean = true,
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
    val captureTime: Long,
    val digest: String = "",
    val signature: String = ""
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
    private const val CURSOR_FLUSH_INTERVAL = 1800
    private const val MAX_BATCH_RETRIES = 5
    private const val INCREMENTAL_BATCH_RETRIES = 2
    private const val INCREMENTAL_DEBOUNCE_MS = 1_500L
    private const val CURSOR_PERSIST_DEBOUNCE_MS = 5_000L
    private const val MAX_PENDING_INCREMENTAL_BUFFER = 2_000
    private const val SNAPSHOT_QUERY_BATCH_SIZE = 200
    private const val DASHBOARD_MIN_REFRESH_MS = 20_000L
    private const val AUTO_PRUNE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val autoPruneGuardLock = Any()
    private val incrementalBufferLock = Any()
    private val cursorFlushLock = Any()

    @Volatile
    private var autoPruneScheduled = false
    private var lastPruneAttemptAt = 0L

    @Volatile
    private var networkCallbackRegistered = false

    @Volatile
    private var lastKnownWifiState: Boolean? = null

    private val pendingIncrementalRecords = LinkedHashMap<String, Long>()
    private var incrementalFlushJob: Job? = null
    private val catchup by lazy {
        NasCatchup(scope, allowed = { canAutoSync(NasSettings.current()) },
            reconcile = { syncAllPending() },
            onFailure = { error ->
                _syncStatus.value = _syncStatus.value.copy(syncing = false, lastError = error.message)
            })
    }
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
            if (!canAutoSync(cfg)) return // the next eligible transition scans the database
            enqueueIncrementalRecords(records)
        }

        override fun onDatabaseCleared() {
            synchronized(incrementalBufferLock) {
                pendingIncrementalRecords.clear()
                incrementalFlushJob?.cancel()
                incrementalFlushJob = null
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
        val power = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (NasSettings.current().syncChargingOnly) catchup.request()
            }
        }
        val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(power, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(power, filter)

        // Never parse potentially ~10MB nas_sync_cursor.json synchronously on Application.onCreate() main thread
        scope.launch {
            val loaded = runCatching { store.load() }.getOrElse { NasSyncCursorState() }
            _syncStatus.value = _syncStatus.value.copy(
                lastSyncAt = loaded.lastSyncAt,
                ackedRecordCount = loaded.ackedRecords.size
            )
            loadDeferred.complete(loaded)
            catchup.request()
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
        catchup.request()
    }

    private fun enqueueIncrementalRecords(records: List<UniversalRecord>) {
        synchronized(incrementalBufferLock) {
            for (r in records) {
                if (r.id <= 0L) {
                    catchup.request()
                    continue
                }
                pendingIncrementalRecords[NasSyncCursorState.recordKey(r.platform, r.platformId)] = r.id
                if (pendingIncrementalRecords.size > MAX_PENDING_INCREMENTAL_BUFFER) {
                    pendingIncrementalRecords.remove(pendingIncrementalRecords.keys.first())
                    catchup.request()
                }
            }
            if (incrementalFlushJob?.isActive == true) return
            incrementalFlushJob = scope.launch {
                delay(INCREMENTAL_DEBOUNCE_MS)
                syncMutex.withLock {
                    val drained = synchronized(incrementalBufferLock) {
                        incrementalFlushJob = null
                        val copy = pendingIncrementalRecords.toMap()
                        pendingIncrementalRecords.clear()
                        copy
                    }
                    if (drained.isNotEmpty()) pushIncrementalRecords(drained)
                }
            }
        }
    }

    private fun scheduleDebouncedCursorFlush(cursorStore: NasSyncStateStore) {
        synchronized(cursorFlushLock) {
            cursorFlushJob?.cancel()
            cursorFlushJob = scope.launch {
                delay(CURSOR_PERSIST_DEBOUNCE_MS)
                runCatching { cursorStore.flush() }.onFailure {
                    _syncStatus.value = _syncStatus.value.copy(lastError = "未能保存同步进度，请检查手机剩余空间")
                }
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
        catchup.request()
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

    internal fun countPendingSnapshots(store: BoxStore, cursor: NasSyncCursorState): Long {
        val q = store.boxFor(RecordSnapshot::class.java).query().build()
        return try {
            q.property(RecordSnapshot_.key).findStrings().orEmpty()
                .count { it !in cursor.ackedSnapshotKeys }.toLong()
        } finally {
            q.close()
        }
    }

    suspend fun refreshDashboardStatus(
        force: Boolean = false,
        store: BoxStore = ObjectBox.store
    ): NasDashboardState {
        val cfg = NasSettings.current()
        val now = System.currentTimeMillis()
        val prev = _dashboardState.value
        val cursor = stateStore?.let { awaitCursorLoaded(it) } ?: NasSyncCursorState()
        if (!force && prev.loading) return prev
        val scan = runCatching {
            val (total, pending) = countLocalTotalAndPending(store, cursor)
            Triple(total, pending, countPendingSnapshots(store, cursor))
        }
        scan.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val local = prev.copy(
            localTotalRecords = scan.getOrNull()?.first ?: prev.localTotalRecords,
            pendingLocalRecords = scan.getOrNull()?.second ?: prev.pendingLocalRecords,
            pendingLocalSnapshots = scan.getOrNull()?.third ?: prev.pendingLocalSnapshots,
            countsReliable = scan.isSuccess && stateStore?.corruptProtected != true
        )
        if (!cfg.isConfigured) {
            val empty = local.copy(loading = false, online = false, remoteStatus = null,
                lastCheckedAt = now, probeError = null)
            _dashboardState.value = empty
            return empty
        }
        if (!force && prev.lastCheckedAt > 0L && (now - prev.lastCheckedAt) < DASHBOARD_MIN_REFRESH_MS) {
            _dashboardState.value = local
            return local
        }
        _dashboardState.value = local.copy(loading = true)
        val remote = runCatching { apiClient.fetchSyncStatus(cfg, forceRefresh = force) }
        remote.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val updated = local.copy(
            loading = false, online = remote.isSuccess,
            remoteStatus = remote.getOrNull() ?: prev.remoteStatus,
            lastCheckedAt = System.currentTimeMillis(),
            probeError = remote.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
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
            if (autoPruneScheduled || now - lastPruneAttemptAt in 0L until 3_600_000L) return
            lastPruneAttemptAt = now
            autoPruneScheduled = true
        }
        scope.launch {
            try {
                val res = runCatching { pruneColdRecords(cfg.pruneRetentionDays, automatic = true) }
                    .getOrElse { error ->
                        if (error is CancellationException) throw error
                        _syncStatus.value = _syncStatus.value.copy(lastError = "未能完成自动清理，请检查本地同步账本")
                        return@launch
                    }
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
        if (!dashboard.countsReliable) return "暂时无法核对本地同步进度"
        if (!sync.lastError.isNullOrBlank()) return "同步未完成 · 请查看同步详情"
        val remote = dashboard.remoteStatus
        if (dashboard.online && remote != null) {
            val pending = dashboard.pendingLocalRecords
            val shadowTag = if (remote.shadowActive) " · 显卡建库中" else ""
            if (dashboard.pendingLocalSnapshots > 0L) {
                return "在线 · 待传 $pending 条记录、${dashboard.pendingLocalSnapshots} 份快照"
            }
            return if (pending == 0L) {
                "在线 · 已全部同步（NAS ${remote.recordsCount} 条）$shadowTag"
            } else {
                "在线 · 剩余 $pending 条待同步$shadowTag"
            }
        }
        if (dashboard.probeError != null) {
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
        onInvalidateRoute: () -> Unit = { resolver.invalidateCache() },
        beforeAttempt: () -> Unit = {}
    ): NasPushResponse {
        var lastErr: Throwable? = null
        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()
            beforeAttempt()
            try {
                return pushAction(cfg, records, snapshots, deviceName)
            } catch (err: Throwable) {
                if (err is CancellationException) throw err
                if (isNasClientError(err) || attempt >= maxRetries) {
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
        if (!forceBypassConditions && !canAutoSync(cfg)) {
            return@withLock Result.success("当前不满足自动同步条件，已暂缓")
        }
        val ledger = stateStore ?: return@withLock Result.failure(IllegalStateException("同步游标未初始化"))
        awaitCursorLoaded(ledger)
        cancelScheduledCursorFlush()
        _syncStatus.value = _syncStatus.value.copy(
            syncing = true, lastBatchSummary = "正在扫描待同步记录和快照…", lastError = null
        )
        val result = runCatching {
            val device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"
            reconcileStore(store, ledger, onProgress = { progress, updated ->
                _syncStatus.value = _syncStatus.value.copy(
                    lastSyncAt = updated.lastSyncAt, ackedRecordCount = updated.ackedRecords.size,
                    lastBatchSummary = progress
                )
            }) { records, snapshots ->
                pushBatchWithRetry(cfg, records, snapshots, device,
                    beforeAttempt = { checkRun(cfg, forceBypassConditions) })
            }
        }
        val error = result.exceptionOrNull()
        val latest = ledger.load()
        _syncStatus.value = _syncStatus.value.copy(
            syncing = false, lastSyncAt = latest.lastSyncAt, ackedRecordCount = latest.ackedRecords.size,
            lastBatchSummary = result.getOrNull() ?: "同步未完成，已保留本地数据",
            lastError = error?.message
        )
        if (error is CancellationException) throw error
        if (error == null || error is NasPartialSyncException) {
            if (forceBypassConditions || _dashboardState.value.lastCheckedAt > 0L) {
                runCatching { refreshDashboardStatus(force = true, store = store) }
            }
            if (error == null) maybeTriggerWeeklyAutoPruneAsync()
        }
        result
    }

    internal suspend fun reconcileStore(
        store: BoxStore,
        ledger: NasSyncStateStore,
        onProgress: (String, NasSyncCursorState) -> Unit = { _, _ -> },
        push: suspend (List<ExportRecord>, List<ExportSnapshot>) -> NasPushResponse
    ): String {
        val initial = ledger.load()
        check(!ledger.corruptProtected) { "同步账本损坏，已暂停自动上传，请先恢复账本" }
        val receipt = NasSyncReceipt(ledger)
        val records = store.boxFor(UniversalRecord::class.java)
        val snapshots = store.boxFor(RecordSnapshot::class.java)
        val total = records.count() + snapshots.count()
        var scanned = 0L
        var inserted = 0
        var merged = 0
        var newSnapshots = 0
        val batch = ArrayList<ExportRecord>(PUSH_BATCH_SIZE)
        val snapBatch = ArrayList<ExportSnapshot>(PUSH_BATCH_SIZE)
        var bytes = 0L
        suspend fun flush() {
            if (batch.isEmpty() && snapBatch.isEmpty()) return
            val response = push(batch, snapBatch)
            val updated = receipt.accept(batch, snapBatch, response, CURSOR_FLUSH_INTERVAL)
            inserted += response.recordsInserted
            merged += response.recordsMerged
            newSnapshots += response.snapshotsInserted
            onProgress("已扫描 $scanned/$total，已确认 ${receipt.recordsAcked} 条记录、${receipt.snapshotsAcked} 份快照", updated)
            batch.clear()
            snapBatch.clear()
            bytes = 0L
        }
        try {
            streamBoxPagesById(records, UniversalRecord_.id, { it.id }) { rec ->
                scanned++
                if (initial.needsSync(rec)) {
                    val item = rec.toExportRecord()
                    val size = estimateRecordBytes(item)
                    if (bytes + size > PUSH_BATCH_MAX_BYTES || batch.size >= PUSH_BATCH_SIZE) flush()
                    batch.add(item)
                    bytes += size
                }
            }
            flush()
            streamBoxPagesById(snapshots, RecordSnapshot_.id, { it.id }) { snap ->
                scanned++
                if (snap.key !in initial.ackedSnapshotKeys) {
                    val item = snap.toExportSnapshot()
                    val size = estimateSnapshotBytes(item)
                    if (bytes + size > PUSH_BATCH_MAX_BYTES || snapBatch.size >= PUSH_BATCH_SIZE) flush()
                    snapBatch.add(item)
                    bytes += size
                }
            }
            flush()
            receipt.requireComplete()
        } finally {
            ledger.flush()
        }
        if (receipt.recordsAcked == 0 && receipt.snapshotsAcked == 0) return "未发现待传记录或快照"
        return "同步完成：新增 $inserted、合并 $merged、快照 $newSnapshots"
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
                currentCoroutineContext().ensureActive()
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

    /** Called under syncMutex. Resolve the latest committed rows instead of replaying stale payloads. */
    private suspend fun pushIncrementalRecords(ids: Map<String, Long>) {
        val cfg = NasSettings.current()
        if (!canAutoSync(cfg)) return
        val ledger = stateStore ?: return
        val cursor = awaitCursorLoaded(ledger)
        val receipt = NasSyncReceipt(ledger)
        val device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"
        val previousError = _syncStatus.value.lastError
        _syncStatus.value = _syncStatus.value.copy(syncing = true)
        val result = runCatching {
            check(!ledger.corruptProtected) { "同步账本损坏，已暂停自动上传，请先恢复账本" }
            val box = ObjectBox.store.boxFor(UniversalRecord::class.java)
            suspend fun push(records: List<ExportRecord>, snapshots: List<ExportSnapshot>) {
                val response = pushBatchWithRetry(
                    cfg, records, snapshots, device, maxRetries = INCREMENTAL_BATCH_RETRIES,
                    backoffMs = longArrayOf(800L, 2_000L), publishRetryNotice = false,
                    beforeAttempt = { checkRun(cfg, manual = false) }
                )
                receipt.accept(records, snapshots, response, CURSOR_FLUSH_INTERVAL)
            }
            for (page in ids.entries.asSequence().chunked(PUSH_BATCH_SIZE)) {
                val current = page.mapNotNull { (key, id) ->
                    box.get(id)?.takeIf { NasSyncCursorState.recordKey(it.platform, it.platformId) == key }
                }
                // Fresh commit events can change content without advancing a legacy v1 timestamp.
                val records = current.filter {
                    cursor.signatureOf(it.platform, it.platformId) == null || cursor.needsSync(it)
                }.map { it.toExportRecord() }
                val touched = current.mapTo(HashSet()) { it.identity }
                val snapshots = queryRelatedUnackedSnapshots(touched, ledger.load().ackedSnapshotKeys)
                if (records.isEmpty() && snapshots.isEmpty()) continue
                if (records.size + snapshots.size <= PUSH_BATCH_SIZE &&
                    records.sumOf(::estimateRecordBytes) + snapshots.sumOf(::estimateSnapshotBytes) <= PUSH_BATCH_MAX_BYTES) {
                    push(records, snapshots)
                } else {
                    for (chunk in chunkItemsByCountAndBytes(records, sizeOf = ::estimateRecordBytes)) push(chunk, emptyList())
                    for (chunk in chunkItemsByCountAndBytes(snapshots, sizeOf = ::estimateSnapshotBytes)) push(emptyList(), chunk)
                }
            }
            receipt.requireComplete()
        }
        if (receipt.recordsAcked + receipt.snapshotsAcked > 0) scheduleDebouncedCursorFlush(ledger)
        val latest = ledger.load()
        val err = result.exceptionOrNull()
        _syncStatus.value = _syncStatus.value.copy(
            syncing = false, lastSyncAt = latest.lastSyncAt, ackedRecordCount = latest.ackedRecords.size,
            lastBatchSummary = if (err == null) "实时同步已确认 ${receipt.recordsAcked} 条记录、${receipt.snapshotsAcked} 份快照" else "",
            lastError = err?.message ?: previousError
        )
        if (err is CancellationException) throw err
        if (err != null) {
            resolver.invalidateCache()
            if (!isNasClientError(err) && !ledger.corruptProtected) catchup.request()
        } else if (previousError != null) {
            catchup.request()
        } else {
            maybeTriggerWeeklyAutoPruneAsync()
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

    /** No data is evicted until every page has passed remote read-back. */
    suspend fun pruneColdRecords(
        retentionDays: Int,
        store: BoxStore = ObjectBox.store,
        nowMillis: Long = System.currentTimeMillis(),
        automatic: Boolean = false,
        onLocalRecordsRemoved: suspend (List<Long>) -> Unit = { ids ->
            SearchRuntime.removeRecords(ids, reclaimSpace = true)
        }
    ): NasPruneResult = syncMutex.withLock {
        val cfg = NasSettings.current()
        val cursorStore = stateStore ?: return@withLock NasPruneResult(0, "同步状态未初始化")
        val cursor = awaitCursorLoaded(cursorStore)
        fun stillAllowed(): Boolean {
            if (NasSettings.current() != cfg || cursorStore.peekCached() !== cursor) return false
            if (!automatic) return cfg.isConfigured
            val ctx = appContext ?: return false
            return cfg.autoPruneEnabled && isWifiConnected(ctx) && isCharging(ctx)
        }
        if (cursorStore.corruptProtected || !stillAllowed()) {
            return@withLock NasPruneResult(0, "当前无法安全核验，已保留本地数据")
        }
        cancelScheduledCursorFlush()
        cursorStore.flush()
        val safeDays = retentionDays.coerceIn(1, 365)
        val cutoff = nowMillis - safeDays * 86_400_000L
        val records = ArrayList<PruneCandidate>()
        val survivors = HashSet<RecordIdentity>()
        val recordBox = store.boxFor(UniversalRecord::class.java)
        streamBoxPagesById(recordBox, UniversalRecord_.id, { it.id }) { r ->
            if (r.captureTime in 1 until cutoff && cursor.isRecordSynced(r)) {
                records.add(PruneCandidate(r.id, r.platform, r.platformId, r.captureTime,
                    NasArchiveIntegrity.recordDigest(r), NasSyncCursorState.computeRecordSignature(r)))
            } else {
                survivors.add(r.identity)
            }
        }
        if (records.isEmpty()) return@withLock NasPruneResult(0, "没有满足保留期且已确认入库的冷记录")
        val evicted = records.mapTo(HashSet()) { RecordIdentity.of(it.platform, it.platformId) }
        evicted.removeAll(survivors)
        val snapshots = ArrayList<PruneSnapshot>()
        val snapshotBox = store.boxFor(RecordSnapshot::class.java)
        streamBoxPagesById(snapshotBox, RecordSnapshot_.id, { it.id }) { s ->
            val identity = RecordIdentity.of(s.platform, s.identityId)
            if (identity in evicted && s.key.isNotBlank() && s.key in cursor.ackedSnapshotKeys) {
                snapshots.add(PruneSnapshot(s.id, s.key, identity, NasArchiveIntegrity.snapshotDigest(s)))
            }
        }
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        fun mayDelete() = job?.isActive != false && stillAllowed()
        executePruneColdRecords(
            config = cfg, candidates = records, retentionDays = safeDays,
            probeCapabilities = {
                check(mayDelete()) { "清理条件已改变" }
                apiClient.fetchCapabilities(it, forceRefresh = true).also { caps ->
                    check(caps.contentVerification == 1) { "请先升级 NAS 容器以支持正文及快照核验" }
                }
            },
            verifyBatch = { c, batch ->
                check(mayDelete()) { "清理条件已改变" }
                val pairs = batch.map { it.platform to it.platformId }
                val hashes = apiClient.fetchContentDigests(c, identities = pairs)
                NasArchiveIntegrity.requireMatch(batch.map { it.digest }, hashes, "记录")
                NasVerifyResponse(true, batch.map { NasSyncCursorState.recordKey(it.platform, it.platformId) }, emptyList())
            },
            deleteLocalIds = {
                for (batch in snapshots.asSequence().chunked(NasArchiveIntegrity.BATCH_LIMIT)) {
                    check(mayDelete()) { "清理条件已改变" }
                    val hashes = apiClient.fetchContentDigests(cfg, snapshotKeys = batch.map { it.key })
                    NasArchiveIntegrity.requireMatch(batch.map { it.digest }, hashes, "快照")
                }
                NasArchiveIntegrity.deleteVerified(store, records, snapshots, ::mayDelete)
            },
            onLocalRecordsRemoved = onLocalRecordsRemoved,
            deleteLocalSnapshots = { snapshots.map { it.key } },
            onPrunedRecordsAndSnapshotsTrimmed = { recordKeys, snapshotKeys ->
                val updated = cursorStore.removeKeys(recordKeys, snapshotKeys)
                _syncStatus.value = _syncStatus.value.copy(ackedRecordCount = updated.ackedRecords.size)
            }
        )
    }

    internal suspend fun executePruneColdRecords(
        config: NasConfigSnapshot,
        candidates: List<PruneCandidate>,
        retentionDays: Int,
        probeCapabilities: (NasConfigSnapshot) -> NasCapabilities,
        verifyBatch: (NasConfigSnapshot, List<PruneCandidate>) -> NasVerifyResponse,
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
            verifyBatch = verifyBatch,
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
        verifyBatch: (NasConfigSnapshot, List<PruneCandidate>) -> NasVerifyResponse,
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
            verifyBatch = verifyBatch,
            deleteLocalIds = { ids ->
                deleteLocalIds(ids)
                if (ids.isNotEmpty()) {
                    onLocalIndexesRemoved(ids)
                }
            }
        )
    }

    private fun evaluateAndPruneCandidates(
        config: NasConfigSnapshot,
        candidates: List<PruneCandidate>,
        retentionDays: Int,
        probeCapabilities: (NasConfigSnapshot) -> NasCapabilities,
        verifyBatch: (NasConfigSnapshot, List<PruneCandidate>) -> NasVerifyResponse,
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
            return NasPruneResult(0, "NAS 预检失败，已中止瘦身：${probe.exceptionOrNull()?.message}")
        }

        // Verify every identity before the first deletion. The server accepts up to 200 per call.
        for (batch in candidates.asSequence().chunked(NasArchiveIntegrity.BATCH_LIMIT)) {
            val pairs = batch.map { it.platform to it.platformId }
            val expected = pairs.map { NasSyncCursorState.recordKey(it.first, it.second) }
            val verify = runCatching { verifyBatch(config, batch) }.getOrElse {
                return NasPruneResult(0, it.message ?: "无法核实远端内容，已保留本地数据")
            }
            if (!verify.allPresent || verify.missing.isNotEmpty() ||
                verify.found.size != expected.size || verify.found.toSet() != expected.toSet()
            ) {
                return NasPruneResult(0, "远端记录未能全部核实，已跳过本次瘦身")
            }
        }

        // Step 3: Safe local eviction (NAS retains full archive + cold detail fallback)
        val deleteAttempt = runCatching { deleteLocalIds(candidates.map { it.id }) }
        if (deleteAttempt.isFailure) {
            val reason = deleteAttempt.exceptionOrNull()?.message ?: deleteAttempt.exceptionOrNull()?.javaClass?.simpleName
            return NasPruneResult(0, "本地冷记录删除失败，已中止瘦身：$reason")
        }
        return NasPruneResult(candidates.size, null)
    }

    private fun canAutoSync(cfg: NasConfigSnapshot): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return cfg.isConfigured && cfg.autoSyncEnabled && cm.activeNetwork != null && checkSyncConditions(cfg)
    }

    private fun checkRun(cfg: NasConfigSnapshot, manual: Boolean) {
        val current = NasSettings.current()
        if (!current.isConfigured || current.lanBaseUrl != cfg.lanBaseUrl ||
            current.wanBaseUrl != cfg.wanBaseUrl || current.bearerToken != cfg.bearerToken ||
            (!manual && !canAutoSync(current))) throw NasSyncPaused()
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
