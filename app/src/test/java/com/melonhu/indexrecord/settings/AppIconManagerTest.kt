package com.melonhu.indexrecord.settings

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconManagerTest {

    @Test
    fun allOptionsHaveUniqueKeysAndAliasNames() {
        val entries = AppIconOption.entries
        assertEquals(6, entries.size)
        assertEquals(entries.size, entries.map { it.storageKey }.distinct().size)
        assertEquals(entries.size, entries.map { it.aliasClassName }.distinct().size)
        assertEquals(1, entries.count { it.isManifestDefault })
        assertEquals(AppIconOption.CHRISTMAS_SPHYNX, AppIconOption.DEFAULT)
    }

    @Test
    fun planTransitionsAlwaysEnablesTargetFirstThenDisablesOthers() {
        for (target in AppIconOption.entries) {
            val plan = AppIconManager.planTransitions(target)
            assertEquals(AppIconOption.entries.size, plan.size)
            assertEquals(target, plan.first().option)
            assertTrue(plan.first().enable)
            val rest = plan.drop(1)
            assertEquals(AppIconOption.entries.size - 1, rest.size)
            assertTrue(rest.all { !it.enable && it.option != target })
        }
    }

    @Test
    fun resolveActiveOptionPrefersExplicitEnabledOtherwiseManifestDefault() {
        // Fresh install: all components are in DEFAULT state -> manifest default wins
        val fresh = AppIconManager.resolveActiveOption { PackageManager.COMPONENT_ENABLED_STATE_DEFAULT }
        assertEquals(AppIconOption.CHRISTMAS_SPHYNX, fresh)

        // Switched to pajamas
        val switched = AppIconManager.resolveActiveOption { option ->
            if (option == AppIconOption.KOMOE_PAJAMAS) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        }
        assertEquals(AppIconOption.KOMOE_PAJAMAS, switched)

        // Fallback if somehow all disabled
        val fallback = AppIconManager.resolveActiveOption { PackageManager.COMPONENT_ENABLED_STATE_DISABLED }
        assertEquals(AppIconOption.DEFAULT, fallback)
        assertFalse(AppIconOption.NT22R_DRESS.isManifestDefault)
    }
}
