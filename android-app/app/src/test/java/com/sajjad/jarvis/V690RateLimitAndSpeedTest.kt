package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V690RateLimitAndSpeedTest {

    @Test
    fun parseZeroTokenCompoundSteps_handlesFullLocalAndPartialAiHandoff() {
        val (tgSteps, tgRem) = UnifiedAgentBrain.parseZeroTokenCompoundSteps("open Telegram and swipe to Personal")
        assertNull(tgRem)
        assertEquals(2, tgSteps.size)
        assertEquals(UnifiedAgentBrain.CompoundStep.OpenApp("Telegram"), tgSteps[0])
        assertEquals(UnifiedAgentBrain.CompoundStep.TapLabel("Personal", isSwipeFallback = true), tgSteps[1])

        val (chSteps, chRem) = UnifiedAgentBrain.parseZeroTokenCompoundSteps("open Chrome and type hello and enter")
        assertNull(chRem)
        assertEquals(2, chSteps.size)
        assertEquals(UnifiedAgentBrain.CompoundStep.OpenApp("Chrome"), chSteps[0])
        assertEquals(UnifiedAgentBrain.CompoundStep.Fast(UnifiedAgentBrain.FastAction.TypeText("hello", true)), chSteps[1])

        val (igSteps, igRem) = UnifiedAgentBrain.parseZeroTokenCompoundSteps("open Instagram and scroll down")
        assertNull(igRem)
        assertEquals(2, igSteps.size)
        assertEquals(UnifiedAgentBrain.CompoundStep.OpenApp("Instagram"), igSteps[0])
        assertEquals(UnifiedAgentBrain.CompoundStep.Fast(UnifiedAgentBrain.FastAction.Scroll("down")), igSteps[1])

        val (ytSteps, ytRem) = UnifiedAgentBrain.parseZeroTokenCompoundSteps("open YouTube and find the newest trailer")
        assertEquals(1, ytSteps.size)
        assertEquals(UnifiedAgentBrain.CompoundStep.OpenApp("YouTube"), ytSteps[0])
        assertEquals("find the newest trailer", ytRem)
    }

    @Test
    fun rateLimitCooldownAndRetryAfter_isolatePerKeyAndModel() {
        DirectLlmClient.clearKeyModelCooldowns()
        assertEquals(15_000L, DirectLlmClient.parseRetryAfterMs(null))
        assertEquals(15_000L, DirectLlmClient.parseRetryAfterMs("invalid"))
        assertEquals(25_000L, DirectLlmClient.parseRetryAfterMs("25"))
        assertEquals(60_000L, DirectLlmClient.parseRetryAfterMs("180"))
        assertEquals(1_000L, DirectLlmClient.parseRetryAfterMs("1"))

        val now = 1_000_000L
        DirectLlmClient.recordKeyModelCooldown("sk-test-12345678", "model-a", 15_000L, now)
        assertTrue(DirectLlmClient.isKeyModelCoolingDown("sk-test-12345678", "model-a", now + 5_000L))
        // Sibling healthy model on same key must NOT be locked out
        assertFalse(DirectLlmClient.isKeyModelCoolingDown("sk-test-12345678", "model-b", now + 5_000L))
        // Cooldown expires cleanly
        assertFalse(DirectLlmClient.isKeyModelCoolingDown("sk-test-12345678", "model-a", now + 16_000L))
    }

    @Test
    fun parseOpenAiResponse_supportsArrayContentAndReasoningField() {
        val arrJson = """
            {
              "choices": [{
                "message": {
                  "content": [
                    {"type": "text", "text": "{\"reply\":\"Done\",\"action\":\"home\",\"done\":true}"}
                  ]
                }
              }]
            }
        """.trimIndent()
        val parsedArr = DirectLlmClient.parseOpenAiResponse(arrJson)
        assertTrue(parsedArr.contains("\"action\":\"home\""))

        val reasoningJson = """
            {
              "choices": [{
                "message": {
                  "content": "",
                  "reasoning": "Thinking... {\"reply\":\"Back\",\"action\":\"back\",\"done\":true}"
                }
              }]
            }
        """.trimIndent()
        val parsedReasoning = DirectLlmClient.parseOpenAiResponse(reasoningJson)
        assertNotNull(parsedReasoning)
        assertTrue(parsedReasoning.contains("\"action\":\"back\""))
    }

    @Test
    fun silenceThresholdsAndRpmPacing_matchResponsiveDefaults() {
        assertEquals(2000L, NativeSpeechRecognizerManager.DEFAULT_COMPLETE_SILENCE_MS)
        assertEquals(2000L, NativeSpeechRecognizerManager.PERSIAN_COMPLETE_SILENCE_MS)
        assertEquals(1800L, NativeSpeechRecognizerManager.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(1200L, NativeSpeechRecognizerManager.MIN_SPEECH_LENGTH_MS)
        assertEquals(1500L, UnifiedAgentBrain.MIN_LLM_CALL_GAP_MS)
    }
}
