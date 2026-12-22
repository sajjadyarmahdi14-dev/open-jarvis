package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for OpenJarvis v6.5.0 real-device fixes:
 * 1. Raw `[ACTION:...]` tag sanitization for TTS and Dynamic Island captions.
 * 2. Strict ONLINE routing (bypassing LocalCommandRouter / legacy chat stream) for "go to images", "google hello", and multi-clause goals.
 * 3. Patient silence tolerance (>= 3000ms) and segmented partial transcript accumulation.
 * 4. Compact subtle idle Dynamic Island pill and Sticker Pilot label-tap bubble text.
 */
class V650RealRoutingAndMicTest {

    @Test
    fun stripRawActionTags_removesLaunchAppAndUnclosedTags() {
        val raw = "[ACTION:launchApp|target=Gallery]"
        assertEquals("", UnifiedAgentBrain.stripRawActionTags(raw))

        val mixed = "Opening it now. [ACTION:launchApp|target=Gallery]"
        assertEquals("Opening it now.", UnifiedAgentBrain.stripRawActionTags(mixed))

        val unclosed = "One moment [ACTION:launchApp|target=Gallery"
        assertEquals("One moment", UnifiedAgentBrain.stripRawActionTags(unclosed))
    }

    @Test
    fun dynamicIsland_sanitizesRawActionCaptionAndUsesCompactIdleWidth() {
        val working = DynamicIslandOverlay.resolveSnapshot(
            DynamicIslandOverlay.IslandState.WORKING,
            "[ACTION:launchApp|target=Gallery]"
        )
        assertFalse(working.caption.contains("ACTION"))
        assertFalse(working.caption.contains("launchApp"))
        assertEquals("Checking screen...", working.caption)

        val idle = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.IDLE)
        assertEquals(44f, idle.targetWidthDp, 0.01f)
    }

    @Test
    fun onlineRoutingMode_bypassesLocalShortcutsForAllUtterances() {
        assertEquals(
            NetworkMonitor.RoutingMode.ONLINE_AI_ONLY,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = true, hasHealthyApiKey = true)
        )
        assertEquals(
            NetworkMonitor.RoutingMode.OFFLINE_LOCAL,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = false, hasHealthyApiKey = true)
        )
        assertEquals(
            NetworkMonitor.RoutingMode.OFFLINE_LOCAL,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = true, hasHealthyApiKey = false)
        )
    }

    @Test
    fun speechRecognizer_hasPatientSilenceThresholdsForMultiClauseCommands() {
        assertTrue(NativeSpeechRecognizerManager.DEFAULT_COMPLETE_SILENCE_MS >= 3000L)
        assertTrue(NativeSpeechRecognizerManager.PERSIAN_COMPLETE_SILENCE_MS >= 3000L)
        assertTrue(NativeSpeechRecognizerManager.POSSIBLY_COMPLETE_SILENCE_MS >= 3000L)
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("en-US"))
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("fa-IR"))
    }

    @Test
    fun accumulatePartialTranscript_preservesEarlierClauseOnReset() {
        val first = "open chrome and google the song hello"
        val resetTail = "go to images"
        val merged = NativeSpeechRecognizerManager.accumulatePartialTranscript(first, resetTail)
        assertTrue(merged.contains("open chrome"))
        assertTrue(merged.contains("go to images"))

        val growing = "open chrome and google the song hello and go to images"
        assertEquals(growing, NativeSpeechRecognizerManager.accumulatePartialTranscript(first, growing))
    }

    @Test
    fun stickerPilot_formatsLabelTapBubbleText() {
        assertEquals(
            "Tapping Images",
            StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.TAPPING, "Tapping Images")
        )
        assertEquals(
            "Thinking...",
            StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.THINKING, "Thinking...")
        )
    }

    @Test
    fun bargeIn_recognizesEnglishAndPersianStopPhrases() {
        assertTrue(BargeInController.isExplicitStopPhrase("stop"))
        assertTrue(BargeInController.isExplicitStopPhrase("jarvis"))
        assertTrue(BargeInController.isExplicitStopPhrase("بایست"))
        assertTrue(BargeInController.isExplicitStopPhrase("وایسا"))
    }
}
