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
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
        assertTrue(ProVoiceEngine.Companion.shouldEmitSttDiagnostic("No speech detected in audio", isDirectTap = true))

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
}
