package com.sajjad.jarvis

/**
 * Instant Barge-In / Stop-and-Listen Interrupt Controller (v2.8.0).
 *
 * Works identically with screen locked, in pocket, or on Bluetooth/wired headphones.
 * When a wake word or stop phrase is detected while TTS or an LLM stream is active:
 * 1. Immediately stops TTS playback
 * 2. Immediately cancels the active LLM streaming job/call
 * 3. Clears queued SpeechPrefetchPipeline chunks
 * 4. Resets StreamGuard active session state
 * 5. Immediately transitions to LISTENING without closing the microphone
 */
class BargeInController(
    private val streamGuard: StreamGuard = StreamGuard.shared
) {
    enum class InterruptState {
        IDLE,
        SPEAKING,
        STREAMING,
        LISTENING
    }

    data class BargeInThreshold(
        val rmsThreshold: Double,
        val sustainedMsRequired: Long,
        val echoRejectionFactor: Double
    )

    data class InterruptOutcome(
        val triggered: Boolean,
        val reason: String,
        val ttsStopped: Boolean,
        val streamCancelled: Boolean,
        val prefetchCleared: Boolean,
        val streamGuardReset: Boolean,
        val nextState: InterruptState
    )

    @Volatile
    var currentState: InterruptState = InterruptState.IDLE
        private set

    companion object {
        // Headphone mode: near-zero speaker-to-mic acoustic echo -> faster, crisper barge-in
        val HEADPHONE_THRESHOLD = BargeInThreshold(
            rmsThreshold = 260.0,
            sustainedMsRequired = 140L,
            echoRejectionFactor = 1.05
        )
        // Speakerphone mode: safe acoustic echo rejection to avoid false self-interruption
        val SPEAKERPHONE_THRESHOLD = BargeInThreshold(
            rmsThreshold = 680.0,
            sustainedMsRequired = 280L,
            echoRejectionFactor = 1.85
        )

        private val WAKE_INTERRUPT_PATTERNS = listOf(
            Regex("""\b(?:jarvis|hey jarvis|ok jarvis|hi jarvis)\b"""),
            Regex("""(?:جارویس|ای جارویس|هی جارویس|جرویس)""")
        )

        const val MIN_CONSECUTIVE_SPEECH_FRAMES = 3

        private val STOP_INTERRUPT_PATTERNS = listOf(
            Regex("""\b(?:stop|cancel|enough|quiet|be quiet|shut up|cut it out|stop talking|halt|abort|nevermind|never mind)\b"""),
            Regex("""(?:استاپ|استپ|بسه|بس کن|کافیه|ساکت|ساکت شو|خاموش|قطع کن|وایسا|بایست|توقف|صبر کن|لغو کن)""")
        )

        fun thresholdForOutput(headphonesConnected: Boolean): BargeInThreshold {
            return if (headphonesConnected) HEADPHONE_THRESHOLD else SPEAKERPHONE_THRESHOLD
        }

        /**
         * Detects EN/FA wake-word or stop-phrase interrupt cues during active speech/streaming.
         */
        /**
         * Explicit EN/FA stop & wake barge-in phrases ("jarvis", "hey jarvis", "جارویس", "stop", "بایست", "صبر کن", "وایسا").
         * Bypasses multi-frame wait and stops TTS immediately.
         */
        fun isExplicitStopPhrase(rawText: String): Boolean = isInstantInterruptPhrase(rawText)

        fun isInstantInterruptPhrase(rawText: String): Boolean {
            val norm = ScreenControlEngine.normalizeText(rawText)
            if (norm.isBlank()) return false
            return WAKE_INTERRUPT_PATTERNS.any { it.containsMatchIn(norm) } ||
                STOP_INTERRUPT_PATTERNS.any { it.containsMatchIn(norm) }
        }
    }

    fun setState(state: InterruptState) {
        currentState = state
    }

    /**
     * Executes atomic stop-and-listen interrupt cleanly without closing the mic session.
     */
    fun executeInterrupt(
        sessionId: String = "",
        reason: String = "instant_barge_in",
        stopTts: () -> Unit,
        cancelStreamJob: () -> Unit,
        clearPrefetchQueue: () -> Unit
    ): InterruptOutcome {
        stopTts()
        cancelStreamJob()
        clearPrefetchQueue()
        if (sessionId.isNotBlank()) {
            streamGuard.clearSession(sessionId)
        } else {
            streamGuard.clearAll()
        }
        currentState = InterruptState.LISTENING
        return InterruptOutcome(
            triggered = true,
            reason = reason,
            ttsStopped = true,
            streamCancelled = true,
            prefetchCleared = true,
            streamGuardReset = true,
            nextState = InterruptState.LISTENING
        )
    }

    /**
     * Evaluates a spoken transcript while speaking/streaming and interrupts immediately if matched.
     */
    fun maybeInterruptForTranscript(
        transcript: String,
        sessionId: String = "",
        stopTts: () -> Unit,
        cancelStreamJob: () -> Unit,
        clearPrefetchQueue: () -> Unit
    ): InterruptOutcome? {
        if (!isInstantInterruptPhrase(transcript)) return null
        return executeInterrupt(
            sessionId = sessionId,
            reason = "phrase:$transcript",
            stopTts = stopTts,
            cancelStreamJob = cancelStreamJob,
            clearPrefetchQueue = clearPrefetchQueue
        )
    }

    @Volatile
    private var consecutiveSpeechFrames: Int = 0

    /**
     * Resets the consecutive-frame energy gate counter.
     */
    fun resetEnergyGate() {
        consecutiveSpeechFrames = 0
    }

    /**
     * Returns true only after >= MIN_CONSECUTIVE_SPEECH_FRAMES (3) consecutive speech frames.
     * Prevents single coughs, clicks, or speaker bumps from aborting playback.
     */
    fun evaluateEnergyFrame(isSpeechFrame: Boolean): Boolean {
        if (isSpeechFrame) {
            consecutiveSpeechFrames += 1
            return consecutiveSpeechFrames >= MIN_CONSECUTIVE_SPEECH_FRAMES
        }
        consecutiveSpeechFrames = 0
        return false
    }

    /**
     * Combined gate: explicit EN/FA stop or wake phrases bypass the 3-frame wait immediately;
     * raw energy/VAD frames require 3 consecutive speech frames.
     */
    fun shouldTriggerBargeIn(transcript: String?, isSpeechFrame: Boolean): Boolean {
        if (!transcript.isNullOrBlank() && isInstantInterruptPhrase(transcript)) {
            consecutiveSpeechFrames = 0
            return true
        }
        return evaluateEnergyFrame(isSpeechFrame)
    }
}
