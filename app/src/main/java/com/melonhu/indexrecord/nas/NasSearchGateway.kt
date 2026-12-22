package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.search.HybridSearchEngine
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchTokenizer
import com.melonhu.indexrecord.search.SearchThreadGroup
import com.melonhu.indexrecord.search.groupSearchHits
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SearchIssue {
    LIBRARY_CHANGED, PAIRING, BUSY, TIMEOUT, OFFLINE, REMOTE_ERROR, REMOTE_MODEL, LOCAL_ERROR
}

internal fun searchIssue(error: Throwable): SearchIssue = when (error) {
    is NasHttpFailure -> when (error.code) {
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
    val issue: SearchIssue? = null,
    val canLoadMore: Boolean = false,
    val atCap: Boolean = false,
    val groups: List<SearchThreadGroup> = groupSearchHits(output.results)
)

/** A change in presentation does not invalidate an active query or restart its model. */
internal data class SearchWindow(val grouped: Boolean, val more: Long = 0L)

internal const val MAX_SEARCH_WINDOW = 200
internal fun expandSearchWindow(limit: Int): Int = (limit * 2).coerceIn(60, MAX_SEARCH_WINDOW)

internal typealias SearchProvider = suspend (String, SearchFilter, Int) -> HybridSearchOutput

internal object NasSearchGateway {
    // A cold model can outlive the ordinary HTTP budget. Exact results are emitted
    // independently, and a query change still cancels both the job and its socket.
    internal const val MODEL_TIMEOUT_MS = 45_000L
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
        window: StateFlow<SearchWindow>? = null,
        localEngineProvider: suspend () -> HybridSearchEngine?
    ): Flow<SearchProgress> = searchWithProviders(
        query, filter, limit, config, immediate, window = window,
        localSearch = { q, f, lim ->
            localEngineProvider()?.search(q, filter = f, limit = lim)
                ?: error("手机索引暂时不可用")
        },
        remoteSearch = { q, f, lim ->
            val out = NasSyncManager.apiClient.searchDetailed(config, q, f, lim).output
            // Older servers lack context. Reconstruct only verifiable parent paths on this device.
            val records = if (out.results.any { it.thread == null || it.thread.partial }) {
                try {
                    out.results.withThreadContexts(ObjectBox.store)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Context is optional. A closed local box must not discard valid remote hits.
                    out.results
                }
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
        modelTimeout: Long = MODEL_TIMEOUT_MS,
        window: StateFlow<SearchWindow>? = null
    ): Flow<SearchProgress> = flow {
        val text = query.trim()
        val empty = HybridSearchOutput(text, SearchTokenizer.extractHighlightTerms(text), emptyList(), false)
        if (text.isEmpty() || filter.sources.isEmpty() || (filter.onlyPrimary && filter.scopedTypes.isEmpty())) {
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
        val goal = limit.coerceIn(1, MAX_SEARCH_WINDOW)
        val widths = stages.associateWith { goal }.toMutableMap()
        val saturated = linkedSetOf<Stage>()
        var batch = stages
        var firstBatch = true
        var more = window?.value?.more
        var local = empty
        var combined = empty
        var groups = emptyList<SearchThreadGroup>()
        var modelError: String? = null
        val localReady = CompletableDeferred<Unit>()
        while (true) {
            var pending = batch.size
            if (!firstBatch) emit(SearchProgress(combined, true, issue, groups = groups))
            val jobs = batch.map { stage ->
                val size = widths.getValue(stage)
                flow {
                    if (firstBatch && !immediate) delay(when {
                        stage.model -> MODEL_SEARCH_DEBOUNCE_MS
                        !stage.remote -> LOCAL_SEARCH_DEBOUNCE_MS
                        else -> REMOTE_SEARCH_DEBOUNCE_MS
                    })
                    val result = try {
                        val scoped = filter.copy(sources = stage.sources)
                        if (stage.remote) {
                            val out = withTimeoutOrNull(if (stage.model) modelTimeout else exactTimeout) {
                                remoteSearch(text, scoped, size)
                            }
                            Response(stage, out, when {
                                out == null -> SearchIssue.TIMEOUT
                                !out.errorMessage.isNullOrBlank() -> if (stage.model) SearchIssue.REMOTE_MODEL else SearchIssue.REMOTE_ERROR
                                else -> null
                            })
                        } else Response(stage, localSearch(text, scoped, size))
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
                val size = widths.getValue(stage)
                val output = response.output
                val incoming = output?.copy(results = filter.selectedHits(output.results))
                if (output != null && (output.results.size >= size || output.windowFull)) {
                    saturated.add(stage)
                } else saturated.remove(stage)
                if (response.issue != null && (issue == null || response.issue.ordinal < issue!!.ordinal)) {
                    issue = response.issue
                }
                val previousHits = combined.results
                if (incoming != null) {
                    // Local and combined share their prefix until the first remote hit.
                    // Do not rebuild either list when a lane returns no new candidates.
                    val merged = if (incoming.results.isEmpty()) previousHits
                        else mergeSearchHits(previousHits, incoming.results)
                    if (!stage.remote) {
                        if (!incoming.errorMessage.isNullOrBlank()) modelError = incoming.errorMessage
                        local = local.copy(
                            results = when {
                                local.results === previousHits -> merged
                                incoming.results.isEmpty() -> local.results
                                else -> mergeSearchHits(local.results, incoming.results)
                            },
                            usedVectorSearch = local.usedVectorSearch || incoming.usedVectorSearch
                        )
                    }
                    combined = combined.copy(
                        results = merged,
                        highlightTerms = (combined.highlightTerms + incoming.highlightTerms).distinct(),
                        usedVectorSearch = combined.usedVectorSearch || incoming.usedVectorSearch
                    )
                }
                val revoked = issue == SearchIssue.LIBRARY_CHANGED || issue == SearchIssue.PAIRING
                if (revoked) {
                    combined = local
                    saturated.removeAll { it.remote }
                }
                // One immutable grouping per emitted hit list, shared by the expansion
                // check and the UI. A revoked archive is discarded before grouping.
                if (combined.results !== previousHits) groups = groupSearchHits(combined.results)
                val terminal = pending == 0
                val error = modelError.takeIf { terminal && combined.results.isEmpty() && issue == null }
                emit(SearchProgress(
                    combined.copy(errorMessage = error), !terminal, issue,
                    canLoadMore = terminal && saturated.any { widths.getValue(it) < MAX_SEARCH_WINDOW },
                    atCap = terminal && saturated.any { widths.getValue(it) >= MAX_SEARCH_WINDOW },
                    groups = groups
                ))
                if (!stage.remote && !stage.model) localReady.complete(Unit)
            }

            if (window == null) break
            val available = saturated.filter { widths.getValue(it) < MAX_SEARCH_WINDOW }
            if (available.isEmpty()) break
            // Widen exact lanes only if folding actually hid other discussions. Additional model
            // work always requires an explicit tap. Keep each lane's previous order on refresh.
            val sparse = available.any { !it.model } && groups.size < goal
            var choice: SearchWindow
            do {
                choice = window.first { it.more != more || (it.grouped && sparse) }
                if (choice.more == more && !immediate) {
                    delay(250)
                    choice = window.value
                }
            } while (choice.more == more && !choice.grouped)
            val manual = choice.more != more
            more = choice.more
            batch = if (manual) available else available.filterNot { it.model }
            for (stage in batch) widths[stage] = expandSearchWindow(widths.getValue(stage))
            firstBatch = false
        }
    }.flowOn(Dispatchers.IO)
}
