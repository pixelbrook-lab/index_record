package com.melonhu.indexrecord.nas

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class NasOutboxStatus(
    val pendingRecords: Long = 0,
    val pendingSnapshots: Long = 0,
    val lastReconciledAt: Long = 0,
    val countsReliable: Boolean = false,
    val nextRetryAt: Long = 0,
    val lastIssue: String? = null,
    val oldestWaitingAt: Long = 0
)

/**
 * A row is a pointer into ObjectBox, never a second copy of the user's posts.
 * Replacing a pointer advances seq. An ACK for an older version can only remove
 * the seq that was actually sent, including when the record ID has not changed.
 *
 * Accepted keys are journaled before dropping pointers. A restart between those
 * commits replays the ACK then discards the pointer without another upload.
 */
internal class NasOutbox(private val file: File) : AutoCloseable {
    data class Ticket(val seq: Long, val kind: Int, val rowId: Long, val fresh: Boolean)

    companion object {
        const val RECORD = 1
        const val SNAPSHOT = 2
        const val CHECKPOINT_SIZE = 8192L
        const val FULL_INTERVAL_MS = 24L * 60 * 60 * 1000
    }

    private var opened: SQLiteConnection? = null
    val exists get() = file.isFile

    private val db: SQLiteConnection
        get() {
            opened?.let { return it }
            file.parentFile?.mkdirs()
            val connection = BundledSQLiteDriver().open(file.path)
            try {
                connection.exec("PRAGMA journal_mode=WAL")
                connection.exec("PRAGMA synchronous=FULL")
                connection.exec("PRAGMA busy_timeout=5000")
                connection.exec("""CREATE TABLE IF NOT EXISTS pending(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    kind INTEGER NOT NULL, row_id INTEGER NOT NULL, fresh INTEGER NOT NULL,
                    UNIQUE(kind,row_id))""")
                connection.exec("CREATE INDEX IF NOT EXISTS dispatch ON pending(kind,seq)")
                val hasTimestamp = connection.prepare("SELECT 1 FROM pragma_table_info('pending') WHERE name='queued_at'").use { it.step() }
                if (!hasTimestamp) {
                    // Old entries have no known enqueue time. Keep zero and avoid inventing a date.
                    connection.exec("ALTER TABLE pending ADD COLUMN queued_at INTEGER NOT NULL DEFAULT 0")
                }
                connection.exec("CREATE INDEX IF NOT EXISTS queue_age ON pending(queued_at)")
                connection.exec("""CREATE TABLE IF NOT EXISTS acknowledged(
                    kind INTEGER NOT NULL, k TEXT NOT NULL, captured INTEGER NOT NULL,
                    signature TEXT, ack_time INTEGER NOT NULL, PRIMARY KEY(kind,k)) WITHOUT ROWID""")
                connection.exec("CREATE TABLE IF NOT EXISTS marks(k TEXT PRIMARY KEY,v INTEGER NOT NULL)")
                opened = connection
                return connection
            } catch (e: Throwable) {
                connection.close()
                throw e
            }
        }

    private fun SQLiteConnection.exec(sql: String) = prepare(sql).use { it.step() }

    private inline fun <T> transaction(block: () -> T): T {
        db.exec("BEGIN IMMEDIATE")
        try {
            val result = block()
            db.exec("COMMIT")
            return result
        } catch (error: Throwable) {
            runCatching { db.exec("ROLLBACK") }
            throw error
        }
    }

    private fun scalar(sql: String): Long = db.prepare(sql).use { if (it.step()) it.getLong(0) else 0L }

    private fun mark(k: String, value: Long) {
        db.prepare("INSERT OR REPLACE INTO marks(k,v) VALUES(?,?)").use {
            it.bindText(1, k)
            it.bindLong(2, value)
            it.step()
        }
    }

    @Synchronized
    fun highWater(kind: Int): Long = scalar("SELECT v FROM marks WHERE k='seen_$kind'")

    @Synchronized
    fun latestSeq(): Long = scalar("SELECT coalesce(max(seq),0) FROM pending")

    @Synchronized
    fun lastReconciledAt(): Long = scalar("SELECT v FROM marks WHERE k='reconciled'")

    @Synchronized
    fun markForReconciliation() = mark("reconciled", 0)

    @Synchronized
    fun markReconciled(time: Long, hasCheckpoint: Boolean) {
        transaction {
            mark("reconciled", time)
            if (hasCheckpoint) mark("checkpoint", 1)
        }
    }

    @Synchronized
    fun reconciliationDue(now: Long): Boolean {
        val last = lastReconciledAt()
        return last <= 0 || now < last || now - last >= FULL_INTERVAL_MS
    }

    @Synchronized
    fun status(): NasOutboxStatus = db.prepare(
        """SELECT (SELECT count(*) FROM pending WHERE kind=$RECORD),
                  (SELECT count(*) FROM pending WHERE kind=$SNAPSHOT),
                  coalesce((SELECT v FROM marks WHERE k='reconciled'),0),
                  coalesce((SELECT v FROM marks WHERE k='retry_at'),0),
                  coalesce((SELECT queued_at FROM pending ORDER BY queued_at LIMIT 1),0)"""
    ).use { stmt ->
        check(stmt.step())
        val last = stmt.getLong(2)
        NasOutboxStatus(
            pendingRecords = stmt.getLong(0),
            pendingSnapshots = stmt.getLong(1),
            lastReconciledAt = last,
            countsReliable = last > 0L,
            nextRetryAt = stmt.getLong(3),
            oldestWaitingAt = stmt.getLong(4)
        )
    }

    @Synchronized
    fun retryAt(time: Long) = mark("retry_at", time)

    @Synchronized
    fun nextRetryAt(): Long = scalar("SELECT v FROM marks WHERE k='retry_at'")

    /** Called after ObjectBox committed, even while offline or waiting for charge. */
    @Synchronized
    fun enqueue(records: LongArray, snapshots: LongArray) {
        if (records.isEmpty() && snapshots.isEmpty()) return
        transaction {
            insert(RECORD, records, fresh = true)
            insert(SNAPSHOT, snapshots, fresh = true)
            if (records.any { it <= 0L } || snapshots.any { it <= 0L }) markForReconciliation()
        }
    }

    private fun insert(kind: Int, ids: LongArray, fresh: Boolean) {
        if (ids.isEmpty()) return
        val conflict = if (fresh) "REPLACE" else "IGNORE"
        val now = System.currentTimeMillis()
        db.prepare("INSERT OR $conflict INTO pending(kind,row_id,fresh,queued_at) VALUES(?,?,?,?)").use { stmt ->
            for (id in ids) {
                if (id <= 0L) continue
                stmt.bindInt(1, kind)
                stmt.bindLong(2, id)
                stmt.bindInt(3, if (fresh) 1 else 0)
                stmt.bindLong(4, now)
                stmt.step()
                stmt.reset()
            }
        }
    }

    /** Store a scan checkpoint together with every undelivered row it covers. */
    @Synchronized
    fun discover(kind: Int, ids: LongArray, through: Long) {
        transaction {
            insert(kind, ids, fresh = false)
            mark("seen_$kind", through)
        }
    }

    @Synchronized
    fun discoverEdits(ids: LongArray) {
        if (ids.isNotEmpty()) transaction { insert(RECORD, ids, fresh = false) }
    }

    @Synchronized
    fun page(kind: Int, after: Long, through: Long, limit: Int): List<Ticket> = db.prepare(
        "SELECT seq,row_id,fresh FROM pending WHERE kind=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?"
    ).use { stmt ->
        stmt.bindInt(1, kind)
        stmt.bindLong(2, after)
        stmt.bindLong(3, through)
        stmt.bindInt(4, limit)
        buildList {
            while (stmt.step()) add(Ticket(stmt.getLong(0), kind, stmt.getLong(1), stmt.getInt(2) != 0))
        }
    }

    @Synchronized
    fun retire(tickets: List<Ticket>) {
        if (tickets.isEmpty()) return
        transaction {
            db.prepare("DELETE FROM pending WHERE seq=?").use { stmt ->
                for (ticket in tickets) {
                    stmt.bindLong(1, ticket.seq)
                    stmt.step()
                    stmt.reset()
                }
            }
        }
    }

    @Synchronized
    fun journal(
        records: Collection<String>, snapshots: Collection<String>,
        captureTimes: Map<String, Long>, signatures: Map<String, String>, now: Long
    ) {
        transaction {
            db.prepare("INSERT OR REPLACE INTO acknowledged VALUES(?,?,?,?,?)").use { stmt ->
                fun put(kind: Int, key: String, captured: Long, signature: String?) {
                    stmt.bindInt(1, kind)
                    stmt.bindText(2, key)
                    stmt.bindLong(3, captured)
                    if (signature != null) stmt.bindText(4, signature) else stmt.bindNull(4)
                    stmt.bindLong(5, now)
                    stmt.step()
                    stmt.reset()
                }
                for (key in records) put(RECORD, key, captureTimes[key]?.takeIf { it > 0 } ?: now, signatures[key])
                for (key in snapshots) put(SNAPSHOT, key, 0, null)
            }
        }
    }

    /** Called under the ledger lock, before publishing the newly parsed checkpoint. */
    @Synchronized
    fun replayUnpublished(base: NasSyncCursorState): NasSyncCursorState {
        if (!exists) return base
        return db.prepare("SELECT kind,k,captured,signature,ack_time FROM acknowledged").use { stmt ->
            if (!stmt.step()) return base
            val records = if (base.ackedRecords is ConcurrentHashMap) base.ackedRecords
                else ConcurrentHashMap(base.ackedRecords)
            val signatures = if (base.ackedRecordSignatures is ConcurrentHashMap) base.ackedRecordSignatures
                else ConcurrentHashMap(base.ackedRecordSignatures)
            val snapshots = if (base.ackedSnapshotKeys is ConcurrentHashMap.KeySetView<String, *>) {
                base.ackedSnapshotKeys
            } else ConcurrentHashMap.newKeySet<String>().apply { addAll(base.ackedSnapshotKeys) }
            var latestCapture = base.lastAckedCaptureTime
            var syncTime = base.lastSyncAt
            do {
                val key = stmt.getText(1)
                syncTime = maxOf(syncTime, stmt.getLong(4))
                if (stmt.getInt(0) == RECORD) {
                    val captured = stmt.getLong(2)
                    latestCapture = maxOf(latestCapture, captured)
                    records[key] = captured
                    if (stmt.isNull(3)) signatures.remove(key) else signatures[key] = stmt.getText(3)
                } else {
                    snapshots.add(key)
                }
            } while (stmt.step())
            base.copy(lastSyncAt = syncTime, lastAckedCaptureTime = latestCapture, ackedRecords = records,
                ackedRecordSignatures = signatures, ackedSnapshotKeys = snapshots)
        }
    }

    @Synchronized
    fun journalSize(): Long = if (exists) scalar("SELECT count(*) FROM acknowledged") else 0L

    @Synchronized
    fun hasCheckpoint(): Boolean = exists && scalar("SELECT v FROM marks WHERE k='checkpoint'") != 0L

    @Synchronized
    fun committedCheckpoint() {
        if (exists) transaction {
            db.exec("DELETE FROM acknowledged")
            mark("checkpoint", 1)
        }
    }

    @Synchronized
    fun reset() {
        if (!exists) return
        transaction {
            db.exec("DELETE FROM acknowledged")
            db.exec("DELETE FROM pending")
            db.exec("DELETE FROM marks")
        }
    }

    @Synchronized
    override fun close() {
        opened?.close()
        opened = null
    }
}
