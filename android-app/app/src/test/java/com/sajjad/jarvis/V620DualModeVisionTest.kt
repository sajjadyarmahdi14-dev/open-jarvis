package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification suite for OpenJarvis v6.2.0 Dual-Mode Routing & Always-On Pixel Vision.
 */
class V620DualModeVisionTest {

    @Test
    fun dualModeRoutingRequiresValidatedInternetAndHealthyKey() {
        assertEquals(
            NetworkMonitor.RoutingMode.ONLINE_AI,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = true, hasHealthyApiKey = true)
        )
        assertEquals(
            NetworkMonitor.RoutingMode.OFFLINE_LOCAL,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = false, hasHealthyApiKey = true)
        )
        assertEquals(
            NetworkMonitor.RoutingMode.OFFLINE_LOCAL,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = true, hasHealthyApiKey = false)
        )
        assertEquals(
            NetworkMonitor.RoutingMode.OFFLINE_LOCAL,
            NetworkMonitor.resolveRoutingMode(hasValidatedInternet = false, hasHealthyApiKey = false)
        )
        assertEquals("ONLINE · LIVE SCREEN", NetworkMonitor.formatModeBadge(NetworkMonitor.RoutingMode.ONLINE_AI))
        assertEquals("OFFLINE · LOCAL", NetworkMonitor.formatModeBadge(NetworkMonitor.RoutingMode.OFFLINE_LOCAL))
    }

    @Test
    fun networkDropClassifierDetectsOfflineAndUnreachableErrors() {
        assertTrue(NetworkMonitor.isNetworkDropError("Unable to resolve host generativelanguage.googleapis.com"))
        assertTrue(NetworkMonitor.isNetworkDropError("Network is unreachable"))
        assertTrue(NetworkMonitor.isNetworkDropError("Failed to connect to /142.250.1.1"))
        assertTrue(NetworkMonitor.isNetworkDropError("Connection refused"))
        assertTrue(NetworkMonitor.isNetworkDropError("SocketTimeoutException"))
        assertFalse(NetworkMonitor.isNetworkDropError("HTTP 429 rate limit exceeded"))
        assertFalse(NetworkMonitor.isNetworkDropError("Invalid JSON response"))
    }

    @Test
    fun modelFilterExcludesNonChatModelsAndRanksFastChatModelsFirst() {
        assertFalse(DirectLlmClient.isChatCapableModel("lyria-realtime-exp"))
        assertFalse(DirectLlmClient.isChatCapableModel("gemini-2.5-flash-tts"))
        assertFalse(DirectLlmClient.isChatCapableModel("text-embedding-004"))
        assertFalse(DirectLlmClient.isChatCapableModel("whisper-large-v3"))
        assertFalse(DirectLlmClient.isChatCapableModel("veo-2.0-generate"))
        assertFalse(DirectLlmClient.isChatCapableModel("imagen-3.0-generate"))
        assertFalse(DirectLlmClient.isChatCapableModel("gemini-audio-preview"))
        assertTrue(DirectLlmClient.isChatCapableModel("gemma-4-27b-it"))
        assertTrue(DirectLlmClient.isChatCapableModel("gemini-2.5-flash"))
        assertTrue(DirectLlmClient.isChatCapableModel("gemini-2.0-flash"))

        val ranked = DirectLlmClient.rankChatModels(
            listOf(
                DirectLlmClient.DiscoveredModelItem(id = "lyria-realtime-exp", name = "Lyria"),
                DirectLlmClient.DiscoveredModelItem(id = "some-other-llm:free", name = "Other"),
                DirectLlmClient.DiscoveredModelItem(id = "gemini-2.5-flash", name = "Gemini 2.5 Flash"),
                DirectLlmClient.DiscoveredModelItem(id = "gemma-4-27b-it", name = "Gemma 4"),
                DirectLlmClient.DiscoveredModelItem(id = "text-embedding-004", name = "Embed")
            )
        )
        assertEquals(listOf("gemma-4-27b-it", "gemini-2.5-flash", "some-other-llm:free"), ranked.map { it.id })
    }

    @Test
    fun pixelVisionAutoAttachesForSparseScreensVisualAppsAndVisualGoals() {
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 4, packageName = "com.example.app", goal = "hello"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 24, packageName = "com.android.camera", goal = "open settings"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 24, packageName = "com.instagram.android", goal = "scroll"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 24, packageName = "com.android.settings", goal = "set timer 3s"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 24, packageName = "com.android.settings", goal = "تایمر ۳ ثانیه بگذار"))
        assertFalse(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 24, packageName = "com.android.settings", goal = "turn on wifi"))
    }

    @Test
    fun universalActionsParseCleanlyAndMaxStepsHasMultiStepHeadroom() {
        assertEquals(12, UnifiedAgentBrain.MAX_STEPS)
        val actions = listOf("tap_label", "long_press", "double_tap", "scroll", "drag", "recents", "wait", "done")
        for (a in actions) {
            val res = UnifiedAgentBrain.parseResponse("""{"reply":"ok","action":"$a","done":false,"x":100,"y":200,"x2":100,"y2":800,"label":"Pro"}""")
            assertEquals(a, res.action)
            assertFalse(res.done)
        }
    }

    @Test
    fun apiKeyPoolHasHealthyKeyTracksAvailability() {
        ApiKeyPool.clearForTests()
        assertFalse(ApiKeyPool.hasHealthyKey())
        val entry = ApiKeyPool.addKey(provider = "google", label = "Primary", apiKey = "AIzaTest123")
        assertTrue(ApiKeyPool.hasHealthyKey())
        ApiKeyPool.recordFailure(id = entry.id, httpCode = 429, cooldownMs = 60_000L)
        assertFalse(ApiKeyPool.hasHealthyKey())
        ApiKeyPool.clearForTests()
    }
}
