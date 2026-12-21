package com.melonhu.indexrecord.settings

import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT as DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED as DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED as ENABLED
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class AppIconUpgradeTest {
    @Test fun eitherFollowOrPinSurvivesAllTransitions() {
        val choices = AppIconOption.entries.toList() + null
        for (from in choices) for (to in choices) {
            val active = AppIconOption.entries.associateWith { DEFAULT }.toMutableMap()
            fun visible(default: AppIconOption) = active.keys.filter { icon ->
                active[icon] == ENABLED || (active[icon] == DEFAULT && icon == default)
            }
            active.putAll(AppIconManager.changes(from, active::getValue))
            for ((key, value) in AppIconManager.changes(to, active::getValue)) {
                active[key] = value
                assertTrue(visible(AppIconOption.DEFAULT).isNotEmpty())
            }
            assertEquals(listOf(to ?: AppIconOption.DEFAULT), visible(AppIconOption.DEFAULT))
            assertEquals(listOf(to ?: AppIconOption.CLASSIC), visible(AppIconOption.CLASSIC))
            assertTrue(AppIconManager.changes(to, active::getValue).isEmpty())
        }
    }

    @Test fun manifestAndExistingDesktopEntryNamesStayInSync() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val aliases = doc.getElementsByTagName("activity-alias")
        assertEquals(AppIconOption.entries.size, aliases.length)
        val found = (0 until aliases.length).map {
            val entry = aliases.item(it) as Element
            assertEquals(".MainActivity", entry.getAttribute("android:targetActivity"))
            assertEquals("true", entry.getAttribute("android:exported"))
            val name = "com.melonhu.indexrecord" + entry.getAttribute("android:name")
            val option = AppIconOption.entries.single { o -> o.aliasClassName == name }
            assertEquals(option.isManifestDefault, entry.getAttribute("android:enabled") == "true")
            assertEquals("android.intent.category.LAUNCHER",
                (entry.getElementsByTagName("category").item(0) as Element).getAttribute("android:name"))
            name.substringAfterLast('.')
        }
        assertEquals(setOf("LauncherDefault","LauncherClassic","LauncherNt22r","LauncherPajamas","LauncherKimono","LauncherCheerleader"), found.toSet())
    }
}
