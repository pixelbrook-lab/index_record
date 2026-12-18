package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.RecordIdentity
import io.objectbox.BoxStore
import java.security.MessageDigest

/** These field names, order and UTF-8 byte lengths match archive_db.content_digests. */
internal object NasArchiveIntegrity {
    const val BATCH_LIMIT = 200

    private fun digest(vararg fields: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        for (value in fields) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            for (shift in 24 downTo 0 step 8) hash.update((bytes.size ushr shift).toByte())
            hash.update(bytes)
        }
        val hex = "0123456789abcdef"
        return buildString(64) {
            for (b in hash.digest()) {
                append(hex[(b.toInt() ushr 4) and 15])
                append(hex[b.toInt() and 15])
            }
        }
    }

    fun recordDigest(r: UniversalRecord) = digest(
        "record-v1", r.platform, r.platformId, r.recordType, r.title, r.content, r.contentFormat,
        r.captureTime.toString()
    )

    fun snapshotDigest(s: RecordSnapshot) = digest(
        "snapshot-v1", s.key, s.platform, s.identityId, s.captureTime.toString(),
        if (s.legacy) "1" else "0", s.recordJson
    )

    fun requireMatch(expected: List<String>, actual: List<String?>, label: String) {
        check(expected.isNotEmpty() && expected == actual) {
            "NAS 的${label}缺失或内容版本不一致，已保留本地数据"
        }
    }

    // No network inside the transaction. Re-read the exact IDs after verification and roll
    // everything back if a capture updated even one item while the phone was waiting.
    fun deleteVerified(
        store: BoxStore,
        records: List<PruneCandidate>,
        snapshots: List<PruneSnapshot>,
        stillAllowed: () -> Boolean
    ) {
        val identities = snapshots.mapTo(HashSet()) { it.identity }
        // In ObjectBox 3.7.1 a throwing runInTx with implicit cursors can leave the
        // thread unable to start another reader. Close both cursors before aborting.
        store.beginTx().use { tx ->
            try {
                tx.createCursor(UniversalRecord::class.java).use { rows ->
                    tx.createCursor(RecordSnapshot::class.java).use { history ->
                        check(stillAllowed()) { "同步设置或清理条件已改变" }
                        for (candidate in records) {
                            val r = rows.get(candidate.id)
                            check(r != null && candidate.platform == r.platform && candidate.platformId == r.platformId &&
                                candidate.signature == NasSyncCursorState.computeRecordSignature(r)) {
                                "核验期间本地记录已改变"
                            }
                            check(rows.deleteEntity(candidate.id)) { "无法清理本地记录" }
                        }
                        if (identities.isNotEmpty()) {
                            // Check survivors inside the same write transaction, including newly captured roles.
                            var remaining = rows.first()
                            while (remaining != null) {
                                check(remaining.identity !in identities) { "本地出现共用快照的记录" }
                                remaining = rows.next()
                            }
                        }
                        for (candidate in snapshots) {
                            val s = history.get(candidate.id)
                            check(s != null && candidate.key == s.key && candidate.digest == snapshotDigest(s)) {
                                "核验期间本地快照已改变"
                            }
                            check(history.deleteEntity(candidate.id)) { "无法清理本地快照" }
                        }
                        check(stillAllowed()) { "同步设置或清理条件已改变" }
                    }
                }
            } catch (error: Throwable) {
                tx.abort()
                throw error
            }
            tx.commit()
        }
    }
}

internal data class PruneSnapshot(
    val id: Long, val key: String, val identity: RecordIdentity, val digest: String
)
