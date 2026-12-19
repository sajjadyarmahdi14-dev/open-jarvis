package com.sajjad.jarvis

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * Native Android SpeechRecognizer Manager (v2.9.0-android Standalone Mode).
 *
 * - Runs strictly on the Main Looper inside JarvisVoiceService.
 * - Uses EXTRA_PARTIAL_RESULTS = true, configurable EXTRA_LANGUAGE (en-US / fa-IR),
 *   and safe EXTRA_PREFER_OFFLINE flag.
 * - Automatic restart-on-error with bounded exponential backoff so 24/7 hands-free
 *   listening stays alive cleanly without spamming UI error banners.
 * - Fuzzy wake-word gate ("jarvis", "jarvish", "jarviz", "جارویس", "جارویش", "جارویز"):
 *   - STANDBY ignores utterances without a wake word.
 *   - Wake word alone -> replies "Yes, sir?" / "بله قربان؟" + 8s ACTIVE_CONVERSATION window.
 *   - "Jarvis <command>" -> strips wake prefix and executes <command> immediately.
 *   - Tap-to-talk bypasses the wake-word gate completely.
 */
class NativeSpeechRecognizerManager(
    private val context: Context,
    private val onUtterance: (result: WakeGateResult) -> Unit,
    private val onPartialTranscript: ((String) -> Unit)? = null,
    private val onInterruptCue: ((String) -> Unit)? = null,
    private val onStateChange: ((String) -> Unit)? = null
) {
    companion object {
        private const val TAG = "NativeSpeechRecognizer"
        const val ACTIVE_CONVERSATION_WINDOW_MS = 8_000L
        const val INITIAL_BACKOFF_MS = 300L
        const val MAX_BACKOFF_MS = 4_000L

        private val FUZZY_WAKE_TOKENS = setOf(
            "jarvis", "jarvish", "jarviz", "jervis", "garvis", "javis",
            "جارویس", "جارویش", "جارویز", "جرویس", "چرویس"
        )

        private val LEADING_GREETING_TOKENS = setOf("hey", "hi", "ok", "okay", "hello", "ای", "هی", "سلام")

        /**
         * Exponential backoff delay for restart-on-error loops.
         */
        fun computeBackoffMs(consecutiveErrors: Int): Long {
            if (consecutiveErrors <= 0) return INITIAL_BACKOFF_MS
            val shift = (consecutiveErrors - 1).coerceIn(0, 4)
            return (INITIAL_BACKOFF_MS * (1L shl shift)).coerceAtMost(MAX_BACKOFF_MS)
        }

        /**
         * Evaluates the wake-word gate cleanly (pure JVM testable).
         */
        fun evaluateWakeGate(
            rawTranscript: String,
            isActiveConversation: Boolean,
            bypassWakeWord: Boolean = false
        ): WakeGateResult {
            val clean = rawTranscript.trim()
            if (clean.isBlank()) return WakeGateResult.Ignored

            if (bypassWakeWord || isActiveConversation) {
                return WakeGateResult.Command(command = clean, strippedWakeWord = false)
            }

            val norm = ScreenControlEngine.normalizeText(clean)
            val tokens = norm.split(Regex("""\s+""")).filter { it.isNotBlank() }
            if (tokens.isEmpty()) return WakeGateResult.Ignored

            // Find optional greeting + fuzzy wake word prefix
            var wakeIndex = -1
            if (tokens[0] in FUZZY_WAKE_TOKENS) {
                wakeIndex = 0
            } else if (tokens.size >= 2 && tokens[0] in LEADING_GREETING_TOKENS && tokens[1] in FUZZY_WAKE_TOKENS) {
                wakeIndex = 1
            }

            if (wakeIndex == -1) {
                return WakeGateResult.Ignored
            }

            val remaining = tokens.drop(wakeIndex + 1).joinToString(" ").trim()
            return if (remaining.isBlank()) {
                WakeGateResult.WakeAlone(isPersian = JarvisVoiceService.isPersianOrArabic(clean))
            } else {
                WakeGateResult.Command(command = remaining, strippedWakeWord = true)
            }
        }
    }

    sealed class WakeGateResult {
        object Ignored : WakeGateResult()
        data class WakeAlone(val isPersian: Boolean) : WakeGateResult()
        data class Command(val command: String, val strippedWakeWord: Boolean) : WakeGateResult()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var shouldListen = false
    @Volatile private var isSpeakingProvider: () -> Boolean = { false }
    @Volatile private var activeConversationUntilMs = 0L
    @Volatile private var bypassWakeOnce = false
    @Volatile private var consecutiveErrors = 0
    @Volatile private var languageCode = "en-US"
    @Volatile private var preferOffline = false

    private val restartRunnable = Runnable {
        if (shouldListen) startListeningInternal()
    }

    fun setSpeakingStateProvider(provider: () -> Boolean) {
        isSpeakingProvider = provider
    }

    fun openActiveConversationWindow(durationMs: Long = ACTIVE_CONVERSATION_WINDOW_MS) {
        activeConversationUntilMs = System.currentTimeMillis() + durationMs
    }

    fun isInActiveConversation(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < activeConversationUntilMs
    }

    fun configure(language: String, offlinePreferred: Boolean) {
        languageCode = language.trim().ifBlank { "en-US" }
        preferOffline = offlinePreferred
    }

    fun startHandsFree() {
        shouldListen = true
        consecutiveErrors = 0
        mainHandler.post {
            ensureRecognizerCreated()
            startListeningInternal()
        }
    }

    fun triggerTapToTalk() {
        bypassWakeOnce = true
        shouldListen = true
        consecutiveErrors = 0
        mainHandler.post {
            mainHandler.removeCallbacks(restartRunnable)
            ensureRecognizerCreated()
            try { recognizer?.cancel() } catch (_: Exception) {}
            startListeningInternal()
        }
    }

    fun stopAndDestroy() {
        shouldListen = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            try {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {}
            recognizer = null
        }
    }

    private fun ensureRecognizerCreated() {
        if (recognizer != null) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.w(TAG, "SpeechRecognizer is not available on this device")
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(listener)
        }
    }

    private fun startListeningInternal() {
        if (!shouldListen) return
        ensureRecognizerCreated()
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageCode)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try {
            r.startListening(intent)
            onStateChange?.invoke(if (isInActiveConversation() || bypassWakeOnce) "listening_cmd" else "listening_wake")
        } catch (e: Exception) {
            Log.w(TAG, "startListening error: ${e.message}")
            scheduleRestart()
        }
    }

    private fun scheduleRestart() {
        if (!shouldListen) return
        mainHandler.removeCallbacks(restartRunnable)
        val delayMs = computeBackoffMs(consecutiveErrors)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            val isExpectedIdle = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!isExpectedIdle) {
                consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                Log.d(TAG, "SpeechRecognizer error=$error (backoff=${computeBackoffMs(consecutiveErrors)}ms)")
            } else {
                consecutiveErrors = 0
            }
            // Never spam red UI errors; quietly restart hands-free loop
            scheduleRestart()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim().orEmpty()
            if (text.isBlank()) return
            onPartialTranscript?.invoke(text)

            // Instant barge-in if speaking when wake word or stop phrase appears in partial transcript
            if (isSpeakingProvider() && BargeInController.isInstantInterruptPhrase(text)) {
                onInterruptCue?.invoke(text)
            }
        }

        override fun onResults(results: Bundle?) {
            consecutiveErrors = 0
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val transcript = matches?.firstOrNull()?.trim().orEmpty()
            val bypass = bypassWakeOnce
            bypassWakeOnce = false

            if (transcript.isNotBlank()) {
                if (isSpeakingProvider() && BargeInController.isInstantInterruptPhrase(transcript)) {
                    onInterruptCue?.invoke(transcript)
                } else {
                    val gateResult = evaluateWakeGate(
                        rawTranscript = transcript,
                        isActiveConversation = isInActiveConversation(),
                        bypassWakeWord = bypass
                    )
                    if (gateResult is WakeGateResult.WakeAlone) {
                        openActiveConversationWindow()
                    }
                    if (gateResult !is WakeGateResult.Ignored) {
                        onUtterance(gateResult)
                    }
                }
            }

            scheduleRestart()
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
