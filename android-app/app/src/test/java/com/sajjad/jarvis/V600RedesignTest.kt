package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification suite for OpenJarvis v6.0.0 Clean Redesign.
 */
class V600RedesignTest {

    @Test
    fun stripRawActionTagsRemovesOpenCameraAndBracketTags() {
        assertEquals("", UnifiedAgentBrain.stripRawActionTags("[OPENCAMERA]"))
        assertEquals("Sure, switching now.", UnifiedAgentBrain.stripRawActionTags("[OPENCAMERA] Sure, switching now. [TAP]"))
        assertEquals("Hello sir.", UnifiedAgentBrain.stripRawActionTags("<thought>internal</thought> [ACTION: open_camera] Hello sir."))
        assertEquals("You are in Telegram.", UnifiedAgentBrain.stripRawActionTags("You are in Telegram. [OPEN_APP]"))
    }

    @Test
    fun parseResponseParsesStructuredJsonActions() {
        val camJson = """{"reply":"Switching camera now, sir.","action":"switch_camera","x":0,"y":0,"text":"","label":""}"""
        val cam = UnifiedAgentBrain.parseResponse(camJson)
        assertEquals("switch_camera", cam.action)
        assertEquals("Switching camera now, sir.", cam.reply)

        val enterJson = """```json
{"reply":"Pressed Enter. [OPENCAMERA]","action":"press_enter","x":0,"y":0,"text":"","label":""}
```"""
        val enter = UnifiedAgentBrain.parseResponse(enterJson)
        assertEquals("press_enter", enter.action)
        assertEquals("Pressed Enter.", enter.reply)

        val hlJson = """{"reply":"Here is the button.","action":"highlight","x":420,"y":900,"text":"","label":"Send"}"""
        val hl = UnifiedAgentBrain.parseResponse(hlJson)
        assertEquals("highlight", hl.action)
        assertEquals(420, hl.x)
        assertEquals(900, hl.y)
        assertEquals("Send", hl.label)

        val plainFallback = UnifiedAgentBrain.parseResponse("[OPENCAMERA]")
        assertEquals("none", plainFallback.action)
        assertEquals("", plainFallback.reply)
    }

    @Test
    fun matchZeroLlmActionHandlesScreenshotQueriesCleanly() {
        val whereEn = UnifiedAgentBrain.matchZeroLlmAction("where am I right")
        assertNotNull(whereEn)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.WHERE_AM_I, whereEn?.kind)

        val whereFa = UnifiedAgentBrain.matchZeroLlmAction("کجام")
        assertNotNull(whereFa)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.WHERE_AM_I, whereFa?.kind)

        val enterEn = UnifiedAgentBrain.matchZeroLlmAction("enter")
        assertNotNull(enterEn)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.PRESS_ENTER, enterEn?.kind)

        val enterFa = UnifiedAgentBrain.matchZeroLlmAction("اینتر")
        assertNotNull(enterFa)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.PRESS_ENTER, enterFa?.kind)

        val camEn = UnifiedAgentBrain.matchZeroLlmAction("switch camera")
        assertNotNull(camEn)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.SWITCH_CAMERA, camEn?.kind)

        val camFa = UnifiedAgentBrain.matchZeroLlmAction("دوربین رو عوض کن")
        assertNotNull(camFa)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.SWITCH_CAMERA, camFa?.kind)

        val typeEn = UnifiedAgentBrain.matchZeroLlmAction("type hello world")
        assertNotNull(typeEn)
        assertEquals(UnifiedAgentBrain.ZeroLlmKind.TYPE_TEXT, typeEn?.kind)
        assertEquals("hello world", typeEn?.payload)

        assertNull(UnifiedAgentBrain.matchZeroLlmAction("tell me a joke about space"))
    }

    @Test
    fun sttDiagnosticSuppressesCalmTimeoutAndSilenceEvenOnDirectTap() {
        assertFalse(ProVoiceEngine.shouldEmitSttDiagnostic("timeout", isDirectTap = true))
        assertFalse(ProVoiceEngine.shouldEmitSttDiagnostic("STT timeout (5.1s)", isDirectTap = true))
        assertFalse(ProVoiceEngine.shouldEmitSttDiagnostic("no speech detected", isDirectTap = true))
        assertFalse(ProVoiceEngine.shouldEmitSttDiagnostic("error_no_match", isDirectTap = true))
        assertFalse(ProVoiceEngine.shouldEmitSttDiagnostic("empty", isDirectTap = true))
        assertTrue(ProVoiceEngine.shouldEmitSttDiagnostic("microphone permission denied", isDirectTap = true))
    }

    @Test
    fun nativeSpeechRecognizerUsesPatientSilenceThresholds() {
        assertEquals(3000L, NativeSpeechRecognizerManager.DEFAULT_COMPLETE_SILENCE_MS)
        assertEquals(3000L, NativeSpeechRecognizerManager.PERSIAN_COMPLETE_SILENCE_MS)
        assertEquals(2500L, NativeSpeechRecognizerManager.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(1500L, NativeSpeechRecognizerManager.MIN_SPEECH_LENGTH_MS)
    }

    @Test
    fun formatWhereAmIReplyFormatsReadableContext() {
        val en = UnifiedAgentBrain.formatWhereAmIReply("Telegram", "Saved Messages", listOf("Search", "Message"), isFa = false)
        assertTrue(en.contains("Telegram"))
        assertFalse(en.contains("OPENCAMERA"))

        val fa = UnifiedAgentBrain.formatWhereAmIReply("دوربین", "", listOf("عکس"), isFa = true)
        assertTrue(fa.contains("دوربین"))
        assertFalse(fa.contains("OPENCAMERA"))
    }
}
