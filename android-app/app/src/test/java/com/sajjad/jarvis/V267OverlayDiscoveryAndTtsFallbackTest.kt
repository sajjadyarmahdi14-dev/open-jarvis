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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class V267OverlayDiscoveryAndTtsFallbackTest {

    @Test
    fun testOverlayDisableBlocksAttachShowStateUpdatesAndRestart() {
        val sm = OverlayVisibilityStateMachine(overlayEnabled = true, overlayPinned = false)

        // Start in ACTIVE speaking -> HUD visible -> background -> returns STANDBY
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onStateUpdate("speaking"))
        assertTrue(sm.isVisible)

        // Toggling overlay_enabled OFF detaches immediately and blocks ALL subsequent updates
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onOverlayEnabledChanged(false))
        assertFalse(sm.overlayEnabled)
        assertFalse(sm.isVisible)

        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onMainActivityForegroundChanged(false))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("listening"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("listening_cmd"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("speaking"))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onExplicitShowRequest())
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onPinnedChanged(true))
        assertFalse(sm.onMicLevel())
        assertFalse(sm.isVisible)

        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onPinnedChanged(false))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        // Even while overlay_enabled=true & unpinned, STANDBY NEVER stays visible
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onOverlayEnabledChanged(true))
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onStateUpdate("standby"))
        assertFalse(sm.isVisible)
        // Pinning ON shows it; flipping pinned OFF hides immediately in STANDBY
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.SHOW, sm.onPinnedChanged(true))
        assertTrue(sm.isVisible)
        assertEquals(OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE, sm.onPinnedChanged(false))
        assertFalse(sm.isVisible)
    }

    @Test
    fun testDiscoveryFallsBackFromLegacy404DiscoverEndpointToFreeEndpointWithHeaderKey() {
        val seenPaths = CopyOnWriteArrayList<String>()
        val seenHeaders = CopyOnWriteArrayList<String>()

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            repeat(2) {
                try {
                    serverSocket.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                        val reqLine = reader.readLine() ?: ""
                        seenPaths.add(reqLine)
                        var keyHdr = ""
                        var contentLen = 0
                        while (true) {
                            val hdr = reader.readLine() ?: break
                            if (hdr.isEmpty()) break
                            val idx = hdr.indexOf(':')
                            if (idx > 0) {
                                val k = hdr.substring(0, idx).trim().lowercase()
                                val v = hdr.substring(idx + 1).trim()
                                if (k == "x-openjarvis-api-key") keyHdr = v
                                if (k == "content-length") contentLen = v.toIntOrNull() ?: 0
                            }
                        }
                        if (contentLen > 0) {
                            val bodyChars = CharArray(contentLen)
                            var rTotal = 0
                            while (rTotal < contentLen) {
                                val r = reader.read(bodyChars, rTotal, contentLen - rTotal)
                                if (r <= 0) break
                                rTotal += r
                            }
                        }
                        seenHeaders.add(keyHdr)

                        val resp = if (reqLine.startsWith("POST /api/models/discover")) {
                            val err = """{"detail":"Not Found"}"""
                            "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: ${err.length}\r\nConnection: close\r\n\r\n$err"
                        } else {
                            val okJson = """{"status":"success","provider":"google_ai_studio","provider_label":"Google AI Studio","verified":true,"verified_count":1,"models":[{"id":"gemini-2.5-flash","name":"Gemini 2.5 Flash","context_length":1048576,"provider":"google_ai_studio","verified":true,"pricing":"free_tier"}]}"""
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${okJson.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$okJson"
                        }
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }

        try {
            val outcome = ModelDiscoveryHelper.discoverModels(
                serverUrl = "http://127.0.0.1:$port",
                apiKey = "AIzaSyLiveEditTextKey777"
            )
            serverThread.join(1500)

            assertTrue(seenPaths.any { it.startsWith("POST /api/models/discover") })
            assertTrue(seenPaths.any { it.startsWith("GET /api/models/free") })
            assertTrue(seenHeaders.all { it == "AIzaSyLiveEditTextKey777" })
            assertTrue(outcome.ok)
            assertEquals("google_ai_studio", outcome.provider)
            assertEquals("Google AI Studio", outcome.providerLabel)
            assertEquals("gemini-2.5-flash", outcome.models.first().id)
        } finally {
            try { serverSocket.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun testTtsFallbackSpeaksViaLocalPlayerWhenEdgeTtsReturnsHttp500AndReleasesAudioFocus() = runBlocking {
        val gen = AtomicLong(1L)
        val events = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        var focusActive = false

        val focusCoord = VoiceAudioFocusCoordinator(
            onRequestFocus = {
                focusActive = true
                events.add("focus_acquired")
                true
            },
            onAbandonFocus = {
                focusActive = false
                events.add("focus_abandoned")
            }
        )

        val fallbackPipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { _, _, _ ->
                // Simulate Edge-TTS /api/tts returning HTTP 500 -> returns null
                null
            },
            onBeforePlayChunk = { text, _ ->
                events.add("before:$text")
            },
            player = { _, _, _, _ ->
                events.add("edge_player_should_not_run")
                true
            },
            fallbackPlayer = { text, _, _ ->
                focusCoord.withAudioFocus {
                    events.add("fallback_speak:$text")
                    assertTrue("AudioFocus must be active while speaking fallback TTS", focusActive)
                    true
                }
            },
            onAllDrained = { _ ->
                events.add("drained")
            },
            finalCooldownMs = 0L,
            fetchTimeoutMs = 500L
        )
        fallbackPipeline.start()
        fallbackPipeline.enqueue(listOf("Yes, sir?"), generationId = 1L)
        delay(200)

        assertTrue(events.contains("before:Yes, sir?"))
        assertTrue(events.contains("focus_acquired"))
        assertTrue(events.contains("fallback_speak:Yes, sir?"))
        assertTrue(events.contains("focus_abandoned"))
        assertTrue(events.contains("drained"))
        assertFalse(events.contains("edge_player_should_not_run"))
        assertFalse("AudioFocus MUST be released in finally after fallback finishes", focusActive)
        fallbackPipeline.stop()
    }

    @Test
    fun testAudioFocusCoordinatorAbandonsEvenIfTtsThrows() {
        var abandoned = AtomicBoolean(false)
        val focusCoord = VoiceAudioFocusCoordinator(
            onRequestFocus = { true },
            onAbandonFocus = { abandoned.set(true) }
        )

        var caught = false
        try {
            focusCoord.withAudioFocus {
                throw IllegalStateException("Simulated MediaPlayer/TTS failure")
            }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertTrue("AudioFocus MUST always be abandoned in finally block", abandoned.get())
        assertFalse(focusCoord.hasAudioFocus)
    }

    @Test
    fun testBackgroundWakeWindowAndCommandParsingContract() {
        assertEquals(120_000L, ProVoiceEngine.ACTIVE_CONV_WINDOW_MS)

        val wakeOnly = ProVoiceEngine.parseWakeAndCommand("Jarvis")
        assertTrue(wakeOnly.isWake)
        assertEquals("", wakeOnly.commandText)

        val wakeFaOnly = ProVoiceEngine.parseWakeAndCommand("جارویس")
        assertTrue(wakeFaOnly.isWake)
        assertEquals("", wakeFaOnly.commandText)

        val oneShot = ProVoiceEngine.parseWakeAndCommand("Jarvis turn on flashlight")
        assertTrue(oneShot.isWake)
        assertEquals("turn on flashlight", oneShot.commandText)
    }
}
