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
import com.melonhu.indexrecord.reading.ReadingLibrary
import com.melonhu.indexrecord.search.SearchRuntime
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.Property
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
import kotlinx.coroutines.flow.update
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
    val probeError: String? = null,
    val archiveCondition: ArchiveCondition = ArchiveCondition.UNKNOWN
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
    private const val DASHBOARD_MIN_REFRESH_MS = 20_000L
    private const val AUTO_PRUNE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val autoPruneGuardLock = Any()

    @Volatile
    private var autoPruneScheduled = false
    private var lastPruneAttemptAt = 0L

    @Volatile
    private var networkCallbackRegistered = false

    @Volatile
    private var lastKnownWifiState: Boolean? = null

    private val catchup by lazy {
        NasCatchup(scope, allowed = { canAutoSync(NasSettings.current()) },
            reconcile = { syncAllPending() },
            settleMs = INCREMENTAL_DEBOUNCE_MS, minimumIntervalMs = 1_000L,
            onFailure = { error ->
                _syncStatus.value = _syncStatus.value.copy(syncing = false, lastError = error.message)
            })
    }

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

    internal lateinit var archives: NasArchiveWorkflow
        private set
    private val archiveProbeMutex = Mutex()
    @Volatile private var lastProbeIssue = SearchIssue.OFFLINE
    @Volatile private var searchSources: Pair<String, Set<String>>? = null

    private val _syncStatus = MutableStateFlow(NasSyncStatus())
    val syncStatus: StateFlow<NasSyncStatus> = _syncStatus.asStateFlow()

    private val _dashboardState = MutableStateFlow(NasDashboardState())
    val dashboardState: StateFlow<NasDashboardState> = _dashboardState.asStateFlow()

    private val _outboxStatus = MutableStateFlow(NasOutboxStatus())
    val outboxStatus: StateFlow<NasOutboxStatus> = _outboxStatus.asStateFlow()

    private val observer = object : RecordStorageObserver {
        override fun onBatchCommitted(records: List<UniversalRecord>, snapshotIds: LongArray) {
            val ledger = stateStore ?: return
            val queue = ledger.outbox ?: return
            // Only capture IDs, not a queue of duplicated bodies or snapshot JSON.
            val ids = LongArray(records.size) { records[it].id }
            scope.launch {
                if (!NasSettings.current().isConfigured && !queue.exists) return@launch
                try {
                    queue.enqueue(ids, snapshotIds)
                    publishPending(ObjectBox.store, ledger)
                } catch (e: Exception) {
                    runCatching { queue.markForReconciliation() }
                    reportQueueFailure()
                }
                requestDrain()
            }
        }

        override fun onDatabaseCleared() {
            scope.launch {
                syncMutex.withLock {
                    val ledger = stateStore ?: return@withLock
                    try {
                        ledger.clear()
                        _syncStatus.value = NasSyncStatus()
                        _outboxStatus.value = NasOutboxStatus()
                        _dashboardState.value = NasDashboardState()
                    } catch (e: Exception) {
                        reportQueueFailure()
                    }
                }
                requestDrain()
            }
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext ?: context
        appContext = ctx
        NasSettings.init(ctx)
        resolver = NasEndpointResolver(isWifiProvider = { isWifiConnected(ctx) })
        val binding = NasArchiveBinding(File(ctx.filesDir, "nas_archive_binding.json")) {
            NasDetailFallback.clearCache()
            NasSearchAccess.invalidate()
        }
        apiClient = NasApiClient(resolver, binding = binding)
        archives = NasArchiveWorkflow(binding, apiClient)
        NasSearchAccess.allowed = binding::allowsRead
        NasSearchAccess.header = binding::readId
        NasSearchAccess.minimum = { c -> binding.state.value.remote?.takeIf { !it.legacy && binding.allowsRead(c) }?.generation }
        NasSearchAccess.deniedReason = {
            if (binding.state.value.condition == ArchiveCondition.UNKNOWN) lastProbeIssue else SearchIssue.LIBRARY_CHANGED
        }
        NasSearchAccess.probeWhenUnknown = {
            if (binding.state.value.condition == ArchiveCondition.UNKNOWN) probeArchiveAsync()
        }
        NasSearchAccess.conflict = binding::rejected
        NasSearchAccess.sources = { c -> searchSources?.takeIf { it.first == binding.readId(c) }?.second }

        scope.launch {
            var formerlyReady = false
            binding.state.collect { state ->
                _dashboardState.update { dashboard ->
                    val latest = dashboard.remoteStatus
                    val updated = if (latest != null && state.canWrite && state.remote != null) latest.copy(
                        recordsCount = state.remote.records.toInt(), snapshotsCount = state.remote.snapshots.toInt(),
                        archive = state.remote
                    ) else latest
                    dashboard.copy(archiveCondition = state.condition, remoteStatus = updated)
                }
                if (state.canWrite && !formerlyReady) NasMediaRelayManager.kickUpload()
                formerlyReady = state.canWrite
            }
        }
        val store = NasSyncStateStore(
            File(ctx.filesDir, "nas_sync_cursor.json"),
            NasOutbox(File(ctx.filesDir, "nas_sync_outbox.sqlite"))
        )
        stateStore = store
        val loadDeferred = CompletableDeferred<NasSyncCursorState>()
        cursorLoadedDeferred = loadDeferred

        RecordStorageEvents.registerObserver(observer)
        registerNetworkCallback(ctx)
        val power = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (NasSettings.current().syncChargingOnly) {
                    ReadingLibrary.onConnected()
                    catchup.request()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(power, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(power, filter)

        // Never parse potentially ~10MB nas_sync_cursor.json synchronously on Application.onCreate() main thread
        scope.launch {
            NasSyncJobs.request(ctx, NasSyncJobs.PERIODIC)
            val loaded = runCatching { store.load() }.getOrElse {
                reportQueueFailure()
                NasSyncCursorState()
            }
            _syncStatus.value = _syncStatus.value.copy(
                lastSyncAt = loaded.lastSyncAt,
                ackedRecordCount = loaded.ackedRecords.size
            )
            loadDeferred.complete(loaded)
            probeArchiveAsync()
            val cfg = NasSettings.current()
            if (cfg.isConfigured) {
                if (!canAutoSync(cfg)) refreshQueue(ObjectBox.store, store)
                requestDrain()
            }
            maybeTriggerWeeklyAutoPruneAsync()
        }
    }

    private suspend fun awaitCursorLoaded(cursorStore: NasSyncStateStore): NasSyncCursorState {
        val deferred = cursorLoadedDeferred
        if (deferred != null && !deferred.isCompleted) {
            deferred.await()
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
        probeArchiveAsync(networkChanged = true)
        ReadingLibrary.onConnected()
        catchup.request()
    }

    private fun probeArchiveAsync(networkChanged: Boolean = false) {
        val cfg = NasSettings.current()
        val ledger = stateStore ?: return
        if (!cfg.isConfigured) return
        scope.launch {
            if (!archiveProbeMutex.tryLock()) return@launch
            try {
                val snapshot = awaitCursorLoaded(ledger)
                if (ledger.corruptProtected || !cfg.sameArchiveConfig(NasSettings.current())) return@launch
                val revision = archives.binding.revision
                val caps = apiClient.fetchCapabilities(cfg, forceRefresh = false)
                if (!cfg.sameArchiveConfig(NasSettings.current())) return@launch
                val previous = searchSources
                val knownBefore = archives.binding.readId(cfg)
                if (caps.archive != null) {
                    searchSources = caps.archive.id to caps.searchSources
                    archives.observe(cfg, caps.archive, snapshot, revision)
                } else {
                    archives.probe(cfg, snapshot)
                }
                if (knownBefore != null && (networkChanged || previous != searchSources) &&
                    knownBefore == archives.binding.readId(cfg)) NasSearchAccess.invalidate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep local reads available. Do not label a cold start without connectivity as a library switch.
                if (!cfg.sameArchiveConfig(NasSettings.current())) return@launch
                val issue = when {
                    listOf(401,403).any { e.message.orEmpty().contains("HTTP $it") } -> SearchIssue.PAIRING
                    listOf(429,502,503).any { e.message.orEmpty().contains("HTTP $it") } -> SearchIssue.BUSY
                    else -> searchIssue(e)
                }
                val prior = lastProbeIssue
                lastProbeIssue = issue
                if (prior != issue && !archives.binding.allowsRead(cfg)) NasSearchAccess.invalidate()
                _dashboardState.update { it.copy(lastCheckedAt = 0L) }
            } finally {
                archiveProbeMutex.unlock()
            }
        }
    }

    private suspend fun installArchivePlan(cfg: NasConfigSnapshot, plan: NasArchivePlan) {
        check(cfg.sameArchiveConfig(NasSettings.current())) { "配对信息已经变化，请重新核对" }
        val ledger = checkNotNull(stateStore)
        archives.binding.rebind(cfg, plan.diff.target) {
            ledger.replaceVerified(plan.confirmed)
        }
        NasMediaRelayManager.resetArchiveCache()
        handleRebasedQueue()
    }

    private suspend fun handleRebasedQueue() {
        try {
            onArchiveRebased()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            reportQueueFailure()
            throw e
        }
    }

    fun checkArchiveAsync() = reviewArchive(null)
    fun confirmArchiveAsync(diff: NasArchiveDiff) = reviewArchive(diff)

    private fun reviewArchive(confirm: NasArchiveDiff?) {
        val cfg = NasSettings.current()
        val ledger = stateStore ?: return
        if (!cfg.isConfigured || archives.review.value.running) return
        scope.launch {
            syncMutex.withLock {
                if (!cfg.sameArchiveConfig(NasSettings.current())) return@withLock
                try {
                    awaitCursorLoaded(ledger)
                    if (confirm == null) {
                        archives.compare(cfg, ledger, ObjectBox.store, automatic = false,
                            stillAllowed = { checkRun(cfg, manual = true) },
                            install = { installArchivePlan(cfg, it) })
                    } else {
                        archives.confirm(cfg, confirm) { installArchivePlan(cfg, it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _syncStatus.update { it.copy(lastError = e.message ?: "核对失败，已保留手机数据") }
                }
            }
            refreshDashboardStatus(force = true)
        }
    }

    private fun requestDrain() {
        appContext?.let { NasSyncJobs.request(it, NasSyncJobs.RECORDS) }
        catchup.request()
    }

    private fun reportQueueFailure() {
        val reason = "同步待办暂不可用，已保留本地记录和快照"
        _outboxStatus.update { it.copy(countsReliable = false, lastIssue = reason) }
        _dashboardState.update { it.copy(countsReliable = false) }
        _syncStatus.update { it.copy(lastError = reason) }
    }

    private fun publishPending(store: BoxStore, ledger: NasSyncStateStore) {
        val queue = ledger.outbox ?: return
        val count = store.boxFor(UniversalRecord::class.java).count()
        val state = queue.status()
        val reliable = state.countsReliable && !ledger.corruptProtected
        _outboxStatus.value = state.copy(countsReliable = reliable, lastIssue = _syncStatus.value.lastError)
        _dashboardState.update {
            it.copy(localTotalRecords = count, pendingLocalRecords = state.pendingRecords,
                pendingLocalSnapshots = state.pendingSnapshots, countsReliable = reliable)
        }
    }

    private suspend fun refreshQueue(store: BoxStore, ledger: NasSyncStateStore) {
        try {
            if (syncMutex.tryLock()) {
                try {
                    awaitCursorLoaded(ledger)
                    NasOutboxSync(store, ledger).discover()
                } finally {
                    syncMutex.unlock()
                }
            }
            publishPending(store, ledger)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportQueueFailure()
        }
    }

    // Called under syncMutex after replacing the old archive's ACK state.
    private suspend fun onArchiveRebased() {
        val ledger = checkNotNull(stateStore)
        val store = ObjectBox.store
        NasOutboxSync(store, ledger).discover(full = true)
        val fresh = ledger.load()
        _syncStatus.update { it.copy(lastSyncAt = fresh.lastSyncAt, ackedRecordCount = fresh.ackedRecords.size, lastError = null) }
        publishPending(store, ledger)
        if (_outboxStatus.value.let { it.pendingRecords > 0 || it.pendingSnapshots > 0 }) requestDrain()
    }

    internal suspend fun runBackgroundSync(): Boolean {
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.autoSyncEnabled) return false
        if (!canAutoSync(cfg)) return true
        val queue = stateStore?.outbox ?: return true
        val error = syncAllPending().exceptionOrNull()
        return when {
            error != null && isNasClientError(error) -> false
            error != null -> true
            else -> queue.latestSeq() > 0L || queue.reconciliationDue(System.currentTimeMillis())
        }
    }

    fun onConfigChanged() {
        resolver.invalidateCache()
        NasDetailFallback.clearCache()
        val cfg = NasSettings.current()
        if (!archives.binding.isFor(cfg)) {
            searchSources = null
            lastProbeIssue = SearchIssue.OFFLINE
            archives.reset()
            _dashboardState.update { it.copy(archiveCondition = ArchiveCondition.UNKNOWN, remoteStatus = null,
                online = false, lastCheckedAt = 0L, probeError = null) }
        } else _dashboardState.update { it.copy(lastCheckedAt = 0L, probeError = null) }
        probeArchiveAsync()
        ReadingLibrary.onConnected()
        scope.launch {
            appContext?.let { NasSyncJobs.request(it, NasSyncJobs.PERIODIC) }
            val ledger = stateStore
            if (ledger?.outbox?.exists == true) runCatching { ledger.outbox.retryAt(0L) }.onFailure { reportQueueFailure() }
            if (ledger != null && NasSettings.current().isConfigured && !canAutoSync(NasSettings.current())) {
                refreshQueue(ObjectBox.store, ledger)
            }
            requestDrain()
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
        if (!force && prev.loading) return prev
        if (!force && prev.lastCheckedAt > 0L && now - prev.lastCheckedAt in 0L until DASHBOARD_MIN_REFRESH_MS) {
            return prev
        }
        _dashboardState.update { it.copy(loading = true) }
        if (!cfg.isConfigured) {
            _dashboardState.update {
                it.copy(loading = false, online = false, remoteStatus = null,
                    lastCheckedAt = now, probeError = null)
            }
            return _dashboardState.value
        }
        try {
            stateStore?.let { refreshQueue(store, it) }
            val remote = runCatching {
                val revision = archives.binding.revision
                val response = apiClient.fetchSyncStatus(cfg, forceRefresh = force)
                val ledger = checkNotNull(stateStore)
                val cursor = awaitCursorLoaded(ledger)
                check(!ledger.corruptProtected) { "同步账本损坏，已保留手机数据" }
                archives.observe(cfg, response.archive ?: response.asLegacy(cfg), cursor, revision)
                response
            }
            remote.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (cfg == NasSettings.current()) _dashboardState.update {
                it.copy(loading = false, online = remote.isSuccess,
                    archiveCondition = archives.binding.state.value.condition,
                    remoteStatus = remote.getOrNull() ?: it.remoteStatus,
                    lastCheckedAt = System.currentTimeMillis(),
                    probeError = remote.exceptionOrNull()?.let { error -> error.message ?: error.javaClass.simpleName })
            }
        } finally {
            _dashboardState.update { it.copy(loading = false) }
        }
        return _dashboardState.value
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
        val archive = dashboard.archiveCondition
        if (archive !in setOf(ArchiveCondition.UNKNOWN, ArchiveCondition.READY, ArchiveCondition.LEGACY)) {
            return archive.message
        }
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
            if (remote.recordsCount.toLong() < (dashboard.localTotalRecords - pending).coerceAtLeast(0L))
                return "资料库记录数量异常，请核对差异"
            if (archive == ArchiveCondition.LEGACY) return "旧版 NAS · 待传 $pending 条，资料库身份未核验"
            if (archive == ArchiveCondition.UNKNOWN) return "正在确认资料库身份"
            return if (pending == 0L) {
                val caption = if (remote.snapshotsCount == 0) "正文已确认，无待传快照" else "正文和快照已确认"
                "在线 · $caption（NAS ${remote.recordsCount} 条）$shadowTag"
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
            if (syncAllPending(forceBypassConditions = true).isSuccess) ReadingLibrary.uploadManually()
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
        val queue = ledger.outbox ?: return@withLock Result.failure(IllegalStateException("同步待办未初始化"))
        val now = System.currentTimeMillis()
        val retryAt = runCatching { queue.nextRetryAt() }.getOrDefault(0L)
        if (!forceBypassConditions && retryAt - now in 1L..NasOutbox.FULL_INTERVAL_MS) {
            return@withLock Result.success("稍后自动补传")
        }
        _syncStatus.update { it.copy(syncing = true, lastBatchSummary = "正在处理待传记录和快照…", lastError = null) }
        val result = runCatching {
            awaitCursorLoaded(ledger)
            archives.beforeSync(cfg, ledger, store,
                stillAllowed = { checkRun(cfg, forceBypassConditions) },
                install = { installArchivePlan(cfg, it) })
            val device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"
            var reportedAt = 0L
            NasOutboxSync(store, ledger).sync(forceBypassConditions, progress = { progress, updated ->
                _syncStatus.update {
                    it.copy(lastSyncAt = updated.lastSyncAt, ackedRecordCount = updated.ackedRecords.size,
                        lastBatchSummary = progress)
                }
                val current = System.currentTimeMillis()
                if (current - reportedAt >= 2_000L) {
                    publishPending(store, ledger)
                    reportedAt = current
                }
            }) { records, snapshots ->
                pushBatchWithRetry(cfg, records, snapshots, device,
                    maxRetries = if (forceBypassConditions) MAX_BATCH_RETRIES else INCREMENTAL_BATCH_RETRIES,
                    beforeAttempt = { checkRun(cfg, forceBypassConditions) })
            }
        }
        val error = result.exceptionOrNull()
        val latest = ledger.peekCached()
        _syncStatus.update {
            it.copy(syncing = false, lastSyncAt = latest?.lastSyncAt ?: it.lastSyncAt,
                ackedRecordCount = latest?.ackedRecords?.size ?: it.ackedRecordCount,
                lastBatchSummary = result.getOrNull() ?: "同步未完成，已保留本地数据",
                lastError = error?.message)
        }
        runCatching {
            val delay = when {
                error == null || error is NasSyncPaused || error is CancellationException -> 0L
                error is NasArchiveHoldException -> 0L
                isNasClientError(error) || ledger.corruptProtected -> 60 * 60_000L
                error is NasPartialSyncException -> 5 * 60_000L
                else -> 60_000L
            }
            if (delay > 0 || retryAt > 0) queue.retryAt(if (delay > 0) System.currentTimeMillis() + delay else 0L)
            publishPending(store, ledger)
            if (error != null && !isNasClientError(error) && !ledger.corruptProtected) {
                appContext?.let { NasSyncJobs.request(it, NasSyncJobs.RECORDS) }
            }
        }.onFailure { reportQueueFailure() }
        if (error is CancellationException) throw error
        if (error == null || error is NasPartialSyncException) {
            if (forceBypassConditions) refreshDashboardStatus(force = true, store = store)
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
        if (ledger.outbox != null) return NasOutboxSync(store, ledger).sync(true, onProgress, push)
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
        if (!cfg.isConfigured || cursorStore.corruptProtected) return@withLock NasPruneResult(0, "同步状态未就绪")
        try {
            archives.probe(cfg, cursor, force = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock NasPruneResult(0, "资料库身份暂时无法确认，已保留本地内容")
        }
        fun stillAllowed(): Boolean {
            if (!archives.binding.canPrune(cfg)) return false
            if (NasSettings.current() != cfg || cursorStore.peekCached() !== cursor) return false
            if (!automatic) return cfg.isConfigured
            val ctx = appContext ?: return false
            return cfg.autoPruneEnabled && isWifiConnected(ctx) && isCharging(ctx)
        }
        if (cursorStore.corruptProtected || !stillAllowed()) {
            return@withLock NasPruneResult(0, "当前无法安全核验，已保留本地数据")
        }
        cursorStore.flush()
        val safeDays = retentionDays.coerceIn(1, 365)
        val cutoff = nowMillis - safeDays * 86_400_000L
        val records = ArrayList<PruneCandidate>()
        val pinned = try {
            ReadingLibrary.protectedIds()
        } catch (_: Exception) {
            return@withLock NasPruneResult(0, "无法读取离线保留清单，已保留本地数据")
        }
        val survivors = HashSet<RecordIdentity>()
        val recordBox = store.boxFor(UniversalRecord::class.java)
        streamBoxPagesById(recordBox, UniversalRecord_.id, { it.id }) { r ->
            if (r.identity !in pinned && r.captureTime in 1 until cutoff && cursor.isRecordSynced(r)) {
                records.add(PruneCandidate(r.id, r.platform, r.platformId, r.captureTime,
                    NasArchiveIntegrity.recordDigest(r), NasSyncCursorState.computeRecordSignature(r)))
            } else {
                survivors.add(r.identity)
            }
        }
        if (records.isEmpty()) return@withLock NasPruneResult(0, "没有满足保留期且已确认入库的冷记录")
        val candidates = records.mapTo(HashSet()) { RecordIdentity.of(it.platform, it.platformId) }
        val evicted = candidates - survivors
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
                    check(caps.archive?.id == archives.binding.requireWrite(cfg).id) { "目标资料库已变化，已中止清理" }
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
                ReadingLibrary.whileUnpinned(candidates) {
                    NasArchiveIntegrity.deleteVerified(store, records, snapshots) {
                        mayDelete() && !ReadingLibrary.hasPendingPin(candidates)
                    }
                }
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

    internal fun canAutoSync(cfg: NasConfigSnapshot): Boolean {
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
