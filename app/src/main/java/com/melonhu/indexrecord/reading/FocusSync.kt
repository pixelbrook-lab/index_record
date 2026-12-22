package com.melonhu.indexrecord.reading

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.nas.NasReadingTransport
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal data class ChangePage(
    val items: List<TopicChange>, val page: Int, val total: Int, val hasMore: Boolean,
    val local: Boolean = false
)

internal class FocusSync(
    private val db: FocusStore,
    private val changed: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delivered: () -> Unit = {},
    private val call: suspend (NasConfigSnapshot, String, String, Map<String, String>, JsonObject?) -> JsonObject =
        { cfg, archive, path, params, body ->
            if (body == null) NasReadingTransport.get(cfg, path, params, archive)
            else NasReadingTransport.put(cfg, path, body, archive)
        }
) {
    private val uploads = Mutex()

    private suspend fun request(
        cfg: NasConfigSnapshot, archive: String, path: String,
        params: Map<String, String> = emptyMap(), body: JsonObject? = null
    ): JsonObject {
        require(archive.isNotBlank() && archive != DEVICE_SHELF && cfg.isConfigured && cfg.detailFallbackEnabled)
        val result = call(cfg, archive, path, params, body)
        if (result["ok"]?.asBoolean != true || result["archiveId"]?.asString != archive) {
            throw IOException("未能核对阅读活动的资料库")
        }
        return result
    }

    /** Retry the same UUID, including after a response is lost. An unrelated or partial
     * acknowledgement cannot make the whole local batch disappear. */
    private suspend fun uploadVisits(
        cfg: NasConfigSnapshot, archive: String, events: List<Visit>, allowed: () -> Boolean
    ) {
        if (events.isEmpty() || !allowed()) return
        val payload = JsonObject().apply {
            add("visits", JsonArray().also { array -> events.forEach { array.add(it.payload()) } })
        }
        val reply = try {
            request(cfg, archive, "visits", body = payload)
        } catch (e: NasHttpFailure) {
            if (e.code != 422) throw e
            // A previously unknown owner can be disproved after indexing. Isolate only
            // that event, keep it locally and do not block independent topics.
            if (events.size == 1) db.keepLocal(events.single())
            else {
                val split = events.size / 2
                uploadVisits(cfg, archive, events.take(split), allowed)
                uploadVisits(cfg, archive, events.drop(split), allowed)
            }
            return
        }
        val expected = events.mapTo(hashSetOf()) { it.id }
        val accepted = reply.getAsJsonArray("accepted").map { it.asString }.toSet()
        if (accepted != expected) throw IOException("阅读记录签收不完整")
        db.acknowledge(archive, accepted.toList())
    }

    suspend fun flush(
        cfg: NasConfigSnapshot, archive: String, allowed: () -> Boolean
    ): Boolean = uploads.withLock {
        if (!allowed() || archive == DEVICE_SHELF) return@withLock false
        val topics = db.pendingTopics(archive)
        for (entry in topics) {
            if (!allowed()) return@withLock false
            if (db.topic(entry.ref.key)?.changedAt != entry.changedAt) continue
            val payload = entry.payload().apply {
                if (clock() - entry.changedAt >= 2_000) addProperty("offline", true)
            }
            val reply = try {
                request(cfg, archive, "focus", body = payload)
            } catch (e: NasHttpFailure) {
                if (e.code != 422) throw e
                // When the target moved, repeat with the stable topic id only.
                payload.remove("platformId")
                if (!allowed()) return@withLock false
                request(cfg, archive, "focus", body = payload)
            }
            val accepted = FocusTopic.parse(archive, reply.getAsJsonObject("item"))
            if (accepted.ref.key != entry.ref.key ||
                (accepted.changedAt < entry.changedAt && accepted.state != entry.state)) {
                throw IOException("关注状态签收不完整")
            }
            if (db.merge(accepted, entry)) changed()
        }
        if (!allowed()) return@withLock false
        val visits = db.pendingVisits(archive)
        uploadVisits(cfg, archive, visits, allowed)
        if (topics.isNotEmpty() || visits.isNotEmpty()) delivered()
        return@withLock topics.size == 25 || visits.size == 100
    }

    suspend fun pull(cfg: NasConfigSnapshot, ref: TopicRef) {
        val json = request(cfg, ref.key.archive, "focus", ref.params)
        val entry = FocusTopic.parse(ref.key.archive, json.getAsJsonObject("item"))
        require(entry.ref.key == ref.key)
        if (db.merge(entry)) changed()
    }

    suspend fun refresh(cfg: NasConfigSnapshot, archive: String, section: FocusSection) {
        val before = db.list(archive, section, clock())
        val keys = hashSetOf<ShelfKey>()
        var page = 0
        var count = -1
        var modified = false
        try {
            do {
                val reply = request(cfg, archive, "focus/list", mapOf(
                    "scope" to section.wire, "page" to page.toString(), "size" to "80"))
                if (count == -1) count = reply["total"].asInt
                check(reply["page"].asInt == page && reply["total"].asInt == count)
                val items = reply.getAsJsonArray("items")
                for (item in items) {
                    val next = FocusTopic.parse(archive, item.asJsonObject)
                    check(keys.add(next.ref.key))
                    if (db.merge(next)) modified = true
                }
                check(items.size() > 0 || keys.size == count)
                page++
            } while (keys.size < count)
            check(keys.size == count)
            // Missing from the list is not a tombstone. A separate authority check
            // distinguishes un-following on the Web from an interrupted response.
            for (old in before) {
                if (old.dirty || old.ref.key in keys) continue
                pull(cfg, old.ref)
            }
        } finally {
            if (modified) changed()
        }
    }

    suspend fun changes(cfg: NasConfigSnapshot, focus: FocusTopic, page: Int): ChangePage {
        val key = focus.ref.key
        val reply = request(cfg, key.archive, "changes",
            focus.ref.params + mapOf("page" to page.toString(), "size" to CHANGE_PAGE_SIZE.toString()))
        check(reply["page"].asInt == page)
        val total = reply["total"].asInt
        val pending = db.opened(key, focus.changedAt, pendingOnly = true)
        val items = reply.getAsJsonArray("items").map { TopicChange.parse(key, it.asJsonObject) }
            .filterNot { it.ref.target in pending }
        return ChangePage(items, page, total, total > (page + 1) * CHANGE_PAGE_SIZE)
    }

    companion object {
        const val CHANGE_PAGE_SIZE = 40
    }
}
