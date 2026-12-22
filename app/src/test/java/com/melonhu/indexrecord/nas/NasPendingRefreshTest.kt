package com.melonhu.indexrecord.nas

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class NasPendingRefreshTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun slowDashboardCoalescesNotificationsButEveryCommitSurvivesReopening() = runBlocking {
        val path = tmp.root.resolve("pending.sqlite")
        val worker = CoroutineScope(coroutineContext + Job())
        val publishing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val displays = Channel<NasOutboxStatus>(Channel.UNLIMITED)
        try {
            NasOutbox(path).use { queue ->
                assertEquals(NasOutboxStatus(), queue.status())
                queue.markReconciled(42L, false)
                queue.retryAt(123L)
                val refresh = NasPendingRefresh(worker, intervalMs = 1L, onFailure = { throw it }) {
                    val snapshot = queue.status()
                    if (!publishing.isCompleted) {
                        publishing.complete(Unit)
                        release.await()
                    }
                    displays.send(snapshot)
                }
                queue.enqueue(longArrayOf(1L), longArrayOf())
                refresh.request()
                withTimeout(5000) { publishing.await() }
                for (n in 2L..101L) {
                    queue.enqueue(longArrayOf(n), longArrayOf(n, n + 1))
                    refresh.request()
                }
                val committed = queue.status()
                assertEquals(101L, committed.pendingRecords)
                assertEquals(101L, committed.pendingSnapshots)
                assertEquals(42L, committed.lastReconciledAt)
                assertEquals(123L, committed.nextRetryAt)
                assertTrue(committed.oldestWaitingAt > 0L)
                assertTrue(committed.countsReliable)
                // Open an independent connection while UI publication is still blocked.
                NasOutbox(path).use { assertEquals(committed, it.status()) }
                release.complete(Unit)
                withTimeout(5000) {
                    assertEquals(1L, displays.receive().pendingRecords)
                    assertEquals(committed, displays.receive())
                }
                assertTrue(displays.tryReceive().isFailure)
                queue.reset()
                assertEquals(NasOutboxStatus(), queue.status())
            }
        } finally {
            worker.cancel()
        }
    }

    @Test fun failedRefreshIsReportedAndSubsequentSignalsStillReadTheQueue() = runBlocking {
        val worker = CoroutineScope(coroutineContext + Job())
        try {
            val events = Channel<String>(Channel.UNLIMITED)
            var fail = true
            val refresh = NasPendingRefresh(worker, intervalMs = 1L, onFailure = { events.trySend("failure") }) {
                if (fail) throw IOException("test failure")
                events.send("new counts")
            }
            withTimeout(5000) {
                refresh.request()
                assertEquals("failure", events.receive())
                fail = false
                refresh.request()
                assertEquals("new counts", events.receive())
            }
        } finally {
            worker.cancel()
        }
    }
}
