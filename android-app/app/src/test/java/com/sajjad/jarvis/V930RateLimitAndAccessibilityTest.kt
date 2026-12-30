package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V930RateLimitAndAccessibilityTest {

    @Test
    fun rateLimitCooldownAndFallbacks_avoidDeprecatedModelsAndHammering() {
        assertEquals(45_000L, DirectLlmClient.DEFAULT_MODEL_COOLDOWN_MS)
        assertTrue(UnifiedAgentBrain.MIN_LLM_CALL_GAP_MS >= 2_500L)

        val geminiFallbacks = DirectLlmClient.fallbackChatModelsForProvider(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO)
        assertTrue(geminiFallbacks.contains("gemini-2.5-flash"))
        assertFalse("Deprecated gemini-2.0-flash must not waste quota", geminiFallbacks.contains("gemini-2.0-flash"))
        assertFalse("Deprecated gemini-1.5-flash must not waste quota", geminiFallbacks.contains("gemini-1.5-flash"))

        DirectLlmClient.clearKeyModelCooldowns()
        val now = 100_000L
        DirectLlmClient.recordKeyModelCooldown("AIzaTestKey1234", "gemini-2.5-flash", nowMs = now)
        assertTrue(DirectLlmClient.isKeyModelCoolingDown("AIzaTestKey1234", "gemini-2.5-flash", nowMs = now + 20_000L))
        assertFalse(DirectLlmClient.isKeyModelCoolingDown("AIzaTestKey1234", "gemini-2.5-flash", nowMs = now + 46_000L))
        // Different model on same key should still be eligible
        assertFalse(DirectLlmClient.isKeyModelCoolingDown("AIzaTestKey1234", "gemini-2.5-flash-lite", nowMs = now + 1_000L))
        DirectLlmClient.clearKeyModelCooldowns()
    }

    @Test
    fun globalPacingThrottle_blocksBurstyBackToBackCalls() {
        assertFalse(DirectLlmClient.shouldThrottleCall(lastCallMs = 0L, nowMs = 1_000L))
        assertTrue(DirectLlmClient.shouldThrottleCall(lastCallMs = 10_000L, nowMs = 10_800L))
        assertFalse(DirectLlmClient.shouldThrottleCall(lastCallMs = 10_000L, nowMs = 12_100L))
    }

    @Test
    fun accessibilityEventDebounce_allowsStateChangesAndThrottlesContentBursts() {
        // Window state changes must NEVER be dropped
        assertTrue(JarvisAccessibilityService.shouldProcessAccessibilityEvent(isWindowStateChanged = true, nowMs = 105L, lastContentEventMs = 100L))
        // Content change bursts within 250ms must be throttled
        assertFalse(JarvisAccessibilityService.shouldProcessAccessibilityEvent(isWindowStateChanged = false, nowMs = 150L, lastContentEventMs = 100L))
        assertTrue(JarvisAccessibilityService.shouldProcessAccessibilityEvent(isWindowStateChanged = false, nowMs = 400L, lastContentEventMs = 100L))
    }
}
