package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V691Step2TimeoutAndTapTest {

    @Test
    fun formatShortErrorReason_distinguishesTimeoutCooldownAndEmptyReply() {
        assertEquals("Timed out", UnifiedAgentBrain.formatShortErrorReason(408, "Timed out after 14s"))
        assertEquals("Timed out", UnifiedAgentBrain.formatShortErrorReason(0, "SocketTimeoutException: Read timed out"))
        assertEquals("Timed out", UnifiedAgentBrain.formatShortErrorReason(0, "InterruptedIOException"))
        assertEquals("Rate limit (429)", UnifiedAgentBrain.formatShortErrorReason(429, "All models cooling down"))
        assertEquals("Empty AI reply", UnifiedAgentBrain.formatShortErrorReason(200, "Planner returned empty output."))
        assertEquals(14_000L, UnifiedAgentBrain.TEXT_STEP_TIMEOUT_MS)
        assertEquals(25_000L, UnifiedAgentBrain.VISION_STEP_TIMEOUT_MS)
    }

    @Test
    fun shouldAttachPixelVision_skipsVisionWhenRichContextMenuIsVisible() {
        val telegramMenu = """{"elements":[{"text":"Reply"},{"text":"Copy"},{"text":"Pin"},{"text":"Translate"},{"text":"Delete"}]}"""
        assertTrue(UnifiedAgentBrain.isRichContextMenuVisible(telegramMenu))
        // Even with prevStepFailed or low nodeCount, a rich context menu should run fast text-only
        assertFalse(
            UnifiedAgentBrain.shouldAttachPixelVision(
                nodeCount = 5,
                packageName = "org.telegram.messenger",
                goal = "reply hello",
                prevStepFailed = true,
                screenText = telegramMenu
            )
        )
        assertFalse(UnifiedAgentBrain.isRichContextMenuVisible("Home screen wallpaper"))
        assertTrue(
            UnifiedAgentBrain.shouldAttachPixelVision(
                nodeCount = 3,
                packageName = "com.example.app",
                goal = "tap button",
                screenText = "Home screen wallpaper"
            )
        )
    }

    @Test
    fun computeOffsetAnchor_keepsStickerClearOfExactTapPixel() {
        val density = 3f
        val mascotSize = (88f * density).toInt()

        // Target on left side of screen -> mascot sits to the RIGHT of targetX
        val (lx, _) = StickerPilotOverlay.computeOffsetAnchor(200f, 900f, 1080, 2400, density)
        assertTrue("Expected mascot left edge > targetX (200), got $lx", lx > 200)

        // Target on right side of screen -> mascot sits to the LEFT of targetX
        val (rx, _) = StickerPilotOverlay.computeOffsetAnchor(880f, 900f, 1080, 2400, density)
        assertTrue("Expected mascot right edge < targetX (880), got ${rx + mascotSize}", rx + mascotSize < 880)
    }
}
