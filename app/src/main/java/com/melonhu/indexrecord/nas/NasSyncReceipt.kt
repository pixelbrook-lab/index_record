package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import java.io.IOException

internal class NasPartialSyncException(message: String) : IOException(message)
internal class NasSyncPaused : IOException("同步条件或配置已改变，已保留进度")

/** Apply only explicit ACKs for this request. Never trust aggregate counts as an ACK. */
internal class NasSyncReceipt(private val store: NasSyncStateStore) {
    var recordsAcked = 0
        private set
    var snapshotsAcked = 0
        private set
    var recordsMissing = 0
        private set
    var snapshotsMissing = 0
        private set
    private var rejected = 0
    private var invalid = false
    private var unsaved = 0

    private fun confirmed(sent: List<String>, acked: List<String>, errors: List<Int>): Set<String> {
        rejected += errors.size
        if (errors.any { it !in sent.indices }) {
            invalid = true
            return emptySet()
        }
        val eligible = sent.toMutableSet()
        if (eligible.size != sent.size) {
            invalid = true
            return emptySet()
        }
        for (index in errors) eligible.remove(sent[index])
        val valid = acked.filterTo(HashSet()) { it in eligible }
        if (valid.size != acked.size) invalid = true
        return valid
    }

    fun accept(
        records: List<ExportRecord>, snapshots: List<ExportSnapshot>, response: NasPushResponse,
        flushInterval: Int = Int.MAX_VALUE
    ): NasSyncCursorState {
        val keys = records.map { NasSyncCursorState.recordKey(it.platform, it.platformId) }
        val accepted = confirmed(keys, response.ackedRecordKeys, response.recordsRejected)
        val snapKeys = confirmed(snapshots.map { it.key }, response.ackedSnapshotKeys, response.snapshotsRejected)
        recordsMissing += records.size - accepted.size
        snapshotsMissing += snapshots.size - snapKeys.size
        if (accepted.isEmpty() && snapKeys.isEmpty()) return store.load()
        val times = HashMap<String, Long>()
        val signatures = HashMap<String, String>()
        for ((i, record) in records.withIndex()) {
            val key = keys[i]
            if (key in accepted) {
                times[key] = record.captureTime
                signatures[key] = NasSyncCursorState.computeExportRecordSignature(record)
            }
        }
        unsaved += accepted.size + snapKeys.size
        val persist = unsaved >= flushInterval
        if (persist) unsaved = 0
        recordsAcked += accepted.size
        snapshotsAcked += snapKeys.size
        return store.recordAcked(accepted, snapKeys, times.values.maxOrNull() ?: 0L,
            persistNow = persist, recordCaptureTimes = times, recordSignatures = signatures)
    }

    fun requireComplete() {
        if (invalid || recordsMissing > 0 || snapshotsMissing > 0 || rejected > 0) {
            val reason = if (invalid) "回执异常" else if (rejected > 0) "NAS 拒收 $rejected 项" else "回执不完整"
            throw NasPartialSyncException("$reason，未确认 $recordsMissing 条记录、$snapshotsMissing 份快照，已保留在手机")
        }
    }
}
