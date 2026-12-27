package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.logic.toExportRecord
import com.melonhu.indexrecord.logic.toExportSnapshot
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.Property
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.Callable

/** Serialized by NasSyncManager.syncMutex. SQLite transactions never span network requests. */
internal class NasOutboxSync(
    private val store: BoxStore,
    private val ledger: NasSyncStateStore,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val queue = requireNotNull(ledger.outbox)
    private val records = store.boxFor(UniversalRecord::class.java)
    private val snapshots = store.boxFor(RecordSnapshot::class.java)

    private data class Item(
        val ticket: NasOutbox.Ticket,
        val record: ExportRecord? = null,
        val snapshot: ExportSnapshot? = null
    ) {
        fun size() = record?.let(NasSyncManager::estimateRecordBytes)
            ?: NasSyncManager.estimateSnapshotBytes(checkNotNull(snapshot))

        fun confirmed(cursor: NasSyncCursorState): Boolean {
            val r = record ?: return checkNotNull(snapshot).key in cursor.ackedSnapshotKeys
            return cursor.signatureOf(r.platform, r.platformId) == NasSyncCursorState.computeExportRecordSignature(r)
        }
    }

    /**
     * Commit events cover edits to old IDs, but may be interrupted between the
     * ObjectBox commit and queue publication. Sweep the two independent ID tails
     * on recovery. New snapshots remain discoverable even without a current row.
     */
    suspend fun discover(full: Boolean = false) {
        val cursor = ledger.load()
        check(!ledger.corruptProtected) { "同步账本损坏，无法确认待传项目" }
        val scanAll = full || queue.lastReconciledAt() == 0L
        if (scanAll) queue.markForReconciliation()
        scan(NasOutbox.RECORD, records, UniversalRecord_.id, { it.id }, scanAll) { cursor.needsSync(it) }
        scan(NasOutbox.SNAPSHOT, snapshots, RecordSnapshot_.id, { it.id }, scanAll, { tail ->
            // A process can stop after updating an existing record and appending its
            // snapshot, but before the observer sends the old record ID to the queue.
            // Recheck just the identities in that unacknowledged tail, not the full box.
            if (!scanAll && tail.isNotEmpty()) recoverEdits(tail, cursor)
        }) {
            it.key !in cursor.ackedSnapshotKeys
        }
        if (scanAll) queue.markReconciled(now(), ledger.hasCheckpointFile())
    }

    private fun recoverEdits(tail: List<RecordSnapshot>, cursor: NasSyncCursorState) {
        val identities = tail.mapTo(hashSetOf()) { RecordIdentity.of(it.platform, it.identityId) }
        val keys = identities.flatMap { it.storageIds() }.distinct().toTypedArray()
        if (keys.isEmpty()) return
        val query = records.query().`in`(UniversalRecord_.platformId, keys, StringOrder.CASE_SENSITIVE).build()
        val matches = try { query.find() } finally { query.close() }
        queue.discoverEdits(matches.filter { it.identity in identities && cursor.needsSync(it) }.map { it.id }.toLongArray())
    }

    // For an ordinary wakeup the checkpoint is normally the very last key.
    // Position on it directly instead of sorting the whole entity for an empty tail.
    // If the checkpoint was pruned, keep the range query for an exact lower bound.
    private fun <T : Any> tailPage(box: Box<T>, property: Property<T>, after: Long): List<T> {
        store.beginReadTx().use { tx ->
            tx.createCursor(box.entityClass).use { cursor ->
                if (after == 0L || cursor.seek(after)) {
                    val rows = ArrayList<T>(PAGE)
                    var row = if (after == 0L) cursor.first() else cursor.next()
                    while (row != null) {
                        rows.add(row)
                        if (rows.size == PAGE) break
                        row = cursor.next()
                    }
                    return rows
                }
            }
        }
        return box.query().greater(property, after).order(property).build().use {
            it.find(0L, PAGE.toLong())
        }
    }

    private suspend fun <T : Any> scan(
        kind: Int, box: Box<T>, property: Property<T>, id: (T) -> Long,
        full: Boolean, alsoCheck: (List<T>) -> Unit = {}, missing: (T) -> Boolean
    ) {
        var after = if (full) 0L else queue.highWater(kind)
        var checkpoint = if (full) -1L else after
        while (true) {
            currentCoroutineContext().ensureActive()
            val rows = tailPage(box, property, after)
            if (rows.isEmpty()) break
            val pending = rows.filter(missing)
            alsoCheck(pending)
            after = id(rows.last())
            if (pending.isNotEmpty()) {
                queue.discover(kind, pending.map(id).toLongArray(), after)
                checkpoint = after
            }
            if (rows.size < PAGE) break
        }
        if (checkpoint != after) queue.discover(kind, longArrayOf(), after)
    }

    private fun pending(tickets: List<NasOutbox.Ticket>): List<Item> {
        val cursor = ledger.load()
        val stale = ArrayList<NasOutbox.Ticket>()
        val result = store.callInReadTx(Callable {
            tickets.mapNotNull { task ->
                val item = if (task.kind == NasOutbox.RECORD) {
                    records.get(task.rowId)?.takeIf { record ->
                        // A v1 timestamp alone cannot cover an observed in-place edit.
                        (task.fresh && cursor.signatureOf(record.platform, record.platformId) == null) ||
                            cursor.needsSync(record)
                    }?.let { Item(task, record = it.toExportRecord()) }
                } else {
                    snapshots.get(task.rowId)?.takeUnless { it.key in cursor.ackedSnapshotKeys }
                        ?.let { Item(task, snapshot = it.toExportSnapshot()) }
                }
                if (item == null) stale.add(task)
                item
            }
        })
        queue.retire(stale)
        return result
    }

    suspend fun sync(
        forceFull: Boolean = false,
        progress: (String, NasSyncCursorState) -> Unit = { _, _ -> },
        push: suspend (List<ExportRecord>, List<ExportSnapshot>) -> NasPushResponse
    ): String {
        ledger.load()
        check(!ledger.corruptProtected) { "同步账本损坏，已暂停自动上传，请先恢复账本" }
        val receipt = NasSyncReceipt(ledger)
        var recordSeq = 0L
        var snapshotSeq = 0L

        suspend fun drain() {
            // Bounded window: a new burst cannot starve older snapshots or make this run infinite.
            val through = queue.latestSeq()
            while (true) {
                currentCoroutineContext().ensureActive()
                val rows = queue.page(NasOutbox.RECORD, recordSeq, through, PAGE / 2)
                val history = queue.page(NasOutbox.SNAPSHOT, snapshotSeq, through, PAGE - rows.size)
                if (rows.isEmpty() && history.isEmpty()) return
                recordSeq = rows.lastOrNull()?.seq ?: recordSeq
                snapshotSeq = history.lastOrNull()?.seq ?: snapshotSeq

                // Interleave before byte-based splitting so a large record batch no longer
                // leaves the whole snapshot queue dependent on a second request.
                val ordered = buildList {
                    for (i in 0 until maxOf(rows.size, history.size)) {
                        rows.getOrNull(i)?.let { add(it) }
                        history.getOrNull(i)?.let { add(it) }
                    }
                }
                val current = pending(ordered)
                for (part in NasSyncManager.chunkItemsByCountAndBytes(current, sizeOf = Item::size)) {
                    currentCoroutineContext().ensureActive()
                    val batch = part.mapNotNull { it.record }
                    val historyBatch = part.mapNotNull { it.snapshot }
                    val response = push(batch, historyBatch)
                    val updated = receipt.accept(batch, historyBatch, response)
                    queue.retire(part.filter { it.confirmed(updated) }.map { it.ticket })
                    if (queue.journalSize() >= NasOutbox.CHECKPOINT_SIZE) ledger.flush()
                    progress("已确认 ${receipt.recordsAcked} 条记录、${receipt.snapshotsAcked} 份快照", updated)
                }
            }
        }

        // Recover a missed tail before the first upload. If the process died after
        // publishing only the records, a failed first POST must not hide snapshots.
        val full = forceFull || queue.reconciliationDue(now())
        if (full) progress("核对本地记录和快照…", ledger.load())
        discover(full)
        drain()
        if (full) ledger.flush()
        receipt.requireComplete()
        return if (receipt.recordsAcked == 0 && receipt.snapshotsAcked == 0) "未发现待传记录或快照"
        else "已确认 ${receipt.recordsAcked} 条记录、${receipt.snapshotsAcked} 份快照"
    }

    private companion object {
        const val PAGE = 150
    }
}
