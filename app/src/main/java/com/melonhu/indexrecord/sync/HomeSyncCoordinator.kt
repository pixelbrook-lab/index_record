package com.melonhu.indexrecord.sync

import android.app.Application
import android.app.BroadcastOptions
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import io.objectbox.BoxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.settings.RecordSettings

/** Owns host wake-up and the bounded foreground drain; tied to the caller's lifecycle scope. */
class HomeSyncCoordinator(
    private val application: Application,
    private val scope: CoroutineScope,
    store: BoxStore = ObjectBox.store,
    private val drainPending: suspend (retryRetained: Boolean) -> Unit = {},
    private val isRootModeEnabled: () -> Boolean = { RecordSettings.rootModeEnabled.value },
    private val pullWithRoot: suspend () -> RootQueueSyncer.SyncResult = {
        RootQueueSyncer.syncAll(application, store)
    }
) {
    private val rawBox = store.boxFor(RawData::class.java)
    private val offlineDrainer by lazy { RootQueueDrainer(application, rawBox) }

    // Select one consumer before touching the queue. Never run both after a partial drain.
    private suspend fun pullIfEnabled(): Boolean {
        if (!isRootModeEnabled()) return false
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) {
            if (!offlineDrainer.isRootAvailable(forceRecheck = true)) return false
            offlineDrainer.drainOfflineQueues(
                hostPackages = PlatformCatalog.hostPackages,
                onBatchPersisted = { drainPending(false) }
            )
            return true
        }
        return pullWithRoot() !is RootQueueSyncer.SyncResult.RootUnavailable
    }
    private val refreshMutex = Mutex()
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    fun start() {
        scope.launch(Dispatchers.IO) {
            if (pullIfEnabled()) return@launch
            sendSyncBroadcast()
        }
    }

    private fun sendSyncBroadcast() {
        RecordSyncBridge.init(application)
        val bundle = Bundle().apply { putBinder("sync_binder", RecordSyncBridge) }
        val options = if (Build.VERSION.SDK_INT >= 34) {
            BroadcastOptions.makeBasic()
                .setDeferralPolicy(BroadcastOptions.DEFERRAL_POLICY_NONE).toBundle()
        } else null
        for (pkg in PlatformCatalog.hostPackages) {
            try {
                val intent = Intent("com.melonhu.indexrecord.ACTION_SYNC").apply {
                    setPackage(pkg)
                    putExtras(bundle)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                }
                application.sendBroadcast(intent, null, options)
            } catch (e: Exception) {
                Log.w("HomeSyncCoordinator", "Failed to request sync from $pkg", e)
            }
        }
    }

    private fun activePendingCount(): Long {
        val query = rawBox.query(RawData_.isParsed.equal(false)).build()
        return try {
            query.count()
        } finally {
            query.close()
        }
    }

    private fun latestActiveRawId(): Long {
        val query = rawBox.query(RawData_.isParsed.equal(false)).orderDesc(RawData_.id).build()
        return try {
            query.findFirst()?.id ?: 0L
        } finally {
            query.close()
        }
    }

    suspend fun refresh(): Boolean {
        if (!refreshMutex.tryLock()) return false
        _isRefreshing.value = true
        var lastMaxId = 0L
        try {
            withContext(Dispatchers.IO) {
                if (pullIfEnabled()) {
                    drainPending(true)
                    lastMaxId = latestActiveRawId()
                    return@withContext
                }
                sendSyncBroadcast()
                // Retry previously retained active items at most once per refresh.
                drainPending(true)
                val start = SystemClock.elapsedRealtime()
                var lastPending = activePendingCount()
                lastMaxId = latestActiveRawId()
                var hasReceivedNew = false
                var stableStart = start
                while (SystemClock.elapsedRealtime() - start < 15_000L) {
                    delay(150)
                    var pending = activePendingCount()
                    val maxId = latestActiveRawId()
                    val now = SystemClock.elapsedRealtime()
                    if (maxId > lastMaxId) {
                        hasReceivedNew = true
                        drainPending(false)
                        pending = activePendingCount()
                        lastMaxId = latestActiveRawId()
                        lastPending = pending
                        stableStart = SystemClock.elapsedRealtime()
                        continue
                    }
                    if (pending != lastPending) {
                        lastPending = pending
                        stableStart = now
                    }
                    if (!hasReceivedNew) {
                        if (now - start >= 1_500L) break
                    } else if (pending == 0L && now - stableStart >= 800L) {
                        break
                    } else if (now - stableStart >= 1_500L) {
                        break
                    }
                }
                if (latestActiveRawId() > lastMaxId) {
                    drainPending(false)
                }
            }
            return true
        } finally {
            _isRefreshing.value = false
            refreshMutex.unlock()
            scope.launch(Dispatchers.IO) {
                if (latestActiveRawId() > lastMaxId) drainPending(false)
            }
        }
    }
}
