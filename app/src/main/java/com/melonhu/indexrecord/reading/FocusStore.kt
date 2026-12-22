package com.melonhu.indexrecord.reading

import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.melonhu.indexrecord.data.model.RecordIdentity
import java.io.File

/** Only deliberate opens belong here. The capture history and last-position bookmark
 * each have different clocks. Never reconstruct visits from either of them. */
internal class FocusStore(file: File) : AutoCloseable {
    private val db = BundledSQLiteDriver().open(file.also { it.parentFile?.mkdirs() }.path)
    private fun sql(text: String) = db.prepare(text).use { it.step() }

    init {
        try {
            sql("PRAGMA busy_timeout=5000")
            sql("PRAGMA journal_mode=WAL")
            sql("PRAGMA synchronous=FULL")
            sql("""CREATE TABLE IF NOT EXISTS visits(
                event TEXT PRIMARY KEY, archive TEXT, platform TEXT, topic TEXT, target TEXT,
                opened INTEGER NOT NULL, source TEXT, title TEXT, dirty INTEGER NOT NULL
            ) WITHOUT ROWID""")
            sql("CREATE INDEX IF NOT EXISTS visit_recent ON visits(archive,opened)")
            sql("CREATE INDEX IF NOT EXISTS visit_target ON visits(archive,platform,topic,target,opened)")
            sql("CREATE INDEX IF NOT EXISTS visit_outbox ON visits(archive,dirty,opened)")
            sql("""CREATE TABLE IF NOT EXISTS topics(
                archive TEXT, platform TEXT, topic TEXT, target TEXT, title TEXT, state TEXT,
                changed INTEGER, opened INTEGER, sessions INTEGER, days INTEGER,
                arrivals INTEGER, late INTEGER, stored INTEGER, dirty INTEGER, baseline INTEGER,
                PRIMARY KEY (archive,platform,topic)
            ) WITHOUT ROWID""")
            sql("CREATE INDEX IF NOT EXISTS focus_outbox ON topics(archive,dirty,changed)")
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    private fun SQLiteStatement.bindKey(key: ShelfKey, start: Int = 1) {
        bindText(start, key.archive)
        bindText(start + 1, key.identity.platform)
        bindText(start + 2, key.identity.contentId)
    }

    private fun SQLiteStatement.key(offset: Int = 0) =
        ShelfKey(getText(offset), RecordIdentity(getText(offset + 1), getText(offset + 2)))

    private fun SQLiteStatement.topic() = FocusTopic(
        TopicRef(key(), getText(3), getText(4)), FocusState.of(getText(5)), getLong(6),
        getLong(7), getInt(8), getInt(9), getInt(10), getInt(11),
        getInt(12) == 1, getInt(13) == 1, if (isNull(14)) null else getLong(14)
    )

    /** Atomic insert by event id survives process death after accepting an offline host delivery. */
    @Synchronized fun note(visit: Visit, send: Boolean): Boolean {
        db.prepare("INSERT OR IGNORE INTO visits VALUES(?,?,?,?,?,?,?,?,?)").use {
            it.bindText(1, visit.id)
            it.bindKey(visit.ref.key, 2)
            it.bindText(5, visit.ref.platformId)
            it.bindLong(6, visit.openedAt)
            it.bindText(7, visit.source)
            it.bindText(8, visit.ref.title)
            it.bindInt(9, if (send && visit.ref.key.archive != DEVICE_SHELF) 1 else 0)
            it.step()
        }
        return db.prepare("SELECT changes()").use { it.step() && it.getInt(0) == 1 }
    }

    @Synchronized fun pendingVisits(archive: String): List<Visit> =
        db.prepare("SELECT * FROM visits WHERE archive=? AND dirty=1 ORDER BY opened,event LIMIT 100").use {
            it.bindText(1, archive)
            buildList {
                while (it.step()) add(Visit(TopicRef(it.key(1), it.getText(4), it.getText(7)),
                    it.getLong(5), it.getText(0), it.getText(6)))
            }
        }

    @Synchronized fun acknowledge(archive: String, ids: List<String>) {
        if (ids.isEmpty()) return
        require(ids.size <= 100)
        val args = ids.joinToString(",") { "?" }
        db.prepare("UPDATE visits SET dirty=0 WHERE archive=? AND event IN ($args)").use {
            it.bindText(1, archive)
            ids.forEachIndexed { i, id -> it.bindText(i + 2, id) }
            it.step()
        }
    }

    @Synchronized fun keepLocal(visit: Visit) {
        db.prepare("UPDATE visits SET dirty=2 WHERE archive=? AND event=? AND dirty=1").use {
            it.bindText(1, visit.ref.key.archive)
            it.bindText(2, visit.id)
            it.step()
        }
    }

    @Synchronized fun opened(key: ShelfKey, since: Long, pendingOnly: Boolean = false): Set<RecordIdentity> {
        val dirty = if (pendingOnly) " AND dirty=1" else ""
        return db.prepare("""SELECT DISTINCT target FROM visits WHERE archive=? AND platform=?
            AND topic=? AND opened>=?$dirty""").use { row ->
            row.bindKey(key)
            row.bindLong(4, since)
            buildSet { while (row.step()) add(RecordIdentity.of(key.identity.platform, row.getText(0))) }
        }
    }

    @Synchronized fun topic(key: ShelfKey): FocusTopic? =
        db.prepare("SELECT * FROM topics WHERE archive=? AND platform=? AND topic=?").use {
            it.bindKey(key)
            if (it.step()) it.topic() else null
        }

    private fun store(row: FocusTopic) {
        db.prepare("INSERT OR REPLACE INTO topics VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use {
            it.bindKey(row.ref.key)
            it.bindText(4, row.ref.platformId)
            it.bindText(5, row.ref.title)
            it.bindText(6, row.state.wire)
            it.bindLong(7, row.changedAt)
            it.bindLong(8, row.lastOpened)
            it.bindInt(9, row.sessions)
            it.bindInt(10, row.days)
            it.bindInt(11, row.newCount)
            it.bindInt(12, row.lateCount)
            it.bindInt(13, if (row.stored) 1 else 0)
            it.bindInt(14, if (row.dirty) 1 else 0)
            if (row.baseline == null) it.bindNull(15) else it.bindLong(15, row.baseline)
            it.step()
        }
    }

    @Synchronized fun select(
        ref: TopicRef, state: FocusState, at: Long, baseline: Long?, send: Boolean
    ): FocusTopic {
        val old = topic(ref.key)
        if (old?.state == state) return old
        val row = (old ?: FocusTopic(ref)).copy(
            ref = if (ref.title.isBlank() && old != null) ref.copy(title = old.ref.title) else ref,
            state = state, changedAt = maxOf(at, (old?.changedAt ?: 0L) + 1),
            newCount = 0, lateCount = 0, dirty = send && ref.key.archive != DEVICE_SHELF,
            baseline = baseline.takeIf { state == FocusState.FOLLOWED }
        )
        store(row)
        return row
    }

    /** Do not let a delayed list response or an ACK for a previous tap consume the new edit. */
    @Synchronized fun merge(incoming: FocusTopic, ack: FocusTopic? = null): Boolean {
        val old = topic(incoming.ref.key)
        if (ack != null && (ack.ref.key != incoming.ref.key || old?.changedAt != ack.changedAt)) return false
        if (old != null && old.dirty && ack == null) return false
        if (old != null && ack == null && old.changedAt > incoming.changedAt) return false
        val ref = if (old != null && incoming.ref.title.isBlank())
            incoming.ref.copy(title = old.ref.title) else incoming.ref
        val row = incoming.copy(
            ref = ref, dirty = false,
            baseline = old?.baseline?.takeIf { old.state == incoming.state && old.changedAt == incoming.changedAt }
        )
        if (old == row) return false
        store(row)
        return true
    }

    @Synchronized fun pendingTopics(archive: String): List<FocusTopic> =
        db.prepare("SELECT * FROM topics WHERE archive=? AND dirty=1 ORDER BY changed LIMIT 25").use {
            it.bindText(1, archive)
            buildList { while (it.step()) add(it.topic()) }
        }

    /** Group adjacent opens within 30 minutes. Count dates of session starts in Beijing time.
     * Every event retains its item id so skipping to a later floor cannot mark earlier ones read. */
    @Synchronized fun list(archive: String, section: FocusSection, now: Long): List<FocusTopic> {
        val start = now - VISIT_WINDOW_MS
        val rows = LinkedHashMap<ShelfKey, FocusTopic>()
        db.prepare("SELECT * FROM topics WHERE archive=? AND (state!='default' OR opened>=?)").use {
            it.bindText(1, archive)
            it.bindLong(2, start)
            while (it.step()) {
                val t = it.topic()
                rows[t.ref.key] = t
            }
        }
        db.prepare("""WITH recent AS (
            SELECT platform,topic,target,title,opened,
            lag(opened) OVER (PARTITION BY platform,topic ORDER BY opened,event) AS prior,
            row_number() OVER (PARTITION BY platform,topic ORDER BY opened DESC,event DESC) AS last
            FROM visits WHERE archive=? AND opened BETWEEN ? AND ?
        ), events AS (
            SELECT *,CASE WHEN prior IS NULL OR opened-prior >= $VISIT_BREAK_MS THEN 1 ELSE 0 END AS first
            FROM recent
        ) SELECT platform,topic,max(case when last=1 then target end),
            max(case when last=1 then title end),max(opened),sum(first),
            count(distinct case when first then (opened+28800000)/86400000 end)
            FROM events GROUP BY platform,topic""").use {
            it.bindText(1, archive)
            it.bindLong(2, start)
            it.bindLong(3, now)
            while (it.step()) {
                val key = ShelfKey(archive, RecordIdentity(it.getText(0), it.getText(1)))
                val ref = TopicRef(key, it.getText(2), it.getText(3))
                val old = rows[key] ?: FocusTopic(ref)
                // Remote aggregates include our acknowledged visits. Adding them would double-count.
                val fresh = old.lastOpened >= start
                rows[key] = old.copy(
                    ref = if (ref.title.isNotBlank() && old.ref.title.isBlank()) old.ref.copy(title = ref.title) else old.ref,
                    lastOpened = maxOf(it.getLong(4), old.lastOpened),
                    sessions = maxOf(it.getInt(5), if (fresh) old.sessions else 0),
                    days = maxOf(it.getInt(6), if (fresh) old.days else 0)
                )
            }
        }
        return rows.values.filter {
            when (section) {
                FocusSection.FOLLOWED -> it.state == FocusState.FOLLOWED
                FocusSection.MUTED -> it.state == FocusState.MUTED
                FocusSection.REPEATED -> it.candidate && it.lastOpened >= start
            }
        }.sortedWith(compareByDescending<FocusTopic> { it.newCount + it.lateCount > 0 }
            .thenByDescending { maxOf(it.lastOpened, it.changedAt) }.thenBy { it.ref.topicId })
    }

    @Synchronized fun clear() {
        sql("BEGIN IMMEDIATE")
        try {
            sql("DELETE FROM visits")
            sql("DELETE FROM topics")
            sql("COMMIT")
        } catch (error: Throwable) {
            sql("ROLLBACK")
            throw error
        }
    }

    @Synchronized override fun close() = db.close()
}
