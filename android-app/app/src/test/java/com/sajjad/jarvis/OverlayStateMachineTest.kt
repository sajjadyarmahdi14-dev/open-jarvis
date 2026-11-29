package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for OverlayVisibilityStateMachine (v2.6.2-android Fix 2).
 * Verifies Floating HUD visibility rules for overlay_enabled, overlay_pinned,
 * STANDBY auto-hide without timer reset, updateMicLevel isolation, and manual dismiss.
 */
class OverlayStateMachineTest {

    @Test
    fun testMasterToggleDisabledNeverShowsUnderAnyState() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = false, overlayPinned = true)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("listening"))
        assertFalse(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("speaking"))
        assertFalse(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        assertFalse(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onExplicitShowRequest())
        assertFalse(sm.isVisible)
        assertFalse(sm.onMicLevel())
    }

    @Test
    fun testUnpinnedNeverShowsOnStandbyAndDoesNotResetAutoHideTimer() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = false)

        // Repeated STANDBY updates while hidden must stay hidden and NEVER call SHOW
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        assertFalse(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("listening_wake"))
        assertFalse(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.KEEP_AS_IS, sm.onExplicitShowRequest())
        assertFalse(sm.isVisible)

        // Speaking shows overlay
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("speaking"))
        assertTrue(sm.isVisible)
        assertTrue(sm.onMicLevel())

        // Transitioning SPEAKING -> STANDBY schedules ONE 2500ms auto-hide
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SCHEDULE_AUTO_HIDE, sm.onStateUpdate("standby"))
        assertTrue(sm.autoHideScheduled)

        // Repeated STANDBY / listening_wake / mic-level / text updates MUST NOT reset or cancel auto-hide
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.KEEP_AS_IS, sm.onStateUpdate("standby"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.KEEP_AS_IS, sm.onStateUpdate("listening_wake"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.KEEP_AS_IS, sm.onTextUpdate())
        assertTrue(sm.autoHideScheduled)
        assertTrue(sm.onMicLevel())

        // Auto-hide fires -> hides cleanly and mic level stops animating
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onAutoHideFired())
        assertFalse(sm.isVisible)
        assertFalse(sm.autoHideScheduled)
        assertFalse(sm.onMicLevel())
    }

    @Test
    fun testTogglingPinOffInStandbyHidesImmediatelyWithZeroDelay() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = true)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("standby"))
        assertTrue(sm.isVisible)

        // Toggling Pin OFF while in STANDBY hides IMMEDIATELY
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onPinnedChanged(false))
        assertFalse(sm.isVisible)
        assertFalse(sm.overlayPinned)
    }

    @Test
    fun testTogglingOverlayDisabledHidesImmediatelyEvenWhenSpeakingOrPinned() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = true)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("speaking"))
        assertTrue(sm.isVisible)

        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onOverlayEnabledChanged(false))
        assertFalse(sm.isVisible)
        assertFalse(sm.overlayEnabled)
    }

    @Test
    fun testManualSwipeOrCloseDismissesEvenWhenPinnedUntilNextActiveTurn() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = true)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("standby"))
        assertTrue(sm.isVisible)

        // User swipes up or taps X
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onManualDismiss())
        assertFalse(sm.isVisible)

        // Subsequent STANDBY updates keep it dismissed
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        assertFalse(sm.isVisible)

        // Next active voice turn clears manual standby dismissal
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("listening"))
        assertTrue(sm.isVisible)
    }

    @Test
    fun testMainActivityForegroundAlwaysHidesAndRestoresProperlyOnBackground() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = false)
        sm.onStateUpdate("speaking")
        assertTrue(sm.isVisible)

        // Entering MainActivity hides overlay
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onMainActivityForegroundChanged(true))
        assertFalse(sm.isVisible)

        // Transitioning to STANDBY while inside MainActivity and then leaving to Home stays hidden when unpinned
        sm.onStateUpdate("standby")
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onMainActivityForegroundChanged(false))
        assertFalse(sm.isVisible)
    }
}
