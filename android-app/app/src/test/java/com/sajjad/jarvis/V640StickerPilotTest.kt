package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification suite for OpenJarvis v6.4.0 Visible Sticker Pilot & Fixed Connection Test.
 */
class V640StickerPilotTest {

    @Test
    fun stickerPilotFormatsBubbleTextForAllStates() {
        assertFalse(StickerPilotOverlay.isVisibleEnabled)
        assertEquals("Ready", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.IDLE))
        assertEquals("Looking...", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.LOOKING))
        assertEquals("Thinking...", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.THINKING))
        assertEquals("Tapping...", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.TAPPING))
        assertEquals("Typing...", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.TYPING))
        assertEquals("Scrolling...", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.SCROLLING))
        assertEquals("Done!", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.DONE))
        assertEquals("Oops!", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.ERROR))
        assertEquals("Tapping Search", StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.TAPPING, "Tapping Search"))
        assertEquals(28, StickerPilotOverlay.formatBubbleText(StickerPilotOverlay.BuddyState.TAPPING, "A".repeat(40)).length)
    }

    @Test
    fun stickerPilotArcInterpolatesSmoothCurve() {
        val (sx, sy) = StickerPilotOverlay.computeArcPoint(100f, 400f, 500f, 400f, 0f)
        assertEquals(100f, sx, 0.01f)
        assertEquals(400f, sy, 0.01f)

        val (ex, ey) = StickerPilotOverlay.computeArcPoint(100f, 400f, 500f, 400f, 1f)
        assertEquals(500f, ex, 0.01f)
        assertEquals(400f, ey, 0.01f)

        val (mx, my) = StickerPilotOverlay.computeArcPoint(100f, 400f, 500f, 400f, 0.5f, arcLiftPx = 80f)
        assertEquals(300f, mx, 0.01f)
        assertTrue("Expected arc midpoint above straight line", my < 400f)
    }

    @Test
    fun connectionTestSummaryFormatsOkErrorsAndFallbackClearly() {
        val okRes = DirectLlmClient.LlmResult(
            ok = true,
            provider = DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO,
            model = "gemini-2.5-flash",
            text = "OK",
            httpCode = 200
        )
        val okSummary = DirectLlmClient.formatConnectionTestSummary(okRes, 185L)
        assertTrue(okSummary.startsWith("OK 200"))
        assertTrue(okSummary.contains("google_ai"))
        assertTrue(okSummary.contains("gemini-2.5-flash"))
        assertTrue(okSummary.contains("185ms"))

        val rlRes = DirectLlmClient.LlmResult(
            ok = false,
            provider = DirectLlmClient.PROVIDER_OPENROUTER,
            model = "nvidia/nemotron-3.5-lightning",
            errorMessage = "Rate limit exceeded",
            httpCode = 429
        )
        val rlSummary = DirectLlmClient.formatConnectionTestSummary(rlRes, 310L, "google_ai · gemini-2.5-flash")
        assertTrue(rlSummary.startsWith("COOLDOWN 429"))
        assertTrue(rlSummary.contains("Fallback ready: google_ai · gemini-2.5-flash"))

        val authRes = DirectLlmClient.LlmResult(
            ok = false,
            provider = DirectLlmClient.PROVIDER_GROQ,
            model = "llama-3.3-70b-versatile",
            errorMessage = "Invalid API key",
            httpCode = 401
        )
        assertTrue(DirectLlmClient.formatConnectionTestSummary(authRes, 95L).startsWith("ERROR 401"))

        val netRes = DirectLlmClient.LlmResult(
            ok = false,
            provider = DirectLlmClient.PROVIDER_OPENROUTER,
            model = "meta-llama/llama-3.3-70b-instruct:free",
            errorMessage = "Unable to resolve host",
            httpCode = 0
        )
        assertTrue(DirectLlmClient.formatConnectionTestSummary(netRes, 5000L).startsWith("OFFLINE"))
    }

    @Test
    fun typeSubmitAndPressEnterParseCleanly() {
        val typeDec = UnifiedAgentBrain.parseResponse("""{"reply":"Searching...","action":"type","done":false,"text":"cat photo","label":"submit"}""")
        assertEquals("type", typeDec.action)
        assertEquals("cat photo", typeDec.text)
        assertEquals("submit", typeDec.label)

        val enterDec = UnifiedAgentBrain.parseResponse("""{"reply":"Submitting","action":"press_enter","done":false}""")
        assertEquals("press_enter", enterDec.action)
    }
}
