package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.search.HybridSearchEngine
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchTokenizer
import com.melonhu.indexrecord.search.mergeSearchHits
import com.melonhu.indexrecord.search.withThreadContexts
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SearchIssue {
    LIBRARY_CHANGED, PAIRING, BUSY, TIMEOUT, OFFLINE, REMOTE_ERROR, REMOTE_MODEL, LOCAL_ERROR
}

internal fun searchIssue(error: Throwable): SearchIssue = when (error) {
    is SearchHttpFailure -> when (error.code) {
        409 -> SearchIssue.LIBRARY_CHANGED
        401, 403 -> SearchIssue.PAIRING
        408, 504 -> SearchIssue.TIMEOUT
        429, 502, 503 -> SearchIssue.BUSY
        else -> SearchIssue.REMOTE_ERROR
    }
    is InterruptedIOException -> SearchIssue.TIMEOUT
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> SearchIssue.OFFLINE
    else -> SearchIssue.REMOTE_ERROR
}

/** The notice belongs to this query; a previous HTTP callback cannot publish to a global badge. */
internal data class SearchProgress(
    val output: HybridSearchOutput,
    val pending: Boolean,
    val issue: SearchIssue? = null
)

internal typealias SearchProvider = suspend (String, SearchFilter, Int) -> HybridSearchOutput

internal object NasSearchGateway {
    internal const val LOCAL_SEARCH_DEBOUNCE_MS = 180L
    internal const val REMOTE_SEARCH_DEBOUNCE_MS = 350L
    private const val MODEL_SEARCH_DEBOUNCE_MS = 700L
    private val exact = setOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.OCR_EXACT)

    fun search(
        query: String,
        filter: SearchFilter,
        limit: Int,
        config: NasConfigSnapshot,
        immediate: Boolean,
        localEngineProvider: suspend () -> HybridSearchEngine?
    ): Flow<SearchProgress> = searchWithProviders(
        query, filter, limit, config, immediate,
        localSearch = { q, f, lim ->
            localEngineProvider()?.search(q, filter = f, limit = lim)
                ?: error("手机索引暂时不可用")
        },
        remoteSearch = { q, f, lim ->
            val out = NasSyncManager.apiClient.searchDetailed(config, q, f, lim).output
            // Older servers lack context. Reconstruct only verifiable parent paths on this device.
            val records = if (out.results.any { it.thread == null || it.thread.partial }) {
                out.results.withThreadContexts(ObjectBox.store)
            } else out.results
            out.copy(results = records)
        }
    )

    private data class Stage(val remote: Boolean, val model: Boolean, val sources: Set<SearchMatchSource>)
    private data class Response(val stage: Stage, val output: HybridSearchOutput?, val issue: SearchIssue? = null,
                                val cancelled: CancellationException? = null)

    internal fun searchWithProviders(
        query: String,
        filter: SearchFilter,
        limit: Int,
        config: NasConfigSnapshot,
        immediate: Boolean = true,
        remoteSearch: SearchProvider,
        localSearch: SearchProvider,
        exactTimeout: Long = 5_000,
        modelTimeout: Long = 15_000
    ): Flow<SearchProgress> = flow {
        val text = query.trim()
        val empty = HybridSearchOutput(text, SearchTokenizer.extractHighlightTerms(text), emptyList(), false)
        if (text.isEmpty() || filter.sources.isEmpty()) {
            emit(SearchProgress(empty, false))
            return@flow
        }
        val requested = config.isConfigured && config.remoteSearchEnabled
        val remote = requested && NasSearchAccess.allowed(config)
        if (requested && !remote && immediate) NasSearchAccess.probeWhenUnknown()
        val supported = if (remote) NasSearchAccess.sources(config) else null
        val localSources = filter.sources.intersect(exact)
        val modelSources = filter.sources - localSources
        val stages = buildList {
            if (localSources.isNotEmpty()) {
                add(Stage(false, false, localSources))
                if (remote) add(Stage(true, false, localSources))
            }
            // No duplicate model pass, and image-only queries never turn into text queries.
            val models = if (supported == null) modelSources else modelSources.filterTo(linkedSetOf()) { it.name in supported }
            if (models.isNotEmpty() && (!requested || remote)) add(Stage(remote, true, models))
        }
        var issue = if (requested && !remote) NasSearchAccess.deniedReason(config) else null
        if (stages.isEmpty()) {
            emit(SearchProgress(empty, false, issue ?: SearchIssue.REMOTE_MODEL))
            return@flow
        }
        var pending = stages.size
        var local = empty
        var combined = empty
        var modelError: String? = null
        val localReady = CompletableDeferred<Unit>()
        val jobs = stages.map { stage ->
            flow {
                if (!immediate) delay(when {
                    stage.model -> MODEL_SEARCH_DEBOUNCE_MS
                    !stage.remote -> LOCAL_SEARCH_DEBOUNCE_MS
                    else -> REMOTE_SEARCH_DEBOUNCE_MS
                })
                val result = try {
                    val scoped = filter.copy(sources = stage.sources)
                    if (stage.remote) {
                        val out = withTimeoutOrNull(if (stage.model) modelTimeout else exactTimeout) {
                            remoteSearch(text, scoped, limit)
                        }
                        Response(stage, out, when {
                            out == null -> SearchIssue.TIMEOUT
                            !out.errorMessage.isNullOrBlank() -> if (stage.model) SearchIssue.REMOTE_MODEL else SearchIssue.REMOTE_ERROR
                            else -> null
                        })
                    } else Response(stage, localSearch(text, scoped, limit))
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    Response(stage, null, cancelled = cancelled)
                } catch (failure: Exception) {
                    Response(stage, null, if (stage.remote) searchIssue(failure) else SearchIssue.LOCAL_ERROR)
                }
                // A cold local index cannot hold up a ready server for more than one short grace period.
                if ((stage.remote || stage.model) && localSources.isNotEmpty()) {
                    withTimeoutOrNull(90) { localReady.await() }
                }
                emit(result)
            }
        }
        jobs.merge().collect { response ->
            currentCoroutineContext().ensureActive()
            response.cancelled?.let { throw it }
            pending--
            val stage = response.stage
            val incoming = response.output
            if (response.issue != null && (issue == null || response.issue.ordinal < issue!!.ordinal)) {
                issue = response.issue
            }
            if (incoming != null) {
                if (!stage.remote) {
                    if (!incoming.errorMessage.isNullOrBlank()) modelError = incoming.errorMessage
                    local = local.copy(
                        results = mergeSearchHits(local.results, incoming.results),
                        usedVectorSearch = local.usedVectorSearch || incoming.usedVectorSearch
                    )
                }
                combined = combined.copy(
                    results = mergeSearchHits(combined.results, incoming.results),
                    highlightTerms = (combined.highlightTerms + incoming.highlightTerms).distinct(),
                    usedVectorSearch = combined.usedVectorSearch || incoming.usedVectorSearch
                )
            }
            if (issue == SearchIssue.LIBRARY_CHANGED || issue == SearchIssue.PAIRING) combined = local
            val terminal = pending == 0
            val error = modelError.takeIf { terminal && combined.results.isEmpty() && issue == null }
            emit(SearchProgress(combined.copy(errorMessage = error), !terminal, issue))
            if (!stage.remote && !stage.model) localReady.complete(Unit)
        }
    }.flowOn(Dispatchers.IO)
}
