package com.melonhu.indexrecord.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticAutoIndexModeTest {

    @Test
    fun defaultFromStoredValueIsOff() {
        assertEquals(SemanticAutoIndexMode.OFF, SemanticAutoIndexMode.fromStoredValue(null))
        assertEquals(SemanticAutoIndexMode.OFF, SemanticAutoIndexMode.fromStoredValue(""))
        assertEquals(SemanticAutoIndexMode.OFF, SemanticAutoIndexMode.fromStoredValue("UNKNOWN"))
        assertEquals(SemanticAutoIndexMode.OFF, SemanticAutoIndexMode.fromStoredValue(123))
    }

    @Test
    fun parsesAllModesFromStoredValue() {
        assertEquals(SemanticAutoIndexMode.OFF, SemanticAutoIndexMode.fromStoredValue("OFF"))
        assertEquals(SemanticAutoIndexMode.ON, SemanticAutoIndexMode.fromStoredValue("ON"))
        assertEquals(SemanticAutoIndexMode.CHARGING_ONLY, SemanticAutoIndexMode.fromStoredValue("CHARGING_ONLY"))
    }

    @Test
    fun allowsAutoIndexingFollowsChargingState() {
        assertFalse(SemanticAutoIndexMode.OFF.allowsAutoIndexing(isCharging = false))
        assertFalse(SemanticAutoIndexMode.OFF.allowsAutoIndexing(isCharging = true))

        assertTrue(SemanticAutoIndexMode.ON.allowsAutoIndexing(isCharging = false))
        assertTrue(SemanticAutoIndexMode.ON.allowsAutoIndexing(isCharging = true))

        assertFalse(SemanticAutoIndexMode.CHARGING_ONLY.allowsAutoIndexing(isCharging = false))
        assertTrue(SemanticAutoIndexMode.CHARGING_ONLY.allowsAutoIndexing(isCharging = true))
    }

    @Test
    fun recordSettingsDefaultsToOff() {
        assertEquals(SemanticAutoIndexMode.OFF, RecordSettings.semanticAutoIndexMode.value)
    }
}
