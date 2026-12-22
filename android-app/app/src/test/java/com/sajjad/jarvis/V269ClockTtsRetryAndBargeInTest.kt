package com.sajjad.jarvis

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.sajjad.jarvis.router.domains.UtilityDomain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class V269ClockTtsRetryAndBargeInTest {

    private class InMemorySharedPreferences(
        initial: Map<String, Any?> = emptyMap()
    ) : SharedPreferences {
        private val data = initial.toMutableMap()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private fun fakeContextWithPrefs(prefsMap: Map<String, Any?>): Context {
        val prefs = InMemorySharedPreferences(prefsMap)
        return object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getPackageName(): String = "com.sajjad.jarvis"
        }
    }

    @Test
    fun testLocalCommandRouterResolvesNaturalTehranTimeWithoutScreenCaptureOrLlm() {
        val tehranCtx = fakeContextWithPrefs(
            mapOf(
                UtilityDomain.PREF_TIMEZONE to "Asia/Tehran",
                "briefing_city" to "Tehran"
            )
        )

        val enQueries = listOf(
            "what time",
            "what time it is",
            "what time is it",
            "tell me the time",
            "current time",
            "without looking at my screen tell me what time it",
            "time in tehran"
        )
        for (q in enQueries) {
            val res = LocalCommandRouter.route(tehranCtx, q)
            assertTrue("Query '$q' MUST resolve locally", res.handled)
            assertEquals("clock_time", res.category)
            assertNotNull(res.spokenFeedback)
            assertTrue(
                "Reply '${res.spokenFeedback}' for '$q' must cite Tehran time",
                res.spokenFeedback!!.contains("Tehran time")
            )
        }

        val faQueries = listOf("ساعت چنده", "ساعت چیه", "الان ساعت چنده")
        for (q in faQueries) {
            val res = LocalCommandRouter.route(tehranCtx, q)
            assertTrue("Persian query '$q' MUST resolve locally", res.handled)
            assertEquals("clock_time", res.category)
            assertNotNull(res.spokenFeedback)
            assertTrue(
                "Persian reply '${res.spokenFeedback}' must cite به وقت تهران",
                res.spokenFeedback!!.contains("به وقت تهران")
            )
        }

        // Verify timezone resolution rules (Asia/Tehran default for Tehran vs explicit zone / device fallback)
        assertEquals("Asia/Tehran", UtilityDomain.resolveTimeZoneFromPrefs("", "Tehran").id)
        assertEquals("America/New_York", UtilityDomain.resolveTimeZoneFromPrefs("America/New_York", "Tehran").id)
        assertEquals(TimeZone.getDefault().id, UtilityDomain.resolveTimeZoneFromPrefs("", "London").id)
        assertEquals(TimeZone.getDefault().id, UtilityDomain.resolveTimeZoneFromPrefs("device", "Tehran").id)
    }

    @Test
    fun testTtsRetriesOnceBeforeFallbackAndPlaysPrimaryOnRecovery() = runBlocking {
        // 1. Transient failure on attempt 1 -> automatic fast retry succeeds on attempt 2 -> NO fallback!
        val attemptsCount = AtomicInteger(0)
        val recovered = TtsRetryHelper.fetchWithRetry(
            maxAttempts = 2,
            retryDelayMs = 20L,
            attemptBlock = { attempt ->
                attemptsCount.incrementAndGet()
                if (attempt == 1) null else byteArrayOf(1, 2, 3, 4)
            }
        )
        assertEquals(2, attemptsCount.get())
        assertNotNull("Second retry attempt must succeed", recovered)

        // Wire into SpeechPrefetchPipeline: must play primary player and NEVER invoke fallbackPlayer
        val primaryPlayed = CopyOnWriteArrayList<String>()
        val fallbackPlayed = CopyOnWriteArrayList<String>()
        val gen = AtomicLong(1L)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val attemptPerCall = AtomicInteger(0)

        val pipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { gen.get() },
            fetcher = { _, _, _ ->
                TtsRetryHelper.fetchWithRetry(
                    maxAttempts = 2,
                    retryDelayMs = 15L,
                    attemptBlock = { att ->
                        attemptPerCall.incrementAndGet()
                        if (att == 1) null else ByteArray(300) { 7 }
                    }
                )
            },
            player = { text, _, _, _ ->
                primaryPlayed.add(text)
                true
            },
            fallbackPlayer = { text, _, _ ->
                fallbackPlayed.add(text)
                true
            },
            finalCooldownMs = 0L
        )
        pipeline.start()
        pipeline.enqueue(listOf("Tehran time check recovered cleanly after single retry, sir."), generationId = 1L)
        delay(180)
        assertEquals(1, primaryPlayed.size)
        assertTrue("Fallback must NOT run when retry succeeds", fallbackPlayed.isEmpty())
        assertEquals(2, attemptPerCall.get())
        pipeline.stop()

        // 2. When BOTH attempts fail, null returns and fallbackPlayer executes cleanly
        val failAttempts = AtomicInteger(0)
        val exhausted = TtsRetryHelper.fetchWithRetry(
            maxAttempts = 2,
            retryDelayMs = 10L,
            attemptBlock = {
                failAttempts.incrementAndGet()
                null
            }
        )
        assertEquals(2, failAttempts.get())
        assertNull(exhausted)
    }

    @Test
    fun testWakeBargeInDuringSpeakingStopsBothPlayersAndEntersListening() {
        // Verify wake recognition during SPEAKING covers "Jarvis", "جارویس" and phonetic variants
        for (wake in listOf("Jarvis", "جارویس", "jarvish", "jarviz", "جارویش", "جارویز")) {
            val res = ProVoiceEngine.Companion.parseBargeInWakeTranscript(wake)
            assertTrue("Expected '$wake' to trigger live wake barge-in", res.isWake)
            assertEquals("", res.commandText)
        }

        // Verify non-empty energy guard & STANDBY "No speech detected" UI suppression
        val allZeroPcm = ByteArray(1600) { 0 }
        assertFalse(ProVoiceEngine.Companion.hasSpeechEnergy(allZeroPcm))
        val speechPcm = ByteArray(1600) { i -> if (i % 2 == 0) 0 else 40 }
        assertTrue(ProVoiceEngine.Companion.hasSpeechEnergy(speechPcm))

        assertFalse(ProVoiceEngine.Companion.shouldEmitSttDiagnostic("No speech detected in audio", isDirectTap = false))
        assertTrue(ProVoiceEngine.Companion.shouldEmitSttDiagnostic("HTTP 502", isDirectTap = false))
        assertFalse(ProVoiceEngine.Companion.shouldEmitSttDiagnostic("No speech detected in audio", isDirectTap = true))

        // Verify atomic interruption: bumps generationId, stops MediaPlayer AND localTts, cancels stream, clears queue, enters LISTENING
        val generationId = AtomicLong(4L)
        val mediaPlayerStopped = AtomicBoolean(false)
        val localTtsStopped = AtomicBoolean(false)
        val activeStreamCancelled = AtomicBoolean(false)
        val queueCleared = AtomicBoolean(false)
        val currentState = java.util.concurrent.atomic.AtomicReference("SPEAKING")

        val controller = LiveWakeBargeInController(
            bumpGenerationId = { generationId.incrementAndGet() },
            stopMediaPlayer = { mediaPlayerStopped.set(true) },
            stopLocalTts = { localTtsStopped.set(true) },
            cancelActiveStream = { activeStreamCancelled.set(true) },
            clearQueuedChunks = { queueCleared.set(true) },
            enterActiveListening = { currentState.set("LISTENING") }
        )

        val newGen = controller.executeWakeInterrupt()
        assertEquals(5L, newGen)
        assertEquals(5L, generationId.get())
        assertTrue("Active MediaPlayer MUST be stopped immediately", mediaPlayerStopped.get())
        assertTrue("Android local TextToSpeech MUST be stopped immediately", localTtsStopped.get())
        assertTrue("Active /api/chat/stream MUST be cancelled immediately", activeStreamCancelled.get())
        assertTrue("Queued TTS chunks MUST be cleared immediately", queueCleared.get())
        assertEquals("LISTENING", currentState.get())
    }

    @Test
    fun testExecuteAtomicBargeInWakeOnlyStopsPlayersCancelsStreamDrainsPrefetchQueueAndEntersListening() = runBlocking {
        val wakeOnlyInputs = listOf(
            "Jarvis",
            "jarvis!",
            "jarvish",
            "jarviz",
            "jarves",
            "جارویس",
            "جارویش",
            "جارویز",
            "یا رویس",
            "سلام، جارویش!"
        )
        for (wake in wakeOnlyInputs) {
            assertTrue("Expected '$wake' to match isJarvisWakeWord", ProVoiceEngine.isJarvisWakeWord(wake))
            val parsed = ProVoiceEngine.parseBargeInWakeTranscript(wake)
            assertTrue(parsed.isWake)
            assertEquals("Expected wake-only '$wake' to yield empty inline command", "", parsed.commandText)
        }

        val generationId = AtomicLong(10L)
        val mediaPlayerStopped = AtomicBoolean(false)
        val localTtsStopped = AtomicBoolean(false)
        val activeStreamCancelled = AtomicBoolean(false)
        val hapticTicked = AtomicBoolean(false)
        val echoTailFlushed = AtomicBoolean(false)
        val state = AtomicReference("SPEAKING")
        val playedChunks = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + Job())

        val pipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { generationId.get() },
            fetcher = { text, g, _ ->
                delay(70)
                if (g != generationId.get()) null else text.toByteArray()
            },
            player = { text, _, g, _ ->
                if (g == generationId.get()) playedChunks.add(text)
                true
            },
            maxConcurrentPrefetch = 2,
            bufferCapacity = 4,
            finalCooldownMs = 0L
        )
        pipeline.start()
        pipeline.enqueue(
            listOf(
                "First sentence interrupted mid-stream by live Jarvis barge-in.",
                "Second queued sentence that must be drained immediately.",
                "Third queued sentence that must never play."
            ),
            generationId = 10L
        )
        delay(20)

        val controller = LiveWakeBargeInController(
            bumpGenerationId = { generationId.incrementAndGet() },
            stopMediaPlayer = { mediaPlayerStopped.set(true) },
            stopLocalTts = { localTtsStopped.set(true) },
            cancelActiveStream = { activeStreamCancelled.set(true) },
            clearQueuedChunks = { pipeline.cancelAll() },
            enterActiveListening = { state.set("ACTIVE_CONVERSATION") },
            triggerHapticTick = { hapticTicked.set(true) },
            flushEchoTail = { echoTailFlushed.set(true) }
        )

        val parsed = ProVoiceEngine.parseBargeInWakeTranscript("جارویش")
        assertTrue(ProVoiceEngine.isJarvisWakeWord("جارویش"))
        val newGen = controller.executeAtomicBargeIn(parsed.commandText)

        delay(160)
        assertEquals(11L, newGen)
        assertEquals(11L, generationId.get())
        assertTrue(mediaPlayerStopped.get())
        assertTrue(localTtsStopped.get())
        assertTrue(activeStreamCancelled.get())
        assertTrue(hapticTicked.get())
        assertTrue(echoTailFlushed.get())
        assertEquals(0, pipeline.pendingCount())
        assertTrue("Drained prefetch queue must play zero queued chunks", playedChunks.isEmpty())
        assertEquals("ACTIVE_CONVERSATION", state.get())
        pipeline.stop()
    }

    @Test
    fun testExecuteAtomicBargeInWithInlineCommandStopsPlaybackAndDispatchesCommand() {
        val cases = listOf(
            "Jarvis stop" to "stop",
            "جارویس بس کن" to "بس کن",
            "Jarvis what time is it" to "what time is it",
            "یا رویس ساعت چنده" to "ساعت چنده"
        )
        for ((transcript, expectedCmd) in cases) {
            assertTrue(ProVoiceEngine.isJarvisWakeWord(transcript))
            val parsed = ProVoiceEngine.parseBargeInWakeTranscript(transcript)
            assertTrue(parsed.isWake)
            assertEquals(expectedCmd, parsed.commandText)

            val gen = AtomicLong(2L)
            val mediaStopped = AtomicBoolean(false)
            val ttsStopped = AtomicBoolean(false)
            val streamCancelled = AtomicBoolean(false)
            val queueCleared = AtomicBoolean(false)
            val dispatched = AtomicReference("")
            val enteredListening = AtomicBoolean(false)

            val controller = LiveWakeBargeInController(
                bumpGenerationId = { gen.incrementAndGet() },
                stopMediaPlayer = { mediaStopped.set(true) },
                stopLocalTts = { ttsStopped.set(true) },
                cancelActiveStream = { streamCancelled.set(true) },
                clearQueuedChunks = { queueCleared.set(true) },
                enterActiveListening = { enteredListening.set(true) },
                dispatchCommand = { cmd -> dispatched.set(cmd) }
            )

            val newGen = controller.executeAtomicBargeIn(parsed.commandText)
            assertEquals(3L, newGen)
            assertTrue(mediaStopped.get())
            assertTrue(ttsStopped.get())
            assertTrue(streamCancelled.get())
            assertTrue(queueCleared.get())
            assertFalse("Inline command must dispatch immediately instead of waiting in passive listening", enteredListening.get())
            assertEquals(expectedCmd, dispatched.get())
        }
    }

    @Test
    fun testSelfEchoGuardBlocksLoudspeakerWhileAllowingHeadphoneBargeIn() {
        val monitor = ProVoiceEngine.Companion.SpeakingBargeInMonitor()
        val selfEchoChunks = listOf(
            "You can just say Jarvis whenever you want.",
            "هر وقت خواستید بگویید جارویس در خدمت شماست.",
            "J.A.R.V.I.S. diagnostics nominal."
        )

        for (chunk in selfEchoChunks) {
            monitor.reset()
            val speakerStep = monitor.step(
                nowMs = 100L,
                filteredRms = 1100.0,
                hasHeadphones = false,
                currentlySpokenText = chunk,
                allowBargeIn = true,
                currentSampleIndex = 1600L
            )
            assertTrue("Loudspeaker must suppress self-echo for '$chunk'", speakerStep is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.SuppressedSelfEcho)

            // With headphones connected, user speaking above 180f RMS triggers 1.1s snapshot cleanly
            monitor.reset()
            var spikeAtMs = -1L
            var readyDurationMs = -1L
            for (i in 0..20) {
                val now = i * 50L
                val act = monitor.step(
                    nowMs = now,
                    filteredRms = 260.0,
                    hasHeadphones = true,
                    currentlySpokenText = chunk,
                    allowBargeIn = true,
                    ambientNoiseFloor = 80.0,
                    currentSampleIndex = (i + 1) * 800L
                )
                if (act is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.SpeechSpikeOnset) {
                    spikeAtMs = now
                }
                if (act is ProVoiceEngine.Companion.SpeakingBargeInMonitor.StepAction.CaptureReady) {
                    readyDurationMs = act.durationMs
                    break
                }
            }
            assertTrue("Headphones must allow barge-in spike onset for '$chunk'", spikeAtMs >= 0L)
            assertEquals(ProVoiceEngine.BARGE_IN_SNAPSHOT_MS, readyDurationMs)
        }

        // AEC allowed ONLY during SPEAKING with allowBargeIn=true, detached in STANDBY/ACTIVE_CONVERSATION
        assertTrue(ProVoiceEngine.shouldUseSpeakingEchoCanceler(ProVoiceEngine.EngineState.SPEAKING, true))
        assertFalse(ProVoiceEngine.shouldUseSpeakingEchoCanceler(ProVoiceEngine.EngineState.SPEAKING, false))
        assertFalse(ProVoiceEngine.shouldUseSpeakingEchoCanceler(ProVoiceEngine.EngineState.STANDBY, true))
        assertFalse(ProVoiceEngine.shouldUseSpeakingEchoCanceler(ProVoiceEngine.EngineState.ACTIVE_CONVERSATION, true))
    }

    @Test
    fun testNonWakeBackgroundSpeechDoesNotInterruptAndRingBufferExtractsSlidingSnapshot() {
        val nonWakeTranscripts = listOf(
            "",
            "hello world",
            "what is the temperature outside",
            "customer service desk is open",
            "سلام امروز هوا چطوره"
        )
        val gen = AtomicLong(7L)
        val stopped = AtomicBoolean(false)
        val controller = LiveWakeBargeInController(
            bumpGenerationId = { gen.incrementAndGet() },
            stopMediaPlayer = { stopped.set(true) },
            stopLocalTts = { stopped.set(true) },
            cancelActiveStream = { stopped.set(true) },
            clearQueuedChunks = { stopped.set(true) },
            enterActiveListening = { stopped.set(true) }
        )

        for (noise in nonWakeTranscripts) {
            assertFalse("Non-wake '$noise' must NOT match isJarvisWakeWord", ProVoiceEngine.isJarvisWakeWord(noise))
            if (ProVoiceEngine.isJarvisWakeWord(noise)) {
                controller.executeAtomicBargeIn(noise)
            }
        }
        assertEquals(7L, gen.get())
        assertFalse("Non-wake speech during SPEAKING must NOT interrupt active playback", stopped.get())

        // Verify 2.0s LockFreePcmRingBuffer extracts exact 1.1s (600ms pre + 500ms post) snapshot
        val ring = ProVoiceEngine.Companion.LockFreePcmRingBuffer()
        assertEquals(32000, ring.capacitySamples)
        repeat(30) { chunkIdx -> // 1.5s = 24000 shorts
            val frame = ShortArray(ProVoiceEngine.CHUNK_SAMPLES) { (chunkIdx + 1).toShort() }
            ring.write(frame, frame.size)
        }
        val spikeSample = 16000L // at 1.0s
        val pcm = ring.snapshotRangeSamples(
            spikeSample - ProVoiceEngine.BARGE_IN_PRE_SPIKE_SAMPLES,
            spikeSample + ProVoiceEngine.BARGE_IN_POST_SPIKE_SAMPLES
        )
        assertEquals(ProVoiceEngine.BARGE_IN_SNAPSHOT_SAMPLES * 2, pcm.size)

        // Verify WAV header validation rejects empty/broken headers and accepts non-empty PCM
        assertEquals(0, ProVoiceEngine.extractWavDataSize(ByteArray(44)))
        val wavHeader = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        wavHeader.put("RIFF".toByteArray(Charsets.US_ASCII))
        wavHeader.putInt(36 + pcm.size)
        wavHeader.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        wavHeader.putInt(16)
        wavHeader.putShort(1)
        wavHeader.putShort(1)
        wavHeader.putInt(16000)
        wavHeader.putInt(32000)
        wavHeader.putShort(2)
        wavHeader.putShort(16)
        wavHeader.put("data".toByteArray(Charsets.US_ASCII))
        wavHeader.putInt(pcm.size)
        wavHeader.put(pcm)
        assertEquals(pcm.size, ProVoiceEngine.extractWavDataSize(wavHeader.array()))
    }
}
