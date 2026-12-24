package com.sajjad.jarvis

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v8.1.0:
 * 1. Routine visible UI actions complete silently (no TTS, no extra LLM wrap-up call).
 * 2. High-stakes actions, Q&A, errors, and disambiguation still speak short reports.
 * 3. Empty reply on done:true is a valid silent completion (never "No reply from AI").
 * 4. Compact system prompt preserves Camera neutrality & honest submit verification.
 */
class V810SilentFastExecutionTest {

    @Test
    fun shouldCompleteSilently_silencesRoutineVisibleActions() {
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("open_camera", "open camera"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("open_app", "open chrome"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("scroll", "scroll down"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("swipe", "swipe left"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("tap", "tap video"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("back", "go back"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("home", "go home"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("type", "search best song 2026"))
        assertTrue(UnifiedAgentBrain.shouldCompleteSilently("done", "open telegram"))
    }

    @Test
    fun shouldCompleteSilently_reportsImportantOutcomesErrorsQuestionsAndDisambiguation() {
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("type", "send hello to Ali"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("done", "reply hello"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("done", "save memory my boss is Ali"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("done", "send email to boss"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("done", "turn on wifi"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("none", "what is the weather?"))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("done", "open camera", isError = true))
        assertFalse(UnifiedAgentBrain.shouldCompleteSilently("open_app", "open music", isAmbiguous = true))
    }

    @Test
    fun isValidSilentDone_acceptsEmptyReplyOnDoneTrue() {
        assertTrue(UnifiedAgentBrain.isValidSilentDone("none", done = true, sanitizedReply = ""))
        assertTrue(UnifiedAgentBrain.isValidSilentDone("open_app", done = true, sanitizedReply = ""))
        assertFalse(UnifiedAgentBrain.isValidSilentDone("none", done = false, sanitizedReply = ""))
        assertFalse(UnifiedAgentBrain.isValidSilentDone("none", done = true, sanitizedReply = "Hello"))
    }

    @Test
    fun prompt_keepsSilentRuleCameraNeutralityAndHonestSubmitVerification() {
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
        assertTrue(prompt.contains("already in field"))
        assertTrue(prompt.contains("no narration"))
        assertTrue(prompt.contains("NEVER return done:true after typing"))
        assertTrue("Expected compact prompt under 220 est tokens", UnifiedAgentBrain.estimateTokens(prompt) < 220)
    }
}
