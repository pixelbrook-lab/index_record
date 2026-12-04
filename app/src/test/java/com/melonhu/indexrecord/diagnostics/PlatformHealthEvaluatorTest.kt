package com.melonhu.indexrecord.diagnostics

import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.BASE_TIME
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.DAY
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.HOUR
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.MINUTE
import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformHealthEvaluatorTest {

    private val now = BASE_TIME + 10 * DAY

    private fun evaluate(
        entries: List<JournalEntry>,
        thresholds: HealthThresholds = HealthThresholds()
    ): PlatformHealth {
        val snapshot = DiagnosticsFixtures.aggregate(entries)
        val platform = snapshot.forPlatform("zhihu")!!
        return PlatformHealthEvaluator.evaluate(platform, now, thresholds)
    }

    @Test
    fun recentSuccessIsHealthy() {
        val health = evaluate(
            listOf(DiagnosticsFixtures.capture(timestamp = now - HOUR))
        )
        assertEquals(PlatformHealth.OK, health)
    }

    @Test
    fun activityWithoutAnySuccessIsNeverCaptured() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.frame(timestamp = now - HOUR, hits = 12, enqueued = 0, rejectedContentType = 12),
                DiagnosticsFixtures.received(timestamp = now - HOUR)
            )
        )
        assertEquals(PlatformHealth.NEVER_CAPTURED, health)
    }

    @Test
    fun repeatedRecentFailuresWin() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = BASE_TIME, outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.capture(
                    timestamp = now - 3 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "boom"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = now - 2 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "boom"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = now - MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("capture.answer", "boom"))
                )
            )
        )
        assertEquals(PlatformHealth.FAILING, health)
    }

    @Test
    fun twoFailuresAreBelowThreshold() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = now - 2 * HOUR, outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.capture(
                    timestamp = now - 2 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = now - MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                )
            )
        )
        assertEquals(PlatformHealth.OK, health)
    }

    @Test
    fun hostUpgradeAfterSuccessSurfacesEarly() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(
                    timestamp = now - HOUR,
                    hostVersion = "10.4.0",
                    outcome = CaptureOutcome.PERSISTED,
                    records = 2
                ),
                DiagnosticsFixtures.received(timestamp = now - MINUTE, hostVersion = "10.5.2")
            )
        )
        assertEquals(PlatformHealth.VERSION_CHANGED, health)
    }

    @Test
    fun manyEmptyCapturesWithFewRecordsIsSuspicious() {
        val empties = (0 until 6).map { index ->
            DiagnosticsFixtures.capture(
                timestamp = now - HOUR + index * MINUTE,
                outcome = CaptureOutcome.EMPTY,
                records = 0
            )
        }
        val health = evaluate(
            empties + DiagnosticsFixtures.capture(
                timestamp = now - 30 * MINUTE,
                outcome = CaptureOutcome.PERSISTED,
                records = 1
            )
        )
        assertEquals(PlatformHealth.EMPTY_HEAVY, health)
    }

    @Test
    fun longSilenceWhileStillActiveIsStale() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + DAY, outcome = CaptureOutcome.PERSISTED, records = 4),
                DiagnosticsFixtures.received(timestamp = now - HOUR)
            )
        )
        assertEquals(PlatformHealth.STALE, health)
    }

    @Test
    fun longSilenceWithoutActivityIsNotFlagged() {
        // 用户只是很久没打开这个宿主 App，不该被判定为「采集坏了」。
        val health = evaluate(
            listOf(DiagnosticsFixtures.capture(timestamp = BASE_TIME + DAY))
        )
        assertEquals(PlatformHealth.OK, health)
    }

    @Test
    fun customThresholdsChangeVerdict() {
        val entries = listOf(
            DiagnosticsFixtures.capture(timestamp = BASE_TIME + DAY, outcome = CaptureOutcome.PERSISTED, records = 1),
            DiagnosticsFixtures.received(timestamp = now - HOUR)
        )
        assertEquals(
            PlatformHealth.OK,
            evaluate(entries, HealthThresholds(staleAfterMs = 30 * DAY))
        )
        assertEquals(
            PlatformHealth.STALE,
            evaluate(entries, HealthThresholds(staleAfterMs = 2 * DAY))
        )
    }

    @Test
    fun failuresOlderThanWindowDoNotCount() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = BASE_TIME, outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.capture(
                    timestamp = now - 5 * DAY,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = now - 5 * DAY + MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                ),
                DiagnosticsFixtures.capture(
                    timestamp = now - 5 * DAY + 2 * MINUTE,
                    outcome = CaptureOutcome.FAILED,
                    records = 0,
                    notes = listOf(DiagnosticNote("s", "m"))
                )
            )
        )
        // 失败都在 24 小时窗口外，不该再算「连续失败」；把 stale 窗口放长以隔离这条规则。
        assertEquals(
            PlatformHealth.OK,
            evaluate(
                listOf(
                    DiagnosticsFixtures.capture(timestamp = BASE_TIME, outcome = CaptureOutcome.PERSISTED, records = 2),
                    DiagnosticsFixtures.capture(
                        timestamp = now - 5 * DAY,
                        outcome = CaptureOutcome.FAILED,
                        records = 0,
                        notes = listOf(DiagnosticNote("s", "m"))
                    ),
                    DiagnosticsFixtures.capture(
                        timestamp = now - 5 * DAY + MINUTE,
                        outcome = CaptureOutcome.FAILED,
                        records = 0,
                        notes = listOf(DiagnosticNote("s", "m"))
                    ),
                    DiagnosticsFixtures.capture(
                        timestamp = now - 5 * DAY + 2 * MINUTE,
                        outcome = CaptureOutcome.FAILED,
                        records = 0,
                        notes = listOf(DiagnosticNote("s", "m"))
                    )
                ),
                HealthThresholds(staleAfterMs = 30 * DAY)
            )
        )
    }

    @Test
    fun singleFailureAfterRecoveryDoesNotTriggerFailing() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = BASE_TIME, outcome = CaptureOutcome.FAILED, records = 0, notes = listOf(DiagnosticNote("s", "m"))),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + MINUTE, outcome = CaptureOutcome.FAILED, records = 0, notes = listOf(DiagnosticNote("s", "m"))),
                DiagnosticsFixtures.capture(timestamp = BASE_TIME + 2 * MINUTE, outcome = CaptureOutcome.FAILED, records = 0, notes = listOf(DiagnosticNote("s", "m"))),
                DiagnosticsFixtures.capture(timestamp = now - HOUR, outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.capture(timestamp = now - MINUTE, outcome = CaptureOutcome.FAILED, records = 0, notes = listOf(DiagnosticNote("s", "m")))
            )
        )
        assertEquals(PlatformHealth.OK, health)
    }

    @Test
    fun newerFrameDoesNotTriggerVersionChanged() {
        val health = evaluate(
            listOf(
                DiagnosticsFixtures.capture(timestamp = now - 2 * MINUTE, hostVersion = "10.5.2", outcome = CaptureOutcome.PERSISTED, records = 2),
                DiagnosticsFixtures.frame(timestamp = now - MINUTE, hostApp = DiagnosticsFixtures.ZHIHU)
            )
        )
        assertEquals(PlatformHealth.OK, health)
    }
}
