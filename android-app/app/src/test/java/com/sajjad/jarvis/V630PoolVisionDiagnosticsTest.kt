package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification suite for OpenJarvis v6.3.0 Pool Auto-Switch, AQ. Keys, Per-Key Probe & Vision Proof.
 */
class V630PoolVisionDiagnosticsTest {

    @Test
    fun googleAqAndAizaKeysRouteToNativeGeminiProvider() {
        assertTrue(DirectLlmClient.isGoogleApiKey("AIzaSyFakeClassicKey123"))
        assertTrue(DirectLlmClient.isGoogleApiKey("AQ.Ab8RN6FakeAuthKey999"))
        assertFalse(DirectLlmClient.isGoogleApiKey("sk-or-v1-abc"))
        assertFalse(DirectLlmClient.isGoogleApiKey("gsk_abc"))

        assertEquals(
            DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO,
            DirectLlmClient.resolveProvider("", "AQ.Ab8RN6FakeAuthKey999")
        )
        assertEquals(
            DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO,
            DirectLlmClient.resolveProvider("google_ai", "AQ.Ab8RN6FakeAuthKey999")
        )
        assertEquals(
            DirectLlmClient.PROVIDER_GROQ,
            DirectLlmClient.resolveProvider("groq", "gsk_test123")
        )
        assertEquals(
            DirectLlmClient.PROVIDER_GROQ,
            DirectLlmClient.resolveProvider("", "gsk_test123")
        )
        assertEquals(
            DirectLlmClient.PROVIDER_OPENROUTER,
            DirectLlmClient.resolveProvider("or", "sk-or-v1-test")
        )
        assertEquals(
            DirectLlmClient.PROVIDER_CUSTOM_OPENAI,
            DirectLlmClient.resolveProvider("cu", "my-custom-key")
        )
    }

    @Test
    fun errorClassifierDistinguishes429Auth404AndNetwork() {
        assertEquals(DirectLlmClient.PoolErrorKind.OK, DirectLlmClient.classifyError(200, ""))
        assertEquals(DirectLlmClient.PoolErrorKind.RATE_LIMIT_429, DirectLlmClient.classifyError(429, "rate limit"))
        assertEquals(DirectLlmClient.PoolErrorKind.AUTH_401_403, DirectLlmClient.classifyError(401, "unauthorized"))
        assertEquals(DirectLlmClient.PoolErrorKind.AUTH_401_403, DirectLlmClient.classifyError(403, "forbidden"))
        assertEquals(DirectLlmClient.PoolErrorKind.MODEL_404, DirectLlmClient.classifyError(404, "model not found"))
        assertEquals(
            DirectLlmClient.PoolErrorKind.NETWORK_DROP,
            DirectLlmClient.classifyError(0, "Unable to resolve host generativelanguage.googleapis.com")
        )
    }

    @Test
    fun pool429And401AutoSwitchAcrossProviders() {
        ApiKeyPool.clearForTests()
        val orKey = ApiKeyPool.addKey(provider = "openrouter", label = "OR #1", apiKey = "sk-or-1")
        val goKey = ApiKeyPool.addKey(provider = "google_ai", label = "Google AQ", apiKey = "AQ.test2")
        val grKey = ApiKeyPool.addKey(provider = "groq", label = "Groq #1", apiKey = "gsk_test3")

        // Normalize saved provider IDs
        assertEquals(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, goKey.provider)
        assertEquals(DirectLlmClient.PROVIDER_GROQ, grKey.provider)

        // OR hits 429 -> cooled down immediately; Google AQ & Groq stay healthy & ranked
        val now = 1_000_000L
        ApiKeyPool.recordProbeResult(
            id = orKey.id,
            ok = false,
            httpCode = 429,
            model = "meta-llama/llama-3.3-70b-instruct:free",
            latencyMs = 240L,
            errorMsg = "Rate limit exceeded",
            nowMs = now
        )
        val healthyAfter429 = ApiKeyPool.getRankedHealthyKeys(nowMs = now)
        assertEquals(2, healthyAfter429.size)
        assertFalse(healthyAfter429.any { it.id == orKey.id })

        val updatedOr = ApiKeyPool.listKeys().first { it.id == orKey.id }
        assertEquals("COOLDOWN 429", updatedOr.statusBadge(now))

        // Google hits 401 -> marked ERROR 401 and skipped; Groq remains READY
        ApiKeyPool.recordProbeResult(
            id = goKey.id,
            ok = false,
            httpCode = 401,
            model = "gemini-2.0-flash",
            latencyMs = 180L,
            errorMsg = "API key invalid",
            nowMs = now
        )
        val updatedGo = ApiKeyPool.listKeys().first { it.id == goKey.id }
        assertEquals("ERROR 401", updatedGo.statusBadge(now))
        assertFalse(updatedGo.isHealthy(now))

        val remaining = ApiKeyPool.getRankedHealthyKeys(nowMs = now)
        assertEquals(1, remaining.size)
        assertEquals(grKey.id, remaining.first().id)

        ApiKeyPool.clearForTests()
    }

    @Test
    fun model404FallbackQueuesProvideMultipleChatModels() {
        assertTrue(DirectLlmClient.fallbackChatModelsForProvider("google_ai_studio").size >= 2)
        assertTrue(DirectLlmClient.fallbackChatModelsForProvider("openrouter").size >= 2)
        assertTrue(DirectLlmClient.fallbackChatModelsForProvider("groq").size >= 2)
    }

    @Test
    fun visionStatusBadgeReflectsAccessibilityAndScreenshotBytes() {
        UnifiedAgentBrain.lastNodeCount = 0
        UnifiedAgentBrain.lastShotBytes = 0
        UnifiedAgentBrain.lastShotError = ""
        assertEquals("EYE OFF · Tap to enable", UnifiedAgentBrain.formatVisionStatusBadge(accessibilityConnected = false))

        UnifiedAgentBrain.lastNodeCount = 14
        assertEquals("EYE TEXT · 14 nodes", UnifiedAgentBrain.formatVisionStatusBadge(accessibilityConnected = true))

        UnifiedAgentBrain.lastShotBytes = 42 * 1024
        UnifiedAgentBrain.lastShotError = ""
        assertEquals("EYE ON · 14 nodes · IMG 42KB", UnifiedAgentBrain.formatVisionStatusBadge(accessibilityConnected = true))
    }
}
