package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.sync.HomeSyncCoordinator

class HomeViewModel(application: Application) : AndroidViewModel(application) {

    data class HomeFilter(
        val startMillis: Long? = null,
        val endMillis: Long? = null,
        val platforms: Set<String> = emptySet(),
        val types: Set<String> = emptySet()
    ) {
        internal fun queryFilter() = HomeQueryFilter(startMillis, endMillis, platforms, types)
        val isActive: Boolean
            get() = queryFilter().isActive
    }

    private val repository = HomeRecordRepository()
    private val recordBox = ObjectBox.store.boxFor(UniversalRecord::class.java)
    private val syncCoordinator = HomeSyncCoordinator(
        application = application,
        scope = viewModelScope,
        drainPending = { retryRetained -> DataProcessor.processPendingData(retryRetained) }
    )

    init {
        DataProcessor.requestProcessing(retryRetained = true)
        syncCoordinator.start()
    }

    fun dismissPendingRawData() {
        viewModelScope.launch(Dispatchers.IO) {
            DataProcessor.dismissPendingRawData()
        }
    }

    private val _filter = MutableStateFlow(HomeFilter())
    val filter: StateFlow<HomeFilter> = _filter.asStateFlow()

    fun updateTimeRange(startMillis: Long?, endMillis: Long?) {
        _filter.value = _filter.value.copy(startMillis = startMillis, endMillis = endMillis)
    }

    fun updatePlatforms(platforms: Set<String>) {
        val validTypes = if (platforms.isEmpty()) emptySet() else {
            _filter.value.types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in platforms }.toSet()
        }
        _filter.value = _filter.value.copy(platforms = platforms, types = validTypes)
    }

    fun updateTypes(types: Set<String>) {
        _filter.value = _filter.value.copy(types = types)
    }

    fun clearFilters() {
        _filter.value = HomeFilter()
    }

    val isRefreshing = syncCoordinator.isRefreshing
    val availablePlatformsFlow = repository.availablePlatforms
    val availableTypesFlow = repository.availableTypes
    val rawPendingCountFlow = repository.rawPendingCount
    val syncProgress = DataProcessor.syncProgress


    private val _isInitialLoaded = MutableStateFlow(false)
    val isInitialLoaded: StateFlow<Boolean> = _isInitialLoaded.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val recordsFlow: StateFlow<List<UniversalRecord>> = _filter
        .flatMapLatest { filterState ->
            repository.records(filterState.queryFilter())
        }
        .onEach { _isInitialLoaded.value = true }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    suspend fun refreshData(): Int = withContext(Dispatchers.IO) {
        val beforeCount = recordBox.count()
        if (!syncCoordinator.refresh()) return@withContext 0
        (recordBox.count() - beforeCount).coerceAtLeast(0).toInt()
    }
}
