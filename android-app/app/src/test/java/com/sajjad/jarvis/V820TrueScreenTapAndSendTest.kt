package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v8.2.0:
 * 1. Row-aligned Send button coordinate computation (keyboard open/closed + RTL).
 * 2. Spatial/ordinal element selection across horizontal strips (EN & FA).
 * 3. On-screen fuzzy matching for noisy STT before jumping to Search.
 * 4. Zero-token standalone "send it" / "بفرست" command detection.
 * 5. Compact prompt keeps @x,y guidance, Camera neutrality, silent rule & honest submit rule.
 */
class V820TrueScreenTapAndSendTest {

    @Test
    fun computeSendButtonPoint_alignsWithInputCenterYOpenClosedAndRtl() {
        // Keyboard closed (input near bottom ~94%)
        val (rx1, ry1) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 120, inputTop = 2160, inputRight = 900, inputBottom = 2280,
            screenWidth = 1080, screenHeight = 2400, isRtl = false
        )
        assertEquals(2220f, ry1, 1f)
        assertTrue(rx1 > 900f && rx1 < 1080f)

        // Keyboard open (input near ~62%)
        val (rx2, ry2) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 120, inputTop = 1440, inputRight = 900, inputBottom = 1560,
            screenWidth = 1080, screenHeight = 2400, isRtl = false
        )
        assertEquals(1500f, ry2, 1f)
        assertTrue(rx2 > 900f && rx2 < 1080f)

        // RTL mode (left edge)
        val (lx, ly) = UnifiedAgentBrain.computeSendButtonPoint(
            inputLeft = 180, inputTop = 2160, inputRight = 960, inputBottom = 2280,
            screenWidth = 1080, screenHeight = 2400, isRtl = true
        )
        assertEquals(2220f, ly, 1f)
        assertTrue(lx < 270f)
    }

    @Test
    fun resolveOrdinalElement_picksCorrectStoryOrTabFromLeftAndRight() {
        val stories = listOf(
            UnifiedAgentBrain.ScreenItem("Your story", 140, 320),
            UnifiedAgentBrain.ScreenItem("tchalamet", 380, 320),
            UnifiedAgentBrain.ScreenItem("osmose1111", 620, 320),
            UnifiedAgentBrain.ScreenItem("michaelbjo", 860, 320)
        )
        assertEquals("Your story", UnifiedAgentBrain.resolveOrdinalElement("first story", stories)?.label)
        assertEquals("tchalamet", UnifiedAgentBrain.resolveOrdinalElement("second story", stories)?.label)
        assertEquals("osmose1111", UnifiedAgentBrain.resolveOrdinalElement("3rd from left", stories)?.label)
        assertEquals("michaelbjo", UnifiedAgentBrain.resolveOrdinalElement("first from right", stories)?.label)
        assertEquals("tchalamet", UnifiedAgentBrain.resolveOrdinalElement("دومی", stories)?.label)
    }

    @Test
    fun fuzzyMatchVisibleItem_handlesNoisySttBeforeJumpingToSearch() {
        val chats = listOf(
            UnifiedAgentBrain.ScreenItem("Saved Messages", 400, 300),
            UnifiedAgentBrain.ScreenItem("Holkimanyus", 400, 520),
            UnifiedAgentBrain.ScreenItem("ZILIDRIN", 400, 740)
        )
        val hit = UnifiedAgentBrain.fuzzyMatchVisibleItem("holky manyus", chats)
        assertNotNull(hit)
        assertEquals("Holkimanyus", hit?.label)
    }

    @Test
    fun isStandaloneSendCommand_matchesEnglishAndPersianSendRequests() {
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send it"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("Send it Jarvis"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("press send"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("بفرست"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("ارسال کن"))
        assertFalse(UnifiedAgentBrain.isStandaloneSendCommand("send hello to Ali"))
        assertFalse(UnifiedAgentBrain.isStandaloneSendCommand("open telegram"))
    }

    @Test
    fun prompt_keepsCompactSizeCoordinatesNeutralityAndRules() {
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
        assertTrue(prompt.contains("@x,y"))
        assertTrue(prompt.contains("no narration"))
        assertTrue(prompt.contains("NEVER return done:true after typing"))
        assertTrue("Expected compact prompt under 220 est tokens", UnifiedAgentBrain.estimateTokens(prompt) < 220)
    }
}
