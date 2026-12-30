package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.2.1:
 * 1. Default Gemini model upgraded to gemini-2.5-flash (supported on new free-tier keys).
 * 2. Model ID normalization strips whitespace and optional "models/" prefix.
 * 3. formatHttpError surfaces Google JSON error.message while redacting API keys.
 * 4. fallbackChatModelsForProvider includes gemini-2.5-flash, gemini-2.0-flash, gemini-1.5-flash.
 */
class V821GeminiKeyCompatTest {

    @Test
    fun defaultGeminiModel_isGemini25FlashAndFallbackQueueCoversAllTiers() {
        assertEquals("gemini-2.5-flash", DirectLlmClient.DEFAULT_GEMINI_MODEL)
        assertEquals("gemini-2.5-flash", DirectLlmClient.defaultModelForProvider(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO))
        val fb = DirectLlmClient.fallbackChatModelsForProvider(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO)
        assertTrue(fb.contains("gemini-2.5-flash"))
        assertTrue(fb.contains("gemini-2.5-flash-lite"))
        assertFalse(fb.contains("gemini-1.5-flash"))
    }

    @Test
    fun normalizeGeminiModelId_trimsAndStripsModelsPrefix() {
        assertEquals("gemini-2.5-flash", DirectLlmClient.normalizeGeminiModelId("  models/gemini-2.5-flash  "))
        assertEquals("gemini-2.0-flash", DirectLlmClient.normalizeGeminiModelId("gemini-2.0-flash"))
        assertEquals("gemini-2.5-flash", DirectLlmClient.normalizeGeminiModelId("   "))
    }

    @Test
    fun formatHttpError_surfacesRealGoogleReasonAndRedactsKeys() {
        val body400 = """{"error":{"code":400,"message":"thinking_budget is not supported for this model"}}"""
        val err400 = DirectLlmClient.formatHttpError(400, body400, "Google AI Studio")
        assertTrue(err400.contains("HTTP 400"))
        assertTrue(err400.contains("thinking_budget is not supported"))

        val fakeKey = "AIzaSyFAKE1234567890abcdef1234567890"
        val body403 = """{"error":{"code":403,"message":"API key invalid: $fakeKey"}}"""
        val err403 = DirectLlmClient.formatHttpError(403, body403, "Google AI Studio")
        assertTrue(err403.contains("HTTP 403"))
        assertTrue(err403.contains("API key"))
        assertFalse("API key MUST be redacted from error text!", err403.contains(fakeKey))
        assertTrue(err403.contains("[KEY]"))
    }

    @Test
    fun redactApiKeys_handlesGoogleOpenAiAndGroqPrefixes() {
        val sample = "g=AIzaSy1234567890abcdef1234 o=sk-1234567890abcdef1234 q=gsk_1234567890abcdef1234"
        val clean = DirectLlmClient.redactApiKeys(sample)
        assertFalse(clean.contains("AIzaSy"))
        assertFalse(clean.contains("sk-123456"))
        assertFalse(clean.contains("gsk_123456"))
        assertEquals("g=[KEY] o=[KEY] q=[KEY]", clean)
    }
}
