package com.melonhu.indexrecord.nas

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class NasMediaRelayStats(
    val uploadedCount: Int = 0,
    val revivedCount: Int = 0,
    val skippedExistingCount: Int = 0,
    val pendingCount: Int = 0,
    val rejectedCount: Int = 0,
    val lastHostApp: String = "",
    val lastError: String? = null
)

/**
 * Mobile-side universal image relay queue.
 * Accepts raw image bytes captured opportunistically while the user views posts in hooked host apps,
 * deduplicates against NAS via /api/v1/media/exists, uploads missing assets to /api/v1/media/upload,
 * and deletes local staging files immediately upon NAS ACK.
 * Never reads, stores, or transmits any host cookies or auth headers.
 */
internal object NasMediaRelayManager {
    private const val TAG = "NasMediaRelay"
    internal const val STAGING_DIR_NAME = "nas_media_relay"
    internal const val MAX_STAGING_BYTES = 64L * 1024L * 1024L
    internal const val MAX_STAGING_FILES = 120
    private const val MAX_SEEN_URLS = 3000
    private const val BATCH_DEBOUNCE_MS = 800L
    private const val MAX_BATCH_SIZE = 20
    internal const val MAX_RETRIES_PER_ITEM = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private val drainScheduled = AtomicBoolean(false)
    private val archiveEpoch = AtomicLong()
    private var networkRetries = 0
    private val seenLock = Any()
    private val seenUrls = object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_SEEN_URLS
    }
    private val retryCounts = ConcurrentHashMap<String, Int>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var networkCallbackRegistered = false

    private val _stats = MutableStateFlow(NasMediaRelayStats())
    val stats: StateFlow<NasMediaRelayStats> = _stats.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        NasSettings.init(ctx)
        registerNetworkCallback(ctx)

        // Keep Application.onCreate() main thread free of filesystem scans
        scope.launch {
            drainMutex.withLock {
                val dir = stagingDir(ctx)
                val cfg = NasSettings.current()
                if (!cfg.enabled || !cfg.mediaRelayEnabled) {
                    clearDirectory(dir)
                    _stats.value = _stats.value.copy(pendingCount = 0)
                    return@withLock
                }
                if (enforceStagingQuota(dir) > 0) {
                    scheduleDrain()
                }
            }
        }
    }

    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkReady(context, cm.getNetworkCapabilities(network))
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    onNetworkReady(context, networkCapabilities)
                }

                override fun onLost(network: Network) {
                    NasSyncManager.resolver.invalidateCache()
                }
            })
            networkCallbackRegistered = true
        }.onFailure { t ->
            runCatching { Log.w(TAG, "Failed to register media relay network callback", t) }
        }
    }

    private fun onNetworkReady(context: Context, caps: NetworkCapabilities?) {
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.mediaRelayEnabled) return
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true
        if (!hasInternet) return
        val isWifiOrEth = caps?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } ?: isWifiConnected(context)
        if (!cfg.mediaRelayWifiOnly || isWifiOrEth) {
            kickUpload()
        }
    }

    /**
     * Triggers an upload pass for any staged images when configuration and network conditions allow.
     */
    fun kickUpload() {
        val ctx = appContext ?: return
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.mediaRelayEnabled) return
        if (cfg.mediaRelayWifiOnly && !isWifiConnected(ctx)) return
        scheduleDrain(debounceMs = 200L)
    }

    fun offerS1Image(raw: String, response: okhttp3.Response): okhttp3.Response {
        val context = appContext ?: return response
        if (!raw.contains("/forum/") || S1Images.key(raw) == null) return response
        val cfg = NasSettings.current()
        if (!cfg.mediaRelayEnabled || !cfg.isConfigured || !NasSearchAccess.allowed(cfg)) return response
        val archive = NasSearchAccess.header(cfg) ?: return response
        return runCatching { S1Images.onImage(context, archive, raw, response) }.getOrDefault(response)
    }

    fun stagingDir(context: Context): File {
        val dir = File(context.cacheDir, STAGING_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun isUrlRecentlyHandled(url: String): Boolean = synchronized(seenLock) {
        seenUrls.containsKey(url)
    }

    fun markUrlHandled(url: String) {
        synchronized(seenLock) { seenUrls[url] = true }
        if (url.contains("/forum/") && S1Images.key(url) != null) {
            NasSearchAccess.header(NasSettings.current())?.let { S1Images.markStored(it, url) }
        }
    }

    /** A different library must not inherit URL hits from the previous NAS. Keep all staged files. */
    fun resetArchiveCache() {
        archiveEpoch.incrementAndGet()
        synchronized(seenLock) { seenUrls.clear() }
        retryCounts.clear()
        networkRetries = 0
        kickUpload()
    }

    fun clearStagingAndReset() {
        scope.launch {
            clearStagingAndResetSync()
        }
    }

    suspend fun clearStagingAndResetSync() {
        val ctx = appContext ?: return
        drainMutex.withLock {
            clearDirectory(stagingDir(ctx))
            retryCounts.clear()
            synchronized(seenLock) { seenUrls.clear() }
            _stats.value = _stats.value.copy(pendingCount = 0, lastError = null)
        }
    }

    fun onConfigChanged(updatePeriodic: Boolean) {
        val cfg = NasSettings.current()
        appContext?.let { context ->
            scope.launch {
                if (updatePeriodic) NasSyncJobs.request(context, NasSyncJobs.PERIODIC)
                NasSyncJobs.request(context, NasSyncJobs.MEDIA)
            }
        }
        if (!cfg.enabled || !cfg.mediaRelayEnabled) {
            clearStagingAndReset()
        } else if (cfg.isConfigured) {
            kickUpload()
        }
    }

    /**
     * Called by HookDataProvider.insert when a host process finishes writing media_payload/<token>.
     * Runs fast and never blocks the host binder thread on network I/O.
     */
    fun enqueueFromProvider(
        context: Context,
        token: String,
        url: String,
        hostApp: String,
        contentType: String,
        expectedArchive: String? = null
    ): Boolean {
        val ctx = context.applicationContext ?: context
        if (appContext == null) {
            appContext = ctx
            registerNetworkCallback(ctx)
        }
        NasSettings.init(ctx)
        val dir = stagingDir(ctx)
        val binFile = File(dir, "$token.bin")
        val metaFile = File(dir, "$token.meta")
        val cleanUrl = url.trim()

        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.mediaRelayEnabled || !isValidHttpUrl(cleanUrl) ||
            (expectedArchive != null && expectedArchive != NasSearchAccess.header(cfg))) {
            binFile.delete()
            metaFile.delete()
            return false
        }
        if (!binFile.isFile || binFile.length() <= 0L) {
            binFile.delete()
            metaFile.delete()
            return false
        }
        if (isUrlRecentlyHandled(cleanUrl)) {
            binFile.delete()
            metaFile.delete()
            _stats.value = _stats.value.copy(
                skippedExistingCount = _stats.value.skippedExistingCount + 1
            )
            return true
        }

        return try {
            val work = File(dir, "$token.meta.part")
            work.writeText(
                buildString {
                    append(cleanUrl).append('\n')
                    append(contentType.lineSequence().first().trim()).append('\n')
                    append(hostApp.lineSequence().first().trim())
                    if (expectedArchive != null) append('\n').append(expectedArchive)
                },
                Charsets.UTF_8
            )
            publishStagedItem(dir, token)
            scheduleDrain()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stage relayed media meta", e)
            binFile.delete()
            metaFile.delete()
            false
        }
    }

    private fun scheduleDrain(debounceMs: Long = BATCH_DEBOUNCE_MS) {
        if (!drainScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                appContext?.let { NasSyncJobs.request(it, NasSyncJobs.MEDIA) }
                if (debounceMs > 0L) delay(debounceMs)
                drainScheduled.set(false)
                drainPending()
            } catch (ce: CancellationException) {
                drainScheduled.set(false)
                throw ce
            } catch (e: Exception) {
                drainScheduled.set(false)
                Log.w(TAG, "Relay drain failed", e)
            }
        }
    }

    internal suspend fun runBackgroundRelay(): Boolean {
        val cfg = NasSettings.current()
        if (NasSyncJobs.constraints(cfg, NasSyncJobs.MEDIA) == null) return false
        drainPending()
        return _stats.value.pendingCount > 0 && NasSettings.current().mediaRelayEnabled
    }

    internal suspend fun drainPending() {
        val ctx = appContext ?: return
        drainMutex.withLock {
            val dir = stagingDir(ctx)
            drainDirectoryLocked(
                dir = dir,
                configProvider = { NasSettings.current() },
                isWifiProvider = { isWifiConnected(ctx) },
                checkExists = { cfg, urls -> NasSyncManager.apiClient.checkMediaExists(cfg, urls) },
                uploadItem = { cfg, item ->
                    NasSyncManager.apiClient.uploadRelayedMedia(cfg, item.url, item.binFile, item.contentType, item.archive)
                },
                onNetworkError = { NasSyncManager.resolver.invalidateCache() }
            )
            val stats = _stats.value
            if (stats.pendingCount == 0 || stats.lastError == null) {
                networkRetries = 0
            } else if (networkRetries < 3 && NasSettings.current().mediaRelayEnabled &&
                (!NasSettings.current().mediaRelayWifiOnly || isWifiConnected(ctx))) {
                val wait = longArrayOf(8_000L, 30_000L, 90_000L)[networkRetries++]
                scope.launch {
                    delay(wait)
                    if (_stats.value.pendingCount > 0 && _stats.value.lastError != null) kickUpload()
                }
            }
        }
    }

    internal suspend fun drainDirectoryLocked(
        dir: File,
        configProvider: () -> NasConfigSnapshot,
        isWifiProvider: () -> Boolean,
        checkExists: (NasConfigSnapshot, List<String>) -> Set<String>,
        uploadItem: (NasConfigSnapshot, StagedMediaItem) -> NasMediaUploadResult,
        onNetworkError: () -> Unit = {}
    ) {
        val cfg = configProvider()
        if (!cfg.isConfigured || !cfg.mediaRelayEnabled) {
            clearDirectory(dir)
            _stats.value = _stats.value.copy(pendingCount = 0)
            return
        }
        if (cfg.mediaRelayWifiOnly && !isWifiProvider()) {
            enforceStagingQuota(dir)
            return
        }

        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val latestCfg = configProvider()
            if (!latestCfg.isConfigured || !latestCfg.mediaRelayEnabled) {
                clearDirectory(dir)
                _stats.value = _stats.value.copy(pendingCount = 0)
                return
            }
            if (latestCfg.mediaRelayWifiOnly && !isWifiProvider()) {
                _stats.value = _stats.value.copy(pendingCount = listStagedItems(dir).size)
                return
            }

            val target = NasSearchAccess.header(latestCfg)
            val batch = listStagedItems(dir).filter { it.archive == null || it.archive == target }.take(MAX_BATCH_SIZE)
            if (batch.isEmpty()) {
                _stats.value = _stats.value.copy(pendingCount = 0)
                return
            }

            val epoch = archiveEpoch.get()
            val uniqueUrls = batch.map { it.url }.distinct()
            val existingSet = try {
                checkExists(latestCfg, uniqueUrls)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                onNetworkError()
                runCatching { Log.w(TAG, "checkMediaExists failed: ${e.message}") }
                _stats.value = _stats.value.copy(
                    pendingCount = listStagedItems(dir).size,
                    lastError = relayError(e)
                )
                return
            }

            var batchUploaded = 0
            var batchRevived = 0
            var batchSkipped = 0
            var batchDropped = 0
            var lastHost = _stats.value.lastHostApp
            var transientNetworkError: String? = null

            for (item in batch) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (archiveEpoch.get() != epoch ||
                    (item.archive != null && item.archive != NasSearchAccess.header(latestCfg))) return
                if (!latestCfg.sameRelayConfig(configProvider()) || (latestCfg.mediaRelayWifiOnly && !isWifiProvider())) break
                if (item.url in existingSet || isUrlRecentlyHandled(item.url)) {
                    markUrlHandled(item.url)
                    deleteItem(item)
                    retryCounts.remove(item.token)
                    batchSkipped++
                    continue
                }
                try {
                    val res = uploadItem(latestCfg, item)
                    if (archiveEpoch.get() != epoch || !latestCfg.sameRelayConfig(configProvider())) return
                    if (res.ok) {
                        markUrlHandled(item.url)
                        deleteItem(item)
                        retryCounts.remove(item.token)
                        batchUploaded++
                        if (res.revived) batchRevived++
                        if (item.hostApp.isNotBlank()) lastHost = item.hostApp
                    } else if (res.permanentRejection) {
                        // Non-image or oversized file: drop immediately so it never retries forever
                        deleteItem(item)
                        retryCounts.remove(item.token)
                        batchDropped++
                    } else {
                        // Defensive fallback (P2-5): unexpected non-ok, non-permanent result must NEVER spin forever
                        val tries = (retryCounts[item.token] ?: 0) + 1
                        if (tries >= MAX_RETRIES_PER_ITEM) {
                            deleteItem(item)
                            retryCounts.remove(item.token)
                            batchDropped++
                        } else {
                            retryCounts[item.token] = tries
                        }
                        transientNetworkError = res.error.ifBlank { "NAS 返回未预期上传状态" }
                        break
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onNetworkError()
                    // A connection error says nothing about the file. Keep it under the normal staging quota.
                    transientNetworkError = relayError(e)
                    break
                }
            }

            val remaining = listStagedItems(dir).size
            val cur = _stats.value
            _stats.value = cur.copy(
                uploadedCount = cur.uploadedCount + batchUploaded,
                revivedCount = cur.revivedCount + batchRevived,
                skippedExistingCount = cur.skippedExistingCount + batchSkipped,
                pendingCount = remaining,
                lastHostApp = lastHost,
                rejectedCount = cur.rejectedCount + batchDropped,
                lastError = transientNetworkError
            )
            if (transientNetworkError != null) return
            if (batchUploaded == 0 && batchSkipped == 0 && batchDropped == 0) return
        }
    }

    private fun relayError(error: Exception): String = when {
        isNasClientError(error) -> "NAS 未接受上传，请检查连接配置和授权。图片暂存在手机"
        else -> "上传中断，图片暂存在手机，恢复连接后重试"
    }

    internal data class StagedMediaItem(
        val token: String,
        val binFile: File,
        val metaFile: File,
        val url: String,
        val contentType: String,
        val hostApp: String,
        val lastModified: Long,
        val archive: String? = null
    )

    @Synchronized
    internal fun listStagedItems(dir: File): List<StagedMediaItem> {
        val metas = dir.listFiles { _, name -> name.endsWith(".meta") } ?: return emptyList()
        val items = ArrayList<StagedMediaItem>(metas.size)
        for (meta in metas) {
            val token = meta.name.removeSuffix(".meta")
            val bin = File(dir, "$token.bin")
            if (!bin.isFile || bin.length() <= 0L) {
                meta.delete()
                bin.delete()
                continue
            }
            val lines = runCatching { meta.readLines(Charsets.UTF_8) }.getOrNull()
            val url = lines?.getOrNull(0)?.trim().orEmpty()
            if (!isValidHttpUrl(url)) {
                meta.delete()
                bin.delete()
                continue
            }
            val ct = lines?.getOrNull(1)?.trim().orEmpty().ifBlank { "application/octet-stream" }
            val host = lines?.getOrNull(2)?.trim().orEmpty()
            val archive = lines?.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            items.add(StagedMediaItem(token, bin, meta, url, ct, host, bin.lastModified(), archive))
        }
        items.sortBy { it.lastModified }
        return items
    }

    // A burst of distinct tokens changes only the totals. Never cache URLs or
    // upload decisions: the uploader always opens the current files from disk.
    private data class Usage(val dir: File, val files: Int, val bytes: Long, val checkedAt: Long)
    private var usage: Usage? = null

    private fun publishUsage(next: Usage): Int {
        usage = next
        _stats.update { it.copy(pendingCount = next.files) }
        return next.files
    }

    /** Only complete .meta files count. Serialize their publication with quota checks,
     * not with network I/O. Reconcile against disk before any eviction, on a
     * replacement, after restart and at least every two seconds of sustained input. */
    @Synchronized
    internal fun publishStagedItem(dir: File, token: String): Int {
        val bin = File(dir, "$token.bin")
        val meta = File(dir, "$token.meta")
        val size = bin.length()
        check(bin.isFile && size > 0L)
        val previous = usage?.takeIf {
            it.dir == dir && System.nanoTime() - it.checkedAt in 0L until 2_000_000_000L &&
                it.files < MAX_STAGING_FILES && size <= MAX_STAGING_BYTES - it.bytes && !meta.exists()
        }
        check(File(dir, "$token.meta.part").renameTo(meta))
        return if (previous == null) enforceStagingQuota(dir)
        else publishUsage(previous.copy(files = previous.files + 1, bytes = previous.bytes + size))
    }

    @Synchronized
    internal fun enforceStagingQuota(
        dir: File,
        maxBytes: Long = MAX_STAGING_BYTES,
        maxFiles: Int = MAX_STAGING_FILES
    ): Int {
        if (!dir.isDirectory) {
            usage = null
            _stats.update { it.copy(pendingCount = 0) }
            return 0
        }
        // Clean orphan .bin files older than 2 minutes with no .meta companion
        val now = System.currentTimeMillis()
        dir.listFiles { _, name -> name.endsWith(".bin") }?.forEach { bin ->
            val token = bin.name.removeSuffix(".bin")
            val meta = File(dir, "$token.meta")
            if (!meta.exists() && now - bin.lastModified() > 120_000L) {
                bin.delete()
            }
        }
        val items = listStagedItems(dir)
        var totalBytes = items.sumOf { it.binFile.length() }
        var remaining = items.size
        for (oldest in items) {
            if (remaining <= maxFiles && totalBytes <= maxBytes) break
            totalBytes -= oldest.binFile.length()
            deleteItem(oldest)
            retryCounts.remove(oldest.token)
            remaining--
        }
        return publishUsage(Usage(dir, remaining, totalBytes, System.nanoTime()))
    }

    @Synchronized
    internal fun resetForTest() {
        usage = null
        retryCounts.clear()
        synchronized(seenLock) { seenUrls.clear() }
        _stats.value = NasMediaRelayStats()
    }

    @Synchronized
    private fun deleteItem(item: StagedMediaItem) {
        usage = null
        item.binFile.delete()
        item.metaFile.delete()
    }

    @Synchronized
    private fun clearDirectory(dir: File) {
        usage = null
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun isValidHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    internal fun isWifiConnected(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(false)
    }
}
