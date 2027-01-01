package com.melonhu.indexrecord.reading

import android.content.Context
import android.widget.Toast
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncJobs
import com.melonhu.indexrecord.nas.NasSyncManager
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A bookmark owns its quote. Refreshing a record must never rewrite the saved words. */
internal data class Passage(
    val key: ShelfKey, val slot: String, val index: Int, val quote: String, val before: String,
    val after: String, val title: String, val captureTime: Long, val note: String = "",
    val changedAt: Long = System.currentTimeMillis(), val removed: Boolean = false
) {
    val position get() = slot == "position"
    fun payload() = JsonObject().apply {
        addProperty("platform", key.identity.platform)
        addProperty("platformId", key.identity.contentId)
        addProperty("slot", slot)
        addProperty("index", index)
        addProperty("quote", quote)
        addProperty("before", before)
        addProperty("after", after)
        addProperty("title", title)
        addProperty("captureTime", captureTime)
        addProperty("note", note)
        addProperty("changedAt", changedAt)
        addProperty("removed", removed)
    }
    companion object {
        fun parse(archive: String, json: JsonObject): Passage {
            fun str(k: String) = json.get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val key = ShelfKey(archive, RecordIdentity.of(str("platform"), str("platformId")))
            require(key.identity.contentId.isNotBlank() && key.identity.platform.isNotBlank())
            return Passage(key, str("slot"), json["index"].asInt, str("quote"), str("before"),
                str("after"), str("title"), json["captureTime"].asLong, str("note"),
                json["changedAt"].asLong, json["removed"].asBoolean)
        }
    }
}

internal class PassageStore(file: File) : AutoCloseable {
    private val db = BundledSQLiteDriver().open(file.also { it.parentFile?.mkdirs() }.path)

    init {
        db.prepare("""CREATE TABLE IF NOT EXISTS snippets(
          archive TEXT NOT NULL,platform TEXT NOT NULL,target TEXT NOT NULL,slot TEXT NOT NULL,
          changed INTEGER NOT NULL,removed INTEGER NOT NULL,dirty INTEGER NOT NULL,data TEXT NOT NULL,
          PRIMARY KEY(archive,platform,target,slot)) WITHOUT ROWID""").use { it.step() }
        db.prepare("CREATE INDEX IF NOT EXISTS snip_time ON snippets(archive,changed DESC)").use { it.step() }
        db.prepare("CREATE INDEX IF NOT EXISTS snip_queue ON snippets(archive,dirty,changed)").use { it.step() }
    }

    private fun SQLiteStatement.key(key: ShelfKey) {
        bindText(1, key.archive)
        bindText(2, key.identity.platform)
        bindText(3, key.identity.contentId)
    }

    /** Older requests never acknowledge a newer local edit. A deletion wins equal timestamps. */
    @Synchronized
    fun save(p: Passage, dirty: Boolean): Boolean {
        val value = if (p.removed) p.copy(quote = "", before = "", after = "", title = "", note = "") else p
        db.prepare("""INSERT INTO snippets VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(archive,platform,target,slot) DO UPDATE SET
                changed=excluded.changed,removed=excluded.removed,dirty=excluded.dirty,data=excluded.data
            WHERE excluded.changed>changed OR (excluded.changed=changed AND
                (excluded.removed>removed OR (excluded.removed=removed AND dirty=1 AND excluded.dirty=0)))""").use {
            it.key(p.key)
            it.bindText(4,p.slot)
            it.bindLong(5,p.changedAt)
            it.bindInt(6,if (p.removed) 1 else 0)
            it.bindInt(7,if (dirty) 1 else 0)
            it.bindText(8,value.payload().toString())
            it.step()
        }
        return db.prepare("SELECT changes()").use { it.step() && it.getInt(0)>0 }
    }

    @Synchronized
    fun rows(archive: String, key: ShelfKey? = null, pending: Boolean = false,
             size: Int = 60, offset: Int = 0): List<Passage> {
        require(key == null || key.archive == archive)
        val filter = when {
            pending -> "dirty=1"
            key == null -> "slot!='position' AND removed=0"
            else -> "platform=? AND target=? AND removed=0"
        }
        val order = when {
            pending -> "changed"
            key == null -> "changed DESC"
            else -> "(slot='position') DESC,changed DESC"
        }
        return db.prepare("SELECT data FROM snippets WHERE archive=? AND $filter ORDER BY $order,platform,target,slot LIMIT ? OFFSET ?").use {
            val base = if (key != null && !pending) { it.key(key); 4 } else { it.bindText(1,archive); 2 }
            it.bindInt(base, size)
            it.bindInt(base+1, offset)
            buildList { while (it.step()) add(Passage.parse(archive,JsonParser.parseString(it.getText(0)).asJsonObject)) }
        }
    }

    @Synchronized
    fun acknowledge(sent: Passage, received: Passage): Boolean {
        require(received.key == sent.key && received.slot == sent.slot)
        if (received.changedAt >= sent.changedAt) return save(received, false)
        // Server clamps clocks ahead of its own. Only accept that correction for the
        // exact request still in the queue. A concurrent edit remains pending.
        db.prepare("""UPDATE snippets SET changed=?, removed=?, dirty=0, data=?
            WHERE archive=? AND platform=? AND target=? AND slot=? AND dirty=1 AND changed=? AND data=?""").use {
            it.bindLong(1,received.changedAt)
            it.bindInt(2,if(received.removed) 1 else 0)
            it.bindText(3,received.payload().toString())
            it.bindText(4,sent.key.archive)
            it.bindText(5,sent.key.identity.platform)
            it.bindText(6,sent.key.identity.contentId)
            it.bindText(7,sent.slot)
            it.bindLong(8,sent.changedAt)
            it.bindText(9,sent.payload().toString())
            it.step()
        }
        return db.prepare("SELECT changes()").use { it.step() && it.getInt(0)>0 }
    }

    @Synchronized override fun close() = db.close()
}

internal object PassageLibrary {
    private lateinit var app: Context
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { PassageStore(File(app.noBackupFilesDir, "reading/passages.sqlite")) }
    private val sync = Mutex()
    private val _changes = MutableStateFlow(0L)
    val changes = _changes.asStateFlow()
    fun init(context: Context) { app = context.applicationContext }

    suspend fun local(archive: String, key: ShelfKey? = null, size: Int = 60): List<Passage> =
        withContext(Dispatchers.IO) { store.rows(archive, key, size = size) }

    fun save(p: Passage) {
        scope.launch {
            try {
                val cfg = NasSettings.current()
                val binding = NasSyncManager.archives.binding
                val send = p.key.archive != DEVICE_SHELF && cfg.isConfigured && cfg.detailFallbackEnabled &&
                    binding.offlineId() == p.key.archive && !binding.state.value.needsReview
                if (!store.save(p,send)) return@launch
                _changes.update { it+1 }
                if (send) {
                    NasSyncJobs.request(app,NasSyncJobs.RECORDS)
                    try { flush() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                        // Pending rows survive process death and wait for the existing NAS retry job.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { Toast.makeText(app,"段落未保存，请检查本机存储",Toast.LENGTH_SHORT).show() }
            }
        }
    }

    suspend fun refresh(archive: String, key: ShelfKey?, page: Int = 0): Boolean = withContext(Dispatchers.IO) {
        val active = ReadingLibrary.access.value
        if (active.archive != archive || !active.passages) return@withContext false
        val params = mutableMapOf("size" to "60","page" to page.toString(), "includeRemoved" to "true")
        if (key != null) {
            require(archive == key.archive)
            params["platform"] = key.identity.platform
            params["platformId"] = key.identity.contentId
        }
        val data = NasReadingTransport.get(NasSettings.current(),"passages",params,archive)
        check(data["archiveId"].asString == archive && active == ReadingLibrary.access.value)
        var changed = false
        data.getAsJsonArray("items").forEach {
            val p = Passage.parse(archive,it.asJsonObject)
            check(key == null || p.key == key)
            if (store.save(p,false)) changed = true
        }
        if (changed) _changes.update { it+1 }
        data["total"].asInt > (page+1)*60
    }

    suspend fun flush(manual: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val active = ReadingLibrary.access.value
        if (!active.passages || !::app.isInitialized) return@withContext false
        sync.withLock {
            val cfg = NasSettings.current()
            val rows = store.rows(active.archive,pending=true,size=9)
            for (p in rows.take(8)) {
                if (active != ReadingLibrary.access.value || (!manual && !ReadingLibrary.canSendNow())) return@withLock false
                val res = NasReadingTransport.put(cfg,"passages",p.payload(),active.archive)
                val saved = Passage.parse(active.archive,res.getAsJsonObject("item"))
                check(res["archiveId"].asString == active.archive && saved.key == p.key && saved.slot == p.slot)
                if (store.acknowledge(p,saved) && saved!=p) _changes.update { it+1 }
            }
            rows.size>8
        }
    }
}
