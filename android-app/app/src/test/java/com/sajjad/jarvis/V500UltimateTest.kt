package com.sajjad.jarvis

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Final comprehensive pure-JVM test suite for OpenJarvis v5.0.0 Ultimate.
 */
class V500UltimateTest {

    @Before
    fun setUp() {
        JarvisSfxEngine.isMuted = false
    }

    @After
    fun tearDown() {
        JarvisSfxEngine.isMuted = false
    }

    @Test
    fun jarvisPersona_buildsEnAndFaDirectivesAndQuickAcks() {
        val directive = JarvisPersona.personaPromptDirective()
        assertTrue(directive.contains("British butler"))
        assertTrue(directive.contains("fa-IR"))

        val ackEn = JarvisPersona.formatMacroAck("YouTube search", isFa = false)
        assertTrue(ackEn.contains("sir"))
        assertTrue(ackEn.contains("YouTube search"))

        val ackFa = JarvisPersona.formatMacroAck("جستجوی یوتیوب", isFa = true)
        assertTrue(ackFa.contains("قربان"))
        assertTrue(ackFa.contains("جستجوی یوتیوب"))

        val confirmEn = JarvisPersona.formatSafetyConfirmation("publishing this post", isFa = false)
        assertTrue(confirmEn.contains("confirmation"))

        val confirmFa = JarvisPersona.formatSafetyConfirmation("انتشار این پست", isFa = true)
        assertTrue(confirmFa.contains("تایید"))
    }

    @Test
    fun jarvisPersona_trimsVerboseRepliesToQuickSpokenSentences() {
        val verbose = "First sentence is here. Second sentence confirms it. Third sentence is extra detail. Fourth is too long."
        val trimmed = JarvisPersona.trimForQuickSpeech(verbose, maxSentences = 2)
        assertEquals("First sentence is here. Second sentence confirms it.", trimmed)
        assertEquals("", JarvisPersona.trimForQuickSpeech("   "))
    }

    @Test
    fun directLlmClient_includesPersonaDirectiveInSystemPrompt() {
        val prompt = DirectLlmClient.buildSystemPrompt(timezoneId = "Asia/Tehran", nowMs = 1_766_376_000_000L)
        assertTrue(prompt.contains("J.A.R.V.I.S."))
        assertTrue(prompt.contains("British butler"))
    }

    @Test
    fun sfxMuteToggle_andEndToEndV5ContractsRemainConsistent() {
        assertFalse(JarvisSfxEngine.isMuted)
        JarvisSfxEngine.isMuted = true
        assertTrue(JarvisSfxEngine.isMuted)
        JarvisSfxEngine.playActionDoneChime()

        val done = DynamicIslandOverlay.resolveSnapshot(DynamicIslandOverlay.IslandState.DONE)
        assertEquals(DynamicIslandOverlay.DONE_AUTO_COLLAPSE_MS, done.autoCollapseMs)

        val card = SpotlightAnswerOverlay.formatCardPayload("این چیه؟", "توضیح کوتاه")
        assertTrue(card.isRtl)

        val macro = ChainedMacroEngine.matchBuiltInMacro("clear calculator")
        assertEquals(ChainedMacroEngine.MacroKind.CALCULATOR_CLEAR, macro?.kind)
    }
}
