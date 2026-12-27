package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.logic.ObjectBoxRecordRepository
import com.melonhu.indexrecord.logic.ObjectBoxBackupStorage
import com.melonhu.indexrecord.logic.RecordStorageEvents
import com.melonhu.indexrecord.logic.RecordStorageObserver
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.logic.toExportRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class NasOutboxTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file get() = File(tmp.root, "nas_sync_cursor.json")
    private fun open() = NasOutbox(File(tmp.root, "nas_sync_outbox.sqlite"))
    private fun rec(n: Int) = UniversalRecord(platform = "stage1st", recordType = "comment",
        platformId = "stage1st_comment_10_$n", parentId = "stage1st_post_10", content = "楼层 $n", captureTime = 1000L + n)
    private fun snap(n: Int) = RecordSnapshot(platform = "stage1st", identityId = rec(n).platformId,
        key = "s$n", recordJson = """{"sample":$n}""", captureTime = 1000L + n)
    private fun key(rec: ExportRecord) = NasSyncCursorState.recordKey(rec.platform, rec.platformId)
    private fun ack(r: List<ExportRecord>, s: List<ExportSnapshot>) =
        NasPushResponse(r.size, 0, s.size, r.map(::key), s.map { it.key }, 42L)

    @Test fun upgradesLegacyRecordOnlyCursorAndRecoversAll118Snapshots() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val records = (1..118).map(::rec)
            store.boxFor(UniversalRecord::class.java).put(records)
            store.boxFor(RecordSnapshot::class.java).put((1..118).map(::snap))
            NasSyncStateStore(file).recordAcked(records.map { key(it.toExportRecord()) }, emptyList(), 9999, 9999)
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                val sent = mutableListOf<String>()
                NasOutboxSync(store, ledger).sync { r, s ->
                    assertTrue(r.isEmpty())
                    sent.addAll(s.map { it.key })
                    ack(r, s)
                }
                assertEquals((1..118).map { "s$it" }, sent)
                assertEquals(118, NasSyncStateStore(file).load().ackedSnapshotKeys.size)
                assertEquals(0L, queue.latestSeq())
                assertTrue(queue.status().countsReliable)
            }
        }
    }

    @Test fun splitSnapshotAndRecordBatchesResumeAfterFirstPostWithoutLedgerRewrite() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val records = (1..118).map(::rec)
            val snapshots = (1..118).map(::snap)
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                NasOutboxSync(store, ledger).discover()
                store.boxFor(UniversalRecord::class.java).put(records)
                store.boxFor(RecordSnapshot::class.java).put(snapshots)
                queue.enqueue(records.map { it.id }.toLongArray(), snapshots.map { it.id }.toLongArray())
                var calls = 0
                val result = runCatching {
                    NasOutboxSync(store, ledger).sync { r, s ->
                        if (++calls == 2) throw NasSyncPaused()
                        assertEquals(75, r.size)
                        assertEquals(75, s.size)
                        ack(r, s)
                    }
                }
                assertTrue(result.exceptionOrNull() is NasSyncPaused)
                assertEquals(43L, queue.status().pendingRecords)
                assertEquals(43L, queue.status().pendingSnapshots)
                assertEquals(150L, queue.journalSize())
                assertFalse(file.exists())
            }
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                assertEquals(75, ledger.load().ackedSnapshotKeys.size)
                var calls = 0
                NasOutboxSync(store, ledger).sync { r, s ->
                    calls++
                    assertEquals((76..118).map { rec(it).platformId }, r.map { it.platformId })
                    assertEquals((76..118).map { "s$it" }, s.map { it.key })
                    ack(r, s)
                }
                assertEquals(1, calls)
                assertEquals(0L, queue.latestSeq())
                ledger.flush()
                assertEquals(0L, queue.journalSize())
                assertEquals(118, NasSyncStateStore(file).load().ackedSnapshotKeys.size)
            }
        }
    }

    @Test fun coldReplayRetainsCheckpointAndNewAcknowledgementsAcrossReopen() {
        val existing = (1..1000).map { "source:$it" }
        NasSyncStateStore(file).recordAcked(
            existing, listOf("old"), 10L, 12L,
            recordSignatures = existing.associateWith { "v1" }
        )
        open().use { queue ->
            val ledger = NasSyncStateStore(file, queue)
            ledger.recordAcked(listOf("source:1", "new"), listOf("fresh"), 20L, 21L,
                persistNow = false, recordCaptureTimes = mapOf("new" to 20L),
                recordSignatures = mapOf("source:1" to "v2", "new" to "v3"))
        }
        open().use { queue ->
            val ledger = NasSyncStateStore(file, queue)
            val state = ledger.load()
            assertEquals(1001, state.ackedRecords.size)
            assertEquals(20L, state.ackedRecords["new"])
            assertEquals("v1", state.ackedRecordSignatures["source:1000"])
            assertEquals("v2", state.ackedRecordSignatures["source:1"])
            assertEquals(setOf("old", "fresh"), state.ackedSnapshotKeys)
            ledger.recordAcked(emptyList(), listOf("another"), 24L, 25L)
            assertEquals(0L, queue.journalSize())
        }
        val saved = NasSyncStateStore(file).load()
        assertEquals(1001, saved.ackedRecords.size)
        assertEquals("v3", saved.ackedRecordSignatures["new"])
        assertEquals(setOf("old", "fresh", "another"), saved.ackedSnapshotKeys)
    }

    @Test fun coldWakeResumesAfterADeletedCheckpointAndCrossesExactPageBoundaries() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val records = store.boxFor(UniversalRecord::class.java)
            val snapshots = store.boxFor(RecordSnapshot::class.java)
            val original = (1..150).map(::rec)
            records.put(original)
            snapshots.put((1..150).map(::snap))
            open().use { queue ->
                NasOutboxSync(store, NasSyncStateStore(file, queue)) { 5000L }.sync(push = ::ack)
                assertEquals(original.last().id, queue.highWater(NasOutbox.RECORD))
                assertEquals(0L, queue.latestSeq())
            }

            val tail = (151..451).map(::rec)
            records.put(tail)
            snapshots.put((151..450).map(::snap))
            records.remove(original.last().id)
            // Record anchor is gone. Snapshot anchor still exists. Both cursors
            // must include the first pending row without replaying the old page.
            open().use { queue ->
                val seen = mutableListOf<String>()
                val history = mutableListOf<String>()
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue)) { 5010L }
                sync.sync { r, s ->
                    seen.addAll(r.map { it.platformId })
                    history.addAll(s.map { it.key })
                    ack(r, s)
                }
                assertEquals(tail.map { it.platformId }, seen)
                assertEquals((151..450).map { "s$it" }, history)
                assertEquals(0L, queue.latestSeq())
                sync.sync { _, _ -> error("An empty tail should not trigger an upload") }
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun partialAckRetainsOnlyMissingRecordsAndRejectedSnapshotsEvenOnRetry() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            store.boxFor(UniversalRecord::class.java).put((1..4).map(::rec))
            store.boxFor(RecordSnapshot::class.java).put((1..4).map(::snap))
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue))
                val partial = runCatching {
                    sync.sync { r, s ->
                        ack(r, s).copy(ackedRecordKeys = r.take(2).map(::key),
                            snapshotsRejected = listOf(2), ackedSnapshotKeys = s.map { it.key } + "foreign")
                    }
                }
                assertTrue(partial.exceptionOrNull() is NasPartialSyncException)
                assertEquals(2, queue.status().pendingRecords.toInt())
                assertEquals(1, queue.status().pendingSnapshots.toInt())
            }
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue))
                sync.sync { r, s ->
                    assertEquals(listOf(rec(3).platformId,rec(4).platformId), r.map { it.platformId })
                    assertEquals(listOf("s3"), s.map { it.key })
                    ack(r, s)
                }
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun inFlightAckCannotRetireConcurrentlyEditedSameKeyOrNewSnapshot() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val rb = store.boxFor(UniversalRecord::class.java)
            val sb = store.boxFor(RecordSnapshot::class.java)
            val base = rec(1)
            rb.put(base)
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue))
                sync.sync { r, s ->
                    assertEquals(base.content, r.single().content)
                    val replacement = base.copy(content = "edited while uploading")
                    rb.put(replacement)
                    val newId = sb.put(snap(1))
                    queue.enqueue(longArrayOf(base.id), longArrayOf(newId))
                    ack(r, s)
                }
                assertEquals(1L, queue.status().pendingRecords)
                assertEquals(1L, queue.status().pendingSnapshots)
            }
            open().use { queue ->
                NasOutboxSync(store, NasSyncStateStore(file, queue)).sync { r, s ->
                    assertEquals("edited while uploading", r.single().content)
                    assertEquals("s1", s.single().key)
                    ack(r, s)
                }
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun objectBoxTailRepairsMissingEventAndManualSweepRepairsOldRows() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val rb = store.boxFor(UniversalRecord::class.java)
            val sb = store.boxFor(RecordSnapshot::class.java)
            val row = rec(1)
            rb.put(row)
            open().use { queue ->
                var time = 3000L
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue)) { time }
                sync.sync(push = ::ack)
                time += 10
                sb.put(snap(5)) // snapshot-only insert after a process death before observer delivery
                sync.sync { r, s ->
                    assertTrue(r.isEmpty())
                    assertEquals("s5", s.single().key)
                    ack(r, s)
                }
                assertEquals(3000, queue.status().lastReconciledAt)
                rb.put(row.copy(content = "missed edit"))
                sync.sync { _, _ -> error("no rescan on every wake-up") }
                sync.sync(forceFull = true) { r, s ->
                    assertEquals("missed edit", r.single().content)
                    ack(r, s)
                }
                assertEquals(3010, queue.status().lastReconciledAt)
                time += NasOutbox.FULL_INTERVAL_MS
                rb.put(row.copy(content = "second edit"))
                sync.sync { r, s ->
                    assertEquals("second edit", r.single().content)
                    ack(r, s)
                }
                assertEquals(time, queue.status().lastReconciledAt)
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun unknownAckAndInterruptedTransportNeverLoseWork() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val r = rec(1)
            store.boxFor(UniversalRecord::class.java).put(r)
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue))
                for (error in listOf(IOException("offline"), CancellationException("job stopped"))) {
                    val failure = runCatching { sync.sync { _, _ -> throw error } }
                    assertSame(error, failure.exceptionOrNull())
                    assertEquals(1L, queue.status().pendingRecords)
                }
                val failure = runCatching { sync.sync { _, _ ->
                    NasPushResponse(1, 0, 0, listOf("alien"), emptyList(), 0)
                } }
                assertTrue(failure.exceptionOrNull() is NasPartialSyncException)
                assertEquals(1L, queue.status().pendingRecords)
                val ledger = NasSyncStateStore(file, queue)
                NasSyncReceipt(ledger).accept(listOf(r.toExportRecord()), emptyList(), ack(listOf(r.toExportRecord()), emptyList()))
                // Process death after durable receipt but before queue cleanup.
            }
            open().use { queue ->
                NasOutboxSync(store, NasSyncStateStore(file, queue)).sync { _, _ -> error("already acknowledged") }
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun rebaseCannotRecoverBackupOrJournalFromOtherArchive() {
        open().use { queue ->
            val ledger = NasSyncStateStore(file, queue)
            ledger.recordAcked(listOf("r1"), listOf("s1"), 1L)
            ledger.recordAcked(listOf("r2"), listOf("s2"), 2L)
            assertTrue(File(file.path + ".bak").exists())
            ledger.recordAcked(listOf("r3"), listOf("s3"), 3L, persistNow = false)
            queue.enqueue(longArrayOf(1), longArrayOf(2))
            queue.retryAt(500L)
            ledger.replaceVerified(NasSyncCursorState(ackedRecords = mapOf("new" to 4L)))
            assertEquals(setOf("new"), NasSyncStateStore(file, queue).load().ackedRecords.keys)
            assertFalse(File(file.path + ".bak").exists())
            assertEquals(0L, queue.journalSize())
            assertEquals(0L, queue.latestSeq())
            assertEquals(0L, queue.status().nextRetryAt)
            File(file.path + ".replacing").writeText("interrupted")
            val interrupted = NasSyncStateStore(file, queue)
            assertTrue(interrupted.load().ackedRecords.isEmpty())
            assertTrue(interrupted.corruptProtected)
            interrupted.replaceVerified(NasSyncCursorState())
            assertFalse(interrupted.corruptProtected)
        }
    }

    @Test fun observerReceivesSnapshotOnlyCommits() {
        val captured = mutableListOf<Long>()
        val observer = object : RecordStorageObserver {
            override fun onBatchCommitted(records: List<UniversalRecord>, snapshotIds: LongArray) {
                assertTrue(records.isEmpty())
                captured.addAll(snapshotIds.toList())
            }
        }
        RecordStorageEvents.registerObserver(observer)
        try {
            MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
                val repo = ObjectBoxRecordRepository(store.boxFor(UniversalRecord::class.java))
                store.runInTx { repo.history.append(snap(77)) }
                val snapshot = store.boxFor(RecordSnapshot::class.java).all.single()
                RecordStorageEvents.notifyRecordsPersisted(repo.drainPersisted(), repo.drainSnapshotIds())
                assertEquals(listOf(snapshot.id), captured)
                assertTrue(repo.drainSnapshotIds().isEmpty())
            }
        } finally {
            RecordStorageEvents.unregisterObserver(observer)
        }
    }

    @Test fun backgroundConstraintsKeepMediaAndRecordsIndependent() {
        val cfg = NasConfigSnapshot(enabled = true, bearerToken = "test", lanBaseUrl = "https://nas.example.org",
            syncChargingOnly = true, syncWifiOnly = true, mediaRelayEnabled = true, mediaRelayWifiOnly = false)
        assertEquals(NasSyncJobs.Constraints(true, true), NasSyncJobs.constraints(cfg, NasSyncJobs.RECORDS))
        assertEquals(NasSyncJobs.Constraints(false, false), NasSyncJobs.constraints(cfg, NasSyncJobs.MEDIA))
        assertEquals(NasSyncJobs.Constraints(false, false), NasSyncJobs.constraints(cfg, NasSyncJobs.PERIODIC))
        assertNull(NasSyncJobs.constraints(cfg.copy(autoSyncEnabled = false), NasSyncJobs.RECORDS))
        assertNull(NasSyncJobs.constraints(cfg.copy(enabled = false), NasSyncJobs.PERIODIC))
    }

    @Test fun missingObserverAfterEditRecoveredFromNewSnapshotWithoutFullRead() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val rb = store.boxFor(UniversalRecord::class.java)
            val row = rec(1)
            rb.put(row)
            open().use { queue ->
                NasOutboxSync(store, NasSyncStateStore(file, queue)) { 1000L }.sync(push = ::ack)
            }
            store.runInTx {
                rb.put(row.copy(content = "new content", captureTime = row.captureTime))
                store.boxFor(RecordSnapshot::class.java).put(snap(1))
            }
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue)) { 1010L }
                var delivered = false
                sync.sync { r, s ->
                    assertEquals("new content", r.single().content)
                    assertEquals("s1", s.single().key)
                    delivered = true
                    ack(r, s)
                }
                assertTrue(delivered)
                assertEquals(1000L, queue.status().lastReconciledAt)
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun bulkImportedSnapshotsAlsoPublishAssignedIds() {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val db = ObjectBoxBackupStorage(store)
            db.writeTx { db.appendSnapshots((1..120).map(::snap)) }
            val ids = (db.repository as ObjectBoxRecordRepository).drainSnapshotIds()
            assertEquals(120, ids.toSet().size)
            assertTrue(ids.all { it > 0L })
        }
    }

    @Test fun cancelled608SnapshotBackfillResumesThenDeliversOneLateSnapshot() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            val history = store.boxFor(RecordSnapshot::class.java)
            val counts = mutableListOf<Int>()
            val received = linkedSetOf<String>()
            history.put((1..608).map(::snap))
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                val sync = NasOutboxSync(store, ledger)
                val result = runCatching {
                    sync.sync { r, s ->
                        assertTrue(r.isEmpty())
                        if (counts.size == 2) throw CancellationException("suspended by system")
                        counts.add(s.size)
                        s.forEach { assertTrue(received.add(it.key)) }
                        ack(r, s)
                    }
                }
                assertTrue(result.exceptionOrNull() is CancellationException)
                assertEquals(308L, queue.status().pendingSnapshots)
                assertEquals(300L, queue.journalSize())
            }
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                val sync = NasOutboxSync(store, ledger)
                sync.sync { r, s ->
                    assertTrue(r.isEmpty())
                    counts.add(s.size)
                    s.forEach { assertTrue(received.add(it.key)) }
                    ack(r, s)
                }
                assertEquals(listOf(150, 150, 150, 150, 8), counts)
                assertEquals(608, received.size)
                val later = history.put(snap(609))
                queue.enqueue(longArrayOf(), longArrayOf(later))
                sync.sync { r, s ->
                    assertTrue(r.isEmpty())
                    assertEquals("s609", s.single().key)
                    ack(r, s)
                }
                assertEquals(609, ledger.load().ackedSnapshotKeys.size)
                assertEquals(0L, queue.status().pendingSnapshots)
            }
        }
    }

    @Test fun recordPointersDoNotHideMissedSnapshotTailOnFirstPostFailure() = runBlocking {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { store ->
            open().use { queue ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, queue))
                sync.discover()
                val rows = (1..118).map(::rec)
                store.boxFor(UniversalRecord::class.java).put(rows)
                store.boxFor(RecordSnapshot::class.java).put((1..118).map(::snap))
                queue.enqueue(rows.map { it.id }.toLongArray(), longArrayOf())
                val result = runCatching { sync.sync { r, s ->
                    assertEquals(75, r.size)
                    assertEquals(75, s.size)
                    throw IOException("interrupted first request")
                } }
                assertTrue(result.exceptionOrNull() is IOException)
                assertEquals(118L, queue.status().pendingRecords)
                assertEquals(118L, queue.status().pendingSnapshots)
            }
            open().use { queue ->
                val ledger = NasSyncStateStore(file, queue)
                NasOutboxSync(store, ledger).sync(push = ::ack)
                assertEquals(118, ledger.load().ackedRecords.size)
                assertEquals(118, ledger.load().ackedSnapshotKeys.size)
                assertEquals(0L, queue.latestSeq())
            }
        }
    }

    @Test fun replyFromOldLibraryCannotDiscardStagedMediaAfterRebase() = runBlocking {
        val dir = tmp.newFolder()
        val media = NasMediaRelayManager
        media.resetForTest()
        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "https://nas.example.org",
            bearerToken = "test", mediaRelayEnabled = true)
        val url = "https://example.org/p.png"
        val bin = File(dir, "a.bin").apply { writeBytes(ByteArray(500)) }
        val meta = File(dir, "a.meta").apply { writeText("$url\nimage/png\nexample") }
        try {
            media.markUrlHandled(url)
            media.resetArchiveCache()
            assertFalse(media.isUrlRecentlyHandled(url))
            media.drainDirectoryLocked(dir, { cfg }, { true }, { _, _ ->
                media.resetArchiveCache()
                setOf(url)
            }, { _, _ -> error("Unexpected upload") })
            assertTrue(bin.exists() && meta.exists())
            media.drainDirectoryLocked(dir, { cfg }, { true }, { _, _ -> emptySet() }, { _, _ ->
                media.resetArchiveCache()
                NasMediaUploadResult(true)
            })
            assertTrue(bin.exists() && meta.exists())
            media.drainDirectoryLocked(dir, { cfg }, { true }, { _, _ -> emptySet() }, { _, _ ->
                NasMediaUploadResult(true)
            })
            assertFalse(bin.exists() || meta.exists())
        } finally {
            media.resetForTest()
        }
    }
}
