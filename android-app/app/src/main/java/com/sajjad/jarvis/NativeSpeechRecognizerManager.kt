package com.sajjad.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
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
    /**
     * Pure-JVM testable mute/restore guard for SpeechRecognizer beep suppression.
     * Mutes ONLY STREAM_NOTIFICATION and STREAM_SYSTEM (never STREAM_MUSIC),
     * respects streams that are already muted, and restores exact prior state.
     */
    class SilentStreamMuteGuard(
        private val isStreamMutedProvider: (Int) -> Boolean,
        private val setStreamMutedAction: (Int, Boolean) -> Unit
    ) {
        val targetStreams: List<Int> = listOf(
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM
        )
        private val mutedByUs = mutableSetOf<Int>()

        @Synchronized
        fun muteForRecognizer() {
            for (stream in targetStreams) {
                try {
                    val alreadyMuted = isStreamMutedProvider(stream)
                    if (!alreadyMuted && mutedByUs.add(stream)) {
                        setStreamMutedAction(stream, true)
                    }
                } catch (_: Exception) {}
            }
        }

        @Synchronized
        fun restoreStreams() {
            val toRestore = mutedByUs.toList()
            mutedByUs.clear()
            for (stream in toRestore) {
                try {
                    setStreamMutedAction(stream, false)
                } catch (_: Exception) {}
            }
        }

        @Synchronized
        fun activeMutedStreams(): Set<Int> = mutedByUs.toSet()
    }

    companion object {
        private const val TAG = "NativeSpeechRecognizer"
        const val ACTIVE_CONVERSATION_WINDOW_MS = 8_000L
        const val INITIAL_BACKOFF_MS = 300L
        const val MAX_BACKOFF_MS = 4_000L
        const val MAX_FOLLOW_UP_LISTENS = 1
        // v6.9.0 Responsive yet safe end-of-speech silence thresholds (cuts ~1.5s dead wait per command)
        const val DEFAULT_COMPLETE_SILENCE_MS = 2000L
        const val PERSIAN_COMPLETE_SILENCE_MS = 2000L
        const val POSSIBLY_COMPLETE_SILENCE_MS = 1800L
        const val MIN_SPEECH_LENGTH_MS = 1200L

        /**
         * Preserves earlier spoken clauses when Android resets partial recognition buffers mid-sentence.
         */
        fun accumulatePartialTranscript(previous: String, incoming: String): String {
            val prev = previous.trim()
            val next = incoming.trim()
            if (next.isBlank()) return prev
            if (prev.isBlank()) return next
            val prevLow = prev.lowercase(Locale.ROOT)
            val nextLow = next.lowercase(Locale.ROOT)
            if (nextLow.startsWith(prevLow) || nextLow.contains(prevLow)) return next
            if (prevLow.startsWith(nextLow)) return prev
            return if (prev.length >= 12 && next.length < prev.length / 2) "$prev $next" else next
        }

        fun resolveSilenceLengthMs(languageCode: String): Long {
            val lang = languageCode.trim().lowercase(Locale.ROOT)
            return if (lang.startsWith("fa")) PERSIAN_COMPLETE_SILENCE_MS else DEFAULT_COMPLETE_SILENCE_MS
        }

        /**
         * Pure-JVM policy enforcing Zero-Loop Zero-Beep Smart Mic:
         * - NEVER restarts in STANDBY.
         * - NEVER restarts on ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT or explicit errors.
         * - Restarts AT MOST ONCE during an active 8s conversation follow-up window.
         */
        fun shouldRestartAfterEvent(
            inActiveConversation: Boolean,
            followUpsUsed: Int,
            isErrorEvent: Boolean,
            maxFollowUps: Int = MAX_FOLLOW_UP_LISTENS
        ): Boolean {
            if (isErrorEvent) return false
            if (!inActiveConversation) return false
            return followUpsUsed < maxFollowUps
        }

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
    @Volatile private var followUpsUsed = 0
    @Volatile private var isCurrentlyListening = false
    @Volatile private var languageCode = "en-US"
    @Volatile private var lastPartialTranscript = ""
    @Volatile private var preferOffline = false
    private val audioManager: AudioManager? =
        runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    private val muteGuard = SilentStreamMuteGuard(
        isStreamMutedProvider = { stream ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audioManager?.isStreamMute(stream) == true
            } else {
                (audioManager?.getStreamVolume(stream) ?: 1) == 0
            }
        },
        setStreamMutedAction = { stream, mute ->
            val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            audioManager?.adjustStreamVolume(stream, dir, 0)
        }
    )
    private val restoreMuteRunnable = Runnable { muteGuard.restoreStreams() }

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

    /**
     * v2.9.2 Zero-Loop Zero-Beep Mode:
     * NEVER calls SpeechRecognizer.startListening() automatically in STANDBY.
     * Keeps recognizer 100% idle so background music never pauses and zero chimes play.
     */
    fun startHandsFree() {
        shouldListen = false
        consecutiveErrors = 0
        followUpsUsed = 0
        isCurrentlyListening = false
        onStateChange?.invoke("standby")
    }

    fun isListeningActive(): Boolean = isCurrentlyListening

    fun triggerTapToTalk() {
        bypassWakeOnce = true
        shouldListen = true
        consecutiveErrors = 0
        followUpsUsed = 0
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
        mainHandler.removeCallbacks(restoreMuteRunnable)
        mainHandler.post {
            try {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            } finally {
                muteGuard.restoreStreams()
            }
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
            val silenceMs = resolveSilenceLengthMs(languageCode)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, POSSIBLY_COMPLETE_SILENCE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, MIN_SPEECH_LENGTH_MS)
        }
        try {
            mainHandler.removeCallbacks(restoreMuteRunnable)
            muteGuard.muteForRecognizer()
            lastPartialTranscript = ""
            isCurrentlyListening = true
            r.startListening(intent)
            mainHandler.postDelayed(restoreMuteRunnable, 320L)
            onStateChange?.invoke(if (isInActiveConversation() || bypassWakeOnce) "listening_cmd" else "listening_wake")
        } catch (e: Exception) {
            muteGuard.restoreStreams()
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
            val capturedPartial = lastPartialTranscript.trim()
            val bypass = bypassWakeOnce
            lastPartialTranscript = ""
            isCurrentlyListening = false
            shouldListen = false
            bypassWakeOnce = false
            consecutiveErrors = 0
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(restoreMuteRunnable)
            muteGuard.restoreStreams()

            // v6.0.0: Auto-submit any captured partial transcript on timeout/no-match instead of dropping speech
            val isTimeoutOrNoMatch = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (isTimeoutOrNoMatch && capturedPartial.isNotBlank()) {
                val gateResult = evaluateWakeGate(
                    rawTranscript = capturedPartial,
                    isActiveConversation = isInActiveConversation(),
                    bypassWakeWord = bypass
                )
                if (gateResult !is WakeGateResult.Ignored) {
                    Log.d(TAG, "Auto-submitting partial transcript on error=$error: '$capturedPartial'")
                    onUtterance(gateResult)
                }
            } else {
                Log.d(TAG, "SpeechRecognizer stopped cleanly (error=$error) — returning to silent STANDBY")
            }
            onStateChange?.invoke("standby")
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim().orEmpty()
            if (text.isBlank()) return
            lastPartialTranscript = accumulatePartialTranscript(lastPartialTranscript, text)
            onPartialTranscript?.invoke(lastPartialTranscript)

            // Instant barge-in if speaking when wake word or stop phrase appears in partial transcript
            if (isSpeakingProvider() && BargeInController.isInstantInterruptPhrase(text)) {
                onInterruptCue?.invoke(text)
            }
        }

        override fun onResults(results: Bundle?) {
            consecutiveErrors = 0
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val finalMatch = matches?.firstOrNull()?.trim().orEmpty()
            val transcript = finalMatch.ifBlank { lastPartialTranscript.trim() }
            lastPartialTranscript = ""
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

            isCurrentlyListening = false
            mainHandler.removeCallbacks(restoreMuteRunnable)
            muteGuard.restoreStreams()

            if (shouldRestartAfterEvent(isInActiveConversation(), followUpsUsed, isErrorEvent = false)) {
                followUpsUsed++
                shouldListen = true
                scheduleRestart()
            } else {
                shouldListen = false
                onStateChange?.invoke("standby")
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
