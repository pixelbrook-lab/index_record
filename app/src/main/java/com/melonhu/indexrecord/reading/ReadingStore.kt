package com.melonhu.indexrecord.reading

import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.decodeSnapshotRecord
import com.melonhu.indexrecord.data.model.encodeSnapshotRecord
import com.melonhu.indexrecord.data.model.identity
import java.io.File

internal data class PinSummary(
    val key: ShelfKey, val title: String, val keptAt: Long, val withImages: Boolean,
    val expected: Int, val saved: Int
)

internal data class OfflineRecord(
    val summary: PinSummary, val record: UniversalRecord, val urls: List<String>, val topic: String?
)

/** Private mobile library only. A server detail copied here must never become a capture or
 * a pending upload. Keep the payload separate from the columns read for the list and pruning. */
internal class ReadingStore(file: File) : AutoCloseable {
    private val db = BundledSQLiteDriver().open(file.also { it.parentFile?.mkdirs() }.path)

    init {
        try {
            sql("PRAGMA busy_timeout=5000")
            sql("PRAGMA journal_mode=WAL")
            sql("PRAGMA synchronous=FULL")
            sql("""CREATE TABLE IF NOT EXISTS progress(
                archive TEXT, platform TEXT, topic TEXT, platform_id TEXT NOT NULL, floor INTEGER,
                opened INTEGER NOT NULL, seen INTEGER NOT NULL, title TEXT NOT NULL, dirty INTEGER NOT NULL,
                PRIMARY KEY(archive,platform,topic)) WITHOUT ROWID""")
            sql("CREATE INDEX IF NOT EXISTS recent ON progress(archive,opened DESC)")
            sql("CREATE INDEX IF NOT EXISTS unsent ON progress(archive,dirty,opened DESC)")
            sql("""CREATE TABLE IF NOT EXISTS pins(
                archive TEXT, platform TEXT, identity TEXT, title TEXT NOT NULL, kept INTEGER NOT NULL,
                images INTEGER NOT NULL, expected INTEGER NOT NULL, saved INTEGER NOT NULL,
                record_json TEXT NOT NULL, urls TEXT NOT NULL, topic TEXT,
                PRIMARY KEY(archive,platform,identity)) WITHOUT ROWID""")
            sql("CREATE INDEX IF NOT EXISTS offline ON pins(archive,kept DESC)")
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    private fun sql(sql: String) = db.prepare(sql).use { it.step() }

    private fun SQLiteStatement.bindKey(key: ShelfKey) {
        bindText(1, key.archive)
        bindText(2, key.identity.platform)
        bindText(3, key.identity.contentId)
    }

    private fun SQLiteStatement.key() = ShelfKey(getText(0), RecordIdentity(getText(1), getText(2)))

    private fun SQLiteStatement.mark() = ReadingMark(key(), getText(3),
        if (isNull(4)) null else getLong(4), getLong(5), getLong(6), getText(7), getInt(8) != 0)

    @Synchronized
    fun progress(key: ShelfKey): ReadingMark? =
        db.prepare("SELECT * FROM progress WHERE archive=? AND platform=? AND topic=?").use {
            it.bindKey(key)
            if (it.step()) it.mark() else null
        }

    @Synchronized
    fun recent(archive: String, dirtyOnly: Boolean = false, limit: Int = 100): List<ReadingMark> {
        val filter = if (dirtyOnly) " AND dirty=1" else ""
        return db.prepare("SELECT * FROM progress WHERE archive=?$filter ORDER BY opened DESC LIMIT ?").use {
            it.bindText(1, archive)
            it.bindInt(2, limit)
            buildList { while (it.step()) add(it.mark()) }
        }
    }

    @Synchronized
    fun merge(next: ReadingMark, local: Boolean = false, acknowledged: ReadingMark? = null): Boolean {
        val old = progress(next.key)
        val mark = mergeReadingMark(old, next, local, acknowledged)
        if (mark == old) return false
        db.prepare("INSERT OR REPLACE INTO progress VALUES(?,?,?,?,?,?,?,?,?)").use {
            it.bindKey(mark.key)
            it.bindText(4, mark.platformId)
            if (mark.floor == null) it.bindNull(5) else it.bindLong(5, mark.floor)
            it.bindLong(6, mark.openedAt)
            it.bindLong(7, mark.seenThrough)
            it.bindText(8, mark.title)
            it.bindInt(9, if (mark.dirty) 1 else 0)
            it.step()
        }
        return true
    }

    @Synchronized
    fun pin(item: OfflineRecord) {
        val info = item.summary
        require(info.key.identity == item.record.identity)
        require(info.expected == item.urls.size && info.saved in 0..info.expected)
        val payload = encodeSnapshotRecord(item.record)
        val images = JsonArray().apply { item.urls.forEach { add(it) } }.toString()
        db.prepare("INSERT OR REPLACE INTO pins VALUES(?,?,?,?,?,?,?,?,?,?,?)").use {
            it.bindKey(info.key)
            it.bindText(4, info.title)
            it.bindLong(5, info.keptAt)
            it.bindInt(6, if (info.withImages) 1 else 0)
            it.bindInt(7, info.expected)
            it.bindInt(8, info.saved)
            it.bindText(9, payload)
            it.bindText(10, images)
            if (item.topic == null) it.bindNull(11) else it.bindText(11, item.topic)
            it.step()
        }
    }

    @Synchronized
    fun updateSaved(key: ShelfKey, count: Int) {
        db.prepare("UPDATE pins SET saved=?4 WHERE archive=?1 AND platform=?2 AND identity=?3").use {
            it.bindKey(key)
            it.bindInt(4, count)
            it.step()
        }
    }

    @Synchronized
    fun unpin(key: ShelfKey) {
        db.prepare("DELETE FROM pins WHERE archive=? AND platform=? AND identity=?").use {
            it.bindKey(key)
            it.step()
        }
    }

    private val summaryColumns = "archive,platform,identity,title,kept,images,expected,saved"

    private fun SQLiteStatement.summary() = PinSummary(
        key(), getText(3), getLong(4), getInt(5) != 0, getInt(6), getInt(7)
    )

    @Synchronized
    fun summary(key: ShelfKey): PinSummary? =
        db.prepare("SELECT $summaryColumns FROM pins WHERE archive=? AND platform=? AND identity=?").use {
            it.bindKey(key)
            if (it.step()) it.summary() else null
        }

    @Synchronized
    fun offline(key: ShelfKey): OfflineRecord? =
        db.prepare("SELECT * FROM pins WHERE archive=? AND platform=? AND identity=?").use {
            it.bindKey(key)
            if (!it.step()) return null
            val record = decodeSnapshotRecord(it.getText(8))
            check(record.identity == key.identity)
            OfflineRecord(it.summary(), record, JsonParser.parseString(it.getText(9)).asJsonArray.map { url ->
                url.asString
            }, if (it.isNull(10)) null else it.getText(10))
        }

    @Synchronized
    fun pins(archive: String): List<PinSummary> =
        db.prepare("SELECT $summaryColumns FROM pins WHERE archive=? ORDER BY kept DESC").use {
            it.bindText(1, archive)
            buildList { while (it.step()) add(it.summary()) }
        }

    /** Protect all pinned identities, even if the NAS binding has changed. Never expose the
     * corresponding private copy through the new archive's shelf. */
    @Synchronized
    fun protectedIds(): Set<RecordIdentity> =
        db.prepare("SELECT platform,identity FROM pins").use {
            buildSet { while (it.step()) add(RecordIdentity(it.getText(0), it.getText(1))) }
        }

    /** No NAS request while holding the lock. Recheck after verification and through the
     * ObjectBox transaction so a pin made during the remote comparison wins. */
    @Synchronized
    fun <T> whileUnpinned(candidates: Set<RecordIdentity>, delete: () -> T): T {
        check(protectedIds().none { it in candidates }) { "有新保留的离线记录，本次清理已暂停" }
        return delete()
    }

    @Synchronized
    override fun close() = db.close()
}
