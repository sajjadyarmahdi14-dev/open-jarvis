package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.4.0:
 * 1. Zero-token app load/splash wait rejects blank/skeleton screens and accepts populated screens.
 * 2. Universal modal/upsell dismiss button detection (EN & FA).
 * 3. Smarter duplicate-action guard allows 1 fallback (GLOBAL_ACTION_BACK) before stopping.
 * 4. Camera shutter node detection & MediaStore capture confirmation.
 * 5. Unchanged-screen LLM call guard for 429 quota protection.
 */
class V840SmartWaitPopupCameraTest {

    @Test
    fun isScreenContentReady_rejectsBlankAndSkeletonScreens() {
        assertFalse(UnifiedAgentBrain.isScreenContentReady(emptyList()))
        assertFalse(
            UnifiedAgentBrain.isScreenContentReady(
                listOf(
                    UnifiedAgentBrain.ScreenItem("Loading...", 100, 200),
                    UnifiedAgentBrain.ScreenItem(" ", 200, 300),
                    UnifiedAgentBrain.ScreenItem("please wait", 300, 400)
                )
            )
        )
        assertFalse(
            UnifiedAgentBrain.isScreenContentReady(
                listOf(
                    UnifiedAgentBrain.ScreenItem("Home", 100, 1800),
                    UnifiedAgentBrain.ScreenItem("Search", 300, 1800)
                )
            )
        )
    }

    @Test
    fun isScreenContentReady_acceptsPopulatedMatchingAppScreen() {
        val populated = listOf(
            UnifiedAgentBrain.ScreenItem("Home", 100, 1800),
            UnifiedAgentBrain.ScreenItem("Shorts", 300, 1800),
            UnifiedAgentBrain.ScreenItem("Search", 900, 150)
        )
        assertTrue(UnifiedAgentBrain.isScreenContentReady(populated, "com.google.android.youtube", "com.google.android.youtube"))
        assertFalse(UnifiedAgentBrain.isScreenContentReady(populated, "com.miui.home", "com.google.android.youtube"))
    }

    @Test
    fun popupDismissDetection_matchesEnglishAndPersianDismissControls() {
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("Close", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("", "Not now"))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("Skip", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("No thanks", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("Maybe later", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("بستن", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("رد کردن", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("بعداً", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("نه ممنون", ""))
        assertTrue(UnifiedAgentBrain.isPopupDismissNode("", "", "com.google.android.apps.youtube.music:id/close_button"))
        assertFalse(UnifiedAgentBrain.isPopupDismissNode("Play music", "Start playlist"))
        assertFalse(UnifiedAgentBrain.isPopupDismissNode("Get another trial of Music Premium and close your ears to ads", ""))

        val hit = UnifiedAgentBrain.findDismissPopupItem(
            listOf(
                UnifiedAgentBrain.ScreenItem("Try it again", 540, 1600),
                UnifiedAgentBrain.ScreenItem("Close", 960, 180)
            )
        )
        assertNotNull(hit)
        assertEquals("Close", hit?.label)
        assertNull(
            UnifiedAgentBrain.findDismissPopupItem(
                listOf(UnifiedAgentBrain.ScreenItem("Home", 100, 1800))
            )
        )
    }

    @Test
    fun duplicateFallbackGuard_allowsOneAlternateFallbackBeforeStopping() {
        assertTrue(UnifiedAgentBrain.shouldAllowDuplicateFallback(duplicateHits = 1, fallbackAlreadyTried = false))
        assertFalse(UnifiedAgentBrain.shouldAllowDuplicateFallback(duplicateHits = 1, fallbackAlreadyTried = true))
        assertFalse(UnifiedAgentBrain.shouldAllowDuplicateFallback(duplicateHits = 2, fallbackAlreadyTried = true))
        assertFalse(UnifiedAgentBrain.shouldAllowDuplicateFallback(duplicateHits = 0, fallbackAlreadyTried = false))
    }

    @Test
    fun cameraShutterAndCaptureConfirmation_behaveHonestly() {
        assertTrue(UnifiedAgentBrain.isCameraShutterLabel("Shutter button"))
        assertTrue(UnifiedAgentBrain.isCameraShutterLabel("Take photo"))
        assertTrue(UnifiedAgentBrain.isCameraShutterLabel("", "com.android.camera:id/btn_shutter"))
        assertTrue(UnifiedAgentBrain.isCameraShutterLabel("دکمه عکس"))
        assertFalse(UnifiedAgentBrain.isCameraShutterLabel("Gallery", "com.android.camera:id/thumbnail"))

        assertTrue(UnifiedAgentBrain.goalWantsPhotoCapture("take a photo"))
        assertTrue(UnifiedAgentBrain.goalWantsPhotoCapture("عکس بگیر"))
        assertFalse(UnifiedAgentBrain.goalWantsPhotoCapture("open gallery"))

        assertTrue(UnifiedAgentBrain.isCaptureConfirmed(beforeId = 100L, afterId = 101L, beforeSec = 5000L, afterSec = 5001L))
        assertFalse(UnifiedAgentBrain.isCaptureConfirmed(beforeId = 100L, afterId = 100L, beforeSec = 5000L, afterSec = 4999L))
        assertFalse(UnifiedAgentBrain.isCaptureConfirmed(beforeId = -1L, afterId = -1L, beforeSec = 5000L, afterSec = 0L))
    }

    @Test
    fun unchangedScreenLlmGuard_blocksRedundantQuotaBurningCalls() {
        assertTrue(UnifiedAgentBrain.shouldSkipUnchangedScreenLlmCall("sig123", "sig123", consecutiveFailures = 1))
        assertFalse(UnifiedAgentBrain.shouldSkipUnchangedScreenLlmCall("sig123", "sig456", consecutiveFailures = 1))
        assertFalse(UnifiedAgentBrain.shouldSkipUnchangedScreenLlmCall("sig123", "sig123", consecutiveFailures = 0))
        assertFalse(UnifiedAgentBrain.shouldSkipUnchangedScreenLlmCall("", "", consecutiveFailures = 2))
    }
}
