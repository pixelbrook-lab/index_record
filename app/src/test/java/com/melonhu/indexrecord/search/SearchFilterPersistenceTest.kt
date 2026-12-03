package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.settings.SavedSearchFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchFilterPersistenceTest {

    @Test
    fun fromSavedFilterRestoresPlatformsValidTypesAndSourcesWithoutTimestamps() {
        val saved = SavedSearchFilter(
            platforms = setOf("zhihu"),
            types = setOf("zhihu:answer", "twitter:tweet"),
            sources = setOf("TEXT_EXACT", "UNKNOWN_SOURCE")
        )
        val restored = SearchFilter.fromSavedFilter(saved)
        assertNull(restored.startMillis)
        assertNull(restored.endMillis)
        assertEquals(setOf("zhihu"), restored.platforms)
        assertEquals(setOf("zhihu:answer"), restored.types)
        assertEquals(setOf(SearchMatchSource.TEXT_EXACT), restored.sources)
    }

    @Test
    fun fromSavedFilterFallsBackToAllSourcesWhenEmpty() {
        val restored = SearchFilter.fromSavedFilter(
            SavedSearchFilter(platforms = emptySet(), types = emptySet(), sources = emptySet())
        )
        assertEquals(SearchMatchSource.entries.toSet(), restored.sources)
    }

    @Test
    fun toSavedFilterSnapshotsPlatformsTypesAndSourcesOnly() {
        val filter = SearchFilter(
            startMillis = 1000L,
            endMillis = 2000L,
            platforms = setOf("weibo"),
            types = setOf("weibo:post"),
            sources = setOf(SearchMatchSource.OCR_EXACT, SearchMatchSource.TEXT_SEMANTIC)
        )
        val saved = filter.toSavedFilter()
        assertEquals(setOf("weibo"), saved.platforms)
        assertEquals(setOf("weibo:post"), saved.types)
        assertEquals(setOf("OCR_EXACT", "TEXT_SEMANTIC"), saved.sources)
    }
}
