package com.sajjad.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pillar 1: Pro-Grade Smart Semantic, Ultra-Low-Latency Voice Engine
 *
 * 1. Continuous 16kHz Mono PCM AudioRecord pipeline (Foreground + Background + Screen-Off).
 * 2. Instant Sub-Second Wake Word Recognition (<200ms - ZERO LLM Round-Trip).
 * 3. TRUE Smart Semantic Endpointing via 450ms Micro-Pause Semantic Probing (NOT sluggish fixed timers).
 * 4. Strict Anti-Stale TTL Guard (12s hard drop rule - IMPOSSIBLE to reply minutes later).
 * 5. Managed PartialWakeLock + WifiLock (LOW_LATENCY) for Xiaomi HyperOS background persistence.
 */
class ProVoiceEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val listener: EngineListener,
    private val isUserTurnInFlight: () -> Boolean = { false }
) {
    companion object {
        private const val TAG = "ProVoiceEngine"
        const val SAMPLE_RATE = 16000

        @Volatile
        var liveAudioChunkListener: ((ShortArray, Int) -> Unit)? = null

        @Volatile
        var voiceRecordListener: ((ShortArray, Int) -> Unit)? = null

        @Volatile
        var securityAudioListener: ((ShortArray, Int) -> Unit)? = null
        const val CHUNK_MS = 50
        const val CHUNK_SAMPLES = (SAMPLE_RATE * CHUNK_MS) / 1000 // 800 shorts
        const val PRE_ROLL_MS = 700
        const val PRE_ROLL_SAMPLES = (SAMPLE_RATE * PRE_ROLL_MS) / 1000 // 11200 shorts (700ms pre-roll)

        const val SPEECH_ONSET_MIN_CHUNKS = 2 // 100ms (2 x 50ms chunks)
        const val SPEECH_ONSET_MUSIC_CHUNKS = 3 // 150ms when music is playing
        const val STANDBY_SILENCE_CUTOFF_MS = 420L
        const val STANDBY_MAX_DURATION_MS = 4500L
        const val ACTIVE_CONV_NO_SPEECH_TIMEOUT_MS = 120_000L
        const val ACTIVE_CONV_SILENCE_CUTOFF_MS = 650L
        const val ACTIVE_CONV_MAX_DURATION_MS = 12000L
        const val POST_SPEECH_COOLDOWN_MS = 100L
        const val ACTIVE_CONV_WINDOW_MS = 120_000L // 2m active conversation window

        const val HARD_STALE_TTL_MS = 20000L
        const val ZERO_PCM_RECOVERY_MS = 1500L
        const val BARGE_IN_RING_MS = 2000
        const val BARGE_IN_RING_SAMPLES = (SAMPLE_RATE * BARGE_IN_RING_MS) / 1000 // 32000 shorts (2.0s lock-free ring buffer)
        const val BARGE_IN_PRE_ROLL_MS = BARGE_IN_RING_MS
        const val BARGE_IN_PRE_ROLL_SAMPLES = BARGE_IN_RING_SAMPLES
        const val BARGE_IN_PRE_SPIKE_MS = 600L
        const val BARGE_IN_POST_SPIKE_MS = 500L
        const val BARGE_IN_PRE_SPIKE_SAMPLES = (SAMPLE_RATE * 600) / 1000 // 9600 shorts (600ms before spike)
        const val BARGE_IN_POST_SPIKE_SAMPLES = (SAMPLE_RATE * 500) / 1000 // 8000 shorts (500ms after spike)
        const val BARGE_IN_SNAPSHOT_MS = BARGE_IN_PRE_SPIKE_MS + BARGE_IN_POST_SPIKE_MS // 1100ms (1.1s sliding window)
        const val BARGE_IN_SNAPSHOT_SAMPLES = BARGE_IN_PRE_SPIKE_SAMPLES + BARGE_IN_POST_SPIKE_SAMPLES // 17600 shorts
        const val BARGE_IN_SLIDE_INTERVAL_MS = 350L
        const val BARGE_IN_MIN_CAPTURE_MS = BARGE_IN_SNAPSHOT_MS
        const val BARGE_IN_MAX_CAPTURE_MS = 1400L
        const val BARGE_IN_TAIL_FLUSH_MS = 120L
        const val BARGE_IN_STT_TIMEOUT_MS = 2000L
        const val PREF_ALLOW_VOICE_BARGE_IN = "allow_voice_barge_in"

        fun shouldUseSpeakingEchoCanceler(state: EngineState, allowBargeIn: Boolean): Boolean {
            return state == EngineState.SPEAKING && allowBargeIn
        }

        fun extractWavDataSize(wavBytes: ByteArray): Int {
            if (wavBytes.size <= 44) return 0
            if (wavBytes[0] != 'R'.code.toByte() ||
                wavBytes[1] != 'I'.code.toByte() ||
                wavBytes[2] != 'F'.code.toByte() ||
                wavBytes[3] != 'F'.code.toByte() ||
                wavBytes[8] != 'W'.code.toByte() ||
                wavBytes[9] != 'A'.code.toByte() ||
                wavBytes[10] != 'V'.code.toByte() ||
                wavBytes[11] != 'E'.code.toByte()
            ) {
                return 0
            }
            val dataSize = ByteBuffer.wrap(wavBytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
            return if (dataSize > 0 && wavBytes.size >= 44 + dataSize) dataSize else 0
        }

        /**
         * Single-producer, lock-free 16kHz PCM ring buffer (2.0s capacity) for SPEAKING barge-in
         * sliding-window extraction without stalling the AudioRecord read loop.
         */
        class LockFreePcmRingBuffer(val capacitySamples: Int = BARGE_IN_RING_SAMPLES) {
            private val buffer = ShortArray(capacitySamples)
            private val totalWritten = AtomicLong(0L)
            private val clearGeneration = AtomicLong(0L)

            fun write(samples: ShortArray, length: Int) {
                val n = minOf(length, samples.size).coerceAtLeast(0)
                if (n == 0) return
                val startPos = totalWritten.get()
                for (i in 0 until n) {
                    val slot = ((startPos + i) % capacitySamples).toInt()
                    buffer[slot] = samples[i]
                }
                totalWritten.set(startPos + n)
            }

            fun clear() {
                clearGeneration.incrementAndGet()
                totalWritten.set(0L)
            }

            fun totalSamplesWritten(): Long = totalWritten.get()

            fun availableSamples(): Int = minOf(totalWritten.get(), capacitySamples.toLong()).toInt()

            fun snapshotLastSamples(sampleCount: Int, minSampleIndex: Long = 0L): ByteArray {
                if (sampleCount <= 0) return ByteArray(0)
                val genBefore = clearGeneration.get()
                val end = totalWritten.get()
                if (end <= 0L) return ByteArray(0)
                val oldestAllowed = maxOf(0L, end - capacitySamples.toLong(), minSampleIndex)
                val start = maxOf(oldestAllowed, end - sampleCount.toLong())
                return copyRangeAsPcmBytes(start, end, genBefore)
            }

            fun snapshotRangeSamples(startSample: Long, endSample: Long, minSampleIndex: Long = 0L): ByteArray {
                val genBefore = clearGeneration.get()
                val currentEnd = totalWritten.get()
                if (currentEnd <= 0L) return ByteArray(0)
                val oldestAvailable = maxOf(0L, currentEnd - capacitySamples.toLong(), minSampleIndex)
                val safeStart = maxOf(startSample, oldestAvailable)
                val safeEnd = minOf(endSample, currentEnd)
                if (safeEnd <= safeStart) return ByteArray(0)
                return copyRangeAsPcmBytes(safeStart, safeEnd, genBefore)
            }

            private fun copyRangeAsPcmBytes(start: Long, end: Long, genBefore: Long): ByteArray {
                val count = (end - start).toInt().coerceAtLeast(0)
                if (count <= 0) return ByteArray(0)
                val out = ByteArray(count * 2)
                for (i in 0 until count) {
                    val slot = ((start + i) % capacitySamples).toInt()
                    val s = buffer[slot].toInt()
                    out[i * 2] = (s and 0xFF).toByte()
                    out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                if (clearGeneration.get() != genBefore) return ByteArray(0)
                if (totalWritten.get() - start > capacitySamples.toLong()) return ByteArray(0)
                return out
            }
        }

        fun hasSpeechEnergy(pcmData: ByteArray, minPeak: Int = 60, minRms: Double = 10.0): Boolean {
            if (pcmData.size < 4) return false
            val count = pcmData.size / 2
            var sumSq = 0.0
            var peak = 0
            for (i in 0 until count) {
                val low = pcmData[i * 2].toInt() and 0xFF
                val high = pcmData[i * 2 + 1].toInt()
                val s = ((high shl 8) or low).toShort().toInt()
                val absVal = Math.abs(s)
                if (absVal > peak) peak = absVal
                sumSq += (s * s).toDouble()
            }
            val rms = Math.sqrt(sumSq / count)
            return peak >= minPeak && rms >= minRms
        }

        fun shouldEmitSttDiagnostic(error: String?, isDirectTap: Boolean): Boolean {
            val cleanErr = error?.trim().orEmpty()
            if (cleanErr.isBlank()) return false
            val low = cleanErr.lowercase(Locale.ROOT)
            val isCalmTimeoutOrSilence = low.contains("no speech") ||
                low.contains("no_speech") ||
                low.contains("no_match") ||
                low.contains("empty") ||
                low.contains("timeout") ||
                low.contains("timed out") ||
                low.contains("silence")
            if (isCalmTimeoutOrSilence) return false
            return isDirectTap || cleanErr.isNotBlank()
        }

        /**
         * Peak-normalize 16-bit signed PCM audio before STT (Fix 2: 2).
         * If peak > 80 and peak < 18000, applies linear gain up to ~24000 (-2.5 dBFS)
         * so quiet, distant, or outdoor speech is crisp and loud for STT without clipping distortion.
         */
        fun peakNormalizePcm(pcmData: ByteArray): ByteArray {
            if (pcmData.size < 4) return pcmData
            val count = pcmData.size / 2
            var maxPeak = 0
            for (i in 0 until count) {
                val low = pcmData[i * 2].toInt() and 0xFF
                val high = pcmData[i * 2 + 1].toInt()
                val s = ((high shl 8) or low).toShort()
                val absVal = Math.abs(s.toInt())
                if (absVal > maxPeak) maxPeak = absVal
            }

            if (maxPeak in 81..17999) {
                val gain = 24000.0 / maxPeak.toDouble()
                val normalized = ByteArray(pcmData.size)
                for (i in 0 until count) {
                    val low = pcmData[i * 2].toInt() and 0xFF
                    val high = pcmData[i * 2 + 1].toInt()
                    val s = ((high shl 8) or low).toShort()
                    val scaled = (s.toDouble() * gain).toInt().coerceIn(-32768, 32767)
                    normalized[i * 2] = (scaled and 0xFF).toByte()
                    normalized[i * 2 + 1] = ((scaled shr 8) and 0xFF).toByte()
                }
                Log.d(TAG, "peakNormalizePcm: peak $maxPeak -> ~24000 (gain=${String.format(Locale.US, "%.2f", gain)})")
                return normalized
            }
            return pcmData
        }

        class HighPassFilter300Hz(val alpha: Float = 0.895f) {
            var prevX: Float = 0f
            var prevY: Float = 0f

            fun reset() {
                prevX = 0f
                prevY = 0f
            }

            fun apply(samples: ShortArray, count: Int): Double {
                var sumSq = 0.0
                var xPrev = prevX
                var yPrev = prevY
                val a = alpha
                for (i in 0 until count) {
                    val x = samples[i].toFloat()
                    val y = a * (yPrev + x - xPrev)
                    xPrev = x
                    yPrev = y
                    sumSq += (y * y).toDouble()
                }
                prevX = xPrev
                prevY = yPrev
                return if (count > 0) Math.sqrt(sumSq / count) else 0.0
            }

            fun filterSamples(samples: ShortArray, count: Int): ShortArray {
                val out = ShortArray(count)
                var xPrev = prevX
                var yPrev = prevY
                val a = alpha
                for (i in 0 until count) {
                    val x = samples[i].toFloat()
                    val y = a * (yPrev + x - xPrev)
                    xPrev = x
                    yPrev = y
                    out[i] = y.toInt().coerceIn(-32768, 32767).toShort()
                }
                prevX = xPrev
                prevY = yPrev
                return out
            }
        }

        /**
         * Speech-Band Band-Pass Filter (300Hz to 3400Hz).
         * Attenuates both low engine/bass rumble (<300Hz) and high cymbal/music hiss (>3400Hz)
         * to protect speech detection and VAD from loud music and street noise.
         */
        class SpeechBandPassFilter(
            val alphaHp: Float = 0.895f, // ~300Hz HPF at 16kHz
            val alphaLp: Float = 0.572f  // ~3400Hz LPF at 16kHz
        ) {
            var prevHpX: Float = 0f
            var prevHpY: Float = 0f
            var prevLpY: Float = 0f

            fun reset() {
                prevHpX = 0f
                prevHpY = 0f
                prevLpY = 0f
            }

            fun apply(samples: ShortArray, count: Int): Double {
                var sumSq = 0.0
                var hpX = prevHpX
                var hpY = prevHpY
                var lpY = prevLpY
                val aHp = alphaHp
                val aLp = alphaLp

                for (i in 0 until count) {
                    val x = samples[i].toFloat()
                    val yHp = aHp * (hpY + x - hpX)
                    hpX = x
                    hpY = yHp
                    val yBpf = lpY + aLp * (yHp - lpY)
                    lpY = yBpf
                    sumSq += (yBpf * yBpf).toDouble()
                }
                prevHpX = hpX
                prevHpY = hpY
                prevLpY = lpY
                return if (count > 0) Math.sqrt(sumSq / count) else 0.0
            }

            fun filterSamples(samples: ShortArray, count: Int): ShortArray {
                val out = ShortArray(count)
                var hpX = prevHpX
                var hpY = prevHpY
                var lpY = prevLpY
                val aHp = alphaHp
                val aLp = alphaLp

                for (i in 0 until count) {
                    val x = samples[i].toFloat()
                    val yHp = aHp * (hpY + x - hpX)
                    hpX = x
                    hpY = yHp
                    val yBpf = lpY + aLp * (yHp - lpY)
                    lpY = yBpf
                    out[i] = yBpf.toInt().coerceIn(-32768, 32767).toShort()
                }
                prevHpX = hpX
                prevHpY = hpY
                prevLpY = lpY
                return out
            }
        }

        private val INCOMPLETE_FA_ENDINGS = setOf(
            "و", "که", "به", "با", "از", "رو", "را", "بگو", "بنویس", "بزار", "اممم", "اه", "خب", "برای", "در", "تا", "کن"
        )
        private val INCOMPLETE_EN_ENDINGS = setOf(
            "and", "to", "that", "with", "for", "say", "tell", "play", "set", "open", "um", "uh", "like", "in", "on", "at", "about", "the", "a", "an"
        )

        fun isSemanticallyIncomplete(text: String): Boolean {
            val words = text.trim().lowercase(Locale.ROOT).split(Regex("\\s+"))
            if (words.isEmpty()) return false
            val lastWord = words.last().trim()
            return INCOMPLETE_FA_ENDINGS.contains(lastWord) || INCOMPLETE_EN_ENDINGS.contains(lastWord)
        }

        fun levenshtein(s1: String, s2: String): Int {
            val dp = IntArray(s2.length + 1) { it }
            for (i in 1..s1.length) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..s2.length) {
                    val temp = dp[j]
                    dp[j] = if (s1[i - 1] == s2[j - 1]) prev else minOf(prev, dp[j], dp[j - 1]) + 1
                    prev = temp
                }
            }
            return dp[s2.length]
        }

        fun isFuzzyWakeWord(token: String): Boolean {
            val clean = token.trim().lowercase(Locale.ROOT).replace(Regex("[^a-zA-Z\\u0600-\\u06FF]"), "")
            if (clean.length < 3) return false
            if (clean in setOf("jarvis", "jarviss", "jarviz", "jervis", "jarv", "jarvs", "travis", "harvis", "جارویس", "جارویز", "جرویس", "جاروئیس", "چارویس")) return true
            if (levenshtein(clean, "jarvis") <= 2) return true
            if (levenshtein(clean, "jervis") <= 2) return true
            if (levenshtein(clean, "garvis") <= 2) return true
            if (levenshtein(clean, "travis") <= 2) return true
            if (levenshtein(clean, "harvis") <= 2) return true
            if (levenshtein(clean, "جارویس") <= 1) return true
            if (levenshtein(clean, "جرویس") <= 1) return true
            if (levenshtein(clean, "جاروئیس") <= 1) return true
            if (levenshtein(clean, "چارویس") <= 1) return true
            return false
        }

        /**
         * Single clean 1st-order 180Hz high-pass filter (alpha = 0.93 at 16kHz) for VAD only.
         * Attenuates DC offset and low rumble while keeping natural speech formants untouched.
         */
        class HighPassFilter180Hz(val alpha: Float = 0.93f) {
            var prevX: Float = 0f
            var prevY: Float = 0f

            fun reset() {
                prevX = 0f
                prevY = 0f
            }

            fun apply(samples: ShortArray, count: Int): Double {
                var sumSq = 0.0
                var xPrev = prevX
                var yPrev = prevY
                val a = alpha
                for (i in 0 until count) {
                    val x = samples[i].toFloat()
                    val y = a * (yPrev + x - xPrev)
                    xPrev = x
                    yPrev = y
                    sumSq += (y * y).toDouble()
                }
                prevX = xPrev
                prevY = yPrev
                return if (count > 0) Math.sqrt(sumSq / count) else 0.0
            }
        }

        fun computeFrameRmsAndPeak(samples: ShortArray, count: Int): Pair<Double, Int> {
            if (count <= 0) return Pair(0.0, 0)
            var sumSq = 0.0
            var peak = 0
            for (i in 0 until count) {
                val s = samples[i].toInt()
                val a = Math.abs(s)
                if (a > peak) peak = a
                sumSq += (s * s).toDouble()
            }
            return Pair(Math.sqrt(sumSq / count), peak)
        }

        /**
         * Apply clean software RMS/peak normalization when the screen is off or mic frames are soft,
         * restoring normal-voice sensitivity on Xiaomi HyperOS without hardware AEC/AGC squashing.
         */
        fun normalizeFrameForCapture(samples: ShortArray, count: Int, isScreenOff: Boolean): ShortArray {
            val out = ShortArray(count)
            val (rms, peak) = computeFrameRmsAndPeak(samples, count)
            if (peak <= 20) {
                System.arraycopy(samples, 0, out, 0, count)
                return out
            }
            val gain = when {
                isScreenOff && peak < 14000 && rms > 10.0 -> {
                    val targetByRms = 1800.0 / rms
                    val targetByPeak = 18000.0 / peak.toDouble()
                    minOf(targetByRms, targetByPeak).coerceIn(1.0, 4.5)
                }
                peak < 1800 && rms > 12.0 -> {
                    (2400.0 / peak.toDouble()).coerceIn(1.0, 2.2)
                }
                else -> 1.0
            }
            if (gain <= 1.02) {
                System.arraycopy(samples, 0, out, 0, count)
                return out
            }
            for (i in 0 until count) {
                out[i] = (samples[i].toDouble() * gain).toInt().coerceIn(-32768, 32767).toShort()
            }
            return out
        }

        const val WATCHDOG_STALE_FRAME_MS = 6_000L
        const val WATCHDOG_STUCK_STATE_MS = 18_000L

        enum class WatchdogAction { OK, REBUILD_AUDIO, RECOVER_TO_STANDBY }

        /**
         * Pure-JVM always-awake mic liveness evaluator (v9.1.0).
         */
        fun evaluateLivenessWatchdog(
            nowMs: Long,
            lastAudioFrameAtMs: Long,
            stateEnteredAtMs: Long,
            isIdleState: Boolean,
            isMuted: Boolean,
            isRecording: Boolean
        ): WatchdogAction {
            if (isMuted) return WatchdogAction.OK
            if (!isIdleState && stateEnteredAtMs > 0L && nowMs - stateEnteredAtMs > WATCHDOG_STUCK_STATE_MS) {
                return WatchdogAction.RECOVER_TO_STANDBY
            }
            if (!isRecording) return WatchdogAction.REBUILD_AUDIO
            if (lastAudioFrameAtMs > 0L && nowMs - lastAudioFrameAtMs > WATCHDOG_STALE_FRAME_MS) {
                return WatchdogAction.REBUILD_AUDIO
            }
            return WatchdogAction.OK
        }

        fun computeVadOnsetThreshold(dynamicNoiseFloor: Double, isMusicActive: Boolean): Double {
            return if (isMusicActive) {
                maxOf(dynamicNoiseFloor * 1.25 + 60.0, 150.0)
            } else {
                maxOf(dynamicNoiseFloor * 1.18 + 38.0, 78.0)
            }
        }

        data class WakeParseResult(val isWake: Boolean, val commandText: String)

        private val LEADING_WAKE_PREFIXES = listOf(
            "hey jarvis", "hi jarvis", "ok jarvis", "okay jarvis", "hello jarvis", "dear jarvis",
            "هی جارویس", "سلام جارویس", "ای جارویس", "آقای جارویس",
            "jarvis", "jarviss", "jervis", "javis", "jarv", "jarvs", "garvis", "charvis", "harvis", "jarvish", "jarviz", "jarvez", "travis",
            "جارویس", "جرویس", "جاروئیس", "چارویس", "چرویس", "جارویز", "جرویز", "جاروویس", "جاربیس", "دارویس", "یارویس", "جارو بیس", "چاویس", "سرویس"
        )
        private val GREETING_ONLY_PREFIXES = setOf("hey", "hi", "ok", "okay", "hello", "dear", "هی", "سلام", "ای")

        /**
         * Strip ONLY a leading wake phrase (or all-wake-words utterance), keeping "Jarvis <command>"
         * intact so multi-word one-shot commands execute immediately in the same turn.
         */
        fun parseWakeAndCommand(transcript: String): WakeParseResult {
            val trimmed = transcript.trim()
            if (trimmed.isBlank()) return WakeParseResult(false, "")
            val lower = trimmed.lowercase(Locale.ROOT)
            if (LocalCommandRouter.isAllWakeWords(lower)) {
                return WakeParseResult(true, "")
            }

            // 1. Check multi-word prefixes sorted longest-first
            for (prefix in LEADING_WAKE_PREFIXES) {
                val matched = Regex("^(?iu)${Regex.escape(prefix)}(?:[\\s,:;!?.،؛]+|$)").find(trimmed)
                if (matched != null) {
                    val rest = trimmed.substring(matched.range.last + 1)
                        .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                        .trim()
                    val isOnlyWake = rest.isBlank() || rest.length < 2 || LocalCommandRouter.isAllWakeWords(rest)
                    return WakeParseResult(true, if (isOnlyWake) "" else rest)
                }
            }

            // 2. Check optional greeting word + fuzzy wake token in first 2 words ("hey jarvish ...", "jervis ...")
            val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (tokens.isNotEmpty()) {
                val firstClean = tokens[0].lowercase(Locale.ROOT).replace(Regex("[^a-zA-Z\\u0600-\\u06FF]"), "")
                val wakeEndIdx = when {
                    isFuzzyWakeWord(firstClean) -> 1
                    tokens.size >= 2 && GREETING_ONLY_PREFIXES.contains(firstClean) &&
                        isFuzzyWakeWord(tokens[1].lowercase(Locale.ROOT).replace(Regex("[^a-zA-Z\\u0600-\\u06FF]"), "")) -> 2
                    else -> 0
                }
                if (wakeEndIdx > 0) {
                    val rest = tokens.drop(wakeEndIdx).joinToString(" ")
                        .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                        .trim()
                    val isOnlyWake = rest.isBlank() || rest.length < 2 || LocalCommandRouter.isAllWakeWords(rest)
                    return WakeParseResult(true, if (isOnlyWake) "" else rest)
                }
            }

            // 3. Fallback: wake word appeared later in sentence (e.g. noisy onset)
            val fallbackIdx = LEADING_WAKE_PREFIXES.firstNotNullOfOrNull { w ->
                val idx = lower.indexOf(w)
                if (idx >= 0) w to idx else null
            }
            if (fallbackIdx != null) {
                val (w, idx) = fallbackIdx
                val after = trimmed.substring(idx + w.length)
                    .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                    .trim()
                return if (after.length >= 2 && !LocalCommandRouter.isAllWakeWords(after)) {
                    WakeParseResult(true, after)
                } else {
                    WakeParseResult(true, "")
                }
            }

            return WakeParseResult(false, "")
        }

        /**
         * Detect sustained all-zero PCM reads (>= 1.5s while unmuted and not in a phone call)
         * so silenced AudioRecord instances on Xiaomi HyperOS screen-off are rebuilt automatically.
         */
        class ZeroPcmWatchdog(
            private val thresholdMs: Long = ZERO_PCM_RECOVERY_MS
        ) {
            private var zeroStartMs: Long = -1L
            var recoveryCount: Int = 0
                private set

            fun reset() {
                zeroStartMs = -1L
            }

            fun step(maxAbs: Int, nowMs: Long, isMuted: Boolean, isInCall: Boolean): Boolean {
                if (isMuted || isInCall || maxAbs > 0) {
                    zeroStartMs = -1L
                    return false
                }
                if (zeroStartMs < 0L) {
                    zeroStartMs = nowMs
                    return false
                }
                if (nowMs - zeroStartMs >= thresholdMs) {
                    zeroStartMs = -1L
                    recoveryCount++
                    return true
                }
                return false
            }
        }

        private val BARGE_IN_WAKE_TOKENS = setOf(
            "jarvis", "jervis", "garvis", "charvis", "jarvish", "jarviz", "jarvez", "jarves",
            "جارویس", "جارویش", "جارویز", "جرویس", "جرویز", "چارویس", "چرویس", "یارویس"
        )
        private val BARGE_IN_WAKE_PREFIXES = listOf(
            "hey jarvis", "hi jarvis", "ok jarvis", "okay jarvis", "hello jarvis",
            "هی جارویس", "سلام جارویس", "ای جارویس",
            "jarvis", "jervis", "garvis", "charvis", "jarvish", "jarviz", "jarvez", "jarves",
            "یا رویس", "جا رویس",
            "جارویس", "جارویش", "جارویز", "جرویس", "جرویز", "چارویس", "چرویس", "یارویس"
        )
        private val SELF_ECHO_WAKE_REGEX = Regex("(?:\\b(?:j\\.?a\\.?r\\.?v\\.?i\\.?s|jarvis|jervis|jarvish|jarviz|jarves)\\b|جارویس|جارویش|جارویز|جرویس|جرویز|چارویس|یا\\s*رویس)", RegexOption.IGNORE_CASE)

        fun containsSelfEchoWakeLiteral(spokenText: String): Boolean {
            if (spokenText.isBlank()) return false
            return SELF_ECHO_WAKE_REGEX.containsMatchIn(normalizeWakeText(spokenText))
        }

        /**
         * High-confidence wake-word parser used ONLY during active TTS SPEAKING barge-in
         * so random TTS words or noise never falsely cancel ongoing responses.
         */
        fun parseBargeInWakeTranscript(transcript: String): WakeParseResult {
            val trimmed = normalizeWakeText(transcript)
            if (trimmed.isBlank()) return WakeParseResult(false, "")
            val lower = trimmed.lowercase(Locale.ROOT)
            val cleanedOnly = lower.replace(Regex("[^a-z\\u0600-\\u06FF\\s]"), "").trim()

            // Isolated high-confidence "service" fallback ONLY if the entire short utterance is literally "service"
            if (cleanedOnly == "service" || cleanedOnly == "سرویس") {
                return WakeParseResult(true, "")
            }

            // Leading wake phrase in first position or after a greeting word
            for (prefix in BARGE_IN_WAKE_PREFIXES) {
                val matched = Regex("^(?iu)${Regex.escape(prefix)}(?:[\\s,:;!?.،؛]+|$)").find(trimmed)
                if (matched != null) {
                    val rest = trimmed.substring(matched.range.last + 1)
                        .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                        .trim()
                    val isOnlyWake = rest.isBlank() || rest.length < 2 || LocalCommandRouter.isAllWakeWords(rest)
                    return WakeParseResult(true, if (isOnlyWake) "" else rest)
                }
            }

            // Strict 1st/2nd token match (levenshtein <= 1 against canonical Jarvis forms)
            val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (tokens.isNotEmpty()) {
                val t0 = tokens[0].lowercase(Locale.ROOT).replace(Regex("[^a-z\\u0600-\\u06FF]"), "")
                val t1 = if (tokens.size >= 2) tokens[1].lowercase(Locale.ROOT).replace(Regex("[^a-z\\u0600-\\u06FF]"), "") else ""
                val isToken0Wake = BARGE_IN_WAKE_TOKENS.contains(t0) ||
                    (t0.length >= 5 && (levenshtein(t0, "jarvis") <= 1 || levenshtein(t0, "جارویس") <= 1))
                val isToken1Wake = !isToken0Wake && tokens.size >= 2 &&
                    GREETING_ONLY_PREFIXES.contains(t0) &&
                    (BARGE_IN_WAKE_TOKENS.contains(t1) || (t1.length >= 5 && (levenshtein(t1, "jarvis") <= 1 || levenshtein(t1, "جارویس") <= 1)))

                val wakeIdx = when {
                    isToken0Wake -> 1
                    isToken1Wake -> 2
                    else -> 0
                }
                if (wakeIdx > 0) {
                    val rest = tokens.drop(wakeIdx).joinToString(" ")
                        .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                        .trim()
                    val isOnlyWake = rest.isBlank() || rest.length < 2 || LocalCommandRouter.isAllWakeWords(rest)
                    return WakeParseResult(true, if (isOnlyWake) "" else rest)
                }
            }

            // Explicit canonical Jarvis appeared anywhere in a multi-word spoken interruption
            val explicitMatch = Regex("(?:\\b(?:jarvis|jarvish|jarviz|jarvez|jarves|jervis)\\b|جارویس|جارویش|جارویز|جرویس|جرویز|چارویس|یا\\s*رویس|جا\\s*رویس)", RegexOption.IGNORE_CASE).find(trimmed)
            if (explicitMatch != null) {
                val after = trimmed.substring(explicitMatch.range.last + 1)
                    .trimStart(',', '.', '!', '?', ':', '،', '؛', ' ')
                    .trim()
                val isOnlyWake = after.isBlank() || after.length < 2 || LocalCommandRouter.isAllWakeWords(after)
                return WakeParseResult(true, if (isOnlyWake) "" else after)
            }

            return WakeParseResult(false, "")
        }

        private fun normalizeWakeText(raw: String): String {
            return raw.replace('\u200c', ' ')
                .replace('ي', 'ی')
                .replace('ك', 'ک')
                .trim()
        }

        fun isJarvisWakeWord(transcript: String): Boolean {
            return parseBargeInWakeTranscript(transcript).isWake
        }

        /**
         * Adaptive SPEAKING_BARGE_IN monitor:
         * - Suppresses loudspeaker self-echo when the spoken chunk itself contains "Jarvis" / "جارویس".
         * - Headphones/Bluetooth: rms > 180f triggers a 1.1s sliding window (600ms before + 500ms after).
         * - Phone loudspeaker: tracks live playbackRms envelope and triggers on vocal transients
         *   (rms > max(playbackRms * 1.35 + 100, 320)) OR during natural inter-word pauses,
         *   running sliding checks every 350ms without waiting for long VAD silence.
         */
        class SpeakingBargeInMonitor {
            sealed class StepAction {
                object None : StepAction()
                object SuppressedSelfEcho : StepAction()
                object SpeechSpikeOnset : StepAction()
                data class CaptureReady(
                    val durationMs: Long,
                    val spikeSampleIndex: Long = 0L,
                    val isSlidingFollowUp: Boolean = false
                ) : StepAction()
            }

            var playbackBaselineRms: Double = 140.0
                private set
            var isCapturingCandidate: Boolean = false
                private set
            var spikeSampleIndex: Long = 0L
                private set
            private var onsetChunks: Int = 0
            private var candidateStartMs: Long = 0L
            private var lastSlideCheckMs: Long = -BARGE_IN_SLIDE_INTERVAL_MS
            private var lastVocalActivityMs: Long = 0L
            private var lastInterWordPauseMs: Long = -1L
            private var hasPendingVocalDuringProbe: Boolean = false

            fun reset() {
                playbackBaselineRms = 140.0
                isCapturingCandidate = false
                spikeSampleIndex = 0L
                onsetChunks = 0
                candidateStartMs = 0L
                lastSlideCheckMs = -BARGE_IN_SLIDE_INTERVAL_MS
                lastVocalActivityMs = 0L
                lastInterWordPauseMs = -1L
                hasPendingVocalDuringProbe = false
            }

            fun step(
                nowMs: Long,
                filteredRms: Double,
                hasHeadphones: Boolean,
                currentlySpokenText: String,
                allowBargeIn: Boolean,
                ambientNoiseFloor: Double = 90.0,
                currentSampleIndex: Long = 0L,
                isProbeInFlight: Boolean = false
            ): StepAction {
                if (!allowBargeIn) {
                    reset()
                    return StepAction.None
                }

                if (!hasHeadphones && containsSelfEchoWakeLiteral(currentlySpokenText)) {
                    onsetChunks = 0
                    isCapturingCandidate = false
                    hasPendingVocalDuringProbe = false
                    playbackBaselineRms = (playbackBaselineRms * 0.85 + filteredRms * 0.15).coerceIn(60.0, 1400.0)
                    return StepAction.SuppressedSelfEcho
                }

                val inPauseWindow = !hasHeadphones &&
                    lastInterWordPauseMs >= 0L &&
                    (nowMs - lastInterWordPauseMs) in 1L..350L

                if (!hasHeadphones && !isCapturingCandidate && filteredRms <= maxOf(ambientNoiseFloor * 1.5 + 40.0, 210.0)) {
                    lastInterWordPauseMs = nowMs
                }

                val triggerThreshold = if (hasHeadphones) {
                    maxOf(ambientNoiseFloor + 40.0, 180.0)
                } else {
                    val envelopeThreshold = maxOf(playbackBaselineRms * 1.35 + 100.0, 320.0)
                    if (inPauseWindow) {
                        minOf(envelopeThreshold, maxOf(ambientNoiseFloor * 1.6 + 80.0, 290.0))
                    } else {
                        envelopeThreshold
                    }
                }

                if (filteredRms > triggerThreshold) {
                    lastVocalActivityMs = nowMs
                }

                if (isProbeInFlight) {
                    if (filteredRms > triggerThreshold) {
                        hasPendingVocalDuringProbe = true
                    } else if (!hasHeadphones) {
                        playbackBaselineRms = (playbackBaselineRms * 0.88 + filteredRms * 0.12).coerceIn(60.0, 1400.0)
                    }
                    return StepAction.None
                }

                if (!isCapturingCandidate) {
                    if (hasPendingVocalDuringProbe &&
                        (nowMs - lastSlideCheckMs) >= BARGE_IN_SLIDE_INTERVAL_MS &&
                        (nowMs - lastVocalActivityMs) <= 650L
                    ) {
                        hasPendingVocalDuringProbe = false
                        lastSlideCheckMs = nowMs
                        return StepAction.CaptureReady(
                            durationMs = BARGE_IN_SNAPSHOT_MS,
                            spikeSampleIndex = currentSampleIndex,
                            isSlidingFollowUp = true
                        )
                    }

                    val requiredChunks = 2 // 100ms fast speech onset detection
                    if (filteredRms > triggerThreshold) {
                        onsetChunks++
                        if (onsetChunks >= requiredChunks &&
                            (lastSlideCheckMs < 0L || (nowMs - lastSlideCheckMs) >= BARGE_IN_SLIDE_INTERVAL_MS)
                        ) {
                            isCapturingCandidate = true
                            onsetChunks = 0
                            candidateStartMs = nowMs
                            spikeSampleIndex = currentSampleIndex
                            return StepAction.SpeechSpikeOnset
                        }
                    } else {
                        onsetChunks = maxOf(0, onsetChunks - 1)
                        if (!hasHeadphones) {
                            playbackBaselineRms = (playbackBaselineRms * 0.88 + filteredRms * 0.12).coerceIn(60.0, 1400.0)
                        }
                    }
                    return StepAction.None
                }

                val elapsed = nowMs - candidateStartMs
                if (elapsed >= BARGE_IN_POST_SPIKE_MS) {
                    isCapturingCandidate = false
                    hasPendingVocalDuringProbe = false
                    lastSlideCheckMs = nowMs
                    return StepAction.CaptureReady(
                        durationMs = BARGE_IN_SNAPSHOT_MS,
                        spikeSampleIndex = spikeSampleIndex,
                        isSlidingFollowUp = false
                    )
                }
                return StepAction.None
            }
        }

        /**
         * Pure-Kotlin deterministic VAD & Endpointer State Machine (zero rolling /api/stt probes).
         */
        class VadCaptureStateMachine {
            sealed class StepAction {
                object None : StepAction()
                data class SpeechStarted(val state: EngineState, val isConvMode: Boolean, val isDirectTap: Boolean) : StepAction()
                data class CommitUtterance(val isConvMode: Boolean, val isDirectTap: Boolean) : StepAction()
                object TimeoutToStandby : StepAction()
            }

            var isCapturing: Boolean = false
                private set
            private var consecutiveSpeechChunks: Int = 0
            private var activeConvWaitStartMs: Long = -1L
            private var captureStartMs: Long = 0L
            private var lastSpeechMs: Long = 0L
            private var silenceStartMs: Long = 0L
            private var speechPeakRms: Double = 0.0
            private var captureIsConv: Boolean = false
            private var captureIsDirectTap: Boolean = false

            fun reset() {
                isCapturing = false
                consecutiveSpeechChunks = 0
                activeConvWaitStartMs = -1L
                captureStartMs = 0L
                lastSpeechMs = 0L
                silenceStartMs = 0L
                speechPeakRms = 0.0
                captureIsConv = false
                captureIsDirectTap = false
            }

            fun beginDirectTapCapture(nowMs: Long) {
                isCapturing = true
                consecutiveSpeechChunks = 0
                activeConvWaitStartMs = -1L
                captureStartMs = nowMs
                lastSpeechMs = nowMs
                silenceStartMs = 0L
                speechPeakRms = 0.0
                captureIsConv = true
                captureIsDirectTap = true
            }

            fun step(
                nowMs: Long,
                filteredRms: Double,
                dynamicNoiseFloor: Double,
                isMusicActive: Boolean,
                inConvWindow: Boolean,
                isDirectTap: Boolean,
                capturedPcmBytes: Int = 0
            ): StepAction {
                if (!isCapturing) {
                    if (isDirectTap) {
                        beginDirectTapCapture(nowMs)
                        return StepAction.SpeechStarted(EngineState.LISTENING_UTTERANCE, true, true)
                    }

                    val onsetThreshold = computeVadOnsetThreshold(dynamicNoiseFloor, isMusicActive)
                    val requiredChunks = if (isMusicActive) SPEECH_ONSET_MUSIC_CHUNKS else SPEECH_ONSET_MIN_CHUNKS
                    if (filteredRms > onsetThreshold) {
                        consecutiveSpeechChunks++
                    } else {
                        consecutiveSpeechChunks = maxOf(0, consecutiveSpeechChunks - 1)
                    }

                    if (inConvWindow) {
                        if (activeConvWaitStartMs < 0L) {
                            activeConvWaitStartMs = nowMs
                        }
                        if (consecutiveSpeechChunks >= requiredChunks) {
                            isCapturing = true
                            consecutiveSpeechChunks = 0
                            activeConvWaitStartMs = -1L
                            captureStartMs = nowMs
                            lastSpeechMs = nowMs
                            silenceStartMs = 0L
                            speechPeakRms = filteredRms
                            captureIsConv = true
                            captureIsDirectTap = false
                            return StepAction.SpeechStarted(EngineState.LISTENING_UTTERANCE, true, false)
                        }
                        if (nowMs - activeConvWaitStartMs >= ACTIVE_CONV_NO_SPEECH_TIMEOUT_MS) {
                            activeConvWaitStartMs = -1L
                            consecutiveSpeechChunks = 0
                            return StepAction.TimeoutToStandby
                        }
                        return StepAction.None
                    } else {
                        activeConvWaitStartMs = -1L
                        if (consecutiveSpeechChunks >= requiredChunks) {
                            isCapturing = true
                            consecutiveSpeechChunks = 0
                            captureStartMs = nowMs
                            lastSpeechMs = nowMs
                            silenceStartMs = 0L
                            speechPeakRms = filteredRms
                            captureIsConv = false
                            captureIsDirectTap = false
                            return StepAction.SpeechStarted(EngineState.LISTENING_UTTERANCE, false, false)
                        }
                        return StepAction.None
                    }
                }

                // Capturing real utterance (no rolling STT probes!)
                val conv = captureIsConv || inConvWindow || isDirectTap
                val tap = captureIsDirectTap || isDirectTap
                captureIsConv = conv
                captureIsDirectTap = tap

                speechPeakRms = maxOf(speechPeakRms, filteredRms)
                val silenceThreshold = maxOf(dynamicNoiseFloor * 1.25 + 35.0, speechPeakRms * 0.38)
                if (filteredRms < silenceThreshold) {
                    if (silenceStartMs == 0L) silenceStartMs = nowMs
                } else {
                    silenceStartMs = 0L
                    lastSpeechMs = nowMs
                }

                val silenceDur = if (silenceStartMs > 0L) nowMs - silenceStartMs else 0L
                val utterDur = nowMs - captureStartMs
                val silenceCutoff = if (conv || tap) ACTIVE_CONV_SILENCE_CUTOFF_MS else STANDBY_SILENCE_CUTOFF_MS
                val maxCap = if (conv || tap) ACTIVE_CONV_MAX_DURATION_MS else STANDBY_MAX_DURATION_MS
                val hasMinAudio = capturedPcmBytes >= (SAMPLE_RATE * 2 * 0.25)
                val minUtteranceDurationMs = if (conv || tap) 250L else 300L

                if ((hasMinAudio && utterDur >= minUtteranceDurationMs && silenceDur >= silenceCutoff) || utterDur >= maxCap) {
                    val outConv = conv
                    val outTap = tap
                    reset()
                    return StepAction.CommitUtterance(outConv, outTap)
                }
                return StepAction.None
            }
        }
    }

    enum class EngineState {
        STANDBY,
        ACTIVE_CONVERSATION,
        LISTENING_UTTERANCE,
        PROCESSING,
        SPEAKING,
        MUTED
    }

    interface EngineListener {
        fun onMicLevel(level: Float)
        fun onSpeechStarted()
        fun onSpeechEnded()
        fun onWakeAlone(isFa: Boolean)
        fun onCommandCaptured(transcript: String, wavBytes: ByteArray, isFa: Boolean, turnId: String, createdAtMs: Long)
        fun onStateChanged(state: EngineState)
        fun onSttEmpty()
        fun onStandbyIgnored(transcript: String)
        fun onMicBlocked()
        fun onZeroPcmRecovery(recoveryCount: Int) {}
        fun onSttDiagnostic(diagnostic: String) {}
        fun onWakeBargeInDetected(commandText: String, wavBytes: ByteArray, isFa: Boolean, turnId: String, createdAtMs: Long) {}
    }

    private data class SttResult(val text: String, val error: String? = null)

    @Volatile private var liveServerUrlOverride: String? = null

    fun setServerUrl(url: String) {
        val clean = url.trim().removeSuffix("/")
        if (clean.isNotBlank()) {
            liveServerUrlOverride = clean
        }
    }

    @Volatile var currentState: EngineState = EngineState.STANDBY
        private set

    @Volatile var isRunning: Boolean = false
        private set

    @Volatile var isMuted: Boolean = false
        private set

    val isMicGated = AtomicBoolean(false)
    @Volatile var isScreenOffState: Boolean = false
        private set
    @Volatile private var allowVoiceBargeInEnabled: Boolean = true
    @Volatile var currentlySpokenText: String = ""
        private set
    @Volatile private var forceRebuildRequested: Boolean = false
    @Volatile private var postBargeInEchoDrainUntilMs: Long = 0L
    @Volatile private var lastSpeakingStateAtMs: Long = 0L
    private val bargeInVerificationInFlight = AtomicBoolean(false)
    private val isSwitchingAudioSource = AtomicBoolean(false)
    @Volatile private var activeBargeInSttCall: Call? = null
    @Volatile private var activeSpeakingAudioSourceMode: Boolean = false

    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var acousticEchoCanceler: AcousticEchoCanceler? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var recordJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile private var lastAudioFrameAtMs: Long = 0L
    @Volatile private var stateEnteredAtMs: Long = System.currentTimeMillis()
    private var cooldownJob: Job? = null
    private var screenOffVerifyJob: Job? = null
    @Volatile private var suppressNextActiveConv: Boolean = false

    private var activeConversationUntil: Long = 0L
    val isUtteranceInProgress = AtomicBoolean(false)
    val isRecordingUtterance: Boolean
        get() = isUtteranceInProgress.get()

    @Volatile var isDirectTapToTalk: Boolean = false
        private set

    // Ring buffers for pre-roll speech capture (700ms standby VAD + 2.0s lock-free SPEAKING barge-in ring)
    private val preRollBuffer = JarvisVoiceService.ShortRingBuffer(PRE_ROLL_SAMPLES)
    private val bargeInRingBuffer = LockFreePcmRingBuffer(BARGE_IN_RING_SAMPLES)
    private val utteranceStream = ByteArrayOutputStream()
    private val vadStateMachine = VadCaptureStateMachine()
    private val zeroPcmWatchdog = ZeroPcmWatchdog(ZERO_PCM_RECOVERY_MS)
    private val bargeInMonitor = SpeakingBargeInMonitor()

    fun start() {
        if (isRunning) return
        try {
            val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            allowVoiceBargeInEnabled = prefs.getBoolean(PREF_ALLOW_VOICE_BARGE_IN, true)
        } catch (_: Exception) {}
        isRunning = true
        forceRebuildRequested = false
        zeroPcmWatchdog.reset()
        bargeInMonitor.reset()
        acquireBackgroundLocks()
        startAudioLoop()
        startWatchdog()
        Log.i(TAG, "ProVoiceEngine started successfully (bargeIn=$allowVoiceBargeInEnabled)")
    }

    fun stop() {
        isRunning = false
        screenOffVerifyJob?.cancel()
        screenOffVerifyJob = null
        cooldownJob?.cancel()
        cooldownJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        recordJob?.cancel()
        recordJob = null
        releaseAudioRecord()
        releaseBackgroundLocks()
        Log.i(TAG, "ProVoiceEngine stopped")
    }

    fun setAllowVoiceBargeIn(enabled: Boolean) {
        allowVoiceBargeInEnabled = enabled
        if (!enabled) {
            try { activeBargeInSttCall?.cancel() } catch (_: Exception) {}
            activeBargeInSttCall = null
            bargeInMonitor.reset()
            detachSpeakingEchoCanceler()
        }
        Log.i(TAG, "Voice barge-in setting updated: $enabled")
    }

    fun setSpeakingContext(text: String) {
        currentlySpokenText = text
    }

    fun onScreenStateChanged(screenOff: Boolean) {
        isScreenOffState = screenOff
        screenOffVerifyJob?.cancel()
        if (screenOff && isRunning && !isMuted) {
            Log.i(TAG, "Screen OFF detected — applying soft-speech boost & scheduling 500ms AudioRecord verify")
            screenOffVerifyJob = scope.launch(Dispatchers.IO) {
                delay(500)
                if (!isRunning || isMuted) return@launch
                val rec = audioRecord
                if (rec == null || rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "AudioRecord not RECORDSTATE_RECORDING 500ms after SCREEN_OFF! Recovering...")
                    forceRebuildRequested = true
                }
            }
        }
    }

    fun prepareForBargeInHandoff(hasInlineCommand: Boolean) {
        cooldownJob?.cancel()
        cooldownJob = null
        try { activeBargeInSttCall?.cancel() } catch (_: Exception) {}
        activeBargeInSttCall = null
        suppressNextActiveConv = false
        currentlySpokenText = ""
        isDirectTapToTalk = false
        vadStateMachine.reset()
        utteranceStream.reset()
        preRollBuffer.clear()
        bargeInRingBuffer.clear()
        bargeInMonitor.reset()
        isUtteranceInProgress.set(false)
        isMicGated.set(false)
        detachSpeakingEchoCanceler()
        // Flush trailing 120ms of speaker tail in ring buffer so no echo enters next turn
        postBargeInEchoDrainUntilMs = SystemClock.elapsedRealtime() + BARGE_IN_TAIL_FLUSH_MS
        if (hasInlineCommand) {
            updateState(EngineState.PROCESSING)
        } else {
            extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
        }
    }

    private fun acquireBackgroundLocks() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis::VoiceCpuLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(24 * 3600 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire error: ${e.message}")
        }

        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiLock == null) {
                val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "Jarvis::VoiceWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock acquire error: ${e.message}")
        }
    }

    private fun releaseBackgroundLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    fun setMutedState(muted: Boolean) {
        isMuted = muted
        if (muted) {
            updateState(EngineState.MUTED)
        } else {
            val isConv = SystemClock.elapsedRealtime() < activeConversationUntil
            updateState(if (isConv) EngineState.ACTIVE_CONVERSATION else EngineState.STANDBY)
        }
    }

    fun extendActiveConversation(durationMs: Long = ACTIVE_CONV_WINDOW_MS) {
        activeConversationUntil = SystemClock.elapsedRealtime() + durationMs
        if (!isMuted) {
            updateState(EngineState.ACTIVE_CONVERSATION)
        }
    }

    fun suppressNextActiveConversation() {
        suppressNextActiveConv = true
    }

    fun triggerStandby() {
        cooldownJob?.cancel()
        cooldownJob = null
        suppressNextActiveConv = false
        activeConversationUntil = 0L
        isDirectTapToTalk = false
        vadStateMachine.reset()
        isUtteranceInProgress.set(false)
        preRollBuffer.clear()
        utteranceStream.reset()
        isMicGated.set(false)
        if (!isMuted) {
            updateState(EngineState.STANDBY)
        }
    }

    fun notifySpeaking(isSpeaking: Boolean) {
        if (isSpeaking) {
            cooldownJob?.cancel()
            cooldownJob = null
            val enteringSpeaking = currentState != EngineState.SPEAKING
            lastSpeakingStateAtMs = SystemClock.elapsedRealtime()
            // Keep mic actively reading in SPEAKING_BARGE_IN mode instead of dead-muting!
            isMicGated.set(false)
            if (enteringSpeaking) {
                bargeInMonitor.reset()
            }
            updateState(EngineState.SPEAKING)
        } else {
            val shouldSuppressConv = suppressNextActiveConv
            suppressNextActiveConv = false
            currentlySpokenText = ""
            bargeInMonitor.reset()
            detachSpeakingEchoCanceler()
            cooldownJob?.cancel()
            cooldownJob = scope.launch {
                isMicGated.set(true)
                delay(POST_SPEECH_COOLDOWN_MS)
                preRollBuffer.clear()
                bargeInRingBuffer.clear()
                utteranceStream.reset()
                vadStateMachine.reset()
                isUtteranceInProgress.set(false)
                isMicGated.set(false)
                if (shouldSuppressConv) {
                    activeConversationUntil = 0L
                    if (!isMuted) updateState(EngineState.STANDBY)
                } else if (!isMuted) {
                    extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
                }
            }
        }
    }

    fun notifyProcessing(isProcessing: Boolean) {
        if (isProcessing) {
            updateState(EngineState.PROCESSING)
        } else if (!isMicGated.get() && currentState != EngineState.SPEAKING) {
            val isConv = SystemClock.elapsedRealtime() < activeConversationUntil
            updateState(if (isConv) EngineState.ACTIVE_CONVERSATION else EngineState.STANDBY)
        }
    }

    /**
     * Tap-to-Talk Override:
     * Immediately resets locks, clears buffers, enters direct command recording right now.
     */
    fun triggerInstantTapToTalk() {
        cooldownJob?.cancel()
        cooldownJob = null
        suppressNextActiveConv = false
        isMicGated.set(false)
        val now = SystemClock.elapsedRealtime()
        isDirectTapToTalk = true
        extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
        vadStateMachine.beginDirectTapCapture(now)
        isUtteranceInProgress.set(true)
        utteranceStream.reset()
        utteranceStream.write(preRollBuffer.toByteArray())
        updateState(EngineState.LISTENING_UTTERANCE)
        scope.launch(Dispatchers.Main) {
            listener.onSpeechStarted()
        }
        Log.i(TAG, "Instant Tap-to-Talk override activated with pre-roll (t=$now)")
    }

    /**
     * Stop Tap-to-Talk and immediately commit whatever audio has been recorded so far.
     */
    fun stopTapToTalkAndCommit() {
        if (isUtteranceInProgress.get()) {
            Log.i(TAG, "Manual tap-to-stop triggered: committing utterance buffer")
            val pcmData = utteranceStream.toByteArray()
            val isConvMode = SystemClock.elapsedRealtime() < activeConversationUntil || isDirectTapToTalk
            vadStateMachine.reset()
            commitUtterance(pcmData, isConvMode, isDirectTapToTalk)
        }
    }

    private fun updateState(newState: EngineState) {
        if (currentState == newState) return
        currentState = newState
        stateEnteredAtMs = System.currentTimeMillis()
        if (newState != EngineState.SPEAKING) {
            detachSpeakingEchoCanceler()
        }
        scope.launch(Dispatchers.Main) {
            listener.onStateChanged(newState)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioLoop() {
        recordJob?.cancel()
        recordJob = scope.launch(Dispatchers.IO) {
            while (isRunning && isActive) {
                var record: AudioRecord? = null
                var recycleForSourceSwitch = false
                try {
                    val minBufSize = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    val bufferSize = maxOf(minBufSize, CHUNK_SAMPLES * 2 * 4)

                    val wantSpeakingSource = shouldUseSpeakingEchoCanceler(currentState, allowVoiceBargeInEnabled)
                    activeSpeakingAudioSourceMode = wantSpeakingSource

                    // During SPEAKING with barge-in ON: use VOICE_COMMUNICATION + AcousticEchoCanceler.
                    // In STANDBY/ACTIVE_CONVERSATION: use raw MIC with AEC detached so screen-off gain stays untouched.
                    var rec: AudioRecord? = if (wantSpeakingSource) {
                        try {
                            AudioRecord(
                                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                                SAMPLE_RATE,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufferSize
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioRecord VOICE_COMMUNICATION failed: ${e.message}, falling back to MIC")
                            null
                        }
                    } else {
                        null
                    }

                    // v8.6.0: Prefer VOICE_RECOGNITION over MIC in STANDBY/ACTIVE_CONVERSATION so Xiaomi HyperOS
                    // does not aggressively squash or zero the mic stream on SCREEN_OFF / background.
                    if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                        rec?.release()
                        rec = try {
                            AudioRecord(
                                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                                SAMPLE_RATE,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufferSize
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioRecord VOICE_RECOGNITION failed: ${e.message}, falling back to MIC")
                            null
                        }
                    }

                    if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                        rec?.release()
                        rec = AudioRecord(
                            MediaRecorder.AudioSource.MIC,
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            bufferSize
                        )
                    }

                    if (rec.state != AudioRecord.STATE_INITIALIZED) {
                        Log.w(TAG, "AudioRecord failed to initialize, retrying in 1s...")
                        rec.release()
                        delay(1000)
                        continue
                    }

                    record = rec
                    audioRecord = record
                    attachHardwareEffects(record.audioSessionId, useSpeakingAec = wantSpeakingSource)
                    record.startRecording()
                    isSwitchingAudioSource.set(false)
                    Log.i(TAG, "AudioRecord continuous capture active (src=${record.audioSource}, aec=$wantSpeakingSource, session=${record.audioSessionId})")
                    JarvisDiagnostics.logMic(
                        engine = "ProVoice",
                        src = record.audioSource,
                        state = currentState.name,
                        rms = 0.0,
                        floor = 0.0,
                        thr = 0.0,
                        screenOn = !isScreenOffState,
                        locked = PocketAudioHelper.isLockedOrScreenOff(context),
                        zeroPcm = false
                    )

                    val readBuffer = ShortArray(CHUNK_SAMPLES)
                    preRollBuffer.clear()
                    utteranceStream.reset()
                    vadStateMachine.reset()

                    val hpf180 = HighPassFilter180Hz(0.93f)
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    var liveNoiseFloor = 90.0
                    var consecutiveZeroReads = 0

                    while (isRunning && isActive) {
                        val desiredSpeakingSource = shouldUseSpeakingEchoCanceler(currentState, allowVoiceBargeInEnabled)
                        if (desiredSpeakingSource != activeSpeakingAudioSourceMode) {
                            Log.i(TAG, "Rebinding AudioRecord for barge-in transition (speakingAec=$desiredSpeakingSource)")
                            recycleForSourceSwitch = true
                            isSwitchingAudioSource.set(true)
                            break
                        }

                        val readCount = record.read(readBuffer, 0, CHUNK_SAMPLES)
                        if (readCount > 0) lastAudioFrameAtMs = System.currentTimeMillis()
                        if (readCount <= 0) {
                            consecutiveZeroReads++
                            if (consecutiveZeroReads > 30) {
                                Log.w(TAG, "AudioRecord zero read stall, recycling...")
                                break
                            }
                            delay(20)
                            continue
                        }
                        consecutiveZeroReads = 0

                        // Live audio continuous listener tap & Voice Recorder Engine tap & Security Evidence Vault tap
                        liveAudioChunkListener?.invoke(readBuffer, readCount)
                        voiceRecordListener?.invoke(readBuffer, readCount)
                        securityAudioListener?.invoke(readBuffer, readCount)

                        val now = SystemClock.elapsedRealtime()
                        val isInCall = am?.let {
                            it.mode == AudioManager.MODE_IN_CALL || it.mode == AudioManager.MODE_IN_COMMUNICATION
                        } ?: false

                        // Detect OS all-zero silenced mic (>= 1.5s) or screen-off rebuild demand and re-bind AudioRecord
                        var maxSample = 0
                        for (i in 0 until readCount) {
                            val absVal = Math.abs(readBuffer[i].toInt())
                            if (absVal > maxSample) maxSample = absVal
                        }

                        if (forceRebuildRequested || zeroPcmWatchdog.step(maxSample, now, isMuted, isInCall)) {
                            val recoveries = zeroPcmWatchdog.recoveryCount
                            Log.w(TAG, "Zero-PCM/screen-off watchdog rebuilding AudioRecord (recoveries=$recoveries, force=$forceRebuildRequested)")
                            forceRebuildRequested = false
                            scope.launch(Dispatchers.Main) {
                                listener.onZeroPcmRecovery(recoveries)
                                if (recoveries >= 3) {
                                    listener.onMicBlocked()
                                }
                            }
                            break
                        }

                        // During brief tail drain, MUTED, PROCESSING, or active user turn: flush audio cleanly
                        if (isMuted || isMicGated.get() ||
                            now < postBargeInEchoDrainUntilMs ||
                            currentState == EngineState.PROCESSING ||
                            (currentState != EngineState.SPEAKING && isUserTurnInFlight())
                        ) {
                            preRollBuffer.clear()
                            bargeInRingBuffer.clear()
                            utteranceStream.reset()
                            vadStateMachine.reset()
                            bargeInMonitor.reset()
                            isUtteranceInProgress.set(false)
                            hpf180.reset()
                            continue
                        }

                        val isScreenOff = isScreenOffState || (pm?.let { !it.isInteractive } ?: false)
                        val captureSamples = normalizeFrameForCapture(readBuffer, readCount, isScreenOff)
                        val filteredRms = hpf180.apply(captureSamples, readCount)

                        // Active SPEAKING_BARGE_IN monitoring: stream 16kHz PCM continuously into lock-free 2.0s ring buffer
                        // and trigger 1.1s sliding snapshots (600ms pre-spike + 500ms post-spike) every 350ms without waiting for long silence.
                        if (currentState == EngineState.SPEAKING) {
                            lastSpeakingStateAtMs = now
                            utteranceStream.reset()
                            vadStateMachine.reset()
                            isUtteranceInProgress.set(false)

                            if (allowVoiceBargeInEnabled) {
                                bargeInRingBuffer.write(captureSamples, readCount)
                                val currentSampleIdx = bargeInRingBuffer.totalSamplesWritten()
                                val hasHeadphones = isHeadphoneOutputConnected(am)
                                val bargeAction = bargeInMonitor.step(
                                    nowMs = now,
                                    filteredRms = filteredRms,
                                    hasHeadphones = hasHeadphones,
                                    currentlySpokenText = currentlySpokenText,
                                    allowBargeIn = allowVoiceBargeInEnabled,
                                    ambientNoiseFloor = liveNoiseFloor,
                                    currentSampleIndex = currentSampleIdx,
                                    isProbeInFlight = bargeInVerificationInFlight.get()
                                )
                                when (bargeAction) {
                                    is SpeakingBargeInMonitor.StepAction.CaptureReady -> {
                                        val pcmSnippet = if (bargeAction.isSlidingFollowUp || bargeAction.spikeSampleIndex <= 0L) {
                                            bargeInRingBuffer.snapshotLastSamples(BARGE_IN_SNAPSHOT_SAMPLES)
                                        } else {
                                            val startSample = maxOf(0L, bargeAction.spikeSampleIndex - BARGE_IN_PRE_SPIKE_SAMPLES)
                                            val endSample = bargeAction.spikeSampleIndex + BARGE_IN_POST_SPIKE_SAMPLES
                                            val ranged = bargeInRingBuffer.snapshotRangeSamples(startSample, endSample)
                                            if (ranged.size >= (SAMPLE_RATE * 2 * 4) / 10) {
                                                ranged
                                            } else {
                                                bargeInRingBuffer.snapshotLastSamples(BARGE_IN_SNAPSHOT_SAMPLES)
                                            }
                                        }
                                        if (pcmSnippet.isNotEmpty()) {
                                            verifySpeakingBargeInAsync(pcmSnippet)
                                        }
                                    }
                                    SpeakingBargeInMonitor.StepAction.SpeechSpikeOnset,
                                    SpeakingBargeInMonitor.StepAction.SuppressedSelfEcho,
                                    SpeakingBargeInMonitor.StepAction.None -> Unit
                                }
                            } else {
                                preRollBuffer.clear()
                                bargeInRingBuffer.clear()
                            }
                            continue
                        }

                        // Update noise floor only when NOT actively buffering speech so floor never balloons mid-sentence
                        if (!vadStateMachine.isCapturing) {
                            liveNoiseFloor = if (filteredRms < liveNoiseFloor) {
                                liveNoiseFloor * 0.85 + filteredRms * 0.15
                            } else {
                                liveNoiseFloor * 0.992 + filteredRms * 0.008
                            }.coerceIn(20.0, 2200.0)
                        }

                        val normalizedMic = ((filteredRms - liveNoiseFloor) / 2200.0).coerceIn(0.0, 1.0).toFloat()
                        scope.launch(Dispatchers.Main) {
                            listener.onMicLevel(normalizedMic)
                        }

                        if (liveAudioChunkListener != null) {
                            preRollBuffer.write(captureSamples, readCount)
                            continue
                        }

                        val inConvWindow = now < activeConversationUntil
                        if (!vadStateMachine.isCapturing && !inConvWindow && currentState == EngineState.ACTIVE_CONVERSATION) {
                            updateState(EngineState.STANDBY)
                        }

                        val isMusicActive = (am?.isMusicActive == true) || JarvisLocalAudioPlayer.isPlaying()
                        if (vadStateMachine.isCapturing) {
                            utteranceStream.write(shortsToBytes(captureSamples, readCount))
                        }

                        when (val action = vadStateMachine.step(
                            nowMs = now,
                            filteredRms = filteredRms,
                            dynamicNoiseFloor = liveNoiseFloor,
                            isMusicActive = isMusicActive,
                            inConvWindow = inConvWindow,
                            isDirectTap = isDirectTapToTalk,
                            capturedPcmBytes = utteranceStream.size()
                        )) {
                            is VadCaptureStateMachine.StepAction.SpeechStarted -> {
                                isUtteranceInProgress.set(true)
                                utteranceStream.reset()
                                utteranceStream.write(preRollBuffer.toByteArray())
                                utteranceStream.write(shortsToBytes(captureSamples, readCount))
                                updateState(action.state)
                                scope.launch(Dispatchers.Main) {
                                    listener.onSpeechStarted()
                                }
                            }
                            is VadCaptureStateMachine.StepAction.CommitUtterance -> {
                                val pcmData = utteranceStream.toByteArray()
                                commitUtterance(pcmData, action.isConvMode, action.isDirectTap)
                            }
                            VadCaptureStateMachine.StepAction.TimeoutToStandby -> {
                                // 8.0s of silence in ACTIVE_CONVERSATION -> return cleanly to STANDBY with ZERO /api/stt or THINKING bounce
                                Log.i(TAG, "No speech for 8s in ACTIVE_CONVERSATION -> returning cleanly to STANDBY")
                                activeConversationUntil = 0L
                                isDirectTapToTalk = false
                                isUtteranceInProgress.set(false)
                                utteranceStream.reset()
                                preRollBuffer.clear()
                                updateState(EngineState.STANDBY)
                            }
                            VadCaptureStateMachine.StepAction.None -> {
                                if (!vadStateMachine.isCapturing) {
                                    preRollBuffer.write(captureSamples, readCount)
                                    bargeInRingBuffer.write(captureSamples, readCount)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "AudioRecord loop error: ${e.message}", e)
                } finally {
                    releaseAudioRecord()
                    isSwitchingAudioSource.set(false)
                }
                if (!recycleForSourceSwitch) {
                    delay(150)
                }
            }
        }
    }

    private fun isHeadphoneOutputConnected(am: AudioManager?): Boolean {
        if (am == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                val t = dev.type
                t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    t == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun verifySpeakingBargeInAsync(pcmSnippet: ByteArray) {
        if (pcmSnippet.size < (SAMPLE_RATE * 2 * 35) / 100) return
        if (!hasSpeechEnergy(pcmSnippet, minPeak = 60, minRms = 10.0)) {
            Log.d(TAG, "Ignoring near-zero/silent PCM snippet during SPEAKING barge-in check")
            return
        }
        val normalized = peakNormalizePcm(pcmSnippet)
        val wavBytes = pcmToWav(normalized, SAMPLE_RATE)
        if (extractWavDataSize(wavBytes) <= 0) {
            Log.w(TAG, "Refusing to send invalid/empty WAV buffer to /api/stt barge-in")
            return
        }
        if (!bargeInVerificationInFlight.compareAndSet(false, true)) return

        val createdAtMs = System.currentTimeMillis()
        val turnId = UUID.randomUUID().toString()
        scope.launch(Dispatchers.IO) {
            try {
                val sttRes = withTimeoutOrNull(BARGE_IN_STT_TIMEOUT_MS) {
                    transcribeBargeInAudio(getServerUrl(), wavBytes)
                } ?: SttResult(text = "", error = "Barge-in STT timeout")
                val transcript = sttRes.text.trim()
                if (transcript.isBlank()) return@launch

                if (!isJarvisWakeWord(transcript)) {
                    Log.d(TAG, "Barge-in STT non-wake '$transcript' ignored without disturbing playback")
                    return@launch
                }
                val parsed = parseBargeInWakeTranscript(transcript)

                // Allow confirmation if still SPEAKING or within 1.5s tail window (in case chunk just transitioned)
                val withinSpeakingWindow = currentState == EngineState.SPEAKING ||
                    (SystemClock.elapsedRealtime() - lastSpeakingStateAtMs <= 1500L)
                if (!withinSpeakingWindow) return@launch

                val isFa = transcript.any { it in '\u0600'..'\u06FF' }
                Log.i(TAG, "LIVE WAKE BARGE-IN CONFIRMED during SPEAKING: '$transcript' (cmd='${parsed.commandText}')")
                listener.onWakeBargeInDetected(parsed.commandText, wavBytes, isFa, turnId, createdAtMs)
            } catch (e: Exception) {
                Log.w(TAG, "verifySpeakingBargeInAsync error: ${e.message}")
            } finally {
                activeBargeInSttCall = null
                bargeInVerificationInFlight.set(false)
            }
        }
    }

    private fun transcribeBargeInAudio(serverUrl: String, wavData: ByteArray): SttResult {
        if (extractWavDataSize(wavData) <= 0) {
            return SttResult(text = "", error = "Empty WAV")
        }
        var call: Call? = null
        return try {
            val cleanBase = serverUrl.trim().removeSuffix("/")
            val req = Request.Builder()
                .url("$cleanBase/api/stt?barge_in=1")
                .post(wavData.toRequestBody("audio/wav".toMediaType()))
                .addHeader("Accept", "application/json")
                .addHeader("X-Barge-In", "true")
                .build()
            call = JarvisHttpClient.bargeInSttClient.newCall(req)
            activeBargeInSttCall = call
            call.execute().use { resp ->
                if (resp.isSuccessful) {
                    val bodyStr = resp.body?.string() ?: "{}"
                    val obj = JSONObject(bodyStr)
                    val txt = obj.optString("text", obj.optString("transcript", "")).trim()
                    val err = obj.optString("error", "").trim().takeIf { it.isNotBlank() }
                    SttResult(text = txt, error = err)
                } else {
                    Log.w(TAG, "POST $cleanBase/api/stt?barge_in=1 returned HTTP ${resp.code}")
                    SttResult(text = "", error = "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            if (call?.isCanceled() != true) {
                Log.w(TAG, "transcribeBargeInAudio error: ${e.message}")
            }
            SttResult(text = "", error = e.message?.take(42) ?: e.javaClass.simpleName)
        } finally {
            if (activeBargeInSttCall === call) {
                activeBargeInSttCall = null
            }
        }
    }

    private fun commitUtterance(pcmData: ByteArray, isConvMode: Boolean, isDirectTap: Boolean) {
        if (!isUtteranceInProgress.compareAndSet(true, false)) return

        isDirectTapToTalk = false
        utteranceStream.reset()
        preRollBuffer.clear()

        scope.launch(Dispatchers.Main) {
            listener.onSpeechEnded()
        }

        if (pcmData.size >= (SAMPLE_RATE * 2 * 0.25)) { // at least 250ms meaningful capture (+ pre-roll)
            val normalizedPcm = peakNormalizePcm(pcmData)
            val wavBytes = pcmToWav(normalizedPcm, SAMPLE_RATE)
            processCapturedAudio(wavBytes, isConvMode, isDirectTap)
        } else {
            val inConvWindow = SystemClock.elapsedRealtime() < activeConversationUntil
            updateState(if (inConvWindow) EngineState.ACTIVE_CONVERSATION else EngineState.STANDBY)
        }
    }

    /**
     * Process captured WAV ONCE (single clean /api/stt upload):
     * - Standby: verify wake word; wake-only -> onWakeAlone, wake+cmd -> strip leading wake & execute in same turn.
     * - Active Conversation / Tap-to-Talk: execute command directly (strip leading wake if present).
     */
    private fun processCapturedAudio(wavBytes: ByteArray, isConvMode: Boolean, isDirectTap: Boolean) {
        val createdAtMs = System.currentTimeMillis()
        val turnId = UUID.randomUUID().toString()

        scope.launch(Dispatchers.IO) {
            updateState(EngineState.PROCESSING)

            val durSec = maxOf(0.0, (wavBytes.size - 44) / (SAMPLE_RATE * 2.0))
            val durStr = String.format(Locale.US, "%.1fs", durSec)
            val serverUrl = getServerUrl()
            val sttStartMs = SystemClock.elapsedRealtime()
            val sttRes = transcribeAudio(serverUrl, wavBytes)
            val sttLatencyMs = (SystemClock.elapsedRealtime() - sttStartMs).coerceAtLeast(0L)
            val transcript = sttRes.text.trim()
            val wakeDiagMatched = transcript.isNotBlank() && (isConvMode || isDirectTap || parseWakeAndCommand(transcript).isWake)
            JarvisDiagnostics.logWake(heard = transcript, matched = wakeDiagMatched, latencyMs = sttLatencyMs, err = sttRes.error.orEmpty())
            val isFa = transcript.any { it in '\u0600'..'\u06FF' }

            if (transcript.isBlank()) {
                val emitToUi = shouldEmitSttDiagnostic(sttRes.error, isDirectTap)
                val diagMsg = if (!sttRes.error.isNullOrBlank()) {
                    if (sttRes.error.orEmpty().lowercase(Locale.ROOT).contains("timeout")) "" else "Mic issue: ${sttRes.error}"
                } else {
                    "STT empty ($durStr)"
                }
                Log.i(TAG, "No speech transcribed from captured utterance: $diagMsg (url=$serverUrl, emitToUi=$emitToUi)")
                scope.launch(Dispatchers.Main) {
                    if (emitToUi) {
                        listener.onSttDiagnostic(diagMsg)
                    }
                    listener.onSttEmpty()
                }
                val isConv = SystemClock.elapsedRealtime() < activeConversationUntil
                updateState(if (isConv) EngineState.ACTIVE_CONVERSATION else EngineState.STANDBY)
                return@launch
            }

            scope.launch(Dispatchers.Main) {
                val shortTr = if (transcript.length > 28) transcript.take(25) + "..." else transcript
                listener.onSttDiagnostic("STT: \"$shortTr\" ($durStr)")
            }
            Log.i(TAG, "Transcribed ONCE: '$transcript' (ConvMode=$isConvMode, DirectTap=$isDirectTap)")

            if (isConvMode || isDirectTap) {
                val wakeParsed = parseWakeAndCommand(transcript)
                if (wakeParsed.isWake && wakeParsed.commandText.isBlank()) {
                    extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
                    scope.launch(Dispatchers.Main) {
                        listener.onWakeAlone(isFa)
                    }
                    return@launch
                }
                val cmdText = if (wakeParsed.isWake && wakeParsed.commandText.isNotBlank()) {
                    wakeParsed.commandText
                } else {
                    transcript
                }
                extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
                scope.launch(Dispatchers.Main) {
                    listener.onCommandCaptured(cmdText, wavBytes, isFa, turnId, createdAtMs)
                }
            } else {
                val wakeParsed = parseWakeAndCommand(transcript)
                if (wakeParsed.isWake) {
                    extendActiveConversation(ACTIVE_CONV_WINDOW_MS)
                    if (wakeParsed.commandText.isBlank()) {
                        scope.launch(Dispatchers.Main) {
                            listener.onWakeAlone(isFa)
                        }
                    } else {
                        scope.launch(Dispatchers.Main) {
                            listener.onCommandCaptured(wakeParsed.commandText, wavBytes, isFa, turnId, createdAtMs)
                        }
                    }
                } else {
                    Log.i(TAG, "Standby audio ignored (no wake word in '$transcript')")
                    scope.launch(Dispatchers.Main) {
                        listener.onStandbyIgnored(transcript)
                    }
                    updateState(EngineState.STANDBY)
                }
            }
        }
    }

    private fun transcribeAudio(serverUrl: String, wavData: ByteArray): SttResult {
        return try {
            val cleanBase = serverUrl.trim().removeSuffix("/")
            val req = Request.Builder()
                .url("$cleanBase/api/stt")
                .post(wavData.toRequestBody("audio/wav".toMediaType()))
                .addHeader("Accept", "application/json")
                .build()
            JarvisHttpClient.sttClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val bodyStr = resp.body?.string() ?: "{}"
                    val obj = JSONObject(bodyStr)
                    val txt = obj.optString("text", obj.optString("transcript", "")).trim()
                    val err = obj.optString("error", "").trim().takeIf { it.isNotBlank() }
                    SttResult(text = txt, error = err)
                } else {
                    Log.w(TAG, "POST $cleanBase/api/stt returned HTTP ${resp.code}")
                    SttResult(text = "", error = "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "transcribeAudio error: ${e.message}")
            SttResult(text = "", error = e.message?.take(42) ?: e.javaClass.simpleName)
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.IO) {
            while (isRunning && isActive) {
                delay(5000)
                try {
                    val record = audioRecord
                    if (!isMuted && isRunning && !isSwitchingAudioSource.get()) {
                        val isRecording = record != null && record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        val isIdle = currentState == EngineState.STANDBY || currentState == EngineState.ACTIVE_CONVERSATION
                        val now = System.currentTimeMillis()
                        when (evaluateLivenessWatchdog(now, lastAudioFrameAtMs, stateEnteredAtMs, isIdle, isMuted, isRecording)) {
                            WatchdogAction.RECOVER_TO_STANDBY -> {
                                Log.w(TAG, "Watchdog: stuck in $currentState > ${WATCHDOG_STUCK_STATE_MS}ms -> recovering to STANDBY")
                                JarvisDiagnostics.log("WATCHDOG", "Recovered stuck state $currentState to STANDBY")
                                activeConversationUntil = 0L
                                isDirectTapToTalk = false
                                isUtteranceInProgress.set(false)
                                utteranceStream.reset()
                                vadStateMachine.reset()
                                updateState(EngineState.STANDBY)
                                if (!isRecording || (lastAudioFrameAtMs > 0L && now - lastAudioFrameAtMs > WATCHDOG_STALE_FRAME_MS)) {
                                    releaseAudioRecord()
                                    startAudioLoop()
                                }
                            }
                            WatchdogAction.REBUILD_AUDIO -> {
                                Log.w(TAG, "Watchdog: AudioRecord not recording or stale frame -> recycling and restarting")
                                JarvisDiagnostics.log("WATCHDOG", "Rebuilding AudioRecord (recording=$isRecording)")
                                lastAudioFrameAtMs = now
                                releaseAudioRecord()
                                startAudioLoop()
                            }
                            WatchdogAction.OK -> Unit
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Watchdog check error: ${e.message}")
                }
            }
        }
    }

    private fun attachHardwareEffects(audioSessionId: Int, useSpeakingAec: Boolean) {
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
                Log.i(TAG, "Lightweight NoiseSuppressor enabled on session $audioSessionId")
            }
        } catch (e: Exception) {
            Log.w(TAG, "NoiseSuppressor attach error: ${e.message}")
        }
        if (useSpeakingAec) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    acousticEchoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
                    Log.i(TAG, "AcousticEchoCanceler attached ONLY for SPEAKING barge-in (session=$audioSessionId)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "AcousticEchoCanceler attach error: ${e.message}")
            }
        } else {
            Log.i(TAG, "STANDBY/LISTENING AudioRecord active (AEC/AGC detached for full screen-off gain)")
        }
    }

    private fun detachSpeakingEchoCanceler() {
        try {
            acousticEchoCanceler?.apply {
                enabled = false
                release()
            }
        } catch (_: Exception) {}
        acousticEchoCanceler = null
    }

    private fun releaseAudioRecord() {
        detachSpeakingEchoCanceler()
        try {
            noiseSuppressor?.release()
            noiseSuppressor = null
        } catch (_: Exception) {}
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }

    private fun getServerUrl(): String {
        return liveServerUrlOverride?.takeIf { it.isNotBlank() } ?: ServerConfig.getServerUrl(context)
    }

    private fun pcmToWav(pcmData: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * 1 * 16 / 8 // 32000
        val blockAlign: Short = 2
        val bitsPerSample: Short = 16
        val channels: Short = 1

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels)
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(bitsPerSample)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmData.size)

        val out = ByteArray(44 + pcmData.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcmData, 0, out, 44, pcmData.size)
        return out
    }

    private fun shortsToBytes(shorts: ShortArray, count: Int): ByteArray {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = shorts[i].toInt()
            bytes[i * 2] = (s and 0x00FF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0x00FF).toByte()
        }
        return bytes
    }
}
