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
 * Pure-JVM unit tests for OpenJarvis v5.0.0 Phase 1:
 * - DynamicIslandOverlay state transitions, captions, target widths & auto-collapse
 * - SpotlightAnswerOverlay RTL detection & truncation formatting
 * - JarvisSfxEngine PCM waveform synthesis & safe headless guards
 */
class V500Phase1Test {

    @Before
    fun setUp() {
        JarvisSfxEngine.isMuted = false
    }

    @After
    fun tearDown() {
        JarvisSfxEngine.isMuted = false
    }

    @Test
    fun dynamicIsland_resolvesAllStatesAndWidths() {
        val idle = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.IDLE)
        assertEquals("", idle.caption)
        assertEquals(84f, idle.targetWidthDp, 0.01f)
        assertNull(idle.autoCollapseMs)

        val listeningEn = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.LISTENING, isFa = false)
        assertEquals("Listening...", listeningEn.caption)
        assertTrue(listeningEn.targetWidthDp > idle.targetWidthDp)

        val listeningFa = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.LISTENING, isFa = true)
        assertEquals("در حال گوش دادن...", listeningFa.caption)

        val working = DynamicIslandOverlay.resolveSnapshot(
            DynamicIslandOverlay.IslandState.WORKING,
            rawCaption = "Opening Camera and checking very long status text that exceeds pill",
            isFa = false
        )
        assertTrue(working.caption.length <= 34)
        assertTrue(working.targetWidthDp >= 220f)

        val speaking = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.SPEAKING, isFa = false)
        assertEquals("Speaking...", speaking.caption)

        val done = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.DONE, isFa = false)
        assertEquals("Done", done.caption)
        assertNotNull(done.autoCollapseMs)
        assertEquals(DynamicIslandOverlay.DONE_AUTO_COLLAPSE_MS, done.autoCollapseMs)

        val error = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.ERROR, isFa = true)
        assertEquals("خطا رخ داد", error.caption)
        assertEquals(DynamicIslandOverlay.ERROR_AUTO_COLLAPSE_MS, error.autoCollapseMs)
    }

    @Test
    fun spotlightAnswer_formatsRtlAndTruncatesCleanly() {
        val en = SpotlightAnswerOverlay.formatCardPayload(
            rawQuestion = "Which one should I buy?",
            rawAnswer = "Go with the P1S Combo for enclosed multi-color printing."
        )
        assertFalse(en.isRtl)
        assertEquals("Which one should I buy?", en.questionEcho)
        assertTrue(en.answerText.contains("P1S Combo"))

        val fa = SpotlightAnswerOverlay.formatCardPayload(
            rawQuestion = "این چیه؟",
            rawAnswer = "این صفحه تنظیمات اپلیکیشن را نشان می‌دهد."
        )
        assertTrue(fa.isRtl)
        assertEquals("این چیه؟", fa.questionEcho)

        val longQ = "Q".repeat(120)
        val longA = "A".repeat(2_000)
        val truncated = SpotlightAnswerOverlay.formatCardPayload(longQ, longA)
        assertTrue(truncated.questionEcho.length <= SpotlightAnswerOverlay.MAX_QUESTION_CHARS)
        assertTrue(truncated.questionEcho.endsWith("…"))
        assertTrue(truncated.answerText.length <= SpotlightAnswerOverlay.MAX_ANSWER_CHARS)
        assertTrue(truncated.answerText.endsWith("…"))
    }

    @Test
    fun jarvisSfxEngine_synthesizesNonEmptyWaveformsAndHandlesHeadlessMode() {
        for (type in JarvisSfxEngine.SfxType.values()) {
            val samples = JarvisSfxEngine.synthesizeSamples(type)
            assertTrue("Expected non-empty PCM buffer for $type", samples.isNotEmpty())
            val peak = samples.maxOf { kotlin.math.abs(it.toInt()) }
            assertTrue("Expected audible peak for $type", peak > 500)
        }

        // Mute guard & headless AudioTrack guard must never throw in JVM tests
        JarvisSfxEngine.isMuted = true
        JarvisSfxEngine.playWakeChime()
        JarvisSfxEngine.playActionDoneChime()
        JarvisSfxEngine.playStepTick()
        JarvisSfxEngine.playErrorTone()
    }
}
