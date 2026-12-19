package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.data.repository.RecordHistoryRepository
import com.melonhu.indexrecord.logic.ComputedStats
import com.melonhu.indexrecord.logic.ComputedStatsBundle
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.logic.DistributionRange
import com.melonhu.indexrecord.logic.StatsCalculator
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.sync.HomeSyncCoordinator
import java.time.ZoneId

data class StatsUiState(
    val selectedRange: DistributionRange = DistributionRange.LAST_30_DAYS,
    val selectedMetric: StatsChartMetric = StatsChartMetric.RECORD_COUNT,
    val stats: ComputedStats = ComputedStats(),
    val includeRepliesAndComments: Boolean = false,
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val hasStats: Boolean = false
)

class StatsViewModel(application: Application) : AndroidViewModel(application) {
    var hasAnimatedNumbers: Boolean = false

    private val historyRepository = RecordHistoryRepository()
    private val homeRecordRepository = HomeRecordRepository()
    private val recordBox = ObjectBox.store.boxFor(UniversalRecord::class.java)
    private val syncCoordinator = HomeSyncCoordinator(
        application = application,
        scope = viewModelScope,
        drainPending = { retryRetained -> DataProcessor.processPendingData(retryRetained) }
    )
    private val zone = ZoneId.systemDefault()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val reads = DetailRetry {
        RecordSettings.statsWeekStart.flatMapLatest { weekStart ->
            historyRepository.observeStatsResult(zone, weekStart = weekStart)
        }
    }
    val isRetrying = reads.isRetrying
    val rawPendingCountFlow = homeRecordRepository.rawPendingCount
    val syncProgress = DataProcessor.syncProgress
    fun retry() = reads.retry()

    suspend fun refreshData(): Int = withContext(Dispatchers.IO) {
        if (state.value.errorMessage != null) {
            retry()
        }
        val beforeCount = recordBox.count()
        if (!syncCoordinator.refresh()) return@withContext 0
        (recordBox.count() - beforeCount).coerceAtLeast(0).toInt()
    }

    private val computedStatsFlow = statsBundleStates(
        reads.snapshots,
        RecordSettings.includeRepliesAndCommentsInStats
    ).flowOn(Dispatchers.Default)

    val state: StateFlow<StatsUiState> = combine(
        RecordSettings.statsDistributionRange,
        RecordSettings.statsChartMetric,
        computedStatsFlow
    ) { range, metric, computed ->
        computed.copy(selectedRange = range, selectedMetric = metric)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = StatsUiState(
            selectedRange = RecordSettings.statsDistributionRange.value,
            selectedMetric = RecordSettings.statsChartMetric.value
        )
    )

    fun selectRange(range: DistributionRange) {
        RecordSettings.setStatsDistributionRange(range)
    }
}

/** Keep the last successful value and its filter together across failed reads and retries. */
internal fun statsBundleStates(
    bundles: Flow<Result<ComputedStatsBundle>>,
    includeRepliesAndComments: Flow<Boolean>
): Flow<StatsUiState> = reduceStatsStates(bundles, includeRepliesAndComments) { bundle, includeReplies ->
    if (includeReplies) bundle.withReplies else bundle.primaryOnly
}

/** Keep the last successful value and its filter together across failed reads and retries. */
internal fun statsStates(
    snapshots: Flow<Result<List<UniversalRecord>>>,
    includeRepliesAndComments: Flow<Boolean>,
    zone: ZoneId
): Flow<StatsUiState> = reduceStatsStates(snapshots, includeRepliesAndComments) { records, includeReplies ->
    StatsCalculator.computeState(
        records, weeks = 52, zone = zone, includeRepliesAndComments = includeReplies
    )
}

private inline fun <T> reduceStatsStates(
    source: Flow<Result<T>>,
    includeRepliesAndComments: Flow<Boolean>,
    crossinline compute: (T, Boolean) -> ComputedStats
): Flow<StatsUiState> = flow {
    var latest = StatsUiState()
    emit(latest)
    combine(source, includeRepliesAndComments) { result, includeReplies ->
        result to includeReplies
    }.collect { (result, includeReplies) ->
        latest = try {
            val value = result.getOrThrow()
            StatsUiState(
                stats = compute(value, includeReplies),
                includeRepliesAndComments = includeReplies,
                isLoading = false,
                hasStats = true
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            latest.copy(isLoading = false, errorMessage = "无法读取或计算本地统计，请重试")
        }
        emit(latest)
    }
}
