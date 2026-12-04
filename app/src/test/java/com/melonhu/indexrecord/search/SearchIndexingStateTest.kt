package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexingStateTest {

    private val readyModel = ModelDownloadState(status = ModelDownloadStatus.READY)

    @Test
    fun defaultStateIsAutoIndexOffAndCannotRunSemantic() {
        val state = SearchIndexingState(
            modelDownloadState = readyModel,
            pendingTextCount = 10
        )
        assertFalse(state.isSemanticAutoAllowed)
        assertFalse(state.canRunSemanticNow)
        assertTrue(state.isSemanticWaitingForPolicy)
    }

    @Test
    fun chargingOnlyRespectsChargingAndManualOverride() {
        val unplugged = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.CHARGING_ONLY,
            isCharging = false,
            modelDownloadState = readyModel,
            pendingTextCount = 5
        )
        assertFalse(unplugged.isSemanticAutoAllowed)
        assertFalse(unplugged.canRunSemanticNow)
        assertTrue(unplugged.isSemanticWaitingForPolicy)

        val plugged = unplugged.copy(isCharging = true)
        assertTrue(plugged.isSemanticAutoAllowed)
        assertTrue(plugged.canRunSemanticNow)
        assertFalse(plugged.isSemanticWaitingForPolicy)

        val manual = unplugged.copy(isManualSemanticIndexing = true)
        assertFalse(manual.isSemanticAutoAllowed)
        assertTrue(manual.canRunSemanticNow)
        assertFalse(manual.isSemanticWaitingForPolicy)

        val pausedWhilePlugged = plugged.copy(isPaused = true)
        assertFalse(pausedWhilePlugged.canRunSemanticNow)
        assertFalse(pausedWhilePlugged.isSemanticWaitingForPolicy)
    }

    @Test
    fun waitingForPolicyRequiresReadyModelAndPendingSemanticWork() {
        val noModel = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.OFF,
            modelDownloadState = ModelDownloadState(status = ModelDownloadStatus.NOT_DOWNLOADED),
            pendingTextCount = 10
        )
        assertFalse(noModel.isSemanticWaitingForPolicy)

        val nothingPending = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.OFF,
            modelDownloadState = readyModel,
            pendingTextCount = 0,
            pendingImageVecCount = 0
        )
        assertFalse(nothingPending.isSemanticWaitingForPolicy)

        val onlyImagePending = nothingPending.copy(pendingImageVecCount = 3)
        assertTrue(onlyImagePending.isSemanticWaitingForPolicy)
    }

    @Test
    fun imageAutoIndexPolicyRespectsWifiAndManualOverride() {
        val defaultOff = SearchIndexingState(pendingDownloadCount = 4)
        assertFalse(defaultOff.isImageAutoAllowed)
        assertFalse(defaultOff.canRunImageNow)
        assertTrue(defaultOff.isImageWaitingForPolicy)
        assertTrue(defaultOff.isAnyWaitingForPolicy)

        val wifiOnlyDisconnected = SearchIndexingState(
            imageAutoIndexMode = ImageAutoIndexMode.WIFI_ONLY,
            isWifiConnected = false,
            pendingOcrCount = 2
        )
        assertFalse(wifiOnlyDisconnected.isImageAutoAllowed)
        assertFalse(wifiOnlyDisconnected.canRunImageNow)
        assertTrue(wifiOnlyDisconnected.isImageWaitingForPolicy)

        val wifiOnlyConnected = wifiOnlyDisconnected.copy(isWifiConnected = true)
        assertTrue(wifiOnlyConnected.isImageAutoAllowed)
        assertTrue(wifiOnlyConnected.canRunImageNow)
        assertFalse(wifiOnlyConnected.isImageWaitingForPolicy)

        val manualImage = wifiOnlyDisconnected.copy(isManualImageIndexing = true)
        assertFalse(manualImage.isImageAutoAllowed)
        assertTrue(manualImage.canRunImageNow)
        assertFalse(manualImage.isImageWaitingForPolicy)
    }

    @Test
    fun screenOffPolicyAndKeepAliveFollowScreenAndQueueState() {
        val screenOnPending = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.SCREEN_OFF_ONLY,
            isScreenOff = false,
            modelDownloadState = readyModel,
            pendingTextCount = 8
        )
        assertFalse(screenOnPending.isSemanticAutoAllowed)
        assertFalse(screenOnPending.canRunSemanticNow)
        assertTrue(screenOnPending.isSemanticWaitingForPolicy)
        assertFalse(screenOnPending.shouldRunScreenOffKeepAlive)

        val screenOffPending = screenOnPending.copy(isScreenOff = true)
        assertTrue(screenOffPending.isSemanticAutoAllowed)
        assertTrue(screenOffPending.canRunSemanticNow)
        assertFalse(screenOffPending.isSemanticWaitingForPolicy)
        assertTrue(screenOffPending.shouldRunScreenOffKeepAlive)

        val screenOffDrained = screenOffPending.copy(pendingTextCount = 0)
        assertFalse(screenOffDrained.shouldRunScreenOffKeepAlive)

        val screenOffChargingUnplugged = screenOffPending.copy(
            autoIndexMode = SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING,
            isCharging = false
        )
        assertFalse(screenOffChargingUnplugged.isSemanticAutoAllowed)
        assertFalse(screenOffChargingUnplugged.shouldRunScreenOffKeepAlive)

        val screenOffChargingPlugged = screenOffChargingUnplugged.copy(isCharging = true)
        assertTrue(screenOffChargingPlugged.isSemanticAutoAllowed)
        assertTrue(screenOffChargingPlugged.shouldRunScreenOffKeepAlive)

        val screenOffImageWifi = SearchIndexingState(
            imageAutoIndexMode = ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY,
            isWifiConnected = true,
            isScreenOff = true,
            pendingDownloadCount = 3
        )
        assertTrue(screenOffImageWifi.isImageAutoAllowed)
        assertTrue(screenOffImageWifi.shouldRunScreenOffKeepAlive)
        assertFalse(screenOffImageWifi.copy(isScreenOff = false).shouldRunScreenOffKeepAlive)
    }
}
