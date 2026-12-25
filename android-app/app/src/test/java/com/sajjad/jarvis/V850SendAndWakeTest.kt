package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.5.0:
 * 1. Standalone EN & FA send commands (with/without "Jarvis" prefix).
 * 2. Duplicate-action guard reset cleanly clears across fresh user turns.
 * 3. Send button coordinate math for full-width & narrow compose bars (LTR & RTL).
 * 4. Expanded fuzzy wake-word matching (EN & FA), lowered VAD onset thresholds,
 *    fast post-speech restart (<= 150ms), and trimmed echo-shield cooldown.
 */
class V850SendAndWakeTest {

    @Test
    fun isStandaloneSendCommand_matchesEnglishAndPersianVariants() {
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send it"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send now"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send message"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("Jarvis send it"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("Hey Jarvis, send now"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("بفرست"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("بفرستش"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("ارسال کن"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("ارسالش کن"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("جارویس بفرستش"))
        assertFalse(UnifiedAgentBrain.isStandaloneSendCommand("send a photo to Ali"))
        assertFalse(UnifiedAgentBrain.isStandaloneSendCommand("open telegram"))
    }

    @Test
    fun resetDuplicateGuardState_advancesGenerationCounter() {
        val before = UnifiedAgentBrain.duplicateGuardResetCounter.get()
        UnifiedAgentBrain.resetDuplicateGuardState()
        val after = UnifiedAgentBrain.duplicateGuardResetCounter.get()
        assertEquals(before + 1, after)
    }

    @Test
    fun computeSendButtonPoint_targetsRightEdgeZoneForLtrAndLeftEdgeForRtl() {
        val sw = 1080
        val sh = 2400
        // Wide compose bar (keyboard closed, Telegram style)
        val (wideX, wideY) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 180, inputTop = 2180, inputRight = 900, inputBottom = 2300,
            screenWidth = sw, screenHeight = sh, isRtl = false
        )
        assertTrue("Expected wideX in [0.85*sw, 0.96*sw], got $wideX", wideX in (sw * 0.85f)..(sw * 0.96f))
        assertEquals(2240f, wideY, 1f)

        // Very wide compose bar (almost touching right edge)
        val (fullX, _) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 120, inputTop = 1400, inputRight = 990, inputBottom = 1520,
            screenWidth = sw, screenHeight = sh, isRtl = false
        )
        assertTrue("Expected fullX in [0.85*sw, 0.96*sw], got $fullX", fullX in (sw * 0.85f)..(sw * 0.96f))

        // RTL compose bar
        val (rtlX, rtlY) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 180, inputTop = 2180, inputRight = 900, inputBottom = 2300,
            screenWidth = sw, screenHeight = sh, isRtl = true
        )
        assertTrue("Expected rtlX in [0.04*sw, 0.15*sw], got $rtlX", rtlX in (sw * 0.04f)..(sw * 0.15f))
        assertEquals(2240f, rtlY, 1f)
    }

    @Test
    fun wakeWordFuzzyMatcher_acceptsEnAndFaVariants() {
        val accepted = listOf(
            "jarvis", "jarviss", "jarviz", "jervis", "jarv", "jarvs", "travis", "harvis",
            "جارویس", "جارویز", "جرویس", "جاروئیس"
        )
        for (tok in accepted) {
            assertTrue("Expected wake match for '$tok'", ProVoiceEngine.isFuzzyWakeWord(tok))
        }
        assertFalse(ProVoiceEngine.isFuzzyWakeWord("telegram"))
        assertFalse(ProVoiceEngine.isFuzzyWakeWord("camera"))
    }

    @Test
    fun wakeThresholdsAndCooldowns_areResponsiveWithoutShouting() {
        assertTrue(ProVoiceEngine.POST_SPEECH_COOLDOWN_MS <= 150L)
        assertTrue(BargeInController.POST_TTS_ECHO_COOLDOWN_MS <= 350L)

        val quietOnset = ProVoiceEngine.computeVadOnsetThreshold(dynamicNoiseFloor = 60.0, isMusicActive = false)
        assertTrue("Expected quiet onset < 120.0, got $quietOnset", quietOnset < 120.0)

        val musicOnset = ProVoiceEngine.computeVadOnsetThreshold(dynamicNoiseFloor = 80.0, isMusicActive = true)
        assertTrue("Expected music onset < 220.0, got $musicOnset", musicOnset < 220.0)
    }
}
