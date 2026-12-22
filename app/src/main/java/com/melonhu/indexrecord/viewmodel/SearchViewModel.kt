package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.SearchIssue
import com.melonhu.indexrecord.nas.SearchProgress
import com.melonhu.indexrecord.nas.SearchWindow
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.search.SearchFacetCache
import com.melonhu.indexrecord.search.SearchFacets
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchHistoryStore
import com.melonhu.indexrecord.search.SearchIndexingState
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchResultItem
import com.melonhu.indexrecord.search.SearchThreadGroup
import com.melonhu.indexrecord.search.SearchRuntime
import com.melonhu.indexrecord.search.SearchTextAnchor
import com.melonhu.indexrecord.settings.RecordSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val highlightTerms: List<String> = emptyList(),
    val results: List<SearchResultItem> = emptyList(),
    val usedVectorSearch: Boolean = false,
    val searchError: String? = null,
    val issue: SearchIssue? = null,
    val limit: Int = 60,
    val previous: Boolean = false,
    val canLoadMore: Boolean = false,
    val atCap: Boolean = false,
    val groups: List<SearchThreadGroup> = emptyList()
)

internal data class SearchQuerySignal(
    val text: String,
    val immediate: Boolean = false,
    val seq: Long = 0L,
    val composing: Boolean = false
)

internal data class SearchRequest(
    val signal: SearchQuerySignal,
    val filter: SearchFilter,
    val limit: Int,
    val config: NasConfigSnapshot,
    val revision: Long
)

/** A pasted URL can include an account/session/tracking query. Search its visible path only. */
private val linkParameters = Regex("""(?i)(https?://[^\s?#]+)[?#][^\s]*""")
internal fun searchText(text: String) = linkParameters.replace(text.trim()) { it.groupValues[1] }

@OptIn(ExperimentalCoroutinesApi::class)
internal class SearchViewModel(application: Application) : AndroidViewModel(application) {

    private val optionRepository = HomeRecordRepository()
    private val historyStore = SearchHistoryStore(application)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _filter = MutableStateFlow(loadInitialFilter())
    val filter: StateFlow<SearchFilter> = _filter.asStateFlow()

    private val _searchHistory = MutableStateFlow(historyStore.load())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    private val _querySignal = MutableStateFlow(SearchQuerySignal(text = "", immediate = true, seq = 0L))

    val indexingState: StateFlow<SearchIndexingState> = SearchRuntime.indexingState
    private val privacy = application.getSharedPreferences("search_privacy", Context.MODE_PRIVATE)
    private val _localOnly = MutableStateFlow(privacy.getBoolean("local_only", false))
    val localOnly = _localOnly.asStateFlow()
    private val _window = MutableStateFlow(SearchWindow(privacy.getBoolean("grouped", false)))
    val window = _window.asStateFlow()
    var searchAnchor by mutableStateOf<SearchTextAnchor?>(null)
    private val facetCache = SearchFacetCache(application)
    private val origin = combine(NasSettings.config, _localOnly, NasSearchAccess.revision) { config, only, rev ->
        (if (only || !config.remoteSearchEnabled || !config.isConfigured) NasConfigSnapshot() else config) to rev
    }.distinctUntilChanged { (a, before), (b, after) ->
        before == after && a.lanBaseUrl == b.lanBaseUrl && a.wanBaseUrl == b.wanBaseUrl && a.bearerToken == b.bearerToken
    }

    init {
        SearchRuntime.init(application)
        SearchRuntime.boostForSearchScreen()
        viewModelScope.launch {
            indexingState
                .map { it.isModelReady }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (_query.value.isNotBlank() && !_querySignal.value.composing &&
                        (_localOnly.value || !NasSettings.current().isConfigured || !NasSettings.current().remoteSearchEnabled)) {
                        val signal = _querySignal.value
                        _querySignal.value = signal.copy(seq = signal.seq + 1L)
                    }
                }
        }
        viewModelScope.launch {
            RecordSettings.rememberSearchFilters
                .drop(1)
                .collect { enabled ->
                    if (enabled) {
                        persistFilterIfEnabled(_filter.value)
                    }
                }
        }
    }

    private fun loadInitialFilter(): SearchFilter =
        if (RecordSettings.rememberSearchFilters.value) {
            SearchFilter.fromSavedFilter(RecordSettings.getSavedSearchFilter())
        } else {
            SearchFilter()
        }

    private fun updateAndPersistFilter(transform: (SearchFilter) -> SearchFilter) {
        val next = transform(_filter.value)
        _filter.value = next
        persistFilterIfEnabled(next)
    }

    private fun persistFilterIfEnabled(filter: SearchFilter) {
        if (!RecordSettings.rememberSearchFilters.value) return
        RecordSettings.saveSearchFilter(filter.toSavedFilter())
    }

    fun onSearchTabOpened() {
        SearchRuntime.boostForSearchScreen()
    }

    fun setLocalOnly(only: Boolean) {
        _localOnly.value = only
        privacy.edit().putBoolean("local_only", only).apply()
    }

    fun setGrouped(grouped: Boolean) {
        _window.value = _window.value.copy(grouped = grouped)
        privacy.edit().putBoolean("grouped", grouped).apply()
    }

    fun loadMore() {
        if (!searchFlow.value.canLoadMore) return
        _window.value = _window.value.copy(more = _window.value.more + 1)
    }

    val searchFlow = buildSearchUiFlow(
        combine(_querySignal, _filter, RecordSettings.searchResultLimit, origin) { signal, selected, limit, source ->
            SearchRequest(signal, selected, limit, source.first, source.second)
        }
    ) { request ->
        SearchRuntime.search(searchText(request.signal.text), request.filter, request.limit, request.config,
            request.signal.immediate, window)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUiState())

    private val remoteFacets = origin.flatMapLatest { (config, _) -> facetCache.observe(config) }
    val facets = combine(
        optionRepository.filterOptions.map { SearchFacets(it.platforms.toSet(), it.types.toSet()) },
        remoteFacets,
        searchFlow
    ) { local, saved, page ->
        val fromResults = SearchFacets.fromHits(page.results)
        if (page.issue == SearchIssue.LIBRARY_CHANGED || page.issue == SearchIssue.PAIRING) local + fromResults
        else local + saved + fromResults
    }

    fun updateQuery(newQuery: String, composing: Boolean = false) {
        if (newQuery == _query.value && composing == _querySignal.value.composing) return
        _query.value = newQuery
        _querySignal.value = SearchQuerySignal(
            text = newQuery,
            immediate = newQuery.isBlank(),
            seq = _querySignal.value.seq,
            composing = composing
        )
    }

    fun submitSearch() {
        val current = _query.value
        recordSearchHistory(current)
        _querySignal.value = SearchQuerySignal(
            text = current,
            immediate = true,
            seq = _querySignal.value.seq + 1L
        )
    }

    fun recordSearchHistory(term: String = _query.value) {
        if (term.isBlank()) return
        _searchHistory.value = historyStore.add(searchText(term))
    }

    fun selectHistoryQuery(term: String) {
        _query.value = term
        recordSearchHistory(term)
        _querySignal.value = SearchQuerySignal(
            text = term,
            immediate = true,
            seq = _querySignal.value.seq + 1L
        )
    }

    fun removeSearchHistory(term: String) {
        _searchHistory.value = historyStore.remove(term)
    }

    fun clearSearchHistory() {
        _searchHistory.value = historyStore.clear()
    }

    fun applyMetadataFilter(
        startMillis: Long?,
        endMillis: Long?,
        platforms: Set<String>,
        types: Set<String>
    ) {
        val normalized = if (startMillis != null && endMillis != null && startMillis > endMillis) {
            endMillis to startMillis
        } else {
            startMillis to endMillis
        }
        val validTypes = if (platforms.isEmpty()) types else {
            types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in platforms }.toSet()
        }
        updateAndPersistFilter {
            it.copy(
                startMillis = normalized.first,
                endMillis = normalized.second,
                platforms = platforms,
                types = validTypes
            ).withPrimary(it.onlyPrimary)
        }
    }

    fun setAuthor(author: String) {
        _filter.value = _filter.value.copy(author = author.trim().take(100))
    }

    fun toggleImages() {
        _filter.value = _filter.value.copy(onlyWithImages = !_filter.value.onlyWithImages)
    }

    fun togglePrimary() = updateAndPersistFilter { it.withPrimary(!it.onlyPrimary) }

    fun clearMetadataFilter() {
        updateAndPersistFilter { it.clearMetadata() }
    }

    fun setStartTime(startMillis: Long?) {
        val currentEnd = _filter.value.endMillis
        val normalized = if (startMillis != null && currentEnd != null && startMillis > currentEnd) {
            currentEnd to startMillis
        } else {
            startMillis to currentEnd
        }
        _filter.value = _filter.value.copy(
            startMillis = normalized.first,
            endMillis = normalized.second
        )
    }

    fun setEndTime(endMillis: Long?) {
        val currentStart = _filter.value.startMillis
        val normalized = if (currentStart != null && endMillis != null && currentStart > endMillis) {
            endMillis to currentStart
        } else {
            currentStart to endMillis
        }
        _filter.value = _filter.value.copy(
            startMillis = normalized.first,
            endMillis = normalized.second
        )
    }

    fun togglePlatform(platform: String) {
        updateAndPersistFilter { current ->
            val nextPlatforms = if (platform in current.platforms) current.platforms - platform else current.platforms + platform
            val validTypes = if (nextPlatforms.isEmpty()) current.types else {
                current.types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in nextPlatforms }.toSet()
            }
            current.copy(
                platforms = nextPlatforms,
                types = validTypes
            )
        }
    }

    fun clearPlatforms() {
        updateAndPersistFilter { it.copy(platforms = emptySet()) }
    }

    fun toggleType(typeKey: String) {
        if (_filter.value.onlyPrimary && !SearchFilter.isPrimaryType(typeKey)) return
        updateAndPersistFilter { current ->
            val nextTypes = if (typeKey in current.types) current.types - typeKey else current.types + typeKey
            current.copy(types = nextTypes)
        }
    }

    fun clearTypes() {
        updateAndPersistFilter { it.copy(types = emptySet()) }
    }

    fun toggleSource(source: SearchMatchSource) {
        updateAndPersistFilter { current ->
            val next = if (source in current.sources) {
                val candidate = current.sources - source
                if (candidate.isEmpty()) current.sources else candidate
            } else {
                current.sources + source
            }
            current.copy(sources = next)
        }
    }

    fun pauseIndexing() {
        SearchRuntime.pauseIndexing()
    }

    fun resumeIndexing() {
        SearchRuntime.resumeIndexing()
    }

    fun retryFailedIndexing() {
        SearchRuntime.retryFailedIndexing()
    }

    fun clearImageCache() {
        SearchRuntime.clearImageCache()
    }

    fun startModelDownload() {
        SearchRuntime.startModelDownload()
    }

    fun pauseModelDownload() {
        SearchRuntime.pauseModelDownload()
    }

    fun cancelModelDownload() {
        SearchRuntime.cancelModelDownload()
    }

    fun deleteDownloadedModel() {
        SearchRuntime.deleteDownloadedModel()
    }

    companion object {
        /** Cancel immediately on *input*, before lane-specific debounce. An old provider in
         * native code must not keep a newly submitted query waiting for cancelAndJoin. */
        internal fun buildSearchUiFlow(
            requests: Flow<SearchRequest>,
            executeSearch: (SearchRequest) -> Flow<SearchProgress>
        ): Flow<SearchUiState> = channelFlow {
            var previous: SearchRequest? = null
            var last = SearchUiState()
            var active: Job? = null
            val generation = AtomicLong()
            requests.collect { request ->
                val token = generation.incrementAndGet()
                active?.cancel()
                val query = searchText(request.signal.text)
                val prior = previous
                previous = request
                if (query.isEmpty()) {
                    last = SearchUiState(limit = request.limit)
                    send(last)
                } else {
                    val canRetain = prior?.config == request.config && prior.filter == request.filter &&
                        prior.revision == request.revision && last.results.isNotEmpty()
                    val loading = SearchUiState(
                        query = query, isSearching = !request.signal.composing, limit = request.limit,
                        results = if (canRetain) last.results else emptyList(),
                        groups = if (canRetain) last.groups else emptyList(),
                        highlightTerms = if (canRetain) last.highlightTerms else emptyList(),
                        previous = canRetain && last.query != query
                    )
                    if (!canRetain) last = loading
                    send(loading)
                    if (request.signal.composing) return@collect
                    active = launch {
                        try {
                            executeSearch(request).collect { stage ->
                                currentCoroutineContext().ensureActive()
                                if (generation.get() == token) {
                                    val out = stage.output
                                    val next = SearchUiState(
                                        query = query, isSearching = stage.pending, limit = request.limit,
                                        results = out.results, groups = stage.groups, highlightTerms = out.highlightTerms,
                                        usedVectorSearch = out.usedVectorSearch,
                                        searchError = out.errorMessage.takeIf { out.results.isEmpty() },
                                        issue = stage.issue,
                                        canLoadMore = stage.canLoadMore, atCap = stage.atCap
                                    )
                                    last = next
                                    send(next)
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            if (generation.get() == token) {
                                last = SearchUiState(query = query, issue = SearchIssue.LOCAL_ERROR)
                                send(last)
                            }
                        }
                    }
                }
            }
        }.buffer(0)
    }
}
