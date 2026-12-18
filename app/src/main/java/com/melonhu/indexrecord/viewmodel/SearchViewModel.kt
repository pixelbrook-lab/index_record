package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchHistoryStore
import com.melonhu.indexrecord.search.SearchIndexingState
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchResultItem
import com.melonhu.indexrecord.search.SearchRuntime
import com.melonhu.indexrecord.settings.RecordSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val highlightTerms: List<String> = emptyList(),
    val results: List<SearchResultItem> = emptyList(),
    val usedVectorSearch: Boolean = false,
    val searchError: String? = null
)

internal data class SearchQuerySignal(
    val text: String,
    val immediate: Boolean = false,
    val seq: Long = 0L
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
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
    val nasSearchNotice: StateFlow<String?> = com.melonhu.indexrecord.nas.NasSearchGateway.lastSearchNotice
    val nasSearchDegraded: StateFlow<Boolean> = com.melonhu.indexrecord.nas.NasSearchGateway.lastSearchDegraded
    val availablePlatformsFlow = optionRepository.availablePlatforms
    val availableTypesFlow = optionRepository.availableTypes

    private val _uiState = MutableStateFlow(SearchUiState())

    init {
        SearchRuntime.init(application)
        SearchRuntime.boostForSearchScreen()
        viewModelScope.launch {
            indexingState
                .map { it.isModelReady }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (_query.value.isNotBlank()) {
                        submitSearch()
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

    val searchFlow = buildSearchUiFlow(
        requests = combine(
            debouncedQueryFlow(_querySignal),
            _filter,
            RecordSettings.searchResultLimit
        ) { signal, filterState, resultLimit ->
            Triple(signal.text.trim(), filterState, resultLimit)
        },
        stateHolder = _uiState,
        onBlankQuery = { com.melonhu.indexrecord.nas.NasSearchGateway.clearNotice() },
        executeSearch = { trimmedQuery, filterState, resultLimit ->
            SearchRuntime.search(trimmedQuery, filter = filterState, limit = resultLimit)
        }
    )

    fun updateQuery(newQuery: String) {
        if (newQuery == _query.value) return
        _query.value = newQuery
        _querySignal.value = SearchQuerySignal(
            text = newQuery,
            immediate = newQuery.isBlank(),
            seq = _querySignal.value.seq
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
        _searchHistory.value = historyStore.add(term)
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
            )
        }
    }

    fun clearMetadataFilter() {
        updateAndPersistFilter {
            it.copy(
                startMillis = null,
                endMillis = null,
                platforms = emptySet(),
                types = emptySet()
            )
        }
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
        internal fun debouncedQueryFlow(
            signals: Flow<SearchQuerySignal>,
            debounceMillisProvider: () -> Long = {
                com.melonhu.indexrecord.nas.NasSearchGateway.searchDebounceMillis()
            }
        ): Flow<SearchQuerySignal> = signals.debounce { signal ->
            if (signal.immediate || signal.text.isBlank()) 0L else debounceMillisProvider()
        }

        internal fun buildSearchUiFlow(
            requests: Flow<Triple<String, SearchFilter, Int>>,
            stateHolder: MutableStateFlow<SearchUiState> = MutableStateFlow(SearchUiState()),
            onBlankQuery: () -> Unit = {},
            executeSearch: suspend (String, SearchFilter, Int) -> HybridSearchOutput
        ): Flow<SearchUiState> = requests.flatMapLatest { (trimmedQuery, filterState, resultLimit) ->
            if (trimmedQuery.isEmpty()) {
                flow {
                    onBlankQuery()
                    val empty = SearchUiState(query = "", isSearching = false)
                    stateHolder.value = empty
                    emit(empty)
                }
            } else {
                flow {
                    val loading = stateHolder.value.copy(
                        query = trimmedQuery,
                        isSearching = true,
                        searchError = null
                    )
                    stateHolder.value = loading
                    emit(loading)

                    val output: Result<HybridSearchOutput> = try {
                        Result.success(executeSearch(trimmedQuery, filterState, resultLimit))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }

                    val next = output.fold(
                        onSuccess = { res ->
                            SearchUiState(
                                query = res.query,
                                isSearching = false,
                                highlightTerms = res.highlightTerms,
                                results = res.results,
                                usedVectorSearch = res.usedVectorSearch,
                                searchError = if (res.results.isEmpty()) res.errorMessage else null
                            )
                        },
                        onFailure = { err ->
                            SearchUiState(
                                query = trimmedQuery,
                                isSearching = false,
                                searchError = err.message ?: err.javaClass.simpleName
                            )
                        }
                    )
                    stateHolder.value = next
                    emit(next)
                }
            }
        }
    }
}
