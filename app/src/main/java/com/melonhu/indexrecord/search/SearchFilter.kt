package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.settings.SavedSearchFilter

internal data class SearchFilter(
    val startMillis: Long? = null,
    val endMillis: Long? = null,
    val platforms: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    val sources: Set<SearchMatchSource> = SearchMatchSource.entries.toSet(),
    val author: String = "",
    val onlyWithImages: Boolean = false,
    val onlyPrimary: Boolean = false
) {
    val hasMetadataFilter: Boolean
        get() = startMillis != null || endMillis != null || platforms.isNotEmpty() || types.isNotEmpty() ||
            author.isNotBlank() || onlyWithImages || onlyPrimary

    // Filter before ranking on both ends. Older NAS versions classify unknown record types
    // as primary, so send the same qualified allowlist in addition to onlyPrimary.
    val scopedTypes: Set<String> = if (!onlyPrimary) types else primaryKeys.filterTo(linkedSetOf()) {
        (platforms.isEmpty() || it.substringBefore(':') in platforms) && (types.isEmpty() || it in types)
    }

    fun acceptsRole(record: UniversalRecord): Boolean = !onlyPrimary ||
        (RecordContentPolicy.isPrimaryContent(record) && RecordContentPolicy.filterTypeKey(record) in scopedTypes)

    fun selectedHits(rows: List<SearchResultItem>): List<SearchResultItem> {
        if (!onlyPrimary) return rows
        return rows.mapNotNull { hit ->
            val roles = (listOf(hit.record) + hit.alternateRoles).filter(::acceptsRole)
            if (roles.isEmpty()) null else hit.copy(record = roles.first(), alternateRoles = roles.drop(1))
        }
    }

    /** Selecting the shortcut clears incompatible selections, never leaves a hidden comment filter. */
    fun withPrimary(enabled: Boolean): SearchFilter = copy(
        onlyPrimary = enabled,
        types = if (enabled) types.intersect(primaryKeys) else types
    )

    fun clearMetadata(): SearchFilter = SearchFilter(sources = sources)

    val hasSemanticSource: Boolean
        get() = SearchMatchSource.TEXT_SEMANTIC in sources || SearchMatchSource.IMAGE_VISUAL in sources

    fun toSavedFilter(): SavedSearchFilter = SavedSearchFilter(
        platforms = platforms,
        types = types,
        sources = sources.map { it.name }.toSet(),
        onlyPrimary = onlyPrimary
    )

    companion object {
        private val primaryKeys: Set<String> by lazy {
            PlatformCatalog.platforms.flatMapTo(linkedSetOf()) { platform ->
                RecordContentPolicy.statsRecordTypes(platform.id, includeRepliesAndComments = false).map {
                    RecordContentPolicy.filterTypeKey(platform.id, it)
                }
            }
        }

        fun isPrimaryType(key: String): Boolean = key in primaryKeys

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
            ).withPrimary(saved.onlyPrimary)
        }
    }
}
