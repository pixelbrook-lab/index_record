package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.logic.toExportRecord
import com.melonhu.indexrecord.logic.toExportSnapshot
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class NasRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun rec(i: Int) = UniversalRecord(platform = "zhihu", platformId = "r$i",
        content = "正文$i", captureTime = 1000L + i)

    private fun snap(i: Int) = RecordSnapshot(platform = "zhihu", identityId = "r$i", key = "snap$i",
        captureTime = 1000L + i, recordJson = """{"index":$i}""")

    private fun queue() = NasOutbox(File(temp.root, "nas_sync_outbox.sqlite"))

    @Test fun restartAfterPartialAckSendsOnlyMissingItemsIncludingSnapshotOnly() = runBlocking {
        val file = File(temp.root, "cursor.json")
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            store.boxFor(UniversalRecord::class.java).put((1..2_005).map(::rec))
            store.boxFor(RecordSnapshot::class.java).put((1..203).map(::snap))
            var sent = 0
            queue().use { pending ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, pending))
                val error = runCatching {
                    sync.sync { r, s ->
                        sent += r.size + s.size
                        assertTrue(r.size + s.size <= 150)
                        NasPushResponse(0, 0, 0,
                            r.filterNot { it.platformId == "r2" }.map { "zhihu:" + it.platformId },
                            s.filterNot { it.key == "snap201" }.map { it.key }, 1000L,
                            recordsRejected = r.indices.filter { r[it].platformId == "r2" })
                    }
                }.exceptionOrNull()
                assertTrue(error is NasPartialSyncException)
                assertEquals(2208, sent)
            }
            // Reopen both SQLite and the checkpoint just as the app does after a restart.
            queue().use { pending ->
                val ledger = NasSyncStateStore(file, pending)
                assertEquals(2004, ledger.load().ackedRecords.size)
                assertEquals(202, ledger.load().ackedSnapshotKeys.size)
                assertEquals(1L, pending.status().pendingRecords)
                assertEquals(1L, pending.status().pendingSnapshots)
                val retry = mutableListOf<String>()
                NasOutboxSync(store, ledger).sync { r, s ->
                    retry.addAll(r.map { it.platformId } + s.map { it.key })
                    NasPushResponse(0, 0, 0, r.map { "zhihu:" + it.platformId }, s.map { it.key }, 2000L)
                }
                assertEquals(listOf("r2", "snap201"), retry)
            }
            queue().use { pending ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, pending))
                sync.sync { _, _ -> error("unexpected retry") }
                assertEquals(0L, pending.latestSeq())
                store.boxFor(RecordSnapshot::class.java).put(snap(204))
                sync.sync { r, s ->
                    assertTrue(r.isEmpty())
                    assertEquals(listOf("snap204"), s.map { it.key })
                    NasPushResponse(0, 0, 1, emptyList(), listOf("snap204"), 2000L)
                }
            }
            queue().use { pending ->
                assertTrue("snap204" in NasSyncStateStore(file, pending).load().ackedSnapshotKeys)
                assertEquals(0L, pending.latestSeq())
            }
        }
    }

    @Test fun interruptedBatchPersistsOnlyExplicitAcks() = runBlocking {
        val file = File(temp.root, "cursor.json")
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val expected = (1..175).map(::rec)
            store.boxFor(UniversalRecord::class.java).put(expected)
            val confirmed = mutableSetOf<String>()
            queue().use { pending ->
                val sync = NasOutboxSync(store, NasSyncStateStore(file, pending))
                val result = runCatching {
                    sync.sync { rows, _ ->
                        if (confirmed.isNotEmpty()) throw NasSyncPaused()
                        rows.mapTo(confirmed) { "zhihu:" + it.platformId }
                        NasPushResponse(0, 0, 0, confirmed.toList(), emptyList(), 0L)
                    }
                }
                assertTrue(result.exceptionOrNull() is NasSyncPaused)
                assertTrue(confirmed.size in 1 until expected.size)
            }
            queue().use { pending ->
                val ledger = NasSyncStateStore(file, pending)
                assertEquals(confirmed, ledger.load().ackedRecords.keys)
                assertEquals((175 - confirmed.size).toLong(), pending.status().pendingRecords)
                val resumed = mutableListOf<String>()
                NasOutboxSync(store, ledger).sync { rows, _ ->
                    val keys = rows.map { "zhihu:" + it.platformId }
                    resumed.addAll(keys)
                    NasPushResponse(0, 0, 0, keys, emptyList(), 0L)
                }
                assertEquals(expected.map { "zhihu:" + it.platformId }.filterNot { it in confirmed }, resumed)
                assertEquals(0L, pending.latestSeq())
            }
        }
    }

    @Test fun conflictingAckDoesNotMarkRejectedOrForeignItemsSynced() {
        val ledger = NasSyncStateStore(File(temp.root, "ledger"))
        val receipt = NasSyncReceipt(ledger)
        val response = NasApiClient.parsePushResponse("""{"ok":true,"recordsRejected":[{"index":1}],
           "snapshotsRejected":[{"index":0}],"ackedRecordKeys":["zhihu:r1","zhihu:r2","other:3"],
           "ackedSnapshotKeys":["snap1","snap2"]}""")
        receipt.accept(listOf(rec(1),rec(2)).map { it.toExportRecord() },
            listOf(snap(1),snap(2)).map { it.toExportSnapshot() }, response)
        assertTrue(runCatching { receipt.requireComplete() }.exceptionOrNull() is NasPartialSyncException)
        assertEquals(setOf("zhihu:r1"), ledger.load().ackedRecords.keys)
        assertEquals(setOf("snap2"), ledger.load().ackedSnapshotKeys)
        assertEquals(1, receipt.recordsMissing)
        assertEquals(1, receipt.snapshotsMissing)
    }

    @Test fun changedLocalSnapshotOrRecordAndCancelledTransactionKeepBoth() {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val rb = store.boxFor(UniversalRecord::class.java)
            val sb = store.boxFor(RecordSnapshot::class.java)
            val r = rec(1)
            val s = snap(1)
            rb.put(r)
            sb.put(s)
            val candidates = listOf(PruneCandidate(r.id,r.platform,r.platformId,r.captureTime,
                NasArchiveIntegrity.recordDigest(r),NasSyncCursorState.computeRecordSignature(r)))
            val snaps = listOf(PruneSnapshot(s.id,s.key,RecordIdentity.of(s.platform,s.identityId),
                NasArchiveIntegrity.snapshotDigest(s)))
            fun tryDelete(check: () -> Boolean = { true }) =
                runCatching { NasArchiveIntegrity.deleteVerified(store,candidates,snaps,check) }
            rb.put(r.copy(content = "edited"))
            assertTrue(tryDelete().isFailure)
            rb.put(r)
            sb.put(s.copy(recordJson = "edited"))
            assertTrue(tryDelete().isFailure)
            sb.put(s)
            var checks = 0
            assertTrue(tryDelete { ++checks < 2 }.isFailure)
            assertEquals(2, checks)
            assertEquals(1L, rb.count())
            assertEquals(1L, sb.count())
            tryDelete().getOrThrow()
            assertEquals(0L, rb.count())
            assertEquals(0L, sb.count())
        }
    }

    @Test fun missingContentWrongOrderAndChangedSnapshotNeverMatch() {
        val a = NasArchiveIntegrity.recordDigest(rec(1))
        val b = NasArchiveIntegrity.snapshotDigest(snap(1))
        for (v in listOf(listOf(a),listOf(a,null),listOf(b,a),listOf(a,"bad"))) {
            assertTrue(runCatching { NasArchiveIntegrity.requireMatch(listOf(a,b),v,"快照") }.isFailure)
        }
        NasArchiveIntegrity.requireMatch(listOf(a,b),listOf(a,b),"快照")
    }

    @Test fun rapidChangesAreCoalescedAndPauseIsCheckedBeforeRetry() = runBlocking {
        val child = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val calls = AtomicInteger()
            var enabled = false
            val manager = NasCatchup(child, { enabled }, {
                calls.incrementAndGet()
                Result.success("ok")
            }, { throw it }, 5L, 30L)
            manager.request()
            delay(20)
            assertEquals(0, calls.get())
            enabled = true
            repeat(100) { manager.request() }
            delay(25)
            assertEquals(1, calls.get())
            enabled = false
            manager.request()
            delay(70)
            assertEquals(1, calls.get())
            var n = 0
            val e = runCatching {
                NasSyncManager.pushBatchWithRetry(NasConfigSnapshot(),emptyList(),emptyList(),"test",
                    maxRetries=2,backoffMs=longArrayOf(1L),publishRetryNotice=false,
                    beforeAttempt={ if (n > 0) throw NasSyncPaused() },
                    pushAction={ _,_,_,_ -> n++; throw IOException("offline") })
            }
            assertTrue(e.exceptionOrNull() is NasSyncPaused)
            assertEquals(1,n)
        } finally { child.cancel() }
    }

    @Test fun snapshotBacklogAndRefusalsAreVisibleEvenWhenRecordCountMatches() {
        val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://192.168.1.9", bearerToken = "test")
        val status = NasApiClient.parseSyncStatusResponse(
            """{"media":{"failed":20,"failureReasons":{"dns":4,"forbidden":16}}}""",
            NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 12L)
        val dashboard = NasDashboardState(online = true, remoteStatus = status, pendingLocalSnapshots = 9)
        assertTrue(status.mediaFailureSummary.contains("域名解析失败 4 张"))
        assertTrue(status.mediaFailureSummary.contains("源站拒绝访问 16 张"))
        assertTrue(NasSyncManager.formatPrimarySettingsSubtitle(cfg, NasSyncStatus(), dashboard, "").contains("9 份快照"))
        assertFalse(NasSyncManager.formatPrimarySettingsSubtitle(cfg, NasSyncStatus(lastError = "error"),
            dashboard.copy(pendingLocalSnapshots = 0), "").contains("已全部同步"))
    }

    @Test fun aNewSiblingRoleRollsBackDeletion() {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val rows = store.boxFor(UniversalRecord::class.java)
            val history = store.boxFor(RecordSnapshot::class.java)
            val r = rec(1).copy(platform = "twitter", platformId = "twitter_tweet_1")
            val s = snap(1).copy(platform = "twitter", identityId = "twitter_status_1")
            rows.put(r)
            history.put(s)
            val candidates = listOf(PruneCandidate(r.id, r.platform, r.platformId, r.captureTime,
                NasArchiveIntegrity.recordDigest(r), NasSyncCursorState.computeRecordSignature(r)))
            val snaps = listOf(PruneSnapshot(s.id, s.key, RecordIdentity.of(s.platform, s.identityId),
                NasArchiveIntegrity.snapshotDigest(s)))
            rows.put(rec(2).copy(platform = "twitter", platformId = "twitter_comment_1"))
            assertTrue(runCatching {
                NasArchiveIntegrity.deleteVerified(store, candidates, snaps) { true }
            }.isFailure)
            assertEquals(2L, rows.count())
            assertEquals(1L, history.count())
        }
    }

    @Test fun temporaryImageUploadErrorsPreserveStagingAndRedactUrls() = runBlocking {
        val dir = temp.newFolder()
        NasMediaRelayManager.resetForTest()
        val bin = File(dir,"relay.bin").apply { writeBytes(ByteArray(512)) }
        File(dir,"relay.meta").writeText("https://example.org/a.jpg\nimage/jpeg\nexample")
        val cfg = NasConfigSnapshot(enabled=true, lanBaseUrl="http://192.168.1.9", bearerToken="test", mediaRelayEnabled=true)
        repeat(4) {
            NasMediaRelayManager.drainDirectoryLocked(dir, { cfg }, { true }, { _,_ -> emptySet() },
                { _,_ -> throw IOException("https://example.org/private") })
        }
        assertTrue(bin.exists())
        assertEquals(1,NasMediaRelayManager.stats.value.pendingCount)
        assertFalse(NasMediaRelayManager.stats.value.lastError.orEmpty().contains("private"))
        NasMediaRelayManager.drainDirectoryLocked(dir,{cfg},{true},{_,_->emptySet()},{_,_->NasMediaUploadResult(true)})
        assertFalse(bin.exists())
        assertNull(NasMediaRelayManager.stats.value.lastError)
    }
}
