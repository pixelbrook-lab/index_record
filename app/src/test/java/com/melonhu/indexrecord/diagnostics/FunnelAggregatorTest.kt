package com.melonhu.indexrecord.diagnostics

import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.BASE_TIME
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.DAY
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.MINUTE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunnelAggregatorTest {

    @Test
    fun emptyJournalProducesEmptySnapshot() {
        val snapshot = DiagnosticsFixtures.aggregate(emptyList())
        assertEquals(0L, snapshot.totals.hits)
        assertEquals(0, snapshot.platforms.size)
        assertEquals(0, snapshot.journalEntries)
    }

    @Test
    fun countsEveryOutcomeSeparately() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.frame(hits = 10, enqueued = 9, rejectedContentType = 1),
                DiagnosticsFixtures.received(),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + MINUTE),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + 2 * MINUTE),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + 3 * MINUTE),
                DiagnosticsFixtures.capture(outcome = CaptureOutcome.PERSISTED, records = 3),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + MINUTE, outcome = CaptureOutcome.EMPTY, records = 0),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + 2 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "NullPointerException"))
                ),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + 3 * MINUTE, outcome = CaptureOutcome.IGNORED, records = 0)
            )
        )
        val totals = snapshot.totals
        assertEquals(10L, totals.hits)
        assertEquals(9L, totals.enqueued)
        assertEquals(1L, totals.rejectedContentType)
        assertEquals(4L, totals.received)
        assertEquals(1L, totals.persistedCaptures)
        assertEquals(1L, totals.emptyCaptures)
        assertEquals(1L, totals.failedCaptures)
        assertEquals(1L, totals.ignoredCaptures)
        assertEquals(3L, totals.parsedRecords)
    }

    @Test
    fun derivesLossAtEachStage() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.frame(hits = 10, enqueued = 9),
                DiagnosticsFixtures.received(),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + MINUTE),
                DiagnosticsFixtures.capture()
            )
        )
        // 命中 10、入队 9：Hook 侧丢了 1；入队 9、接收 2：传输丢了 7；接收 2、解析 1：积压 1。
        assertEquals(1L, snapshot.totals.lostAtHook)
        assertEquals(7L, snapshot.totals.lostInTransit)
        assertEquals(1L, snapshot.totals.backlog)
    }

    @Test
    fun mergesHostPackagesIntoOnePlatform() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.received(hostApp = DiagnosticsFixtures.ZHIHU),
                DiagnosticsFixtures.received(
                    timestamp = BASE_TIME + MINUTE,
                    hostApp = DiagnosticsFixtures.ZHIHU_PLUS
                ),
                DiagnosticsFixtures.written(platform = "zhihu", records = 2)
            )
        )
        assertEquals(1, snapshot.platforms.size)
        val zhihu = snapshot.forPlatform("zhihu")!!
        assertEquals(2L, zhihu.counts.received)
        assertEquals(2L, zhihu.counts.writtenRecords)
        assertEquals(setOf(DiagnosticsFixtures.ZHIHU, DiagnosticsFixtures.ZHIHU_PLUS), zhihu.hostApps)
    }

    @Test
    fun lastSuccessIgnoresEmptyAndFailedCaptures() {
        val success = BASE_TIME
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = success, outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.capture(
                    timestamp = success + DAY,
                    outcome = CaptureOutcome.EMPTY,
                    records = 0
                ),
                DiagnosticsFixtures.capture(
                    timestamp = success + 2 * DAY,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("x", "boom"))
                )
            )
        )
        val zhihu = snapshot.forPlatform("zhihu")!!
        assertEquals(success, zhihu.lastSuccessAt)
        assertEquals(success + 2 * DAY, zhihu.lastFailureAt)
        // 只有失败计入连续失败次数；空结果属于「可疑」而不是「崩了」。
        assertEquals(1L, zhihu.failuresAfterLastSuccess)
    }

    @Test
    fun groupsFailuresByNormalizedSignature() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "missing id 1234567"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "missing id 7654321"))
                )
            )
        )
        val failures = snapshot.forPlatform("zhihu")!!.failures
        assertEquals(1, failures.size)
        assertEquals(2L, failures.first().count)
        assertEquals("capture.answer", failures.first().stage)
    }

    @Test
    fun tracksHostVersionAtSuccessAndLatest() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.received(timestamp = BASE_TIME, hostVersion = "10.4.0"),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + MINUTE, hostVersion = "10.4.0"),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + DAY, hostVersion = "10.5.2")
            )
        )
        val zhihu = snapshot.forPlatform("zhihu")!!
        assertEquals("10.4.0", zhihu.versionAtLastSuccess)
        assertEquals("10.5.2", zhihu.latestHostVersion)
    }

    @Test
    fun unknownPlatformWithoutRecordedHostStaysOut() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(DiagnosticsFixtures.written(platform = "", records = 0))
        )
        assertNull(snapshot.forPlatform(""))
        assertTrue(snapshot.platforms.isEmpty())
    }

    @Test
    fun bucketsByLocalDay() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.received(timestamp = BASE_TIME),
                DiagnosticsFixtures.written(timestamp = BASE_TIME, records = 2),
                DiagnosticsFixtures.received(timestamp = BASE_TIME + DAY),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + DAY + MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                )
            )
        )
        assertEquals(2, snapshot.days.size)
        assertEquals(1L, snapshot.days.first().received)
        assertEquals(2L, snapshot.days.first().writtenRecords)
        assertEquals(0L, snapshot.days.first().failed)
        assertEquals(1L, snapshot.days.last().received)
        assertEquals(1L, snapshot.days.last().failed)
    }

    @Test
    fun frameDoesNotOverwriteHostVersionWithPackageName() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.received(timestamp = BASE_TIME, hostVersion = "10.5.2"),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + MINUTE, hostVersion = "10.5.2"),
                DiagnosticsFixtures.frame(timestamp = BASE_TIME + 2 * MINUTE, hostApp = DiagnosticsFixtures.ZHIHU)
            )
        )
        val zhihu = snapshot.forPlatform("zhihu")!!
        assertEquals("10.5.2", zhihu.versionAtLastSuccess)
        assertEquals("10.5.2", zhihu.latestHostVersion)
    }

    @Test
    fun successResetsConsecutiveFailureCount() {
        val snapshot = DiagnosticsFixtures.aggregate(
            listOf(
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + 2 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + 3 * MINUTE,
                    outcome = CaptureOutcome.PERSISTED,
                    records = 1
                ),
                DiagnosticsFixtures.capture(
                    timestamp = BASE_TIME + 4 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                )
            )
        )
        val zhihu = snapshot.forPlatform("zhihu")!!
        assertEquals(1L, zhihu.failuresAfterLastSuccess)
    }
}
