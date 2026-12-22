package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification suite for OpenJarvis v6.1.0 True Agentic Loop & Anti-Hijack.
 */
class V610TrueAgentTest {

    @Test
    fun antiHijackGuardFlagsCompoundAndGoalCommands() {
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("open camera and swipe to video"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("open telegram and message ali"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("دوربین رو باز کن و برو روی ویدیو"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("open camera video mode"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("scroll down and tap settings"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("swipe to video"))
        assertTrue(LocalCommandRouter.isCompoundOrGoalCommand("what is on my screen"))
    }

    @Test
    fun antiHijackGuardAllowsPureAtomicCommands() {
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("open camera"))
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("battery"))
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("time"))
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("flashlight on"))
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("home"))
        assertFalse(LocalCommandRouter.isCompoundOrGoalCommand("back"))
    }

    @Test
    fun parseResponseParsesSwipeAndDoneBoolean() {
        val json = """{"reply":"Swiping to Video mode, sir.","action":"swipe","done":false,"x":900,"y":1600,"x2":200,"y2":1600,"text":"","label":"Video","direction":"left"}"""
        val decision = UnifiedAgentBrain.parseResponse(json)
        assertEquals("swipe", decision.action)
        assertFalse(decision.done)
        assertEquals(900, decision.x)
        assertEquals(1600, decision.y)
        assertEquals(200, decision.x2)
        assertEquals(1600, decision.y2)
        assertEquals("Video", decision.label)
        assertEquals("left", decision.direction)
        assertEquals("Swiping to Video mode, sir.", decision.reply)

        val doneJson = """{"reply":"Video mode is active, sir.","action":"none","done":true}"""
        val doneDecision = UnifiedAgentBrain.parseResponse(doneJson)
        assertEquals("none", doneDecision.action)
        assertTrue(doneDecision.done)
    }

    @Test
    fun bargeInExplicitStopPhraseMatchesJarvisAndStopInEnAndFa() {
        assertTrue(BargeInController.isExplicitStopPhrase("jarvis"))
        assertTrue(BargeInController.isExplicitStopPhrase("hey jarvis"))
        assertTrue(BargeInController.isExplicitStopPhrase("stop"))
        assertTrue(BargeInController.isExplicitStopPhrase("جارویس"))
        assertTrue(BargeInController.isExplicitStopPhrase("صبر کن"))
        assertTrue(BargeInController.isExplicitStopPhrase("بایست"))
        assertTrue(BargeInController.isExplicitStopPhrase("وایسا"))
        assertFalse(BargeInController.isExplicitStopPhrase("the weather looks nice today"))
    }

    @Test
    fun autonomousStepPromptIncludesGoalHistoryAndSchema() {
        val prompt = UnifiedAgentBrain.buildAutonomousStepPrompt(
            goal = "open camera and swipe to video",
            stepIndex = 1,
            maxSteps = UnifiedAgentBrain.MAX_STEPS,
            stepHistory = listOf("action=open_camera ok=true"),
            screenJson = """{"app":"Camera","elements":"Photo Video"}"""
        )
        assertTrue(prompt.contains("open camera and swipe to video"))
        assertTrue(prompt.contains("Step: 2/${UnifiedAgentBrain.MAX_STEPS}"))
        assertTrue(prompt.contains("action=open_camera ok=true"))
        assertTrue(prompt.contains(""""done":false"""))
        assertTrue(prompt.contains("swipe"))
    }
}
