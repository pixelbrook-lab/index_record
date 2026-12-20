package com.melonhu.indexrecord.nas

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NasArchiveBindingTest {
    @get:Rule val temp = TemporaryFolder()
    private val cfg = NasConfigSnapshot(
        enabled = true, lanBaseUrl = "http://127.0.0.1:8787", bearerToken = "test-only"
    )
    private val a = NasArchiveIdentity("9552e3e4-cb04-4f24-b253-80de49228808", 9, 16, 2)
    private val b = a.copy(id = "30f9ede3-2e1b-4513-9adb-cc8873e77e4c", generation = 1, records = 0, snapshots = 0)
    private val file get() = File(temp.root, "binding.json")
    private fun binding() = NasArchiveBinding(file)
    private fun refused(block: () -> Unit) {
        try { block(); fail("unexpected write") } catch (_: NasArchiveHoldException) { }
    }

    @Test fun sameEndpointEmptyLibraryNeverReusesOldReceipts() {
        val first = binding()
        assertEquals(ArchiveCondition.READY, first.observe(cfg, a, 0, 0))
        assertEquals(a, first.requireWrite(cfg))
        val next = binding()
        assertEquals(ArchiveCondition.CHANGED, next.observe(cfg, b, 16, 2))
        refused { next.requireWrite(cfg) }
        assertFalse(next.allowsRead(cfg))
        assertEquals(a.id, next.state.value.bound?.id)
        assertFalse(next.canPrune(cfg))
        // Returning to A before the user accepts B must keep A's receipts.
        assertEquals(ArchiveCondition.READY, next.observe(cfg, a, 16, 2))
        assertTrue(next.canPrune(cfg))
    }

    @Test fun locationAndCredentialRotationRequireProbeButDoNotReplaceTheLibrary() {
        val session = binding()
        session.observe(cfg, a, 0, 0)
        val changed = cfg.copy(wanBaseUrl = "https://example.com", bearerToken = "rotated-secret")
        refused { session.requireWrite(changed) }
        assertEquals(ArchiveCondition.READY, session.observe(changed, a, 16, 2))
        assertTrue(session.canPrune(changed))
        assertFalse(file.readText().contains("rotated-secret"))
        assertFalse(file.readText().contains("127.0.0.1"))
        assertFalse(file.readText().contains("example.com"))
    }

    @Test fun acknowledgementsTrackGenerationAndRejectRollbackOrShrinkEvenWithSameId() {
        val session = binding()
        session.observe(cfg, a, 0, 0)
        val newer = a.copy(generation = 23, snapshots = 20)
        session.acceptPush(cfg, a, newer)
        assertEquals(newer, session.requireWrite(cfg))
        assertEquals(ArchiveCondition.ROLLED_BACK, binding().observe(cfg, a, 16, 2))
        assertEquals(ArchiveCondition.ROLLED_BACK, session.observe(cfg, newer.copy(generation=24, records=15), 15, 2))
        refused { session.requireWrite(cfg) }
        assertEquals(ArchiveCondition.ROLLED_BACK, session.observe(cfg, newer, 16, 25))
        assertFalse(session.canPrune(cfg))
    }

    @Test fun badOrInterruptedRebindingAlwaysRequiresAnExplicitReview() {
        val session = binding()
        session.observe(cfg, a, 0, 0)
        session.observe(cfg, b, 16, 2)
        assertThrows(IllegalStateException::class.java) {
            session.rebind(cfg, b) { error("simulated interruption") }
        }
        val restarted = binding()
        assertEquals(ArchiveCondition.INTERRUPTED, restarted.observe(cfg, b, 0, 0))
        refused { restarted.requireWrite(cfg) }
        restarted.rebind(cfg, b) { }
        assertEquals(b, restarted.requireWrite(cfg))
        file.writeText("{")
        assertEquals(ArchiveCondition.INTERRUPTED, binding().observe(cfg, a, 0, 0))
    }

    @Test fun firstUpgradeCannotSimplyApproveTheOldCursorAndNeitherCanALegacyServer() {
        val session = binding()
        assertEquals(ArchiveCondition.MIGRATING, session.observe(cfg, a, 14, 1))
        refused { session.requireWrite(cfg) }
        assertFalse(session.canPrune(cfg))
        assertEquals(ArchiveCondition.ROLLED_BACK, session.observe(cfg, b, 14, 1))
        session.observe(cfg, a, 14, 1)
        session.rebind(cfg, a) { }
        val old = NasArchiveIdentity.legacy(cfg, 16, 2)
        assertEquals(ArchiveCondition.LEGACY_BLOCKED, session.observe(cfg, old, 14, 1))
        refused { session.requireWrite(cfg) }
    }

    @Test fun changedReplyAndMissingWireIdentityCannotAdvanceTheLedger() {
        val session = binding()
        session.observe(cfg, a, 0, 0)
        refused { session.acceptPush(cfg, a, b) }
        refused { session.requireWrite(cfg) }
        session.observe(cfg, a, 0, 0)
        refused { session.acceptPush(cfg, a, null) }
        assertFalse(session.canPrune(cfg))
    }

    @Test fun parsesOnlyCompleteAndValidWireIdentity() {
        fun parse(text: String) = NasArchiveIdentity.parse(JsonParser.parseString(text).asJsonObject)
        assertNull(parse("""{"recordsCount":1}"""))
        val example = """{"archiveId":"${a.id}","archiveGeneration":9,"recordsCount":16,"snapshotsCount":2}"""
        assertEquals(a, parse(example))
        for (bad in listOf(example.replace(a.id, "other"), example.replace(":9", ":-1"),
            example.replace(":9", ":9.2"), example.replace("snapshotsCount", "nope"))) {
            assertTrue(runCatching { parse(bad) }.isFailure)
        }
    }

    @Test fun changingConfigurationWhileSavingCannotActivateTheOldJournal() {
        val session = binding()
        session.observe(cfg, a, 0, 0)
        session.observe(cfg, b, 16, 2)
        assertThrows(IllegalStateException::class.java) {
            session.rebind(cfg, b) { session.invalidate() }
        }
        refused { session.requireWrite(cfg) }
        assertEquals(ArchiveCondition.INTERRUPTED, binding().observe(cfg, b, 0, 0))
    }

    @Test fun sameGenerationDoesNotExcuseLostSnapshotsOrAnInterruptedCursor() {
        val gate = binding()
        gate.observe(cfg, a, 0, 0)
        assertEquals(ArchiveCondition.ROLLED_BACK, gate.observe(cfg, a.copy(snapshots = 0), 16, 0))
        assertFalse(gate.canPrune(cfg))
        assertEquals(ArchiveCondition.INTERRUPTED, gate.observe(cfg, a, 0, 0, forceReview = true))
        refused { gate.requireWrite(cfg) }
    }

    @Test fun staleStatusCannotAuthorizeAnEarlierArchive() {
        val gate = binding()
        gate.observe(cfg, a, 0, 0)
        val revision = gate.revision
        gate.observe(cfg, b, 16, 2)
        assertEquals(ArchiveCondition.CHANGED, gate.observe(cfg, a, 0, 0, revision))
        assertFalse(gate.canPrune(cfg))
        refused { gate.requireWrite(cfg) }
    }

    @Test fun oldReceiptsDoNotImplyZeroReceived() {
        fun parse(s: String) = NasApiClient.parseSyncStatusResponse(s, NasResolvedEndpoint.Route.LAN,
            cfg.lanBaseUrl, 2L).receipt!!
        val old = parse("""{"lastBatch":{"records_received":118,"snapshots_inserted":0}}""")
        val split = parse("""{"lastBatch":{"records_received":118,"snapshots_received":0}}""")
        val replay = parse("""{"lastBatch":{"snapshots_received":118,"snapshots_skipped":118}}""")
        assertNull(old.snapshots)
        assertTrue(old.summary().contains("旧版"))
        assertTrue(split.summary().contains("未携带"))
        assertTrue(replay.summary().contains("已有 118"))
    }
}
