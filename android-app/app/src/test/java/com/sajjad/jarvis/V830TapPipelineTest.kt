package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.3.0 end-to-end tap pipeline:
 * 1. All tap/click action aliases map onto valid executable actions (never "none").
 * 2. Reliable gesture duration (>= 75ms) to avoid dropped taps on Xiaomi/MIUI/Samsung.
 * 3. Ordinal and fuzzy matching helpers resolve story/row elements cleanly.
 */
class V830TapPipelineTest {

    @Test
    fun normalizeActionName_mapsAllTapAndClickAliasesToExecutableActions() {
        assertEquals("tap_xy", UnifiedAgentBrain.normalizeActionName("tap_xy"))
        assertEquals("tap_xy", UnifiedAgentBrain.normalizeActionName("click_xy"))
        assertEquals("tap_xy", UnifiedAgentBrain.normalizeActionName("tap_at"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("tap_label"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("click"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("select"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("press"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("tap_text"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("open_item"))
        assertEquals("tap_label", UnifiedAgentBrain.normalizeActionName("touch"))
        assertTrue("tap_xy" in UnifiedAgentBrain.VALID_ACTIONS)
    }

    @Test
    fun tapGestureDuration_isAtLeast75MsForOemReliability() {
        assertTrue(JarvisAccessibilityService.TAP_GESTURE_DURATION_MS >= 75L)
        assertTrue(JarvisAccessibilityService.TAP_GESTURE_START_DELAY_MS >= 0L)
        assertTrue(JarvisAccessibilityService.TAP_RESULT_WAIT_MS >= 200L)
    }

    @Test
    fun ordinalAndFuzzyHelpers_matchVisibleStoryAndChatItems() {
        val items = listOf(
            UnifiedAgentBrain.ScreenItem("Your story", 140, 320),
            UnifiedAgentBrain.ScreenItem("tchalamet", 380, 320),
            UnifiedAgentBrain.ScreenItem("Holkimanyus", 400, 620)
        )
        assertEquals("tchalamet", UnifiedAgentBrain.resolveOrdinalElement("second story", items)?.label)
        assertEquals("Holkimanyus", UnifiedAgentBrain.fuzzyMatchVisibleItem("holky manyus", items)?.label)
    }
}
