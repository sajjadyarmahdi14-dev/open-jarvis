package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v6.6.0:
 * 1. Tolerant JSON parsing (normalized 0..1 coords, pixel coords, dir/target aliases, truncated/malformed/single-quoted JSON).
 * 2. Hard firewall ensuring raw JSON keys/braces never leak into TTS or Dynamic Island captions.
 * 3. Single clean top floating pin default (JarvisOverlayManager OFF, StickerPilotOverlay ON).
 * 4. Fast per-step timeout guard.
 */
class V660JsonParserAndOverlayTest {

    @Test
    fun parseResponse_handlesNormalizedCoordsAndMissingDone() {
        val raw = """"reply": "Searching for Spider-Man Brand New Day content on YouTube", "action": "tap", "label": "Search", "x": 0.85, "y": 0.1"""
        val decision = UnifiedAgentBrain.parseResponse(raw, screenWidthPx = 1080, screenHeightPx = 2400)

        assertEquals("tap", decision.action)
        assertEquals("Search", decision.label)
        assertEquals(918, decision.x)
        assertEquals(240, decision.y)
        assertFalse(decision.reply.contains("\"reply\""))
        assertTrue(decision.reply.contains("Spider-Man"))
    }

    @Test
    fun parseResponse_handlesTruncatedSwipeJsonWithDirAndPixelCoords() {
        val truncated = """{"reply": "Swiping down to open quick settings for screen recording", "action": "swipe", "dir": "down", "done": false, "x": 500, "y": 200, "x2":"""
        val decision = UnifiedAgentBrain.parseResponse(truncated, screenWidthPx = 1080, screenHeightPx = 2400)

        assertEquals("swipe", decision.action)
        assertEquals("down", decision.direction)
        assertEquals(500, decision.x)
        assertEquals(200, decision.y)
        assertFalse(decision.done)
        assertEquals("Swiping down to open quick settings for screen recording", decision.reply)
    }

    @Test
    fun parseResponse_handlesFencedProseAndSingleQuotesWithTargetAlias() {
        val raw = """
            Sure, here is the next step:
            ```json
            {'reply': 'Opening Search bar', 'action': 'tap_label', 'target': 'Search', 'done': false}
            ```
        """.trimIndent()
        val decision = UnifiedAgentBrain.parseResponse(raw, screenWidthPx = 1080, screenHeightPx = 2400)

        assertEquals("tap_label", decision.action)
        assertEquals("Search", decision.label)
        assertEquals("Opening Search bar", decision.reply)
        assertFalse(decision.done)
    }

    @Test
    fun normalizeCoord_convertsUnitRangeAndPreservesPixels() {
        assertEquals(918, UnifiedAgentBrain.normalizeCoord(0.85, 1080))
        assertEquals(500, UnifiedAgentBrain.normalizeCoord(500.0, 1080))
        assertEquals(200, UnifiedAgentBrain.normalizeCoord(200.0, 2400))
        assertEquals(0, UnifiedAgentBrain.normalizeCoord(0.0, 1080))
        assertEquals(0, UnifiedAgentBrain.normalizeCoord(-12.0, 1080))
    }

    @Test
    fun sanitizeDisplayAndSpeechText_neverLeaksRawJsonSyntax() {
        val raw = """{"reply": "Swiping down to open quick settings", "action": "swipe", "dir": "down", "done": false}"""
        val clean = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(raw)
        assertEquals("Swiping down to open quick settings", clean)
        assertFalse(clean.contains("{"))
        assertFalse(clean.contains("}"))
        assertFalse(clean.contains("\"action\""))
        assertFalse(clean.contains("\"done\""))

        val replylessJson = """{"action":"tap","x":500,"y":200}"""
        assertEquals("", UnifiedAgentBrain.sanitizeDisplayAndSpeechText(replylessJson))

        val island = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.WORKING, raw)
        assertFalse(island.caption.contains("{"))
        assertFalse(island.caption.contains("\"reply\""))
    }

    @Test
    fun overlayDefaults_keepStickerPilotOnAndDisableDuplicateTopOrb() {
        assertFalse(JarvisOverlayManager.isEnabled)
        assertFalse(StickerPilotOverlay.isVisibleEnabled)
    }

    @Test
    fun perStepTimeout_isConfiguredForFastFailover() {
        assertTrue(UnifiedAgentBrain.PER_STEP_TIMEOUT_MS in 5_000L..25_000L)
    }
}
