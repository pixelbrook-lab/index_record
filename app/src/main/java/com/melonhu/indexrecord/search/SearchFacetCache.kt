package com.melonhu.indexrecord.search

import android.content.Context
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasArchiveIdentity
import com.melonhu.indexrecord.nas.SearchIssue
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.nas.SearchHttpFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull

/** Persist only the archive id and filter keys. Unidentified legacy libraries are session-only. */
internal class SearchFacetCache(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("search_archive_facets", Context.MODE_PRIVATE)
    private var lastLegacySource: NasConfigSnapshot? = null
    private var legacy = SearchFacets()

    fun observe(config: NasConfigSnapshot) = flow {
        val empty = SearchFacets()
        if (!config.isConfigured || !config.remoteSearchEnabled) {
            emit(empty)
            return@flow
        }
        val tag = NasArchiveIdentity.legacy(config, 0, 0).id
        val live = NasSearchAccess.allowed(config)
        val allowCache = !live && NasSearchAccess.deniedReason(config) in
            setOf(SearchIssue.TIMEOUT, SearchIssue.OFFLINE, SearchIssue.BUSY) && prefs.getString("pair", null) == tag
        val id = if (allowCache) prefs.getString("archive", null)
            else NasSearchAccess.header(config)?.takeIf(String::isNotBlank)
        val cached = when {
            id != null && prefs.getString("archive", null) == id -> SearchFacets(
                prefs.getStringSet("platforms", null).orEmpty().toSet(),
                prefs.getStringSet("types", null).orEmpty().toSet()
            )
            live && id == null && config == lastLegacySource -> legacy
            else -> empty
        }
        emit(cached)
        if (!live) return@flow
        val fresh = try {
            withTimeoutOrNull(4500) { NasSyncManager.apiClient.searchFacets(config) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is SearchHttpFailure && error.code in listOf(401,403,409)) {
                legacy = empty
                lastLegacySource = null
                if (id != null && prefs.getString("archive", null) == id) prefs.edit().clear().apply()
                emit(empty)
            }
            null
        } ?: return@flow
        currentCoroutineContext().ensureActive()
        if (id != null) {
            prefs.edit().putString("archive", id).putString("pair", tag)
                .putStringSet("platforms", fresh.platforms).putStringSet("types", fresh.types).apply()
        } else {
            lastLegacySource = config
            legacy = fresh
        }
        if (fresh != cached) emit(fresh)
    }.flowOn(Dispatchers.IO)
}
