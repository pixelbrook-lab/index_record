package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class NasArchiveAuditTest {
    @get:Rule val temp = TemporaryFolder()
    private val target = NasArchiveIdentity("9552e3e4-cb04-4f24-b253-80de49228808",10,500,500)

    @Test fun reconcilePartialRevisionBatchWithoutUploadingConfirmedBodies() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { db ->
            val records = (1..118).map {
                UniversalRecord(platform = "stage1st", platformId = "post_$it", captureTime = it + 1000L, content = "第 $it 楼")
            }
            val history = records.mapIndexed { i, r ->
                RecordSnapshot(platform = r.platform, identityId = r.platformId, key = "rev_$i",
                    captureTime = r.captureTime, recordJson = "v$i")
            }
            db.boxFor(UniversalRecord::class.java).put(records)
            db.boxFor(RecordSnapshot::class.java).put(history)
            val before = NasSyncCursorState(
                ackedRecords = records.associate { "stage1st:" + it.platformId to it.captureTime },
                ackedSnapshotKeys = history.take(60).map { it.key }.toSet()
            )
            val replies = records.associate { it.platformId to NasArchiveIntegrity.recordDigest(it) }
            val versions = history.take(60).associate { it.key to NasArchiveIntegrity.snapshotDigest(it) }
            val pages = mutableListOf<Int>()
            val plan = NasArchiveAudit.compare(db, before, target, 47) { pairs, keys ->
                pages.add(pairs.size + keys.size)
                pairs.map { replies[it.second] } + keys.map { versions[it] }
            }
            assertEquals(listOf(47,47,24,47,47,24), pages)
            assertTrue(plan.diff.demonstratesContinuity)
            assertEquals(118L, plan.diff.validRecords)
            assertEquals(60L, plan.diff.validSnapshots)
            assertEquals(58L, plan.diff.missingSnapshots)
            assertEquals(0L, plan.diff.absentPreviouslyAcked)
            assertTrue(records.none(plan.confirmed::needsSync))
            NasOutbox(temp.root.resolve("queue.sqlite")).use { queue ->
                val ledger = NasSyncStateStore(temp.root.resolve("cursor.json"), queue)
                ledger.replaceVerified(plan.confirmed)
                NasOutboxSync(db, ledger).discover(full = true)
                assertEquals(0L, queue.status().pendingRecords)
                assertEquals(58L, queue.status().pendingSnapshots)
            }
            // Equal counts on a different archive cannot prove coverage.
            val other = NasArchiveAudit.compare(db, before, target, 1000) { pairs, keys ->
                List(pairs.size + keys.size) { null }
            }
            assertFalse(other.diff.demonstratesContinuity)
            assertEquals(178L, other.diff.absentPreviouslyAcked)
            assertEquals(118L, other.diff.missingRecords)
            assertEquals(118L, other.diff.missingSnapshots)
            val empty = NasArchiveAudit.compare(db, before, target.copy(records = 0, snapshots = 0), 200) { _, _ ->
                error("an authenticated empty archive needs no local keys")
            }
            assertEquals(118L, empty.diff.missingRecords)
            assertEquals(118L, empty.diff.missingSnapshots)
        }
    }

    @Test fun conflictingSnapshotIsNotAcknowledgedAndAnIncompleteAnswerFailsClosed() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { db ->
            db.boxFor(RecordSnapshot::class.java).put(
                RecordSnapshot(platform = "zhihu", identityId = "answer", key = "key", captureTime = 13, recordJson = "{}")
            )
            val previous = NasSyncCursorState(ackedSnapshotKeys = setOf("key"))
            val result = NasArchiveAudit.compare(db, previous, target, 100) { _, _ -> listOf("0".repeat(64)) }
            assertFalse(result.diff.demonstratesContinuity)
            assertEquals(1L, result.diff.conflictingSnapshots)
            assertTrue(result.confirmed.ackedSnapshotKeys.isEmpty())
            for (bad in listOf(emptyList(), listOf("bad"), listOf(null,null))) {
                val fail = runCatching { NasArchiveAudit.compare(db, previous, target, 100) { _, _ -> bad } }
                assertTrue(fail.exceptionOrNull() is IOException)
                assertEquals(setOf("key"), previous.ackedSnapshotKeys)
            }
        }
    }
}
