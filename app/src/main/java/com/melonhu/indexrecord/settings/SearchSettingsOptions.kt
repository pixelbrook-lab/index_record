package com.melonhu.indexrecord.settings

enum class ImageAutoIndexMode {
    OFF,
    ON,
    WIFI_ONLY,
    SCREEN_OFF_WIFI_ONLY;

    val requiresScreenOff: Boolean
        get() = this == SCREEN_OFF_WIFI_ONLY

    fun allowsAutoIndexing(isWifiConnected: Boolean, isScreenOff: Boolean = false): Boolean = when (this) {
        OFF -> false
        ON -> true
        WIFI_ONLY -> isWifiConnected
        SCREEN_OFF_WIFI_ONLY -> isScreenOff && isWifiConnected
    }

    companion object {
        fun fromStoredValue(value: Any?): ImageAutoIndexMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

enum class SemanticBackendMode {
    AUTO,
    CPU_ONLY;

    companion object {
        fun fromStoredValue(value: Any?): SemanticBackendMode =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}

internal object SemanticBackendDisplay {
    const val BACKEND_GPU = "GPU"
    const val BACKEND_CPU = "CPU"

    fun normalizeResolvedBackend(value: Any?): String? = when (value) {
        BACKEND_GPU -> BACKEND_GPU
        BACKEND_CPU -> BACKEND_CPU
        else -> null
    }

    /**
     * Returns the backend label ("GPU" / "CPU") to display alongside "Auto" based on
     * live runtime state and the last observed AUTO initialization result, or null if unknown.
     */
    fun resolveAutoDisplayBackend(
        selectedMode: SemanticBackendMode,
        activeBackend: String,
        lastResolvedAutoBackend: String?,
        isModelReady: Boolean
    ): String? {
        if (selectedMode == SemanticBackendMode.AUTO) {
            normalizeResolvedBackend(activeBackend)?.let { return it }
        }
        if (!isModelReady) return null
        return normalizeResolvedBackend(lastResolvedAutoBackend)
    }
}

internal object SearchSettingsDefaults {
    const val IMAGE_CACHE_UNLIMITED_BYTES = 0L
    const val DEFAULT_IMAGE_CACHE_LIMIT_BYTES = IMAGE_CACHE_UNLIMITED_BYTES

    private const val MB = 1024L * 1024L
    private const val GB = 1024L * MB

    val IMAGE_CACHE_LIMIT_OPTIONS: List<Long> = listOf(
        128L * MB,
        256L * MB,
        512L * MB,
        1L * GB,
        2L * GB,
        4L * GB,
        8L * GB,
        IMAGE_CACHE_UNLIMITED_BYTES
    )

    const val DEFAULT_SEARCH_RESULT_LIMIT = 60
    val SEARCH_RESULT_LIMIT_OPTIONS: List<Int> = listOf(
        20, 40, 60, 80, 100, 120, 140, 160, 180, 200
    )

    fun normalizeImageCacheLimitBytes(value: Long): Long =
        if (value in IMAGE_CACHE_LIMIT_OPTIONS) value else DEFAULT_IMAGE_CACHE_LIMIT_BYTES

    fun normalizeSearchResultLimit(value: Int): Int =
        if (value in SEARCH_RESULT_LIMIT_OPTIONS) value else DEFAULT_SEARCH_RESULT_LIMIT
}

internal data class SavedSearchFilter(
    val platforms: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    val sources: Set<String> = emptySet(),
    val onlyPrimary: Boolean = false
)
