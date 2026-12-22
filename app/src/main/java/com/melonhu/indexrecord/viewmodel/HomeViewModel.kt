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
import com.melonhu.indexrecord.data.repository.HomeFilterOptions
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.sync.HomeSyncCoordinator
import com.melonhu.indexrecord.ui.home.HomeListSnapshot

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

    fun applyFilter(startMillis: Long?, endMillis: Long?, platforms: Set<String>, types: Set<String>) {
        _filter.value = if (startMillis != null && endMillis != null && startMillis > endMillis) {
            HomeFilter(endMillis, startMillis, platforms, types)
        } else {
            HomeFilter(startMillis, endMillis, platforms, types)
        }
    }

    fun clearFilters() {
        _filter.value = HomeFilter()
    }

    val isRefreshing = syncCoordinator.isRefreshing
    private val whileVisible = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0)
    internal val filterOptions = repository.filterOptions
        .stateIn(viewModelScope, whileVisible, HomeFilterOptions())
    val rawPendingCountFlow = repository.rawPendingCount
    val syncProgress = DataProcessor.syncProgress

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val listSnapshot: StateFlow<HomeListSnapshot?> = _filter
        .flatMapLatest { filterState ->
            repository.records(filterState.queryFilter()).map { HomeListSnapshot(it) }
        }
        .flowOn(Dispatchers.Default)
        .conflate()
        .stateIn(viewModelScope, whileVisible, null)

    suspend fun refreshData(): Int = withContext(Dispatchers.IO) {
        val beforeCount = recordBox.count()
        if (!syncCoordinator.refresh()) return@withContext 0
        (recordBox.count() - beforeCount).coerceAtLeast(0).toInt()
    }
}
