package com.sajjad.jarvis

/**
 * Witty British Butler Persona & Spoken-Response Formatter (v5.0.0 Final).
 *
 * - English (`en-GB-RyanNeural`): Crisp, calm, subtly witty British-butler tone.
 * - Persian (`fa-IR-FaridNeural`): Warm, sharp, respectful natural Persian tone.
 * - Keeps quick-command acknowledgments concise (1–2 spoken sentences max).
 */
object JarvisPersona {

    const val MAX_QUICK_SENTENCES = 2

    fun personaPromptDirective(): String = buildString {
        append("Persona: Crisp, calm, subtly witty British butler in English (en-GB); warm, sharp, and respectful in Persian (fa-IR).\n")
        append("For quick commands and screen checks, reply in 1-2 short natural spoken sentences without filler or lists.\n")
        append("Acknowledge completed actions cleanly and never sound robotic or overly verbose.")
    }

    fun formatMacroAck(actionLabel: String, isFa: Boolean): String {
        val label = actionLabel.trim().ifBlank { if (isFa) "درخواست" else "that" }
        return if (isFa) {
            "انجام شد قربان — $label آماده است."
        } else {
            "All sorted, sir — $label is done."
        }
    }

    fun formatSafetyConfirmation(actionSummary: String, isFa: Boolean): String {
        val summary = actionSummary.trim().ifBlank { if (isFa) "این اقدام" else "this action" }
        return if (isFa) {
            "قبل از $summary نیاز به تایید شما دارم قربان. ادامه بدهم؟"
        } else {
            "Before I proceed with $summary, I shall need your confirmation, sir. Shall I go ahead?"
        }
    }

    fun formatScreenExplanationLead(isFa: Boolean): String =
        if (isFa) "روی صفحه شما:" else "On your screen, sir:"

    /**
     * Trims verbose text down to at most [maxSentences] concise sentences for quick voice playback.
     */
    fun trimForQuickSpeech(raw: String, maxSentences: Int = MAX_QUICK_SENTENCES): String {
        val clean = raw.replace(Regex("""\s+"""), " ").trim()
        if (clean.isBlank()) return ""
        val parts = clean.split(Regex("""(?<=[.!?؟])\s+""")).filter { it.isNotBlank() }
        if (parts.size <= maxSentences) return clean
        return parts.take(maxSentences).joinToString(" ").trim()
    }
}
