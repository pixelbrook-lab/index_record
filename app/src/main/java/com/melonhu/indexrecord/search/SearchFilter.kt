package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.settings.SavedSearchFilter

internal data class SearchFilter(
    val startMillis: Long? = null,
    val endMillis: Long? = null,
    val platforms: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    val sources: Set<SearchMatchSource> = SearchMatchSource.entries.toSet(),
    val author: String = "",
    val onlyWithImages: Boolean = false
) {
    val hasMetadataFilter: Boolean
        get() = startMillis != null || endMillis != null || platforms.isNotEmpty() || types.isNotEmpty() ||
            author.isNotBlank() || onlyWithImages

    val hasSemanticSource: Boolean
        get() = SearchMatchSource.TEXT_SEMANTIC in sources || SearchMatchSource.IMAGE_VISUAL in sources

    fun toSavedFilter(): SavedSearchFilter = SavedSearchFilter(
        platforms = platforms,
        types = types,
        sources = sources.map { it.name }.toSet()
    )

    companion object {
        fun fromSavedFilter(saved: SavedSearchFilter?): SearchFilter {
            if (saved == null) return SearchFilter()
            val platforms = saved.platforms
            val types = if (platforms.isEmpty()) {
                saved.types
            } else {
                saved.types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in platforms }.toSet()
            }
            val parsedSources = saved.sources.mapNotNull { name ->
                SearchMatchSource.entries.firstOrNull { it.name == name }
            }.toSet().ifEmpty { SearchMatchSource.entries.toSet() }
            return SearchFilter(
                platforms = platforms,
                types = types,
                sources = parsedSources
            )
        }
    }
}
