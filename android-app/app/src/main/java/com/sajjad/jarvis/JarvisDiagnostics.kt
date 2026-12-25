package com.sajjad.jarvis

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Zero-bloat, zero-cloud in-memory diagnostic ring buffer (v8.6.0).
 * Captures exact real-device truth for [MIC], [WAKE], [SEND], and [TIME]
 * with automatic API-key redaction (AIza..., sk-..., gsk_...).
 */
object JarvisDiagnostics {
    const val MAX_ENTRIES = 200

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val SECRET_PATTERNS = listOf(
        Regex("""AIza[0-9A-Za-z\-_]{12,}"""),
        Regex("""sk-[0-9A-Za-z\-_]{12,}"""),
        Regex("""gsk_[0-9A-Za-z\-_]{12,}"""),
        Regex("""Bearer\s+[0-9A-Za-z\.\-_]{12,}""", RegexOption.IGNORE_CASE)
    )

    fun redactSecrets(raw: String): String {
        var out = raw
        for (re in SECRET_PATTERNS) {
            out = out.replace(re) { m ->
                val v = m.value
                if (v.startsWith("Bearer ", ignoreCase = true)) "Bearer [REDACTED]"
                else v.take(4) + "[REDACTED]"
            }
        }
        return out
    }

    fun log(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val clean = redactSecrets(message.replace("\n", " ").trim())
        val line = "[$ts] [$tag] $clean"
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
        }
    }

    fun logMic(
        engine: String,
        src: Int,
        state: String,
        rms: Double,
        floor: Double,
        thr: Double,
        screenOn: Boolean,
        locked: Boolean,
        zeroPcm: Boolean
    ) {
        val msg = String.format(
            Locale.US,
            "engine=%s src=%d state=%s rms=%.1f floor=%.1f thr=%.1f screenOn=%b locked=%b zeroPcm=%b",
            engine, src, state, rms, floor, thr, screenOn, locked, zeroPcm
        )
        log("MIC", msg)
    }

    fun logWake(heard: String, matched: Boolean, latencyMs: Long, err: String = "") {
        log("WAKE", "heard=\"${heard.take(48)}\" matched=$matched latencyMs=$latencyMs err=${err.take(48)}")
    }

    fun logSend(
        cmd: String,
        inputBounds: String,
        textLen: Int,
        nodeInfo: String,
        iconInfo: String,
        gestureInfo: String,
        ime: String,
        verified: Boolean
    ) {
        log(
            "SEND",
            "cmd=\"${cmd.take(32)}\" input=$inputBounds textLen=$textLen node=$nodeInfo icon=$iconInfo gesture=$gestureInfo ime=$ime verified=$verified"
        )
    }

    fun logTiming(wakeToSttMs: Long, sttToActionMs: Long, totalMs: Long) {
        log("TIME", "wake->stt=${wakeToSttMs}ms stt->action=${sttToActionMs}ms total=${totalMs}ms")
    }

    fun dump(): String {
        synchronized(lock) {
            if (buffer.isEmpty()) return "OpenJarvis Diagnostics (empty)"
            return buildString {
                append("OpenJarvis Diagnostics (${buffer.size}/$MAX_ENTRIES entries)\n")
                for (entry in buffer) {
                    append(entry).append('\n')
                }
            }.trimEnd()
        }
    }

    fun size(): Int = synchronized(lock) { buffer.size }

    fun clear() {
        synchronized(lock) { buffer.clear() }
    }
}
