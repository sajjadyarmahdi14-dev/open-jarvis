package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v7.1.0:
 * 1. Already-typed verification detects text already in editable/search field so re-typing is skipped.
 * 2. Neutral global prompt has zero Camera "Video mode" / "swipe to video" bias.
 * 3. Longer EN/FA stop sentences trigger hard stop immediately.
 * 4. MAX_CONSECUTIVE_STALLS is lowered to 3.
 */
class V710SmartVerifyAndStopTest {

    @Test
    fun isTextAlreadyPresentInField_matchesNormalizedSubstringAndExactText() {
        assertTrue(UnifiedAgentBrain.isTextAlreadyPresentInField("the best song in 2026", "the best song in 2026"))
        assertTrue(UnifiedAgentBrain.isTextAlreadyPresentInField("  The Best   Song in 2026 ", "the best song in 2026"))
        assertTrue(UnifiedAgentBrain.isTextAlreadyPresentInField("Search: the best song in 2026", "best song in 2026"))
        assertFalse(UnifiedAgentBrain.isTextAlreadyPresentInField("Search...", "the best song in 2026"))
        assertFalse(UnifiedAgentBrain.isTextAlreadyPresentInField("", "hello"))
        assertFalse(UnifiedAgentBrain.isTextAlreadyPresentInField("hello", ""))
    }

    @Test
    fun goalWantsSubmitOrEnter_detectsSearchEnterAndSendGoals() {
        assertTrue(UnifiedAgentBrain.goalWantsSubmitOrEnter("search the best song in 2026 and enter it"))
        assertTrue(UnifiedAgentBrain.goalWantsSubmitOrEnter("type hello and send"))
        assertTrue(UnifiedAgentBrain.goalWantsSubmitOrEnter("جستجو بهترین آهنگ"))
        assertTrue(UnifiedAgentBrain.goalWantsSubmitOrEnter("سلام بفرست"))
        assertFalse(UnifiedAgentBrain.goalWantsSubmitOrEnter("open camera"))
    }

    @Test
    fun globalPrompt_isNeutralWithNoCameraVideoBias() {
        val prompt = UnifiedAgentBrain.buildAutonomousStepPrompt(
            goal = "open camera",
            stepIndex = 0,
            maxSteps = UnifiedAgentBrain.MAX_STEPS,
            stepHistory = emptyList(),
            screenJson = "",
            currentPackage = "com.android.camera"
        )
        assertFalse(prompt.contains("swipe to video"))
        assertFalse(prompt.contains("Video mode"))
        assertFalse(prompt.contains("NEVER open Gallery"))
        assertTrue(prompt.contains("STAY in CURRENT app"))
        assertTrue(prompt.contains("already in the field"))
        assertTrue(prompt.contains("done:true"))
        assertTrue("Expected compact prompt under 220 est tokens", UnifiedAgentBrain.estimateTokens(prompt) < 220)
    }

    @Test
    fun isHardStopCommand_catchesLongNaturalEnglishAndPersianStopSentences() {
        assertTrue(BargeInController.isHardStopCommand("Jarvis stop, you have already done that"))
        assertTrue(BargeInController.isHardStopCommand("stop doing that it's already done"))
        assertTrue(BargeInController.isHardStopCommand("please cancel that"))
        assertTrue(BargeInController.isHardStopCommand("that's enough"))
        assertTrue(BargeInController.isHardStopCommand("جارویس استاپ دیگه تمومه"))
        assertTrue(BargeInController.isHardStopCommand("دیگه تمومه"))
        assertTrue(BargeInController.isHardStopCommand("انجام شد"))
        assertFalse(BargeInController.isHardStopCommand("open chrome"))
        assertFalse(BargeInController.isHardStopCommand("jarvis"))
    }

    @Test
    fun maxConsecutiveStalls_isThree() {
        assertEquals(3, UnifiedAgentBrain.MAX_CONSECUTIVE_STALLS)
    }
}
