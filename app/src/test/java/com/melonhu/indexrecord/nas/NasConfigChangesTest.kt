package com.melonhu.indexrecord.nas

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NasConfigChangesTest {
    private val active = NasConfigSnapshot(
        enabled = true, lanBaseUrl = "https://nas.example.com", bearerToken = "test",
        mediaRelayEnabled = true
    )
    private val none = NasConfigChanges(false, false, false, false)

    @Test fun scheduleAndMediaChangesLeaveTheRouteAndUnrelatedWorkersAlone() {
        val schedule = none.copy(sync = true)
        assertEquals(schedule, active.changesTo(active.copy(syncChargingOnly = true)))
        assertEquals(schedule, active.changesTo(active.copy(syncWifiOnly = true)))
        assertEquals(schedule, active.changesTo(active.copy(autoSyncEnabled = false)))
        val media = none.copy(media = true)
        assertEquals(media, active.changesTo(active.copy(mediaRelayEnabled = false)))
        assertEquals(media, active.changesTo(active.copy(mediaRelayWifiOnly = false)))
        assertEquals(none, active.changesTo(active.copy(remoteSearchEnabled = false,
            imageProxyMode = NasImageProxyMode.OFF, detailFallbackEnabled = false)))
    }

    @Test fun pairingAndDisablingInvalidateConnectionWhileBookkeepingIsSilent() {
        val all = NasConfigChanges(true, true, true, false)
        assertEquals(none, active.changesTo(active))
        assertEquals(none, active.changesTo(active.copy(pruneRetentionDays = 7, lastAutoPruneAt = 400)))
        assertEquals(none.copy(startPruning = true), active.changesTo(active.copy(autoPruneEnabled = true)))
        assertEquals(none, active.copy(autoPruneEnabled = true).changesTo(active))
        val paired = NasPairingPayload("", "https://other.example.com", "").applyTo(active)
        assertEquals(active.lanBaseUrl, paired.lanBaseUrl)
        assertEquals(active.bearerToken, paired.bearerToken)
        for (value in listOf(paired, active.copy(enabled = false),
            active.copy(lanBaseUrl = ""), active.copy(bearerToken = "new"))) {
            assertEquals(all, active.changesTo(value))
        }
    }

    @Test fun normalizedAddressAndTokenDoNotForceReconnection() {
        val old = NasSettings.current()
        try {
            NasSettings.update { active }
            val result = NasSettings.update {
                it.copy(lanBaseUrl = "  https://nas.example.com/ ", bearerToken = " test ")
            }
            assertEquals(none, result)
            assertEquals(active, NasSettings.current())
        } finally {
            NasSettings.update { old }
        }
    }

    @Test fun retryUsesResponseStatusAndIgnoresFreeText() = runBlocking {
        for (code in listOf(400, 401, 403, 404, 409, 413, 422)) {
            val failure = NasHttpFailure(code, "请检查请求")
            assertTrue(isNasClientError(failure))
            var attempts = 0
            val result = runCatching {
                NasSyncManager.pushBatchWithRetry(active, emptyList(), emptyList(), "test",
                    maxRetries = 1, backoffMs = longArrayOf(0), publishRetryNotice = false,
                    pushAction = { _, _, _, _ -> attempts++; throw failure },
                    onInvalidateRoute = { fail("unexpected invalidation") })
            }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(1, attempts)
        }
        val busy = NasHttpFailure(503, "proxy failed: HTTP 401")
        assertFalse(isNasClientError(busy))
        assertFalse(isNasClientError(IOException("offline (HTTP 401 from another operation)")))
        assertTrue(isNasClientError(NasArchiveHoldException("changed")))
        assertEquals(SearchIssue.BUSY, searchIssue(busy))
        assertEquals(SearchIssue.PAIRING, searchIssue(NasHttpFailure(401, "配对失效")))
        var attempts = 0
        var invalidations = 0
        NasSyncManager.pushBatchWithRetry(active, emptyList(), emptyList(), "test",
            maxRetries = 1, backoffMs = longArrayOf(0), publishRetryNotice = false,
            pushAction = { _, _, _, _ ->
                if (++attempts == 1) throw busy
                NasPushResponse(0, 0, 0, emptyList(), emptyList(), 0L)
            }, onInvalidateRoute = { invalidations++ })
        assertEquals(2, attempts)
        assertEquals(1, invalidations)
    }
}
