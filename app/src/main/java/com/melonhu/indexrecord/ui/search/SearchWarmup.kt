package com.melonhu.indexrecord.ui.search

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.nas.sameArchiveConfig
import com.melonhu.indexrecord.search.SearchMatchSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** A tab-specific effect, deliberately separate from the application-wide indexing and sync workers. */
@Composable
internal fun SearchWarmup(
    host: ComponentActivity?, cfg: NasConfigSnapshot, selected: Set<SearchMatchSource>, localOnly: Boolean
) {
    val capability by NasSyncManager.readingSupport.collectAsState()
    val revision by NasSearchAccess.revision.collectAsState()
    val target = capability ?: return
    if (host == null || localOnly || !cfg.usesRemoteSearch || !target.lookup) return
    LaunchedEffect(host, cfg, selected, target, revision) {
        host.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(400)
            val current = NasSettings.current()
            val only = host.getSharedPreferences("search_privacy", 0).getBoolean("local_only", false)
            if (!current.sameArchiveConfig(cfg) || !NasSearchAccess.allowed(current) ||
                target.archive != NasSearchAccess.header(current)) return@repeatOnLifecycle
            val online = runCatching {
                val cm = host.getSystemService(ConnectivityManager::class.java)
                val network = cm?.activeNetwork ?: return@runCatching false
                cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            }.getOrDefault(false)
            val sources = warmSources(
                selected, NasSearchAccess.sources(current), only, current.usesRemoteSearch, target.lookup,
                foregroundOnline = host.hasWindowFocus() && online
            )
            if (sources.isEmpty()) return@repeatOnLifecycle
            val hint = JsonObject().apply {
                add("sources", JsonArray().apply { sources.forEach { add(it) } })
            }
            try {
                NasSyncManager.apiClient.archiveLookup(current, "warmup", hint)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Search handles its own network errors and never waits for the optional hint.
            }
        }
    }
}
