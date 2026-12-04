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
        assertEquals(SemanticAutoIndexMode.SCREEN_OFF_ONLY, SemanticAutoIndexMode.fromStoredValue("SCREEN_OFF_ONLY"))
        assertEquals(SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING, SemanticAutoIndexMode.fromStoredValue("SCREEN_OFF_AND_CHARGING"))
    }

    @Test
    fun allowsAutoIndexingFollowsChargingAndScreenState() {
        assertFalse(SemanticAutoIndexMode.OFF.allowsAutoIndexing(isCharging = false, isScreenOff = false))
        assertFalse(SemanticAutoIndexMode.OFF.allowsAutoIndexing(isCharging = true, isScreenOff = true))

        assertTrue(SemanticAutoIndexMode.ON.allowsAutoIndexing(isCharging = false, isScreenOff = false))
        assertTrue(SemanticAutoIndexMode.ON.allowsAutoIndexing(isCharging = true, isScreenOff = true))

        assertFalse(SemanticAutoIndexMode.CHARGING_ONLY.allowsAutoIndexing(isCharging = false, isScreenOff = true))
        assertTrue(SemanticAutoIndexMode.CHARGING_ONLY.allowsAutoIndexing(isCharging = true, isScreenOff = false))

        assertFalse(SemanticAutoIndexMode.SCREEN_OFF_ONLY.allowsAutoIndexing(isCharging = true, isScreenOff = false))
        assertTrue(SemanticAutoIndexMode.SCREEN_OFF_ONLY.allowsAutoIndexing(isCharging = false, isScreenOff = true))

        assertFalse(SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING.allowsAutoIndexing(isCharging = true, isScreenOff = false))
        assertFalse(SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING.allowsAutoIndexing(isCharging = false, isScreenOff = true))
        assertTrue(SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING.allowsAutoIndexing(isCharging = true, isScreenOff = true))

        assertFalse(SemanticAutoIndexMode.OFF.requiresScreenOff)
        assertFalse(SemanticAutoIndexMode.CHARGING_ONLY.requiresScreenOff)
        assertTrue(SemanticAutoIndexMode.SCREEN_OFF_ONLY.requiresScreenOff)
        assertTrue(SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING.requiresScreenOff)
    }

    @Test
    fun recordSettingsDefaultsToOff() {
        assertEquals(SemanticAutoIndexMode.OFF, RecordSettings.semanticAutoIndexMode.value)
    }
}
