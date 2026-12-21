package com.melonhu.indexrecord.settings

import android.content.Context
import android.content.SharedPreferences
import com.melonhu.indexrecord.logic.DistributionRange
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.logic.StatsWeekStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class TweetRecordMode {
    PUSH,
    READ;

    fun shouldProcess(url: String): Boolean = this == PUSH || url.contains("ConversationTimeline")

    companion object {
        fun fromStoredValue(value: Any?): TweetRecordMode =
            entries.firstOrNull { it.name == value } ?: READ
    }
}

enum class WeiboRecordMode {
    PUSH,
    READ;

    fun shouldProcess(url: String): Boolean {
        if (this == PUSH) return true
        val path = runCatching { java.net.URI(url).path }.getOrNull() ?: return false
        // 信息流及批量长文接口也会预加载正文，不能作为点进详情的依据。
        return path in setOf(
            "/2/statuses/container_detail",
            "/2/statuses/container_detail_comment",
            "/2/comments/build_comments",
            "/2/statuses/show",
            "/statuses/show"
        )
    }

    companion object {
        fun fromStoredValue(value: Any?): WeiboRecordMode =
            entries.firstOrNull { it.name == value } ?: READ
    }
}

enum class ThreadsRecordMode {
    PUSH,
    READ;

    fun shouldProcess(url: String): Boolean {
        if (this == PUSH) return true
        val path = runCatching { java.net.URI(url).path }.getOrNull() ?: return false
        // 仅接受详情/回复入口；首页、资料页及通用 media/GraphQL 接口可能预加载帖子。
        return Regex("^/api/v1/text_feed/[0-9]+/replies_streaming/?$").matches(path) ||
            path.trimEnd('/') == "/api/v1/feed/text_post_app_replies"
    }

    companion object {
        fun fromStoredValue(value: Any?): ThreadsRecordMode =
            entries.firstOrNull { it.name == value } ?: READ
    }
}

enum class RedditRecordMode {
    PUSH,
    READ;

    companion object {
        fun fromStoredValue(value: Any?): RedditRecordMode =
            entries.firstOrNull { it.name == value } ?: READ
    }
}

enum class BlueskyRecordMode {
    PUSH,
    READ;

    fun shouldProcess(url: String): Boolean {
        if (this == PUSH) return true
        val path = runCatching { java.net.URI(url).path }.getOrNull() ?: return false
        return path == "/xrpc/app.bsky.feed.getPostThread" ||
            path == "/xrpc/app.bsky.unspecced.getPostThreadV2"
    }

    companion object {
        fun fromStoredValue(value: Any?): BlueskyRecordMode =
            entries.firstOrNull { it.name == value } ?: READ
    }
}

object RecordSettings {
    private const val TWEET_RECORD_MODE = "tweet_record_mode"
    private const val WEIBO_RECORD_MODE = "weibo_record_mode"
    private const val THREADS_RECORD_MODE = "threads_record_mode"
    private const val REDDIT_RECORD_MODE = "reddit_record_mode"
    private const val BLUESKY_RECORD_MODE = "bluesky_record_mode"
    private const val ROOT_MODE_ENABLED = "root_mode_enabled"
    private val _rootModeEnabled = MutableStateFlow(false)
    val rootModeEnabled = _rootModeEnabled.asStateFlow()
    private const val INCLUDE_REPLIES_AND_COMMENTS_IN_STATS = "include_replies_and_comments_in_stats"
    private val _includeRepliesAndCommentsInStats = MutableStateFlow(false)
    val includeRepliesAndCommentsInStats = _includeRepliesAndCommentsInStats.asStateFlow()
    private const val STATS_DISTRIBUTION_RANGE = "stats_distribution_range"
    private val _statsDistributionRange = MutableStateFlow(DistributionRange.LAST_30_DAYS)
    val statsDistributionRange = _statsDistributionRange.asStateFlow()
    private const val STATS_CHART_METRIC = "stats_chart_metric"
    private val _statsChartMetric = MutableStateFlow(StatsChartMetric.RECORD_COUNT)
    val statsChartMetric = _statsChartMetric.asStateFlow()
    private const val STATS_WEEK_START = "stats_week_start"
    private val _statsWeekStart = MutableStateFlow(StatsWeekStart.SUNDAY)
    val statsWeekStart = _statsWeekStart.asStateFlow()
    private const val COLLAPSE_MULTIPLE_ITEMS = "collapse_multiple_items"
    private val _collapseMultipleItems = MutableStateFlow(true)
    val collapseMultipleItems = _collapseMultipleItems.asStateFlow()
    private const val APP_LANGUAGE = "app_language"
    private val _appLanguage = MutableStateFlow(AppLanguage.SYSTEM)
    val appLanguage = _appLanguage.asStateFlow()
    private const val SEMANTIC_AUTO_INDEX_MODE = "semantic_auto_index_mode"
    private val _semanticAutoIndexMode = MutableStateFlow(SemanticAutoIndexMode.OFF)
    val semanticAutoIndexMode = _semanticAutoIndexMode.asStateFlow()
    private const val IMAGE_AUTO_INDEX_MODE = "image_auto_index_mode"
    private val _imageAutoIndexMode = MutableStateFlow(ImageAutoIndexMode.OFF)
    val imageAutoIndexMode = _imageAutoIndexMode.asStateFlow()
    private const val SEMANTIC_BACKEND_MODE = "semantic_backend_mode"
    private val _semanticBackendMode = MutableStateFlow(SemanticBackendMode.AUTO)
    val semanticBackendMode = _semanticBackendMode.asStateFlow()
    private const val SEMANTIC_AUTO_RESOLVED_BACKEND = "semantic_auto_resolved_backend"
    private val _resolvedAutoBackend = MutableStateFlow<String?>(null)
    val resolvedAutoBackend = _resolvedAutoBackend.asStateFlow()
    private const val IMAGE_CACHE_LIMIT_BYTES = "image_cache_limit_bytes"
    private val _imageCacheLimitBytes = MutableStateFlow(SearchSettingsDefaults.DEFAULT_IMAGE_CACHE_LIMIT_BYTES)
    val imageCacheLimitBytes = _imageCacheLimitBytes.asStateFlow()
    private const val REMEMBER_SEARCH_FILTERS = "remember_search_filters"
    private val _rememberSearchFilters = MutableStateFlow(false)
    val rememberSearchFilters = _rememberSearchFilters.asStateFlow()
    private const val SEARCH_RESULT_LIMIT = "search_result_limit"
    private val _searchResultLimit = MutableStateFlow(SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT)
    val searchResultLimit = _searchResultLimit.asStateFlow()
    private const val SAVED_SEARCH_FILTER = "saved_search_filter"
    @Volatile
    private var inMemorySavedSearchFilter: SavedSearchFilter? = null
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _collapseMultipleItems.value = prefs.getBoolean(COLLAPSE_MULTIPLE_ITEMS, true)
        _rootModeEnabled.value = prefs.getBoolean(ROOT_MODE_ENABLED, false)
        _includeRepliesAndCommentsInStats.value = prefs.getBoolean(INCLUDE_REPLIES_AND_COMMENTS_IN_STATS, false)
        _statsDistributionRange.value = DistributionRange.fromStoredValue(prefs.all[STATS_DISTRIBUTION_RANGE])
        _statsChartMetric.value = StatsChartMetric.fromStoredValue(prefs.all[STATS_CHART_METRIC])
        _statsWeekStart.value = StatsWeekStart.fromStoredValue(prefs.all[STATS_WEEK_START])
        _appLanguage.value = AppLanguage.fromCode(prefs.getString(APP_LANGUAGE, ""))
        _semanticAutoIndexMode.value = SemanticAutoIndexMode.fromStoredValue(prefs.all[SEMANTIC_AUTO_INDEX_MODE])
        _imageAutoIndexMode.value = ImageAutoIndexMode.fromStoredValue(prefs.all[IMAGE_AUTO_INDEX_MODE])
        _semanticBackendMode.value = SemanticBackendMode.fromStoredValue(prefs.all[SEMANTIC_BACKEND_MODE])
        _resolvedAutoBackend.value = SemanticBackendDisplay.normalizeResolvedBackend(
            prefs.all[SEMANTIC_AUTO_RESOLVED_BACKEND]
        )
        val storedCacheLimit = (prefs.all[IMAGE_CACHE_LIMIT_BYTES] as? Number)?.toLong()
            ?: SearchSettingsDefaults.DEFAULT_IMAGE_CACHE_LIMIT_BYTES
        _imageCacheLimitBytes.value = SearchSettingsDefaults.normalizeImageCacheLimitBytes(storedCacheLimit)
        _rememberSearchFilters.value = prefs.getBoolean(REMEMBER_SEARCH_FILTERS, false)
        val storedResultLimit = (prefs.all[SEARCH_RESULT_LIMIT] as? Number)?.toInt()
            ?: SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT
        _searchResultLimit.value = SearchSettingsDefaults.normalizeSearchResultLimit(storedResultLimit)
        inMemorySavedSearchFilter = decodeSavedSearchFilter(prefs.getString(SAVED_SEARCH_FILTER, null))
    }

    fun getLanguage(context: Context): AppLanguage {
        if (!::prefs.isInitialized) {
            init(context)
        }
        return _appLanguage.value
    }

    fun setAppLanguage(language: AppLanguage) {
        prefs.edit().putString(APP_LANGUAGE, language.code).apply()
        _appLanguage.value = language
    }

    fun setRootModeEnabled(enabled: Boolean) {
        if (::prefs.isInitialized) {
            prefs.edit().putBoolean(ROOT_MODE_ENABLED, enabled).apply()
        }
        _rootModeEnabled.value = enabled
    }

    fun setIncludeRepliesAndCommentsInStats(enabled: Boolean) {
        prefs.edit().putBoolean(INCLUDE_REPLIES_AND_COMMENTS_IN_STATS, enabled).apply()
        _includeRepliesAndCommentsInStats.value = enabled
    }

    fun setStatsDistributionRange(range: DistributionRange) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_DISTRIBUTION_RANGE, range.name).apply()
        }
        _statsDistributionRange.value = range
    }

    fun setStatsChartMetric(metric: StatsChartMetric) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_CHART_METRIC, metric.name).apply()
        }
        _statsChartMetric.value = metric
    }

    fun setStatsWeekStart(weekStart: StatsWeekStart) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_WEEK_START, weekStart.name).apply()
        }
        _statsWeekStart.value = weekStart
    }

    fun setCollapseMultipleItems(enabled: Boolean) {
        prefs.edit().putBoolean(COLLAPSE_MULTIPLE_ITEMS, enabled).apply()
        _collapseMultipleItems.value = enabled
    }

    fun setSemanticAutoIndexMode(mode: SemanticAutoIndexMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(SEMANTIC_AUTO_INDEX_MODE, mode.name).apply()
        }
        _semanticAutoIndexMode.value = mode
    }

    fun setImageAutoIndexMode(mode: ImageAutoIndexMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(IMAGE_AUTO_INDEX_MODE, mode.name).apply()
        }
        _imageAutoIndexMode.value = mode
    }

    fun setSemanticBackendMode(mode: SemanticBackendMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(SEMANTIC_BACKEND_MODE, mode.name).apply()
        }
        _semanticBackendMode.value = mode
    }

    fun setResolvedAutoBackend(backend: String?) {
        val normalized = SemanticBackendDisplay.normalizeResolvedBackend(backend)
        if (::prefs.isInitialized) {
            val editor = prefs.edit()
            if (normalized != null) {
                editor.putString(SEMANTIC_AUTO_RESOLVED_BACKEND, normalized)
            } else {
                editor.remove(SEMANTIC_AUTO_RESOLVED_BACKEND)
            }
            editor.apply()
        }
        _resolvedAutoBackend.value = normalized
    }

    fun setImageCacheLimitBytes(limitBytes: Long) {
        val normalized = SearchSettingsDefaults.normalizeImageCacheLimitBytes(limitBytes)
        if (::prefs.isInitialized) {
            prefs.edit().putLong(IMAGE_CACHE_LIMIT_BYTES, normalized).apply()
        }
        _imageCacheLimitBytes.value = normalized
    }

    fun setRememberSearchFilters(enabled: Boolean) {
        if (::prefs.isInitialized) {
            val editor = prefs.edit().putBoolean(REMEMBER_SEARCH_FILTERS, enabled)
            if (!enabled) {
                editor.remove(SAVED_SEARCH_FILTER)
            }
            editor.apply()
        }
        if (!enabled) {
            inMemorySavedSearchFilter = null
        }
        _rememberSearchFilters.value = enabled
    }

    fun setSearchResultLimit(limit: Int) {
        val normalized = SearchSettingsDefaults.normalizeSearchResultLimit(limit)
        if (::prefs.isInitialized) {
            prefs.edit().putInt(SEARCH_RESULT_LIMIT, normalized).apply()
        }
        _searchResultLimit.value = normalized
    }

    internal fun getSavedSearchFilter(): SavedSearchFilter? =
        if (::prefs.isInitialized) {
            decodeSavedSearchFilter(prefs.getString(SAVED_SEARCH_FILTER, null))
        } else {
            inMemorySavedSearchFilter
        }

    internal fun saveSearchFilter(filter: SavedSearchFilter) {
        inMemorySavedSearchFilter = filter
        if (::prefs.isInitialized) {
            prefs.edit().putString(SAVED_SEARCH_FILTER, encodeSavedSearchFilter(filter)).apply()
        }
    }

    internal fun encodeSavedSearchFilter(filter: SavedSearchFilter): String {
        val obj = JSONObject()
        obj.put("platforms", JSONArray(filter.platforms.toList()))
        obj.put("types", JSONArray(filter.types.toList()))
        obj.put("sources", JSONArray(filter.sources.toList()))
        obj.put("onlyPrimary", filter.onlyPrimary)
        return obj.toString()
    }

    internal fun decodeSavedSearchFilter(raw: String?): SavedSearchFilter? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            fun readSet(key: String): Set<String> {
                val arr = obj.optJSONArray(key) ?: return emptySet()
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) set.add(v)
                }
                return set
            }
            SavedSearchFilter(
                platforms = readSet("platforms"),
                types = readSet("types"),
                sources = readSet("sources"),
                onlyPrimary = obj.optBoolean("onlyPrimary", false)
            )
        }.getOrNull()
    }

    var blueskyRecordMode: BlueskyRecordMode
        get() = BlueskyRecordMode.fromStoredValue(prefs.all[BLUESKY_RECORD_MODE])
        set(value) {
            prefs.edit().putString(BLUESKY_RECORD_MODE, value.name).apply()
        }

    var redditRecordMode: RedditRecordMode
        get() = RedditRecordMode.fromStoredValue(prefs.all[REDDIT_RECORD_MODE])
        set(value) {
            prefs.edit().putString(REDDIT_RECORD_MODE, value.name).apply()
        }

    var threadsRecordMode: ThreadsRecordMode
        get() = ThreadsRecordMode.fromStoredValue(prefs.all[THREADS_RECORD_MODE])
        set(value) {
            prefs.edit().putString(THREADS_RECORD_MODE, value.name).apply()
        }

    var weiboRecordMode: WeiboRecordMode
        get() = WeiboRecordMode.fromStoredValue(prefs.all[WEIBO_RECORD_MODE])
        set(value) {
            prefs.edit().putString(WEIBO_RECORD_MODE, value.name).apply()
        }

    var tweetRecordMode: TweetRecordMode
        // 旧安装可能保存了整数；按原始类型读取，未知值安全回退到阅读。
        get() = TweetRecordMode.fromStoredValue(prefs.all[TWEET_RECORD_MODE])
        set(value) {
            prefs.edit().putString(TWEET_RECORD_MODE, value.name).apply()
        }
}
