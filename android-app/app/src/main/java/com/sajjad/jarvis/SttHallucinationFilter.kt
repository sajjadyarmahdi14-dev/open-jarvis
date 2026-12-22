package com.sajjad.jarvis

import java.util.Locale

/**
 * Compact EN/FA Speech-to-Text Silence Hallucination Filter (v3.1.0).
 *
 * Drops classic Whisper/ASR silence artifacts before they reach LocalCommandRouter
 * or DirectLlmClient, while leaving legitimate user commands untouched.
 */
object SttHallucinationFilter {

    private val EXACT_HALLUCINATIONS = setOf(
        // English silence artifacts
        "thank you",
        "thanks for watching",
        "thank you for watching",
        "subscribe",
        "subscribe to my channel",
        "please subscribe",
        "like and subscribe",
        "bye",
        "bye bye",
        "goodbye",
        "you",
        "the end",
        "amara.org",
        "www.mooji.org",
        "subtitles by the amara.org community",
        "music",
        // Persian silence artifacts
        "ممنون از تماشا",
        "ممنون از تماشای شما",
        "از تماشای شما متشکرم",
        "سپاس از تماشا",
        "لایک و سابسکرایب",
        "سابسکرایب کنید",
        "لطفا سابسکرایب کنید",
        "خداحافظ",
        "پایان",
        "زیرنویس"
    )

    private val REPEAT_NOISE_RE = Regex(
        """^(?:thank you|thanks|bye|you|ok|okay|the end|ممنون|خداحافظ|[.\s,!،؟…-]+)+$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns true when the transcript matches a known silence hallucination artifact.
     */
    fun shouldDropTranscript(raw: String): Boolean {
        val cleaned = raw
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
            .lowercase(Locale.ROOT)
        if (cleaned.isBlank()) return true
        val stripped = cleaned.trimEnd('.', '!', '?', '،', '؟', '…', ' ')
        if (stripped.isBlank()) return true
        if (stripped in EXACT_HALLUCINATIONS) return true
        if (REPEAT_NOISE_RE.matches(cleaned)) return true
        return false
    }

    /**
     * Returns the trimmed transcript or empty string if dropped as a hallucination.
     */
    fun filter(raw: String): String {
        return if (shouldDropTranscript(raw)) "" else raw.trim()
    }
}
