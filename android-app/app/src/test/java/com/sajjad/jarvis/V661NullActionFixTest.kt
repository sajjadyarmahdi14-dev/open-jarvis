package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v6.6.1:
 * 1. JSON `"reply": null` / missing `reply` / placeholder literals never leak `"null"` to UI or TTS.
 * 2. `open_app`, `launch_app`, `launchApp`, `open`, `start_app` aliases normalize cleanly with `target`/`app`/`label`.
 * 3. Concise human status messages replace raw `"Step 1/12"`.
 */
class V661NullActionFixTest {

    @Test
    fun sanitizeAndIsland_neverLeakNullPlaceholders() {
        for (bad in listOf("null", "NULL", "None", "undefined", "N/A", "   ", "")) {
            assertTrue("Expected null-like: '$bad'", UnifiedAgentBrain.isNullLikePlaceholder(bad))
            assertEquals("", UnifiedAgentBrain.sanitizeDisplayAndSpeechText(bad))
        }
        val doneSnap = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.DONE, "null")
        assertFalse(doneSnap.caption.equals("null", ignoreCase = true))
        assertEquals("Done", doneSnap.caption)

        val workSnap = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.WORKING, "undefined")
        assertEquals("Checking screen...", workSnap.caption)
    }

    @Test
    fun parseResponse_normalizesLaunchAliasesAndBuildsHumanReplyWhenReplyIsNull() {
        val cases = listOf(
            """{"reply":null,"action":"launchApp","target":"Camera","done":false}""" to "Camera",
            """{"reply":"null","action":"launch_app","app":"Chrome","done":false}""" to "Chrome",
            """{"action":"open","label":"Telegram","done":false}""" to "Telegram",
            """{"reply":null,"action":"start_app","package":"com.android.chrome","done":false}""" to "com.android.chrome"
        )
        for ((json, expectedTarget) in cases) {
            val d = UnifiedAgentBrain.parseResponse(json)
            assertEquals("open_app", d.action)
            assertEquals(expectedTarget, d.label)
            assertFalse(d.done)
            assertFalse(d.reply.equals("null", ignoreCase = true))
            assertTrue("Expected Opening $expectedTarget in '${d.reply}'", d.reply.contains(expectedTarget))
        }
    }

    @Test
    fun normalizeActionName_mapsAllCommonAliases() {
        assertEquals("open_app", UnifiedAgentBrain.normalizeActionName("launchApp"))
        assertEquals("open_app", UnifiedAgentBrain.normalizeActionName("launch_app"))
        assertEquals("open_app", UnifiedAgentBrain.normalizeActionName("open"))
        assertEquals("open_app", UnifiedAgentBrain.normalizeActionName("start_app"))
        assertEquals("open_camera", UnifiedAgentBrain.normalizeActionName("openCamera"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("click_label"))
        assertEquals("press_enter", UnifiedAgentBrain.normalizeActionName("enter"))
        assertEquals("switch_camera", UnifiedAgentBrain.normalizeActionName("flipCamera"))
        assertEquals("take_photo", UnifiedAgentBrain.normalizeActionName("shutter"))
        assertEquals("none", UnifiedAgentBrain.normalizeActionName("unknown_bogus"))
    }

    @Test
    fun describeActionStatus_returnsHumanReadableMessagesWithoutStepCounters() {
        val cam = UnifiedAgentBrain.describeActionStatus("open_camera")
        val chrome = UnifiedAgentBrain.describeActionStatus("open_app", label = "Chrome")
        val tap = UnifiedAgentBrain.describeActionStatus("tap_label", label = "Search")
        assertEquals("Opening Camera...", cam)
        assertEquals("Opening Chrome...", chrome)
        assertEquals("Tapping Search...", tap)
        assertFalse(cam.contains("Step"))
        assertFalse(chrome.contains("Step"))
    }

    @Test
    fun agentLoop_hasNoArtificial12StepCapAndHasSmartStallGuard() {
        assertEquals(0, UnifiedAgentBrain.MAX_STEPS)
        assertEquals(3, UnifiedAgentBrain.MAX_CONSECUTIVE_STALLS)
        val prompt = UnifiedAgentBrain.buildAutonomousStepPrompt(
            goal = "finish multi-step task",
            stepIndex = 2,
            maxSteps = UnifiedAgentBrain.MAX_STEPS,
            stepHistory = emptyList(),
            screenJson = ""
        )
        assertTrue(prompt.contains("Step: 3"))
        assertFalse(prompt.contains("/12"))
    }
}
