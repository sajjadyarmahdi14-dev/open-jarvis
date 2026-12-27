package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V920MultiStepCanvasTermuxTest {

    @Test
    fun landscapeCoordinateScaling_handlesRotatedScreensAndStaleDisplayMetrics() {
        // Landscape 2400x1080 -> 480x216
        val (srcW, srcH) = UnifiedAgentBrain.computeVisionSourceSize(2400, 1080, 480)
        assertEquals(480, srcW)
        assertEquals(216, srcH)

        // If displayMetrics is stale portrait (1080x2400) while screenshot is landscape (480x216), swap!
        val (realW, realH) = UnifiedAgentBrain.resolveOrientedScreenSize(1080, 2400, 480, 216)
        assertEquals(2400, realW)
        assertEquals(1080, realH)

        // Matching portrait stays portrait
        val (pW, pH) = UnifiedAgentBrain.resolveOrientedScreenSize(1080, 2400, 216, 480)
        assertEquals(1080, pW)
        assertEquals(2400, pH)

        // Scaling a center tap from 480x216 -> 2400x1080
        assertEquals(1200, UnifiedAgentBrain.normalizeCoord(240.0, realW, sourceMaxPx = srcW))
        assertEquals(540, UnifiedAgentBrain.normalizeCoord(108.0, realH, sourceMaxPx = srcH))
    }

    @Test
    fun shouldBypassStallAndBack_protectsCanvasAndTapSequence() {
        assertTrue(UnifiedAgentBrain.shouldBypassStallAndBack("tap_sequence", nodeCount = 20, goal = "play melody"))
        assertTrue(UnifiedAgentBrain.shouldBypassStallAndBack("tap", nodeCount = 2, goal = "tap piano key"))
        assertTrue(UnifiedAgentBrain.shouldBypassStallAndBack("tap", nodeCount = 12, goal = "open telegram and say hi"))
        assertFalse(UnifiedAgentBrain.shouldBypassStallAndBack("tap", nodeCount = 18, goal = "open settings"))
    }

    @Test
    fun shouldPreferClipboardPaste_detectsMultilineShellCodeAndLongText() {
        assertTrue(UnifiedAgentBrain.shouldPreferClipboardPaste("echo hi\nls -la"))
        assertTrue(UnifiedAgentBrain.shouldPreferClipboardPaste("git status && git pull"))
        assertTrue(UnifiedAgentBrain.shouldPreferClipboardPaste("python3 script.py"))
        assertTrue(UnifiedAgentBrain.shouldPreferClipboardPaste("a".repeat(65)))
        assertFalse(UnifiedAgentBrain.shouldPreferClipboardPaste("hello"))
        assertFalse(UnifiedAgentBrain.shouldPreferClipboardPaste("سلام خوبی"))
    }

    @Test
    fun v913SendGuardAndStripAnd_remainIntact() {
        assertEquals("hello", UnifiedAgentBrain.sanitizeMessageBodyBeforeType("hello and", "say hello and send it"))
        assertTrue(UnifiedAgentBrain.shouldProtectExistingComposeText("hello and", "send the message"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("پیام رو بفرست"))
    }
}
