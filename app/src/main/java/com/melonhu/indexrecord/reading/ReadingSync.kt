package com.melonhu.indexrecord.reading

import com.google.gson.JsonObject
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.nas.SearchHttpFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Local-first, newest visit wins. A NAS without the progress API may still be a valid
 * paired archive. Remember that result for a while so every tap does not cause a 404. */
internal class ReadingSync(
    private val store: ReadingStore,
    private val changed: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val call: suspend (NasConfigSnapshot, String, String, Map<String, String>, JsonObject?) -> JsonObject =
        { cfg, archive, path, params, body ->
            if (body == null) NasReadingTransport.get(cfg, path, params, archive)
            else NasReadingTransport.put(cfg, path, body, archive)
        }
) {
    private val unsupported = ConcurrentHashMap<String, Long>()
    private val writeLock = Mutex()

    private suspend fun request(
        cfg: NasConfigSnapshot, archive: String, path: String,
        params: Map<String, String> = emptyMap(), body: JsonObject? = null
    ): JsonObject? {
        if (archive == DEVICE_SHELF || !cfg.isConfigured || !cfg.detailFallbackEnabled ||
            (unsupported[archive] ?: 0) > now()) return null
        try {
            val result = call(cfg, archive, path, params, body)
            if (result.get("ok")?.asBoolean != true) throw IOException("阅读进度返回异常")
            return result
        } catch (err: SearchHttpFailure) {
            if (err.code != 404 && err.code != 405) throw err
            unsupported[archive] = now() + 60 * 60_000L
            return null
        }
    }

    suspend fun pull(cfg: NasConfigSnapshot, key: ShelfKey) {
        val obj = request(cfg, key.archive, "progress",
            mapOf("platform" to key.identity.platform, "topicId" to key.identity.contentId)) ?: return
        val row = obj.get("progress")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val mark = ReadingMark.parse(key.archive, row)?.takeIf { it.key == key } ?: return
        if (store.merge(mark)) changed()
    }

    suspend fun recent(cfg: NasConfigSnapshot, archive: String) {
        val reply = request(cfg, archive, "progress/recent", mapOf("limit" to "20")) ?: return
        var touched = false
        for (el in reply["items"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return) {
            if (!el.isJsonObject) continue
            val mark = ReadingMark.parse(archive, el.asJsonObject) ?: continue
            if (store.merge(mark)) touched = true
        }
        if (touched) changed()
    }

    /** Return true if a further bounded pass is needed. A delayed response may never
     * acknowledge a newer update of this topic. */
    suspend fun flush(
        cfg: NasConfigSnapshot, archive: String, allowed: () -> Boolean = { true }
    ): Boolean = writeLock.withLock {
        val marks = store.recent(archive, dirtyOnly = true, limit = 20)
        for (mark in marks) {
            if (!allowed()) return@withLock false
            if (mark.target == mark.key.identity) {
                // On a new device the first thing opened may be the thread header.
                // Check for an existing remote floor before sending that initial visit.
                pull(cfg, mark.key)
            }
            if (store.progress(mark.key) != mark) continue
            if (!allowed()) return@withLock false
            val response = try {
                request(cfg, archive, "progress", body = mark.payload()) ?: return@withLock false
            } catch (err: SearchHttpFailure) {
                if (err.code != 400 && err.code != 422) throw err
                // A target for a different topic cannot be uploaded as-is. Keep the
                // local visit and let a later open with corrected ownership retry it.
                if (store.merge(mark.copy(dirty = false), acknowledged = mark)) changed()
                continue
            }
            val row = response.get("progress")?.takeIf { it.isJsonObject }?.asJsonObject
            val winning = row?.let { ReadingMark.parse(archive, it) }
            if (winning == null || winning.key != mark.key || winning.openedAt < mark.openedAt) {
                throw IOException("阅读进度尚未确认")
            }
            if (store.merge(winning, acknowledged = mark)) changed()
        }
        return@withLock marks.size == 20
    }
}
