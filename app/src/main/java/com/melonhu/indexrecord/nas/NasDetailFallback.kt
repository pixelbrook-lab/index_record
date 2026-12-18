package com.melonhu.indexrecord.nas

import android.util.Log
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import java.util.Collections

/**
 * Cold-data & pruned-comment detail fallback backed by NAS `/api/v1/records/by-identity`.
 * Uses an in-memory LRU cache so repeated detail views incur zero extra network requests.
 */
internal object NasDetailFallback {
    private const val TAG = "NasDetailFallback"
    private const val MAX_CACHE_ENTRIES = 64

    private val cache: MutableMap<RecordIdentity, NasRemoteDetail> =
        Collections.synchronizedMap(object : LinkedHashMap<RecordIdentity, NasRemoteDetail>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RecordIdentity, NasRemoteDetail>?): Boolean =
                size > MAX_CACHE_ENTRIES
        })

    fun isEnabled(): Boolean {
        val cfg = NasSettings.current()
        return cfg.isConfigured && cfg.detailFallbackEnabled
    }

    fun clearCache() {
        cache.clear()
    }

    fun fetch(identity: RecordIdentity): NasRemoteDetail? = when (val res = fetchDetailed(identity)) {
        is NasDetailFetchResult.Found -> res.detail
        else -> null
    }

    fun fetchDetailed(identity: RecordIdentity): NasDetailFetchResult {
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.detailFallbackEnabled) {
            return NasDetailFetchResult.NotFound
        }
        cache[identity]?.let { return NasDetailFetchResult.Found(it) }

        var firstError: NasDetailFetchResult.Error? = null
        for (storageId in identity.storageIds()) {
            when (val res = NasSyncManager.apiClient.fetchDetailByIdentityResult(cfg, identity.platform, storageId)) {
                is NasDetailFetchResult.Found -> {
                    cache[identity] = res.detail
                    return res
                }
                is NasDetailFetchResult.Error -> {
                    runCatching { Log.w(TAG, "Cold detail fallback failed for ${identity.platform}/$storageId: ${res.message}", res.cause) }
                    if (firstError == null) firstError = res
                }
                NasDetailFetchResult.NotFound -> Unit
            }
        }
        return firstError ?: NasDetailFetchResult.NotFound
    }

    fun findRecord(identity: RecordIdentity): UniversalRecord? {
        val detail = fetch(identity) ?: return null
        if (detail.record.identity == identity) return detail.record
        if (detail.relatedParent?.identity == identity) return detail.relatedParent
        return detail.comments.firstOrNull { it.identity == identity }
    }

    fun findComments(record: UniversalRecord): List<UniversalRecord> {
        return fetch(record.identity)?.comments.orEmpty()
    }
}
