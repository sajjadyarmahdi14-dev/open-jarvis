package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v6.7.1:
 * 1. Zero-token pure app-launch fast-path (EN & FA) with strict chaining rejection.
 * 2. Leading "open <app> and <rest>" splitting for 0-token pre-step launch.
 * 3. Honest short error formatting (429, 401/403, 404, 408/timeout, offline, empty).
 */
class V671FastOpenAndRealErrorTest {

    @Test
    fun parsePureAppLaunchTarget_handlesSingleClauseEnglishAndPersian() {
        assertEquals("Telegram", UnifiedAgentBrain.parsePureAppLaunchTarget("Open Telegram"))
        assertEquals("Telegram", UnifiedAgentBrain.parsePureAppLaunchTarget("Jarvis open Telegram"))
        assertEquals("Camera", UnifiedAgentBrain.parsePureAppLaunchTarget("open camera"))
        assertEquals("Chrome", UnifiedAgentBrain.parsePureAppLaunchTarget("launch Chrome app"))
        assertEquals("Telegram", UnifiedAgentBrain.parsePureAppLaunchTarget("تلگرام رو باز کن"))
        assertEquals("Camera", UnifiedAgentBrain.parsePureAppLaunchTarget("باز کن دوربین"))
        assertEquals("Settings", UnifiedAgentBrain.parsePureAppLaunchTarget("تنظیمات رو باز کن"))
    }

    @Test
    fun parsePureAppLaunchTarget_rejectsMultiStepGoals() {
        assertNull(UnifiedAgentBrain.parsePureAppLaunchTarget("Open Telegram and message Ali"))
        assertNull(UnifiedAgentBrain.parsePureAppLaunchTarget("Open Chrome and search cats"))
        assertNull(UnifiedAgentBrain.parsePureAppLaunchTarget("open camera and swipe to video"))
        assertNull(UnifiedAgentBrain.parsePureAppLaunchTarget("تلگرام رو باز کن و پیام بده"))
        assertNull(UnifiedAgentBrain.parsePureAppLaunchTarget("where am I right now"))
    }

    @Test
    fun splitLeadingAppLaunchGoal_extractsAppAndRemainingGoal() {
        val (app1, rest1) = UnifiedAgentBrain.splitLeadingAppLaunchGoal("Open Chrome and search cats")!!
        assertEquals("Chrome", app1)
        assertEquals("search cats", rest1)

        val (app2, rest2) = UnifiedAgentBrain.splitLeadingAppLaunchGoal("open camera then swipe to video")!!
        assertEquals("Camera", app2)
        assertEquals("swipe to video", rest2)

        assertNull(UnifiedAgentBrain.splitLeadingAppLaunchGoal("Open Telegram"))
    }

    @Test
    fun formatShortErrorReason_mapsRealCausesConcisely() {
        assertEquals("Rate limit (429)", UnifiedAgentBrain.formatShortErrorReason(429, "quota exceeded"))
        assertEquals("API key error", UnifiedAgentBrain.formatShortErrorReason(401, "invalid api key"))
        assertEquals("API key error", UnifiedAgentBrain.formatShortErrorReason(403, "forbidden"))
        assertEquals("Model not found (404)", UnifiedAgentBrain.formatShortErrorReason(404, "model_not_found"))
        assertEquals("Timed out", UnifiedAgentBrain.formatShortErrorReason(408, "Step timed out"))
        assertEquals("Offline", UnifiedAgentBrain.formatShortErrorReason(0, "Unable to resolve host"))
        assertEquals("No reply from AI", UnifiedAgentBrain.formatShortErrorReason(200, ""))
    }
}
