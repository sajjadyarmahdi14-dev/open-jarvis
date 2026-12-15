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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class ProVoiceEngineBargeInAndPrefetchTest {

    @Test
    fun testWakeLockAndWifiLockAcquireAndReleaseLifecycle() {
        var cpuHeld = false
        var wifiHeld = false
        val coordinator = VoiceLockCoordinator(
            onAcquireCpu = { cpuHeld = true; true },
            onAcquireWifi = { wifiHeld = true; true },
            onReleaseCpu = { cpuHeld = false },
            onReleaseWifi = { wifiHeld = false }
        )

        assertFalse(coordinator.cpuLockActive)
        assertFalse(coordinator.wifiLockActive)

        coordinator.acquireAll()
        assertTrue("PARTIAL_WAKE_LOCK must be acquired when 24/7 mode starts", cpuHeld)
        assertTrue("WifiLock must be acquired when 24/7 mode starts", wifiHeld)
        assertTrue(coordinator.cpuLockActive)
        assertTrue(coordinator.wifiLockActive)

        coordinator.releaseAll()
        assertFalse("PARTIAL_WAKE_LOCK must be released cleanly on stop", cpuHeld)
        assertFalse("WifiLock must be released cleanly on stop", wifiHeld)
        assertFalse(coordinator.cpuLockActive)
        assertFalse(coordinator.wifiLockActive)
    }

    @Test
    fun testZeroPcmWatchdogTriggersRecoveryAfter1500msZeroAudio() {
        val watchdog = ProVoiceEngine.Companion.ZeroPcmWatchdog(1500L)

        // Normal non-zero audio never triggers recovery
        assertFalse(watchdog.step(maxAbs = 450, nowMs = 0L, isMuted = false, isInCall = false))
        assertFalse(watchdog.step(maxAbs = 320, nowMs = 500L, isMuted = false, isInCall = false))

        // Sustained all-zero PCM while muted or in-call never triggers recovery
        assertFalse(watchdog.step(maxAbs = 0, nowMs = 1000L, isMuted = true, isInCall = false))
        assertFalse(watchdog.step(maxAbs = 0, nowMs = 3000L, isMuted = true, isInCall = false))
        assertFalse(watchdog.step(maxAbs = 0, nowMs = 3100L, isMuted = false, isInCall = true))
        assertFalse(watchdog.step(maxAbs = 0, nowMs = 5000L, isMuted = false, isInCall = true))

        // Unmuted + not-in-call: 0..1450ms does not trigger yet
        for (t in 0L..1450L step 50L) {
            assertFalse(watchdog.step(maxAbs = 0, nowMs = 6000L + t, isMuted = false, isInCall = false))
        }
        // Reaching >= 1500ms triggers recovery cleanly
        assertTrue(watchdog.step(maxAbs = 0, nowMs = 7550L, isMuted = false, isInCall = false))
        assertEquals(1, watchdog.recoveryCount)
    }

    @Test
    fun testParallelTtsPrefetchPreservesStrictOrderAndCancelsCleanlyOnGenerationBump() = runBlocking {
        val coalesced = SpeechCoalescer.coalesceSentences(
            listOf("One.", "Check battery optimization now.", "2.", "Disable restrictions for clean listening.")
        )
        assertTrue(coalesced.isNotEmpty())
        assertFalse(coalesced.any { it.trim().equals("One.", ignoreCase = true) || it.trim() == "2." })

        val gen = AtomicLong(1L)
        val fetchStarted = CopyOnWriteArrayList<String>()
        val playedOrder = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + Job())

        val pipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { text, _, _ ->
                fetchStarted.add(text)
                // Make chunk #1 slower than chunk #2 to prove parallel fetch + strict ordered playback
                if (text.startsWith("Sentence one")) delay(120) else delay(20)
                text.toByteArray()
            },
            player = { text, _, genId, _ ->
                if (genId != gen.get()) return@SpeechPrefetchPipeline false
                playedOrder.add(text)
                delay(40)
                true
            },
            maxConcurrentPrefetch = 2,
            bufferCapacity = 4,
            finalCooldownMs = 10L
        )
        pipeline.start()

        pipeline.enqueue(
            listOf(
                "Sentence one is long enough to exceed the sixty character coalescing threshold cleanly.",
                "Sentence two is also long enough to trigger parallel Edge TTS audio prefetching right away."
            ),
            generationId = 1L
        )
        delay(450)
        assertEquals(2, playedOrder.size)
        assertTrue(playedOrder[0].startsWith("Sentence one"))
        assertTrue(playedOrder[1].startsWith("Sentence two"))
        // Verify chunk #2 started fetching concurrently BEFORE chunk #1 finished (120ms) + played (40ms)
        assertEquals(2, fetchStarted.size)

        // Verify generation bump + cancelAll drains pending chunks cleanly without playing them
        playedOrder.clear()
        val slowPipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { text, g, _ ->
                delay(80)
                if (g != gen.get()) null else text.toByteArray()
            },
            player = { text, _, g, _ ->
                if (g == gen.get()) playedOrder.add(text)
                true
            },
            maxConcurrentPrefetch = 2,
            bufferCapacity = 4,
            finalCooldownMs = 0L
        )
        slowPipeline.start()
        slowPipeline.enqueue(
            listOf("Long first spoken sentence that gets interrupted immediately.", "Second stale sentence must never play."),
            generationId = 1L
        )
        delay(15)
        gen.incrementAndGet()
        slowPipeline.cancelAll()
        delay(160)
        assertTrue("Bumping speechGenerationId and canceling pipeline must drop all stale chunks", playedOrder.isEmpty())
        pipeline.stop()
        slowPipeline.stop()
    }

    @Test
    fun testSpeakingBargeInMonitorWakeParseAndSelfEchoSuppression() {
        val monitor = ProVoiceEngine.Companion.SpeakingBargeInMonitor()

        // 1. Self-echo guard: speaker active + spoken text contains "Jarvis" -> MUST suppress!
        val echoStep = monitor.step(
            nowMs = 100L,
            filteredRms = 1200.0,
            hasHeadphones = false,
            currentlySpokenText = "Say Jarvis whenever you need me, sir.",
            allowBargeIn = true
        )
        assertTrue(echoStep is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.SuppressedSelfEcho)

        // 2. With headphones connected, self-echo suppression does NOT mute genuine user barge-in!
        monitor.reset()
        var onsetSeen = false
        for (i in 0..3) {
            val st = monitor.step(
                nowMs = i * 50L,
                filteredRms = 320.0,
                hasHeadphones = true,
                currentlySpokenText = "Say Jarvis whenever you need me, sir.",
                allowBargeIn = true,
                ambientNoiseFloor = 85.0
            )
            if (st is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.SpeechSpikeOnset) {
                onsetSeen = true
                break
            }
        }
        assertTrue("Headphones active must allow crisp user barge-in even if Jarvis appears in spoken text", onsetSeen)

        // 3. Loudspeaker steady TTS bleed (~200 RMS) -> normal playback does not trigger; crisp voice spike (700 RMS) triggers onset & CaptureReady (1.1s+)
        monitor.reset()
        for (i in 0..5) {
            val st = monitor.step(
                nowMs = i * 50L,
                filteredRms = 200.0,
                hasHeadphones = false,
                currentlySpokenText = "The weather in Tehran today is sunny and clear.",
                allowBargeIn = true
            )
            assertTrue(st is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.None)
        }

        var spikeOnset = false
        var captureReady = false
        for (i in 6..35) {
            val rms = if (i in 6..18) 850.0 else 120.0
            val st = monitor.step(
                nowMs = i * 50L,
                filteredRms = rms,
                hasHeadphones = false,
                currentlySpokenText = "The weather in Tehran today is sunny and clear.",
                allowBargeIn = true
            )
            if (st is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.SpeechSpikeOnset) spikeOnset = true
            if (st is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.CaptureReady) {
                captureReady = true
                break
            }
        }
        assertTrue("Loudspeaker user voice spike must trigger barge-in onset", spikeOnset)
        assertTrue("Barge-in snippet must finish capture ready after >= 1.1s", captureReady)

        // 4. Wake-word transcript matching strictness
        val wakeOnlyEn = ProVoiceEngine.Companion.parseBargeInWakeTranscript("Jarvis")
        assertTrue(wakeOnlyEn.isWake)
        assertEquals("", wakeOnlyEn.commandText)

        val wakeOnlyFa = ProVoiceEngine.Companion.parseBargeInWakeTranscript("جارویس")
        assertTrue(wakeOnlyFa.isWake)
        assertEquals("", wakeOnlyFa.commandText)

        val wakeCmdEn = ProVoiceEngine.Companion.parseBargeInWakeTranscript("Jarvis turn off flashlight")
        assertTrue(wakeCmdEn.isWake)
        assertEquals("turn off flashlight", wakeCmdEn.commandText)

        val wakeCmdFa = ProVoiceEngine.Companion.parseBargeInWakeTranscript("جارویس نه منظورم ساعت بود")
        assertTrue(wakeCmdFa.isWake)
        assertEquals("نه منظورم ساعت بود", wakeCmdFa.commandText)

        // Non-wake noise / random TTS words containing "service" in a sentence must NEVER cut playback!
        val randomTts = ProVoiceEngine.Companion.parseBargeInWakeTranscript("customer service desk is available today")
        assertFalse(randomTts.isWake)
    }
}
