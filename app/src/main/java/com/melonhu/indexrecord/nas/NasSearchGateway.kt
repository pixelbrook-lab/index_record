package com.melonhu.indexrecord.nas

import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.search.HybridSearchEngine
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchMatchSource
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Thin search routing gateway sitting above HybridSearchEngine:
 * - Local mode: straight pass-through to local engine.
 * - NAS mode: calls NAS 4-way hybrid search with short 2.5s/5s timeout and publishes latency badge.
 * - Network failure/offline: silently degrades to local FTS5 exact search and publishes a gentle degraded badge.
 */
internal object NasSearchGateway {
    private const val TAG = "NasSearchGateway"
    internal const val LOCAL_SEARCH_DEBOUNCE_MS = 180L
    internal const val REMOTE_SEARCH_DEBOUNCE_MS = 350L

    private val _lastSearchNotice = MutableStateFlow<String?>(null)
    val lastSearchNotice: StateFlow<String?> = _lastSearchNotice.asStateFlow()

    private val _lastSearchDegraded = MutableStateFlow(false)
    val lastSearchDegraded: StateFlow<Boolean> = _lastSearchDegraded.asStateFlow()

    /**
     * Adaptive search input debounce:
     * - Local search keeps 180ms for instant feel.
     * - NAS remote search raises debounce to 350ms to cut redundant HTTP requests while typing.
     */
    internal fun searchDebounceMillis(config: NasConfigSnapshot = NasSettings.current()): Long =
        if (config.isConfigured && config.remoteSearchEnabled) REMOTE_SEARCH_DEBOUNCE_MS else LOCAL_SEARCH_DEBOUNCE_MS

    fun clearNotice() {
        _lastSearchNotice.value = null
        _lastSearchDegraded.value = false
    }

    suspend fun search(
        query: String,
        filter: SearchFilter,
        limit: Int,
        localEngineProvider: suspend () -> HybridSearchEngine?
    ): HybridSearchOutput {
        val cfg = NasSettings.current()
        return searchWithProvidersDetailed(
            query = query,
            filter = filter,
            limit = limit,
            config = cfg,
            remoteSearch = { q, f, lim ->
                withContext(Dispatchers.IO) {
                    NasSyncManager.apiClient.searchDetailed(
                        config = cfg,
                        query = q,
                        filter = f,
                        limit = lim,
                        localIdResolver = ::findLocalRecordId
                    )
                }
            },
            localSearch = { q, f, lim ->
                localEngineProvider()?.search(q, filter = f, limit = lim)
                    ?: HybridSearchOutput(query = q.trim(), highlightTerms = emptyList(), results = emptyList(), usedVectorSearch = false)
            }
        )
    }

    internal suspend fun searchWithProviders(
        query: String,
        filter: SearchFilter,
        limit: Int,
        config: NasConfigSnapshot,
        remoteSearch: suspend (String, SearchFilter, Int) -> HybridSearchOutput,
        localSearch: suspend (String, SearchFilter, Int) -> HybridSearchOutput
    ): HybridSearchOutput = searchWithProvidersDetailed(
        query = query,
        filter = filter,
        limit = limit,
        config = config,
        remoteSearch = { q, f, lim ->
            val started = System.nanoTime()
            val out = remoteSearch(q, f, lim)
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            NasSearchExecution(output = out, serverLatencyMs = elapsed, clientLatencyMs = elapsed, embeddingModel = "")
        },
        localSearch = localSearch
    )

    internal suspend fun searchWithProvidersDetailed(
        query: String,
        filter: SearchFilter,
        limit: Int,
        config: NasConfigSnapshot,
        remoteSearch: suspend (String, SearchFilter, Int) -> NasSearchExecution,
        localSearch: suspend (String, SearchFilter, Int) -> HybridSearchOutput
    ): HybridSearchOutput {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            clearNotice()
            return HybridSearchOutput(query = "", highlightTerms = emptyList(), results = emptyList(), usedVectorSearch = false)
        }

        if (!config.isConfigured || !config.remoteSearchEnabled) {
            clearNotice()
            return localSearch(trimmed, filter, limit)
        }

        val remoteResult = runCatching { remoteSearch(trimmed, filter, limit) }
        val err = remoteResult.exceptionOrNull()
        if (err is CancellationException) throw err
        if (remoteResult.isSuccess) {
            val exec = remoteResult.getOrThrow()
            val latencyMs = (if (exec.serverLatencyMs > 0L) exec.serverLatencyMs else exec.clientLatencyMs).coerceAtLeast(1L)
            val engineLabel = when {
                exec.output.usedVectorSearch && exec.embeddingModel.isNotBlank() ->
                    "NAS 语义检索 (${exec.embeddingModel})"
                exec.output.usedVectorSearch -> "NAS 语义混合检索"
                else -> "NAS 精确检索"
            }
            _lastSearchDegraded.value = false
            _lastSearchNotice.value = "$engineLabel · ${latencyMs}ms"
            return exec.output
        }

        // Offline / weak WAN graceful degradation -> local exact FTS5 without freezing UI
        runCatching { Log.w(TAG, "NAS search unavailable, falling back to local FTS5: ${err?.message}") }
        _lastSearchDegraded.value = true
        _lastSearchNotice.value = "NAS 离线 · 已自动降级手机本地检索"

        val localSafeSources = filter.sources
            .filterTo(LinkedHashSet()) { it == SearchMatchSource.TEXT_EXACT || it == SearchMatchSource.OCR_EXACT }
            .ifEmpty { setOf(SearchMatchSource.TEXT_EXACT) }
        return localSearch(trimmed, filter.copy(sources = localSafeSources), limit)
    }

    private fun findLocalRecordId(platform: String, platformId: String): Long? = runCatching {
        val box = ObjectBox.store.boxFor(UniversalRecord::class.java)
        val q = box.query()
            .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
            .equal(UniversalRecord_.platformId, platformId, StringOrder.CASE_SENSITIVE)
            .build()
        try {
            q.findFirst()?.id
        } finally {
            q.close()
        }
    }.getOrNull()
}
