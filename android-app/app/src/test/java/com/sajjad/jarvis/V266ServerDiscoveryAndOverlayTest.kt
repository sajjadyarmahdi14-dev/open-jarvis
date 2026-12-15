package com.sajjad.jarvis

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V266ServerDiscoveryAndOverlayTest {

    @Test
    fun testDefaultServerUrlAndOneTimeLegacyIpMigration() {
        assertEquals("http://31.57.63.41:8765", ServerConfig.DEFAULT_SERVER_URL)

        val (blankResolved, _) = ServerConfig.migrateOrNormalizeServerUrl("", migratedBefore = false)
        assertEquals("http://31.57.63.41:8765", blankResolved)

        val (legacyResolved, _) = ServerConfig.migrateOrNormalizeServerUrl(
            "http://104.252.175.159:8765",
            migratedBefore = false
        )
        assertEquals("http://31.57.63.41:8765", legacyResolved)

        val (customPreserved, _) = ServerConfig.migrateOrNormalizeServerUrl(
            "http://192.168.1.50:8765/",
            migratedBefore = true
        )
        assertEquals("http://192.168.1.50:8765", customPreserved)
    }

    @Test
    fun testTtsPrefetchAlwaysExitsSpeakingOnHttp500OrTimeout() = runBlocking {
        val gen = java.util.concurrent.atomic.AtomicLong(1L)
        val beforePlayCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)
        val drainedCalled = AtomicBoolean(false)
        val scope = CoroutineScope(Dispatchers.Default + Job())

        // 1. Immediate HTTP 500 -> fetcher returns null -> NEVER enters SPEAKING, exits cleanly via onAllDrained
        val errorPipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { _, _, _ -> null },
            onBeforePlayChunk = { _, _ -> beforePlayCount.incrementAndGet() },
            player = { _, _, _, _ -> true },
            onAllDrained = { _ -> drainedCalled.set(true) },
            finalCooldownMs = 0L,
            fetchTimeoutMs = 500L,
            onChunkSkipped = { _, _ -> skippedCount.incrementAndGet() }
        )
        errorPipeline.start()
        errorPipeline.enqueue(
            listOf("Hello sir, checking server audio error recovery right now cleanly."),
            generationId = 1L
        )
        delay(180)
        assertEquals("SPEAKING must NOT start when TTS returns null", 0, beforePlayCount.get())
        assertEquals("onChunkSkipped must fire for failed TTS", 1, skippedCount.get())
        assertTrue("onAllDrained must ALWAYS run cleanly in finally", drainedCalled.get())
        assertEquals(0, errorPipeline.pendingCount())
        errorPipeline.stop()

        // 2. Hanging /api/tts exceeding fetchTimeoutMs -> strict timeout unblocks & exits cleanly
        drainedCalled.set(false)
        skippedCount.set(0)
        val timeoutPipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { _, _, _ ->
                delay(2_000L)
                "late".toByteArray()
            },
            onBeforePlayChunk = { _, _ -> beforePlayCount.incrementAndGet() },
            player = { _, _, _, _ -> true },
            onAllDrained = { _ -> drainedCalled.set(true) },
            finalCooldownMs = 0L,
            fetchTimeoutMs = 150L,
            onChunkSkipped = { _, _ -> skippedCount.incrementAndGet() }
        )
        timeoutPipeline.start()
        timeoutPipeline.enqueue(
            listOf("Timeout test sentence long enough not to be merged accidentally."),
            generationId = 1L
        )
        delay(350)
        assertEquals(0, beforePlayCount.get())
        assertEquals(1, skippedCount.get())
        assertTrue("Timed out TTS chunk must exit SPEAKING cleanly via onAllDrained", drainedCalled.get())
        timeoutPipeline.stop()
    }

    @Test
    fun testModelDiscoverySendsCurrentApiKeyFieldAndKeepsGoogleModelsWithoutOpenRouterFallback() {
        val capturedHeaderKey = java.util.concurrent.atomic.AtomicReference<String>("")
        val capturedRequestPath = java.util.concurrent.atomic.AtomicReference<String>("")
        val capturedRequestBody = java.util.concurrent.atomic.AtomicReference<String>("")

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            try {
                serverSocket.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val reqLine = reader.readLine() ?: ""
                    capturedRequestPath.set(reqLine)
                    var contentLen = 0
                    while (true) {
                        val hdr = reader.readLine() ?: break
                        if (hdr.isEmpty()) break
                        val idx = hdr.indexOf(':')
                        if (idx > 0) {
                            val k = hdr.substring(0, idx).trim().lowercase()
                            val v = hdr.substring(idx + 1).trim()
                            if (k == "x-openjarvis-api-key") capturedHeaderKey.set(v)
                            if (k == "content-length") contentLen = v.toIntOrNull() ?: 0
                        }
                    }
                    val bodyChars = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val r = reader.read(bodyChars, read, contentLen - read)
                        if (r <= 0) break
                        read += r
                    }
                    capturedRequestBody.set(String(bodyChars, 0, read))

                    val jsonBody = """{"status":"success","provider":"google_ai_studio","provider_label":"Google AI Studio","verified":true,"verified_count":1,"models":[{"id":"gemini-2.5-flash","name":"Gemini 2.5 Flash","context_length":1048576,"description":"Verified Live","provider":"google_ai_studio","verified":true,"pricing":"free_tier"}]}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${jsonBody.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$jsonBody"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }

        try {
            val outcome = ModelDiscoveryHelper.discoverModels(
                serverUrl = "http://127.0.0.1:$port",
                apiKey = "AIzaSyLiveInputKey999"
            )
            serverThread.join(1500)

            assertTrue(capturedRequestPath.get().startsWith("POST /api/models/discover"))
            assertEquals("AIzaSyLiveInputKey999", capturedHeaderKey.get())
            assertTrue(capturedRequestBody.get().contains("AIzaSyLiveInputKey999"))

            assertTrue(outcome.ok)
            assertEquals("google_ai_studio", outcome.provider)
            assertEquals("Google AI Studio", outcome.providerLabel)
            assertTrue(outcome.verified)
            assertEquals(1, outcome.models.size)
            assertEquals("gemini-2.5-flash", outcome.models[0].id)
            assertFalse("Curated OpenRouter fallback must NEVER activate for Google keys", ModelDiscoveryHelper.shouldAllowCuratedOpenRouterFallback("AIzaSyLiveInputKey999", "google_ai_studio", hadError = true))
        } finally {
            try { serverSocket.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun testOverlayDisabledToggleNeverShowsAcrossAllStatesOrServiceRestart() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = true)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("listening"))
        assertTrue(sm.isVisible)

        // Turning overlay_enabled OFF hides immediately
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onOverlayEnabledChanged(false))
        assertFalse(sm.isVisible)

        // Calling show / state updates / mic ticks while disabled NEVER displays HUD
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onExplicitShowRequest())
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("listening"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("speaking"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onTextUpdate())
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onMainActivityForegroundChanged(false))
        assertFalse(sm.onMicLevel())
        assertFalse(sm.isVisible)

        // Re-enabling restores normal HUD operation (respecting pinned state)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onOverlayEnabledChanged(true))
        assertTrue(sm.isVisible)
    }
}
