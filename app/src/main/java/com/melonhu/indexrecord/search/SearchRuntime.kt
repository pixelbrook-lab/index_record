package com.melonhu.indexrecord.search

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.logic.RecordStorageEvents
import com.melonhu.indexrecord.logic.RecordStorageObserver
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchGateway
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.SearchWindow
import com.melonhu.indexrecord.nas.SearchProgress
import kotlinx.coroutines.flow.Flow
import com.melonhu.indexrecord.settings.RecordSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped search & indexing runtime initialized off the main thread.
 * Safe to invoke from unit tests without Android context (no-op when uninitialized).
 */
internal object SearchRuntime {

    private const val TAG = "SearchRuntime"
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recent = RecentSearchWindow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var coordinator: SearchIndexingCoordinator? = null

    @Volatile
    private var engine: HybridSearchEngine? = null

    @Volatile
    private var initDeferred: CompletableDeferred<HybridSearchEngine?>? = null

    private val _indexingState = MutableStateFlow(SearchIndexingState())
    val indexingState: StateFlow<SearchIndexingState> = _indexingState.asStateFlow()

    private val _isCharging = MutableStateFlow(false)
    private val _isScreenOff = MutableStateFlow(false)
    private val _isWifiConnected = MutableStateFlow(false)
    private var powerReceiverRegistered = false
    private var screenReceiverRegistered = false
    private var displayListenerRegistered = false
    private var networkCallbackRegistered = false
    @Volatile
    private var lastScreenOffKeepAlive = false

    private val storageObserver = object : RecordStorageObserver {
        override fun onRecordsPersisted(records: List<UniversalRecord>) {
            this@SearchRuntime.onRecordsPersisted(records)
        }

        override fun onDatabaseCleared() {
            recent.clear()
            this@SearchRuntime.clearAllIndexes()
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        _isCharging.value = queryIsCharging(ctx)
        _isScreenOff.value = queryIsScreenOff(ctx)
        _isWifiConnected.value = queryIsWifiConnected(ctx)
        registerPowerReceiver(ctx)
        registerScreenReceiver(ctx)
        registerDisplayListener(ctx)
        registerNetworkCallback(ctx)
        RecordStorageEvents.registerObserver(storageObserver)
        val deferred = CompletableDeferred<HybridSearchEngine?>()
        initDeferred = deferred

        runtimeScope.launch {
            try {
                val coord = SearchIndexingCoordinator.create(
                    context = ctx,
                    store = ObjectBox.store,
                    autoIndexModeFlow = RecordSettings.semanticAutoIndexMode,
                    isChargingFlow = _isCharging.asStateFlow(),
                    isScreenOffFlow = _isScreenOff.asStateFlow(),
                    imageAutoIndexModeFlow = RecordSettings.imageAutoIndexMode,
                    isWifiConnectedFlow = _isWifiConnected.asStateFlow(),
                    backendModeFlow = RecordSettings.semanticBackendMode,
                    isScreenOffNow = { _isScreenOff.value && queryIsScreenOff(ctx) }
                )
                val eng = HybridSearchEngine(
                    ftsStore = coord.ftsStore,
                    vectorStore = coord.vectorStore,
                    modelManager = coord.modelManager,
                    store = ObjectBox.store,
                    recent = recent
                )
                coordinator = coord
                engine = eng
                deferred.complete(eng)
                coord.start(remoteSearch = NasSettings.current().usesRemoteSearch)
                coord.state.collect { state ->
                    _indexingState.value = state
                    val shouldKeepAlive = state.shouldRunScreenOffKeepAlive
                    if (shouldKeepAlive != lastScreenOffKeepAlive) {
                        lastScreenOffKeepAlive = ScreenOffIndexingService.sync(ctx, shouldKeepAlive)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize search runtime", t)
                _indexingState.value = _indexingState.value.copy(
                    lastError = t.message ?: t.javaClass.simpleName
                )
                deferred.complete(null)
            }
        }
    }

    suspend fun awaitEngine(): HybridSearchEngine? {
        engine?.let { return it }
        return initDeferred?.await()
    }

    fun search(
        query: String,
        filter: SearchFilter,
        limit: Int,
        config: NasConfigSnapshot,
        immediate: Boolean,
        window: StateFlow<SearchWindow>? = null
    ): Flow<SearchProgress> {
        return NasSearchGateway.search(
            query = query,
            filter = filter,
            limit = limit,
            config = config,
            immediate = immediate,
            window = window,
            localEngineProvider = {
                val local = awaitEngine()
                coordinator?.awaitRecentHistory()
                local
            }
        )
    }

    internal fun seedRecent(records: io.objectbox.Box<UniversalRecord>, fts: SearchFtsStore) {
        recent.seed(records, fts)
    }

    fun onRecordsPersisted(records: List<UniversalRecord>) {
        if (records.isEmpty()) return
        recent.remember(records)
        val coord = coordinator
        if (coord != null) {
            coord.onRecordsPersisted(records)
            recent.indexed(records)
        } else {
            runtimeScope.launch {
                awaitEngine()
                coordinator?.let {
                    it.onRecordsPersisted(records)
                    recent.indexed(records)
                }
            }
        }
    }

    internal fun onTextBackfilled(rows: List<RecordTextInput>) {
        recent.backfilled(rows)
    }

    fun boostForSearchScreen() {
        val coord = coordinator
        if (coord != null) {
            coord.boostForSearchScreen()
        } else {
            runtimeScope.launch {
                awaitEngine()
                coordinator?.boostForSearchScreen()
            }
        }
    }

    fun pauseIndexing() {
        coordinator?.pause()
    }

    fun resumeIndexing() {
        coordinator?.resume()
    }

    fun retryFailedIndexing() {
        coordinator?.retryFailed()
    }

    fun clearImageCache() {
        coordinator?.clearImageCache()
    }

    suspend fun clearImageCacheSync() {
        val coord = coordinator ?: run {
            awaitEngine()
            coordinator
        }
        coord?.let {
            withContext(Dispatchers.IO) { it.clearImageCacheSync() }
        }
    }

    fun startModelDownload() {
        val coord = coordinator
        if (coord != null) {
            coord.startModelDownload()
        } else {
            runtimeScope.launch {
                awaitEngine()
                coordinator?.startModelDownload()
            }
        }
    }

    fun pauseModelDownload() {
        coordinator?.pauseModelDownload()
    }

    fun cancelModelDownload() {
        coordinator?.cancelModelDownload()
    }

    fun deleteDownloadedModel() {
        coordinator?.deleteDownloadedModel()
    }

    suspend fun deleteDownloadedModelSync() {
        val coord = coordinator ?: run {
            awaitEngine()
            coordinator
        }
        coord?.let {
            withContext(Dispatchers.IO) { it.deleteDownloadedModelSync() }
        }
    }

    suspend fun clearVectorIndexSync() {
        val coord = coordinator ?: run {
            awaitEngine()
            coordinator
        }
        coord?.let {
            withContext(Dispatchers.IO) { it.clearVectorIndexOnlySync() }
        }
    }

    suspend fun clearFtsIndexSync(keepPaused: Boolean = false) {
        val coord = coordinator ?: run {
            awaitEngine()
            coordinator
        }
        coord?.let {
            withContext(Dispatchers.IO) { it.clearFtsIndexOnlySync(keepPaused = keepPaused) }
        }
    }

    fun clearAllIndexes() {
        val coord = coordinator
        if (coord != null) {
            coord.clearAllIndexes()
        } else {
            runtimeScope.launch {
                awaitEngine()
                coordinator?.clearAllIndexes()
            }
        }
    }

    suspend fun removeRecords(recordIds: Collection<Long>, reclaimSpace: Boolean = true): Int {
        if (recordIds.isEmpty()) return 0
        recent.remove(recordIds)
        val coord = coordinator ?: run {
            awaitEngine()
            coordinator
        }
        return if (coord != null) {
            withContext(Dispatchers.IO) {
                coord.removeRecords(recordIds, reclaimSpace = reclaimSpace)
            }
        } else {
            0
        }
    }

    fun refreshScreenState() {
        val ctx = appContext ?: return
        val screenOff = queryIsScreenOff(ctx)
        updateScreenOffState(ctx, screenOff)
    }

    private fun updateScreenOffState(context: Context, screenOff: Boolean) {
        _isScreenOff.value = screenOff
        if (!screenOff && lastScreenOffKeepAlive) {
            lastScreenOffKeepAlive = ScreenOffIndexingService.sync(context, false)
        }
    }

    private fun registerPowerReceiver(context: Context) {
        if (powerReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ignored: Context?, intent: Intent?) {
                _isCharging.value = when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED -> true
                    Intent.ACTION_POWER_DISCONNECTED -> false
                    else -> queryIsCharging(context)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        powerReceiverRegistered = true
    }

    private fun registerScreenReceiver(context: Context) {
        if (screenReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ignored: Context?, intent: Intent?) {
                val screenOff = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> true
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> false
                    else -> queryIsScreenOff(context)
                }
                updateScreenOffState(context, screenOff)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        screenReceiverRegistered = true
    }

    private fun registerDisplayListener(context: Context) {
        if (displayListenerRegistered) return
        val dm = context.getSystemService(DisplayManager::class.java) ?: return
        runCatching {
            dm.registerDisplayListener(
                object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = Unit
                    override fun onDisplayRemoved(displayId: Int) = Unit
                    override fun onDisplayChanged(displayId: Int) {
                        if (displayId == Display.DEFAULT_DISPLAY) {
                            updateScreenOffState(context, queryIsScreenOff(context))
                        }
                    }
                },
                Handler(Looper.getMainLooper())
            )
            displayListenerRegistered = true
        }.onFailure { t ->
            Log.w(TAG, "Failed to register display listener", t)
        }
    }

    private fun queryIsScreenOff(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        !pm.isInteractive
    }.getOrDefault(false)

    private fun queryIsCharging(context: Context): Boolean {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (batteryIntent != null) {
            return isChargingFromBatteryIntent(batteryIntent)
        }
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return batteryManager?.isCharging == true
    }

    internal fun isChargingFromBatteryIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (plugged != 0) return true
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _isWifiConnected.value = queryIsWifiConnected(context)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    _isWifiConnected.value = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }

                override fun onLost(network: Network) {
                    _isWifiConnected.value = queryIsWifiConnected(context)
                }
            })
            networkCallbackRegistered = true
        }.onFailure { t ->
            Log.w(TAG, "Failed to register network callback", t)
        }
    }

    private fun queryIsWifiConnected(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)
}
