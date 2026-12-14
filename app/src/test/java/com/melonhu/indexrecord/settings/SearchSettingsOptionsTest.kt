package com.melonhu.indexrecord.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSettingsOptionsTest {

    @Test
    fun imageAutoIndexModeDefaultsToOffAndRespectsWifiAndScreenOff() {
        assertEquals(ImageAutoIndexMode.OFF, ImageAutoIndexMode.fromStoredValue(null))
        assertEquals(ImageAutoIndexMode.OFF, ImageAutoIndexMode.fromStoredValue("INVALID"))
        assertEquals(ImageAutoIndexMode.ON, ImageAutoIndexMode.fromStoredValue("ON"))
        assertEquals(ImageAutoIndexMode.WIFI_ONLY, ImageAutoIndexMode.fromStoredValue("WIFI_ONLY"))
        assertEquals(ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY, ImageAutoIndexMode.fromStoredValue("SCREEN_OFF_WIFI_ONLY"))

        assertFalse(ImageAutoIndexMode.OFF.allowsAutoIndexing(isWifiConnected = true, isScreenOff = true))
        assertTrue(ImageAutoIndexMode.ON.allowsAutoIndexing(isWifiConnected = false, isScreenOff = false))
        assertFalse(ImageAutoIndexMode.WIFI_ONLY.allowsAutoIndexing(isWifiConnected = false, isScreenOff = true))
        assertTrue(ImageAutoIndexMode.WIFI_ONLY.allowsAutoIndexing(isWifiConnected = true, isScreenOff = false))
        assertFalse(ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY.allowsAutoIndexing(isWifiConnected = true, isScreenOff = false))
        assertFalse(ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY.allowsAutoIndexing(isWifiConnected = false, isScreenOff = true))
        assertTrue(ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY.allowsAutoIndexing(isWifiConnected = true, isScreenOff = true))
        assertTrue(ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY.requiresScreenOff)
    }

    @Test
    fun semanticBackendModeDefaultsToAuto() {
        assertEquals(SemanticBackendMode.AUTO, SemanticBackendMode.fromStoredValue(null))
        assertEquals(SemanticBackendMode.AUTO, SemanticBackendMode.fromStoredValue("UNKNOWN"))
        assertEquals(SemanticBackendMode.CPU_ONLY, SemanticBackendMode.fromStoredValue("CPU_ONLY"))
    }

    @Test
    fun resolveAutoDisplayBackendUsesLiveAndFallbackStateAccurately() {
        assertNull(
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.AUTO,
                activeBackend = "UNINITIALIZED",
                lastResolvedAutoBackend = null,
                isModelReady = false
            )
        )
        assertNull(
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.AUTO,
                activeBackend = "UNINITIALIZED",
                lastResolvedAutoBackend = "GPU",
                isModelReady = false
            )
        )
        assertEquals(
            "CPU",
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.AUTO,
                activeBackend = "CPU",
                lastResolvedAutoBackend = "GPU",
                isModelReady = true
            )
        )
        assertEquals(
            "GPU",
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.AUTO,
                activeBackend = "GPU",
                lastResolvedAutoBackend = null,
                isModelReady = true
            )
        )
        assertEquals(
            "CPU",
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.AUTO,
                activeBackend = "UNINITIALIZED",
                lastResolvedAutoBackend = "CPU",
                isModelReady = true
            )
        )
        // When CPU_ONLY is active, activeBackend="CPU" must not override AUTO's last observed backend.
        assertEquals(
            "GPU",
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.CPU_ONLY,
                activeBackend = "CPU",
                lastResolvedAutoBackend = "GPU",
                isModelReady = true
            )
        )
        assertNull(
            SemanticBackendDisplay.resolveAutoDisplayBackend(
                selectedMode = SemanticBackendMode.CPU_ONLY,
                activeBackend = "CPU",
                lastResolvedAutoBackend = null,
                isModelReady = true
            )
        )
    }

    @Test
    fun resolvedAutoBackendNormalizesAndClearsInMemory() {
        RecordSettings.setResolvedAutoBackend("INVALID")
        assertNull(RecordSettings.resolvedAutoBackend.value)

        RecordSettings.setResolvedAutoBackend("CPU")
        assertEquals("CPU", RecordSettings.resolvedAutoBackend.value)

        RecordSettings.setResolvedAutoBackend(null)
        assertNull(RecordSettings.resolvedAutoBackend.value)
    }

    @Test
    fun defaultsAndNormalizationMatchExpectations() {
        assertEquals(ImageAutoIndexMode.OFF, RecordSettings.imageAutoIndexMode.value)
        assertEquals(SemanticBackendMode.AUTO, RecordSettings.semanticBackendMode.value)
        assertEquals(
            SearchSettingsDefaults.IMAGE_CACHE_UNLIMITED_BYTES,
            RecordSettings.imageCacheLimitBytes.value
        )
        assertEquals(
            SearchSettingsDefaults.IMAGE_CACHE_UNLIMITED_BYTES,
            SearchSettingsDefaults.IMAGE_CACHE_LIMIT_OPTIONS.last()
        )
        assertFalse(RecordSettings.rememberSearchFilters.value)
        assertEquals(SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT, RecordSettings.searchResultLimit.value)

        assertEquals(
            SearchSettingsDefaults.DEFAULT_IMAGE_CACHE_LIMIT_BYTES,
            SearchSettingsDefaults.normalizeImageCacheLimitBytes(-1L)
        )
        assertEquals(
            SearchSettingsDefaults.IMAGE_CACHE_LIMIT_OPTIONS.first(),
            SearchSettingsDefaults.normalizeImageCacheLimitBytes(SearchSettingsDefaults.IMAGE_CACHE_LIMIT_OPTIONS.first())
        )
        assertEquals(
            SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT,
            SearchSettingsDefaults.normalizeSearchResultLimit(999)
        )
        assertEquals(120, SearchSettingsDefaults.normalizeSearchResultLimit(120))
    }

    @Test
    fun savedSearchFilterJsonRoundTrips() {
        val original = SavedSearchFilter(
            platforms = setOf("zhihu", "twitter"),
            types = setOf("zhihu:answer"),
            sources = setOf("TEXT_EXACT", "OCR_EXACT")
        )
        val encoded = RecordSettings.encodeSavedSearchFilter(original)
        val decoded = RecordSettings.decodeSavedSearchFilter(encoded)
        assertEquals(original, decoded)
        assertNull(RecordSettings.decodeSavedSearchFilter(""))
        assertNull(RecordSettings.decodeSavedSearchFilter("not-json"))
    }
}
