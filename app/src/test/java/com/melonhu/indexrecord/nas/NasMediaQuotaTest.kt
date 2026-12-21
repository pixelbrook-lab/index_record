package com.melonhu.indexrecord.nas

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NasMediaQuotaTest {
    @get:Rule val root = TemporaryFolder()
    private val relay = NasMediaRelayManager
    private val started = System.currentTimeMillis()

    @After fun reset() = relay.resetForTest()

    private fun publish(token: Int, size: Long = 32L): Int {
        val bin = root.root.resolve("$token.bin")
        RandomAccessFile(bin, "rw").use { it.setLength(size) }
        check(bin.setLastModified(started + token * 1000L))
        root.root.resolve("$token.meta.part").writeText("https://test.example.com/$token.png\nimage/png\nsample")
        return relay.publishStagedItem(root.root, token.toString())
    }

    @Test fun concurrentWritersEnforceFileLimitAndKeepNewestCompleteItems() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..125).map { n -> pool.submit<Int> { publish(n) } }
            jobs.forEach { assertTrue(it.get(20, TimeUnit.SECONDS) in 1..120) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(120, relay.stats.value.pendingCount)
        assertEquals((6..125).map { it.toString() }, relay.listStagedItems(root.root).map { it.token })
    }

    @Test fun externalEvictionAndRestartReconcileFromDiskBeforeDiscardingAnything() {
        val mib = 1024L * 1024L
        assertEquals(1, publish(1, 32*mib))
        assertEquals(2, publish(2, 32*mib))
        assertTrue(root.root.resolve("2.bin").delete())
        assertEquals(2, publish(3, 5*mib))
        assertTrue(root.root.resolve("1.bin").isFile)
        assertFalse(root.root.resolve("2.meta").exists())
        relay.resetForTest()
        assertEquals(3, publish(4, 20*mib))
        assertEquals(3, publish(5, 10*mib))
        assertEquals(listOf("3", "4", "5"), relay.listStagedItems(root.root).map { it.token })
    }

    @Test fun onlyRelayOrConnectionChangesCanInterruptAnUpload() = kotlinx.coroutines.runBlocking {
        val base = NasConfigSnapshot(enabled = true, lanBaseUrl = "https://nas.example.com",
            bearerToken = "test", mediaRelayEnabled = true)
        var cfg = base
        var calls = 0
        suspend fun upload(next: NasConfigSnapshot) {
            relay.drainDirectoryLocked(root.root, { cfg }, { true }, { _, _ -> emptySet() },
                { _, _ ->
                    calls++
                    cfg = next
                    NasMediaUploadResult(ok = true)
                })
        }
        publish(1)
        upload(base.copy(syncChargingOnly = true))
        assertEquals(1, calls)
        assertTrue(relay.listStagedItems(root.root).isEmpty())
        publish(2)
        upload(base.copy(bearerToken = "other"))
        assertEquals(2, calls)
        assertEquals(listOf("2"), relay.listStagedItems(root.root).map { it.token })
    }

    @Test fun pendingFilesWithoutPublishedMetadataDoNotCountAsReady() {
        assertEquals(1, publish(1))
        assertEquals(2, publish(2))
        val active = File(root.root, "active.bin").apply { writeText("still writing") }
        val stale = File(root.root, "stale.bin").apply { writeText("orphan"); setLastModified(1L) }
        assertEquals(2, relay.enforceStagingQuota(root.root))
        assertTrue(active.exists())
        assertFalse(stale.exists())
        assertEquals(2, relay.stats.value.pendingCount)
    }
}
