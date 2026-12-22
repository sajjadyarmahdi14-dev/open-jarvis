package com.sajjad.jarvis

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit test suite for OpenJarvis v5.1.0 Iron Man Edition.
 */
class V510IronManTest {

    @Before
    fun setUp() {
        ProactiveCopilotEngine.resetStateForTests()
        JarvisMemoryStore.clearForTests()
    }

    @After
    fun tearDown() {
        ProactiveCopilotEngine.resetStateForTests()
        JarvisMemoryStore.clearForTests()
    }

    @Test
    fun protocolManager_parsesEnAndFaProtocolsAndFormatsBriefing() {
        assertEquals(ProtocolManager.ProtocolKind.FOCUS, ProtocolManager.parseProtocolCommand("focus protocol"))
        assertEquals(ProtocolManager.ProtocolKind.FOCUS, ProtocolManager.parseProtocolCommand("پروتکل تمرکز"))
        assertEquals(ProtocolManager.ProtocolKind.STEALTH, ProtocolManager.parseProtocolCommand("stealth protocol"))
        assertEquals(ProtocolManager.ProtocolKind.STEALTH, ProtocolManager.parseProtocolCommand("پروتکل خواب"))
        assertEquals(ProtocolManager.ProtocolKind.MORNING_BRIEFING, ProtocolManager.parseProtocolCommand("morning briefing"))
        assertEquals(ProtocolManager.ProtocolKind.MORNING_BRIEFING, ProtocolManager.parseProtocolCommand("گزارش سیستم"))
        assertNull(ProtocolManager.parseProtocolCommand("open calculator"))

        val brief = ProtocolManager.formatSystemBriefing("08:30", 88, 54, "API key sk-or-v1-1234567890abcdef1234567890abcdef", isFa = false)
        assertTrue(brief.contains("08:30"))
        assertTrue(brief.contains("88 percent"))
        assertFalse(brief.contains("sk-or-v1-1234567890abcdef"))
        assertTrue(brief.contains("[hidden]"))
    }

    @Test
    fun proactiveCopilot_dedupesBatteryAlertsAndRedactsClipboardOffers() {
        val alert1 = ProactiveCopilotEngine.evaluateBatteryAlert(14, isCharging = false)
        assertNotNull(alert1)
        assertNull(ProactiveCopilotEngine.evaluateBatteryAlert(13, isCharging = false))
        assertNull(ProactiveCopilotEngine.evaluateBatteryAlert(50, isCharging = true))
        assertNotNull(ProactiveCopilotEngine.evaluateBatteryAlert(15, isCharging = false))

        val codeOffer = ProactiveCopilotEngine.classifyClipboardOffer("NullPointerException: token sk-or-v1-1234567890abcdef1234567890abcdef")
        assertNotNull(codeOffer)
        assertEquals(ProactiveCopilotEngine.ClipboardKind.CODE_OR_ERROR, codeOffer!!.kind)
        assertFalse(codeOffer.redactedPreview.contains("sk-or-v1-1234567890abcdef"))

        val urlOffer = ProactiveCopilotEngine.classifyClipboardOffer("https://github.com/example/repo")
        assertEquals(ProactiveCopilotEngine.ClipboardKind.URL, urlOffer?.kind)

        val faOffer = ProactiveCopilotEngine.classifyClipboardOffer("سلام حال شما چطوره")
        assertEquals(ProactiveCopilotEngine.ClipboardKind.FOREIGN_TEXT, faOffer?.kind)

        val gist1 = ProactiveCopilotEngine.formatUrgentNotificationGist("n1", "gmail", "Boss", "OTP: 583920")
        assertNotNull(gist1)
        assertFalse(gist1!!.contains("583920"))
        assertNull(ProactiveCopilotEngine.formatUrgentNotificationGist("n1", "gmail", "Boss", "duplicate"))
    }

    @Test
    fun arcReactorOverlay_normalizesRmsAndFormatsDiagnostics() {
        assertEquals(0f, ArcReactorOverlay.normalizeRmsAmplitude(-10f), 0.001f)
        assertEquals(0f, ArcReactorOverlay.normalizeRmsAmplitude(Float.NaN), 0.001f)
        assertEquals(1f, ArcReactorOverlay.normalizeRmsAmplitude(30f), 0.001f)
        val mid = ArcReactorOverlay.normalizeRmsAmplitude(5f)
        assertTrue(mid in 0.4f..0.6f)

        assertEquals("BAT 82% • RAM 47% • ONLINE", ArcReactorOverlay.formatDiagnostics(82, 47, "online"))
        assertEquals("BAT 100% • RAM 0% • IDLE", ArcReactorOverlay.formatDiagnostics(140, -5, "idle"))
    }

    @Test
    fun jarvisMemoryStore_remembersRecallsForgetsAndRedactsSecrets() {
        val remCmd = JarvisMemoryStore.parseMemoryCommand("remember that my coffee order is latte")
        assertEquals(JarvisMemoryStore.MemoryActionKind.REMEMBER, remCmd?.kind)
        val remFa = JarvisMemoryStore.parseMemoryCommand("یادت باشه فردا جلسه دارم")
        assertEquals(JarvisMemoryStore.MemoryActionKind.REMEMBER, remFa?.kind)
        val recallFa = JarvisMemoryStore.parseMemoryCommand("چی یادت هست درباره جلسه؟")
        assertEquals(JarvisMemoryStore.MemoryActionKind.RECALL, recallFa?.kind)
        val forgetEn = JarvisMemoryStore.parseMemoryCommand("forget about coffee")
        assertEquals(JarvisMemoryStore.MemoryActionKind.FORGET, forgetEn?.kind)

        JarvisMemoryStore.remember("Project token sk-or-v1-1234567890abcdef1234567890abcdef")
        val hits = JarvisMemoryStore.recall("Project")
        assertEquals(1, hits.size)
        assertFalse(hits[0].text.contains("sk-or-v1-1234567890abcdef"))
        assertTrue(hits[0].text.contains("[hidden]"))

        val ctx = JarvisMemoryStore.buildCompactMemoryContext()
        assertTrue(ctx.contains("User Local Notes:"))
        assertEquals(1, JarvisMemoryStore.forget("Project"))
        assertTrue(JarvisMemoryStore.recall("Project").isEmpty())
    }

    @Test
    fun ghostCursorOverlay_normalizesHighlightBounds() {
        val norm = GhostCursorOverlay.normalizeHighlightBox(300f, 500f, 100f, 200f)
        assertEquals(100f, norm.left, 0.01f)
        assertEquals(200f, norm.top, 0.01f)
        assertEquals(300f, norm.right, 0.01f)
        assertEquals(500f, norm.bottom, 0.01f)

        val tiny = GhostCursorOverlay.normalizeHighlightBox(50f, 50f, 52f, 52f, minSizePx = 24f)
        assertEquals(74f, tiny.right, 0.01f)
        assertEquals(74f, tiny.bottom, 0.01f)
    }

    @Test
    fun selfHealingExecutor_filtersBlockersAndUsesExponentialBackoff() {
        assertTrue(SelfHealingExecutor.isSafeTransientBlocker("Dismiss"))
        assertTrue(SelfHealingExecutor.isSafeTransientBlocker("Not now"))
        assertTrue(SelfHealingExecutor.isSafeTransientBlocker("Skip"))
        assertTrue(SelfHealingExecutor.isSafeTransientBlocker("بعداً"))
        assertTrue(SelfHealingExecutor.isSafeTransientBlocker("رد شدن"))

        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("Pay now"))
        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("Confirm Payment"))
        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("Delete all"))
        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("پرداخت"))
        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("حذف"))
        assertFalse(SelfHealingExecutor.isSafeTransientBlocker("Enter password"))

        assertEquals(250L, SelfHealingExecutor.getBackoffDelayMs(0))
        assertEquals(600L, SelfHealingExecutor.getBackoffDelayMs(1))
        assertEquals(1_100L, SelfHealingExecutor.getBackoffDelayMs(2))
        assertEquals(1_100L, SelfHealingExecutor.getBackoffDelayMs(9))
    }
}
