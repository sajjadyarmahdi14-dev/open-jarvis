package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V680NoReplyAndFastActionsTest {

    @Test
    fun parseFastInAppAction_handlesUniversalEnglishAndPersianActions() {
        assertEquals(UnifiedAgentBrain.FastAction.Scroll("down"), UnifiedAgentBrain.parseFastInAppAction("scroll down"))
        assertEquals(UnifiedAgentBrain.FastAction.Scroll("up"), UnifiedAgentBrain.parseFastInAppAction("Hey Jarvis scroll up!"))
        assertEquals(UnifiedAgentBrain.FastAction.Scroll("down"), UnifiedAgentBrain.parseFastInAppAction("اسکرول پایین"))
        assertEquals(UnifiedAgentBrain.FastAction.Swipe("left"), UnifiedAgentBrain.parseFastInAppAction("swipe left"))
        assertEquals(UnifiedAgentBrain.FastAction.Back, UnifiedAgentBrain.parseFastInAppAction("go back"))
        assertEquals(UnifiedAgentBrain.FastAction.Back, UnifiedAgentBrain.parseFastInAppAction("برگرد"))
        assertEquals(UnifiedAgentBrain.FastAction.Home, UnifiedAgentBrain.parseFastInAppAction("home"))
        assertEquals(UnifiedAgentBrain.FastAction.Home, UnifiedAgentBrain.parseFastInAppAction("صفحه اصلی"))
        assertEquals(UnifiedAgentBrain.FastAction.PressEnter, UnifiedAgentBrain.parseFastInAppAction("press enter"))
        assertEquals(UnifiedAgentBrain.FastAction.Like, UnifiedAgentBrain.parseFastInAppAction("like the video"))
        assertEquals(UnifiedAgentBrain.FastAction.Like, UnifiedAgentBrain.parseFastInAppAction("لایک کن"))

        val typeSubmit = UnifiedAgentBrain.parseFastInAppAction("type hello and enter")
        assertEquals(UnifiedAgentBrain.FastAction.TypeText("hello", true), typeSubmit)

        val typeOnly = UnifiedAgentBrain.parseFastInAppAction("type good morning")
        assertEquals(UnifiedAgentBrain.FastAction.TypeText("good morning", false), typeOnly)

        val typeFa = UnifiedAgentBrain.parseFastInAppAction("بنویس سلام و بزن")
        assertEquals(UnifiedAgentBrain.FastAction.TypeText("سلام", true), typeFa)
    }

    @Test
    fun parseFastInAppAction_rejectsComplexMultiStepCommands() {
        assertNull(UnifiedAgentBrain.parseFastInAppAction("scroll down and find the settings button"))
        assertNull(UnifiedAgentBrain.parseFastInAppAction("open youtube and search for music"))
        assertNull(UnifiedAgentBrain.parseFastInAppAction("when the video ends like it"))
        assertNull(UnifiedAgentBrain.parseFastInAppAction("type hello then go back"))
        assertNull(UnifiedAgentBrain.parseFastInAppAction("اگر دیدی لایک کن"))
    }

    @Test
    fun appLauncherIsLaunchSuccessJson_rejectsFailureJson() {
        assertTrue(AppLauncher.isLaunchSuccessJson("""{"success": true, "package": "org.telegram.messenger", "label": "Telegram"}"""))
        assertFalse(AppLauncher.isLaunchSuccessJson("""{"success": false, "error": "App not found for query: foo"}"""))
        assertFalse(AppLauncher.isLaunchSuccessJson(""))
        assertFalse(AppLauncher.isLaunchSuccessJson(null))
    }

    @Test
    fun thinkingOffPayloadsAndTokenLimit_preventEmptyReplies() {
        assertTrue(UnifiedAgentBrain.AGENT_MAX_OUTPUT_TOKENS >= 320)
        assertTrue(DirectLlmClient.shouldDisableGeminiThinking("gemini-2.5-flash"))
        assertFalse(DirectLlmClient.shouldDisableGeminiThinking("gemini-1.5-flash"))
        assertTrue(DirectLlmClient.shouldDisableOpenAiReasoning("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free"))

        val gPayload = DirectLlmClient.buildGoogleVisionPayload(
            prompt = "Check screen",
            screenshotBase64Jpeg = null,
            maxOutputTokens = 384,
            disableThinking = true
        )
        val genCfg = gPayload.getJSONObject("generationConfig")
        assertEquals(384, genCfg.getInt("maxOutputTokens"))
        assertEquals(0, genCfg.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        val oPayload = DirectLlmClient.buildOpenAiVisionPayload(
            model = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free",
            prompt = "Check screen",
            screenshotBase64Jpeg = null,
            maxTokens = 384
        )
        assertEquals(384, oPayload.getInt("max_tokens"))
        assertEquals(0, oPayload.getJSONObject("reasoning").getInt("max_tokens"))
        assertTrue(oPayload.getJSONObject("reasoning").getBoolean("exclude"))
    }

    @Test
    fun responseExtractors_recoverJsonAndFormatEmptyDiagnostics() {
        val reasoningOnlyOpenAi = """
            {
              "choices": [{
                "finish_reason": "length",
                "message": {
                  "content": "",
                  "reasoning_content": "I will tap ok. {\"reply\":\"Scrolling\",\"action\":\"scroll\",\"dir\":\"down\",\"done\":true}"
                }
              }]
            }
        """.trimIndent()
        val extracted = DirectLlmClient.parseOpenAiResponse(reasoningOnlyOpenAi)
        assertNotNull(extracted)
        assertTrue(extracted.contains("\"action\":\"scroll\""))

        val diag = DirectLlmClient.extractBlankResponseDiagnostics(reasoningOnlyOpenAi, DirectLlmClient.PROVIDER_OPENROUTER)
        assertTrue(diag.contains("finish=length"))

        assertEquals("Empty AI reply", UnifiedAgentBrain.formatShortErrorReason(200, "Planner returned empty output."))
        assertEquals("Rate limit (429)", UnifiedAgentBrain.formatShortErrorReason(429, "Too many requests"))
    }
}
