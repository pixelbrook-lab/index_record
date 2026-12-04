package com.melonhu.indexrecord.logic.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class AutoBackupPolicyTest {
    private val hour = 3_600_000L
    private val now = 1_700_000_000_000L
    private val enabled = AutoBackupConfig(enabled = true, intervalHours = 24)

    @Test
    fun disabledConfigNeverRuns() {
        assertFalse(AutoBackupPolicy.isDue(AutoBackupConfig(enabled = false), now, 0L))
    }

    @Test
    fun firstRunIsAlwaysDue() {
        assertTrue(AutoBackupPolicy.isDue(enabled, now, 0L))
    }

    @Test
    fun notDueOneSecondBeforeInterval() {
        assertFalse(AutoBackupPolicy.isDue(enabled, now, now - 24 * hour + 1_000))
    }

    @Test
    fun dueExactlyAtInterval() {
        assertTrue(AutoBackupPolicy.isDue(enabled, now, now - 24 * hour))
    }

    @Test
    fun clockRollbackTriggersRunAgain() {
        assertTrue(AutoBackupPolicy.isDue(enabled, now, now + hour))
    }

    @Test
    fun intervalIsClampedToSaneRange() {
        assertEquals(1, AutoBackupPolicy.normalizeInterval(0))
        assertEquals(1, AutoBackupPolicy.normalizeInterval(-5))
        assertEquals(168, AutoBackupPolicy.normalizeInterval(9_999))
        assertEquals(6, AutoBackupPolicy.normalizeInterval(6))
    }

    @Test
    fun nextDueAtReturnsNullWhenNeverBackedUp() {
        assertNull(AutoBackupPolicy.nextDueAt(enabled, 0L))
        assertNull(AutoBackupPolicy.nextDueAt(AutoBackupConfig(enabled = false), now))
        assertEquals(now + 6 * hour, AutoBackupPolicy.nextDueAt(AutoBackupConfig(enabled = true, intervalHours = 6), now))
    }

    @Test
    fun archiveNameDistinguishesFullAndDelta() {
        val zone = ZoneId.of("Asia/Shanghai")
        val full = AutoBackupPolicy.archiveFileName(now, incremental = false, zone = zone)
        val delta = AutoBackupPolicy.archiveFileName(now, incremental = true, zone = zone)
        assertTrue(full.startsWith("index_record_backup_full_"))
        assertTrue(delta.startsWith("index_record_backup_delta_"))
        assertTrue(full.endsWith(".zip"))
        assertEquals(full.removePrefix("index_record_backup_full_"), delta.removePrefix("index_record_backup_delta_"))
    }
}
