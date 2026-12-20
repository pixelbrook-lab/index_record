package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.Property
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal data class NasArchiveDiff(
    val target: NasArchiveIdentity,
    val validRecords: Long,
    val validSnapshots: Long,
    val missingRecords: Long,
    val changedRecords: Long,
    val missingSnapshots: Long,
    val conflictingSnapshots: Long,
    val absentPreviouslyAcked: Long
) {
    val hasWork get() = missingRecords + changedRecords + missingSnapshots + conflictingSnapshots > 0
    val demonstratesContinuity get() = validRecords + validSnapshots > 0 &&
        absentPreviouslyAcked == 0L && conflictingSnapshots == 0L
}

internal data class NasArchivePlan(val diff: NasArchiveDiff, val confirmed: NasSyncCursorState)

/** Compare the phone's current data with a particular authenticated archive. Send only keys.
 * Do not change the active cursor on a timeout, cancellation, malformed response or mismatched target.
 */
internal object NasArchiveAudit {
    private data class Item(
        val record: Pair<String, String>?,
        val key: String,
        val digest: String,
        val signature: String?,
        val captureTime: Long
    )

    suspend fun compare(
        store: BoxStore, before: NasSyncCursorState, target: NasArchiveIdentity, batchSize: Int,
        progress: (Long, Long) -> Unit = { _, _ -> },
        read: suspend (List<Pair<String, String>>, List<String>) -> List<String?>
    ): NasArchivePlan {
        require(!target.legacy && batchSize in 1..1000)
        val rows = store.boxFor(UniversalRecord::class.java)
        val history = store.boxFor(RecordSnapshot::class.java)
        val total = rows.count() + history.count()
        val times = HashMap<String, Long>()
        val signatures = HashMap<String, String>()
        val keys = HashSet<String>()
        var missingRows = 0L
        var differentRows = 0L
        var missingHistory = 0L
        var conflicts = 0L
        var absentAck = 0L
        var processed = 0L
        var lastCapture = 0L
        val batch = ArrayList<Item>(batchSize)
        suspend fun flush() {
            if (batch.isEmpty()) return
            currentCoroutineContext().ensureActive()
            val ids = batch.mapNotNull { it.record }
            val snaps = batch.filter { it.record == null }.map { it.key }
            val actual = if (ids.isNotEmpty() && target.records == 0L ||
                snaps.isNotEmpty() && target.snapshots == 0L) List(batch.size) { null }
            else read(ids, snaps)
            if (actual.size != batch.size || actual.any { s ->
                    s != null && (s.length != 64 || s.any { it !in '0'..'9' && it !in 'a'..'f' })
                }) throw IOException("资料库返回的核对结果不完整")
            for ((index, item) in batch.withIndex()) {
                val observed = actual[index]
                val isSnapshot = item.record == null
                if (observed == null) {
                    if (isSnapshot) missingHistory++ else missingRows++
                    if (if (isSnapshot) item.key in before.ackedSnapshotKeys else item.key in before.ackedRecords) absentAck++
                } else if (observed != item.digest) {
                    if (isSnapshot) conflicts++ else differentRows++
                } else if (isSnapshot) {
                    keys.add(item.key)
                } else {
                    // A local metadata edit may leave the old v1 body digest unchanged.
                    val previous = before.ackedRecordSignatures[item.key]
                    if (previous != null && previous != item.signature) {
                        differentRows++
                    } else {
                        times[item.key] = item.captureTime.coerceAtLeast(1)
                        signatures[item.key] = requireNotNull(item.signature)
                        lastCapture = maxOf(lastCapture, item.captureTime)
                    }
                }
            }
            processed += batch.size
            batch.clear()
            progress(processed, total)
        }
        progress(0, total)
        // Release bodies before a network wait. Each network batch contains compact descriptors.
        pages(rows, UniversalRecord_.id, { it.id }) { record ->
            val key = NasSyncCursorState.recordKey(record.platform, record.platformId)
            batch.add(Item(record.platform to record.platformId, key, NasArchiveIntegrity.recordDigest(record),
                NasSyncCursorState.computeRecordSignature(record), record.captureTime))
            if (batch.size >= batchSize) flush()
        }
        flush()
        pages(history, RecordSnapshot_.id, { it.id }) { snap ->
            batch.add(Item(null, snap.key, NasArchiveIntegrity.snapshotDigest(snap), null, snap.captureTime))
            if (batch.size >= batchSize) flush()
        }
        flush()
        currentCoroutineContext().ensureActive()
        val diff = NasArchiveDiff(target, times.size.toLong(), keys.size.toLong(),
            missingRows, differentRows, missingHistory, conflicts, absentAck)
        return NasArchivePlan(diff, NasSyncCursorState(
            lastSyncAt = if (times.isEmpty() && keys.isEmpty()) 0 else System.currentTimeMillis(),
            lastAckedCaptureTime = lastCapture, ackedRecords = times, ackedSnapshotKeys = keys,
            ackedRecordSignatures = signatures
        ))
    }

    private suspend fun <T> pages(box: Box<T>, id: Property<T>, key: (T) -> Long, consume: suspend (T) -> Unit) {
        val query = box.query().greater(id, 0L).order(id).build()
        try {
            var last = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                query.setParameter(id, last)
                val page = query.find(0L, 64L)
                if (page.isEmpty()) return
                last = key(page.last())
                for (row in page) consume(row)
            }
        } finally {
            query.close()
        }
    }
}
