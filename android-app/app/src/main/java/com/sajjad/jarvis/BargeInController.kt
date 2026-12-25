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

        const val POST_TTS_ECHO_COOLDOWN_MS = 300L
        const val SELF_ECHO_WINDOW_MS = 4_000L

        private val STOP_INTERRUPT_PATTERNS = listOf(
            Regex("""\b(?:stop|stop it|stop doing that|already done|you have already done that|you already did that|it(?:'|\s+)?s\s+over|it(?:'|\s+)?s\s+done|cancel|cancel that|enough|that(?:'|\s+)?s\s+enough|quiet|be quiet|shut up|cut it out|stop talking|halt|abort|nevermind|never mind|forget it)\b"""),
            Regex("""(?:استاپ|استپ|بسه|بس کن|کافیه|ساکت|ساکت شو|خاموش|قطع کن|وایسا|بایست|توقف|صبر کن|لغو کن|تمومه|دیگه تمومه|تمام شد|ولش کن|انجام شد)""")
        )

        private val SELF_ECHO_SUBSTRINGS = listOf(
            "checking screen", "is open sir", "is open, sir", "yes, sir", "done, sir",
            "tapping message", "tapping on the chat", "بله قربان", "باز شد قربان", "انجام شد قربان"
        )

        /**
         * Returns true ONLY for explicit stop/abort commands (never bare "jarvis" wake word).
         * Always bypasses the TTS self-echo gate.
         */
        fun isHardStopCommand(rawText: String): Boolean {
            val norm = ScreenControlEngine.normalizeText(rawText)
            if (norm.isBlank()) return false
            return STOP_INTERRUPT_PATTERNS.any { it.containsMatchIn(norm) }
        }

        /**
         * Pure-JVM self-echo shield preventing Jarvis from re-hearing its own TTS output
         * or status phrases ("Opening Chrome, sir", "Chrome is open, sir", "Checking screen").
         */
        fun isLikelySelfEcho(
            transcript: String,
            lastSpoken: String,
            msSinceSpoken: Long
        ): Boolean {
            if (isHardStopCommand(transcript)) return false
            if (msSinceSpoken > SELF_ECHO_WINDOW_MS) return false
            val low = transcript.trim().lowercase(java.util.Locale.ROOT)
            if (low.isBlank()) return false
            if ((low.contains("opening ") && low.contains("sir")) ||
                (low.contains("opened ") && low.contains("sir")) ||
                SELF_ECHO_SUBSTRINGS.any { low.contains(it) }
            ) {
                return true
            }
            val spokenClean = lastSpoken.trim().lowercase(java.util.Locale.ROOT)
            if (spokenClean.isBlank()) return false
            val stopTokens = setOf("a", "an", "the", "is", "to", "on", "in", "it")
            val tTokens = low.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 2 && it !in stopTokens }.toSet()
            val sTokens = spokenClean.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 2 && it !in stopTokens }.toSet()
            if (tTokens.isEmpty() || sTokens.isEmpty()) return false
            val overlap = tTokens.intersect(sTokens).size.toDouble() / tTokens.size.toDouble()
            return overlap >= 0.55
        }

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
