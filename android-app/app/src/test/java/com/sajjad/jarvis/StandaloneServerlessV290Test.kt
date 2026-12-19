package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StandaloneServerlessV290Test {

    // -------------------------------------------------------------------------
    // 1. Standalone Mode makes ZERO HTTP calls to /api/stt, /api/tts, or VPS
    // -------------------------------------------------------------------------
    @Test
    fun testStandaloneModeBlocksVpsEndpointsByDefault() {
        val vpsUrl = "http://31.57.63.41:8765"

        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/stt",
                serverUrl = vpsUrl
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/tts",
                serverUrl = vpsUrl
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/chat",
                serverUrl = vpsUrl
            )
        )

        // Custom Edge-TTS VPS toggle unlocks ONLY /api/tts when a valid URL is provided
        assertTrue(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = true,
                endpointPath = "/api/tts",
                serverUrl = vpsUrl
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = true,
                endpointPath = "/api/chat",
                serverUrl = vpsUrl
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = true,
                endpointPath = "/api/tts",
                serverUrl = ""
            )
        )
    }

    // -------------------------------------------------------------------------
    // 2. DirectLlmClient strips reasoning tags & injects Asia/Tehran date/time
    // -------------------------------------------------------------------------
    @Test
    fun testDirectLlmClientStripsThinkingTagsAndInjectsTehranTimezone() {
        val raw1 = "<thought>Let me think step by step.</thought>Hello, sir!"
        assertEquals("Hello, sir!", DirectLlmClient.stripThinkingTags(raw1))

        val raw2 = "<think>internal reasoning</think>\nThe answer is 42."
        assertEquals("The answer is 42.", DirectLlmClient.stripThinkingTags(raw2))

        val raw3 = "Visible prefix <thought>unclosed reasoning never finishes"
        assertEquals("Visible prefix", DirectLlmClient.stripThinkingTags(raw3))

        val prompt = DirectLlmClient.buildSystemPrompt("Asia/Tehran", 1734595200000L)
        assertTrue(prompt.contains("Asia/Tehran"))
        assertTrue(prompt.contains("2024"))
    }

    @Test
    fun testDirectLlmClientResponseParsingAndErrorMessages() {
        val googleJson = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {"text": "hidden thought", "thought": true},
                    {"text": "<think>nope</think>Ready, sir."}
                  ]
                }
              }]
            }
        """.trimIndent()
        assertEquals("Ready, sir.", DirectLlmClient.parseGoogleResponse(googleJson))

        val openAiJson = """
            {
              "choices": [{
                "message": {
                  "reasoning_content": "secret chain of thought",
                  "content": "<thought>skip</thought>Good afternoon, sir."
                }
              }]
            }
        """.trimIndent()
        assertEquals("Good afternoon, sir.", DirectLlmClient.parseOpenAiResponse(openAiJson))

        assertTrue(DirectLlmClient.formatHttpError(403, "", "Google AI Studio").contains("HTTP 403"))
        assertTrue(DirectLlmClient.formatHttpError(403, "", "Google AI Studio").contains("API key"))
    }

    @Test
    fun testDirectLlmClientProviderResolutionAndModelParsers() {
        assertEquals(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, DirectLlmClient.resolveProvider("", "AIzaSyTest123"))
        assertEquals(DirectLlmClient.PROVIDER_OPENROUTER, DirectLlmClient.resolveProvider("", "sk-or-v1-test"))
        assertEquals(DirectLlmClient.PROVIDER_CUSTOM_OPENAI, DirectLlmClient.resolveProvider(DirectLlmClient.PROVIDER_CUSTOM_OPENAI, "sk-custom"))

        val orModelsJson = """
            {
              "data": [
                {"id": "meta-llama/llama-3.3-70b-instruct:free", "name": "Llama 3.3 Free", "pricing": {"prompt": "0"}},
                {"id": "openai/gpt-4o", "name": "GPT-4o Paid", "pricing": {"prompt": "0.000005"}}
              ]
            }
        """.trimIndent()
        val freeModels = DirectLlmClient.parseOpenRouterFreeModelsList(orModelsJson)
        assertEquals(1, freeModels.size)
        assertEquals("meta-llama/llama-3.3-70b-instruct:free", freeModels[0].id)
    }

    // -------------------------------------------------------------------------
    // 3. NativeSpeechRecognizerManager fuzzy wake gate & exponential backoff
    // -------------------------------------------------------------------------
    @Test
    fun testNativeSpeechRecognizerFuzzyWakeGateAndBackoff() {
        // Standby ignores utterances without wake word
        assertTrue(NativeSpeechRecognizerManager.evaluateWakeGate("what time is it", isActiveConversation = false) is NativeSpeechRecognizerManager.WakeGateResult.Ignored)

        // Fuzzy wake words alone
        val wakeEn = NativeSpeechRecognizerManager.evaluateWakeGate("jarvish", isActiveConversation = false)
        assertTrue(wakeEn is NativeSpeechRecognizerManager.WakeGateResult.WakeAlone)
        assertFalse((wakeEn as NativeSpeechRecognizerManager.WakeGateResult.WakeAlone).isPersian)

        val wakeFa = NativeSpeechRecognizerManager.evaluateWakeGate("جارویز", isActiveConversation = false)
        assertTrue(wakeFa is NativeSpeechRecognizerManager.WakeGateResult.WakeAlone)
        assertTrue((wakeFa as NativeSpeechRecognizerManager.WakeGateResult.WakeAlone).isPersian)

        // Wake word + inline command strips prefix cleanly
        val cmd = NativeSpeechRecognizerManager.evaluateWakeGate("hey jarvis what time is it", isActiveConversation = false)
        assertTrue(cmd is NativeSpeechRecognizerManager.WakeGateResult.Command)
        assertEquals("what time is it", (cmd as NativeSpeechRecognizerManager.WakeGateResult.Command).command)
        assertTrue(cmd.strippedWakeWord)

        // Tap-to-talk bypasses wake-word gate
        val tap = NativeSpeechRecognizerManager.evaluateWakeGate("turn on flashlight", isActiveConversation = false, bypassWakeWord = true)
        assertTrue(tap is NativeSpeechRecognizerManager.WakeGateResult.Command)
        assertEquals("turn on flashlight", (tap as NativeSpeechRecognizerManager.WakeGateResult.Command).command)

        // Exponential backoff bounded to MAX_BACKOFF_MS
        assertEquals(300L, NativeSpeechRecognizerManager.computeBackoffMs(0))
        assertEquals(300L, NativeSpeechRecognizerManager.computeBackoffMs(1))
        assertEquals(600L, NativeSpeechRecognizerManager.computeBackoffMs(2))
        assertEquals(1200L, NativeSpeechRecognizerManager.computeBackoffMs(3))
        assertEquals(4000L, NativeSpeechRecognizerManager.computeBackoffMs(99))
    }

    // -------------------------------------------------------------------------
    // 4. Headless LocalCommandRouter / ActionDispatcher & Barge-In State Cleanup
    // -------------------------------------------------------------------------
    @Test
    fun testHeadlessRoutingAndBargeInCleansSpeakingState() {
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("play music"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("send sms to ali and say salam"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("call mom"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("media_play", explicitFlag = false))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("send_sms", explicitFlag = false))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_call", explicitFlag = false))

        val controller = BargeInController()
        controller.setState(BargeInController.InterruptState.SPEAKING)
        var ttsStopped = false
        var llmCancelled = false
        var queueCleared = false

        val outcome = controller.maybeInterruptForTranscript(
            transcript = "jarvis",
            sessionId = "standalone_turn",
            stopTts = { ttsStopped = true },
            cancelStreamJob = { llmCancelled = true },
            clearPrefetchQueue = { queueCleared = true }
        )
        assertTrue(outcome != null && outcome.triggered)
        assertTrue(ttsStopped && llmCancelled && queueCleared)
        assertEquals(BargeInController.InterruptState.LISTENING, controller.currentState)
    }
}
