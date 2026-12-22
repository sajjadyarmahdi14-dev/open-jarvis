package com.sajjad.jarvis

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Android PCM Chime Synthesizer (v5.0.0 Phase 1).
 *
 * Zero external MP3 assets, zero APK bloat, respects mute toggle, and degrades
 * to a safe no-op in headless JVM unit tests.
 */
object JarvisSfxEngine {

    const val SAMPLE_RATE_HZ = 22_050

    enum class SfxType {
        WAKE,
        ACTION_DONE,
        STEP_TICK,
        ERROR
    }

    @Volatile var isMuted: Boolean = false

    /** Pure-JVM 16-bit PCM tone synthesizer for clean unit testing and AudioTrack playback. */
    fun synthesizeSamples(type: SfxType, sampleRate: Int = SAMPLE_RATE_HZ): ShortArray {
        return when (type) {
            SfxType.WAKE -> concat(
                tone(freqHz = 587.33, durationMs = 55, volume = 0.24f, sampleRate = sampleRate),
                silence(durationMs = 20, sampleRate = sampleRate),
                tone(freqHz = 880.0, durationMs = 85, volume = 0.28f, sampleRate = sampleRate)
            )
            SfxType.ACTION_DONE -> concat(
                tone(freqHz = 783.99, durationMs = 60, volume = 0.24f, sampleRate = sampleRate),
                silence(durationMs = 15, sampleRate = sampleRate),
                tone(freqHz = 1174.66, durationMs = 140, volume = 0.30f, sampleRate = sampleRate)
            )
            SfxType.STEP_TICK -> tone(
                freqHz = 1046.5,
                durationMs = 22,
                volume = 0.12f,
                sampleRate = sampleRate
            )
            SfxType.ERROR -> concat(
                tone(freqHz = 290.0, durationMs = 70, volume = 0.22f, sampleRate = sampleRate),
                silence(durationMs = 35, sampleRate = sampleRate),
                tone(freqHz = 220.0, durationMs = 100, volume = 0.22f, sampleRate = sampleRate)
            )
        }
    }

    fun playWakeChime() = playAsync(SfxType.WAKE)
    fun playActionDoneChime() = playAsync(SfxType.ACTION_DONE)
    fun playStepTick() = playAsync(SfxType.STEP_TICK)
    fun playErrorTone() = playAsync(SfxType.ERROR)

    private fun playAsync(type: SfxType) {
        if (isMuted) return
        val samples = synthesizeSamples(type)
        if (samples.isEmpty()) return
        thread(start = true, isDaemon = true, name = "jarvis-sfx-${type.name.lowercase()}") {
            try {
                val byteSize = samples.size * 2
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(byteSize)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(samples, 0, samples.size)
                track.play()
                val sleepMs = ((samples.size * 1000L) / SAMPLE_RATE_HZ) + 40L
                Thread.sleep(sleepMs)
                track.release()
            } catch (_: Throwable) {
                // Safe no-op in headless JVM tests or when audio output is unavailable.
            }
        }
    }

    private fun tone(freqHz: Double, durationMs: Int, volume: Float, sampleRate: Int): ShortArray {
        val count = ((sampleRate * durationMs) / 1000.0).roundToInt().coerceAtLeast(1)
        val out = ShortArray(count)
        val attackCount = (count * 0.12).roundToInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate.toDouble()
            val attack = if (i < attackCount) i.toDouble() / attackCount else 1.0
            val decay = exp(-3.8 * (i.toDouble() / count.toDouble()))
            val env = attack * decay * volume
            val sample = sin(2.0 * PI * freqHz * t) * env * Short.MAX_VALUE
            out[i] = sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun silence(durationMs: Int, sampleRate: Int): ShortArray {
        val count = ((sampleRate * durationMs) / 1000.0).roundToInt().coerceAtLeast(0)
        return ShortArray(count)
    }

    private fun concat(vararg chunks: ShortArray): ShortArray {
        var total = 0
        for (c in chunks) total += c.size
        val out = ShortArray(total)
        var offset = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, offset, c.size)
            offset += c.size
        }
        return out
    }
}
