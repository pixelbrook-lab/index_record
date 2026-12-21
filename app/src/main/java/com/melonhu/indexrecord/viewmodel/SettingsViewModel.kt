package com.melonhu.indexrecord.viewmodel

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.logic.StatsWeekStart
import com.melonhu.indexrecord.sync.RootQueueSyncer
import com.melonhu.indexrecord.search.SearchIndexingState
import com.melonhu.indexrecord.search.SearchRuntime
import com.melonhu.indexrecord.ui.theme.ThemeColor
import com.melonhu.indexrecord.ui.theme.ThemeMode
import com.melonhu.indexrecord.settings.AppIconManager
import com.melonhu.indexrecord.settings.AppIconOption
import com.melonhu.indexrecord.settings.AppLanguage
import com.melonhu.indexrecord.settings.LocaleHelper
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.settings.RedditRecordMode
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendMode
import com.melonhu.indexrecord.settings.TweetRecordMode
import com.melonhu.indexrecord.settings.WeiboRecordMode
import com.melonhu.indexrecord.settings.ThreadsRecordMode
import com.melonhu.indexrecord.settings.BlueskyRecordMode

sealed interface LsposedStatus {
    object Checking : LsposedStatus
    object Inactive : LsposedStatus
    data class Active(
        val frameworkName: String,
        val frameworkVersion: String?,
        val activeScopes: List<String>
    ) : LsposedStatus
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val syncProgress: StateFlow<DataProcessor.SyncProgress> = MutableStateFlow(
        DataProcessor.SyncProgress(isRunning = false, total = 0, processed = 0)
    )

    suspend fun refreshData(): Int {
        withContext(Dispatchers.IO) {
            LsposedServiceMonitor.refresh()
        }
        return 0
    }

    val lsposedStatus: StateFlow<LsposedStatus> = LsposedServiceMonitor.status

    private val _themeMode = MutableStateFlow(loadThemeMode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _monetDynamicColor = MutableStateFlow(loadMonetDynamicColor())
    val monetDynamicColor: StateFlow<Boolean> = _monetDynamicColor.asStateFlow()

    private val _themeColor = MutableStateFlow(loadThemeColor())
    val themeColor: StateFlow<ThemeColor> = _themeColor.asStateFlow()

    private val _appIcon = MutableStateFlow(AppIconManager.currentIcon(application))
    val appIcon: StateFlow<AppIconOption> = _appIcon.asStateFlow()
    private val _iconFollowsDefault = MutableStateFlow(AppIconManager.followsDefault(application))
    val iconFollowsDefault = _iconFollowsDefault.asStateFlow()

    private val _tweetRecordMode = MutableStateFlow(RecordSettings.tweetRecordMode)
    val tweetRecordMode: StateFlow<TweetRecordMode> = _tweetRecordMode.asStateFlow()

    private val _weiboRecordMode = MutableStateFlow(RecordSettings.weiboRecordMode)
    val weiboRecordMode: StateFlow<WeiboRecordMode> = _weiboRecordMode.asStateFlow()

    private val _threadsRecordMode = MutableStateFlow(RecordSettings.threadsRecordMode)
    val threadsRecordMode: StateFlow<ThreadsRecordMode> = _threadsRecordMode.asStateFlow()

    private val _redditRecordMode = MutableStateFlow(RecordSettings.redditRecordMode)
    val redditRecordMode: StateFlow<RedditRecordMode> = _redditRecordMode.asStateFlow()

    private val _blueskyRecordMode = MutableStateFlow(RecordSettings.blueskyRecordMode)
    val blueskyRecordMode: StateFlow<BlueskyRecordMode> = _blueskyRecordMode.asStateFlow()

    val includeRepliesAndCommentsInStats: StateFlow<Boolean> = RecordSettings.includeRepliesAndCommentsInStats

    fun setIncludeRepliesAndCommentsInStats(enabled: Boolean) {
        RecordSettings.setIncludeRepliesAndCommentsInStats(enabled)
    }

    val statsChartMetric: StateFlow<StatsChartMetric> = RecordSettings.statsChartMetric

    fun setStatsChartMetric(metric: StatsChartMetric) {
        RecordSettings.setStatsChartMetric(metric)
    }

    val statsWeekStart: StateFlow<StatsWeekStart> = RecordSettings.statsWeekStart

    fun setStatsWeekStart(weekStart: StatsWeekStart) {
        RecordSettings.setStatsWeekStart(weekStart)
    }

    val rootModeEnabled: StateFlow<Boolean> = RecordSettings.rootModeEnabled

    private val _isCheckingRoot = MutableStateFlow(false)
    val isCheckingRoot: StateFlow<Boolean> = _isCheckingRoot.asStateFlow()

    private val _rootModeDenied = MutableStateFlow(false)
    val rootModeDenied: StateFlow<Boolean> = _rootModeDenied.asStateFlow()

    fun setRootModeEnabled(enabled: Boolean) {
        if (!enabled) {
            RecordSettings.setRootModeEnabled(false)
            _rootModeDenied.value = false
            return
        }
        if (_isCheckingRoot.value) return
        _isCheckingRoot.value = true
        _rootModeDenied.value = false
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (RootQueueSyncer.probeRoot()) {
                    RecordSettings.setRootModeEnabled(true)
                } else {
                    RecordSettings.setRootModeEnabled(false)
                    _rootModeDenied.value = true
                }
            } finally {
                _isCheckingRoot.value = false
            }
        }
    }

    fun dismissRootModeDenied() {
        _rootModeDenied.value = false
    }

    val collapseMultipleItems: StateFlow<Boolean> = RecordSettings.collapseMultipleItems

    fun setCollapseMultipleItems(enabled: Boolean) {
        RecordSettings.setCollapseMultipleItems(enabled)
    }

    val appLanguage: StateFlow<AppLanguage> = RecordSettings.appLanguage

    fun setAppLanguage(language: AppLanguage) {
        val app = getApplication<Application>()
        LocaleHelper.setApplicationLanguage(app, language)
    }

    val semanticAutoIndexMode: StateFlow<SemanticAutoIndexMode> = RecordSettings.semanticAutoIndexMode

    fun setSemanticAutoIndexMode(mode: SemanticAutoIndexMode) {
        RecordSettings.setSemanticAutoIndexMode(mode)
    }

    val imageAutoIndexMode: StateFlow<ImageAutoIndexMode> = RecordSettings.imageAutoIndexMode

    fun setImageAutoIndexMode(mode: ImageAutoIndexMode) {
        RecordSettings.setImageAutoIndexMode(mode)
    }

    val semanticBackendMode: StateFlow<SemanticBackendMode> = RecordSettings.semanticBackendMode

    val resolvedAutoBackend: StateFlow<String?> = RecordSettings.resolvedAutoBackend

    internal val searchIndexingState: StateFlow<SearchIndexingState> = SearchRuntime.indexingState

    fun setSemanticBackendMode(mode: SemanticBackendMode) {
        RecordSettings.setSemanticBackendMode(mode)
    }

    val imageCacheLimitBytes: StateFlow<Long> = RecordSettings.imageCacheLimitBytes

    fun setImageCacheLimitBytes(limitBytes: Long) {
        RecordSettings.setImageCacheLimitBytes(limitBytes)
    }

    val rememberSearchFilters: StateFlow<Boolean> = RecordSettings.rememberSearchFilters

    fun setRememberSearchFilters(enabled: Boolean) {
        RecordSettings.setRememberSearchFilters(enabled)
    }

    val searchResultLimit: StateFlow<Int> = RecordSettings.searchResultLimit

    fun setSearchResultLimit(limit: Int) {
        RecordSettings.setSearchResultLimit(limit)
    }

    fun setRedditRecordMode(mode: RedditRecordMode) {
        RecordSettings.redditRecordMode = mode
        _redditRecordMode.value = mode
    }

    fun setBlueskyRecordMode(mode: BlueskyRecordMode) {
        RecordSettings.blueskyRecordMode = mode
        _blueskyRecordMode.value = mode
    }

    fun setThreadsRecordMode(mode: ThreadsRecordMode) {
        RecordSettings.threadsRecordMode = mode
        _threadsRecordMode.value = mode
    }

    fun setWeiboRecordMode(mode: WeiboRecordMode) {
        RecordSettings.weiboRecordMode = mode
        _weiboRecordMode.value = mode
    }

    fun setTweetRecordMode(mode: TweetRecordMode) {
        RecordSettings.tweetRecordMode = mode
        _tweetRecordMode.value = mode
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putInt("theme_mode", mode.ordinal).apply()
        _themeMode.value = mode
    }

    private fun loadThemeMode(): ThemeMode {
        val v = prefs.getInt("theme_mode", ThemeMode.SYSTEM.ordinal)
        return ThemeMode.entries.getOrNull(v) ?: ThemeMode.SYSTEM
    }

    fun setMonetDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean("monet_dynamic_color", enabled).apply()
        _monetDynamicColor.value = enabled
    }

    private fun loadMonetDynamicColor(): Boolean {
        return prefs.getBoolean("monet_dynamic_color", false)
    }

    fun setThemeColor(color: ThemeColor) {
        prefs.edit().putString("theme_color", color.name).apply()
        _themeColor.value = color
    }

    fun setAppIcon(option: AppIconOption?): Boolean {
        val changed = AppIconManager.applyIcon(getApplication(), option)
        _appIcon.value = AppIconManager.currentIcon(getApplication())
        _iconFollowsDefault.value = AppIconManager.followsDefault(getApplication())
        return changed
    }

    private fun loadThemeColor(): ThemeColor {
        val name = prefs.getString("theme_color", null)
        return ThemeColor.entries.firstOrNull { it.name == name } ?: ThemeColor.INDEX_BLUE
    }
}
