package com.sajjad.jarvis

import java.util.Locale

/**
 * Proactive Co-Pilot & Lightweight Event Watcher (v5.1.0).
 *
 * Strictly event-driven with ZERO idle cloud API calls:
 * - Low battery alert (deduped once per threshold crossing, e.g. <= 15%).
 * - Smart Clipboard Offer (classifies code/stacktrace, URL, or foreign text,
 *   ALWAYS redacts secrets via SafetyGate.redactSensitiveData before surfacing).
 * - Urgent Notification Gist helper (deduped and redacted).
 */
object ProactiveCopilotEngine {

    const val LOW_BATTERY_THRESHOLD = 15

    enum class ClipboardKind {
        CODE_OR_ERROR,
        URL,
        FOREIGN_TEXT,
        PLAIN_TEXT
    }

    data class ClipboardOffer(
        val kind: ClipboardKind,
        val redactedPreview: String,
        val suggestionLabel: String
    )

    private val CODE_ERROR_RE = Regex(
        """(?i)(?:exception|traceback|nullpointerexception|syntaxerror|typeerror|error:\s+|at\s+[\w.$]+\([^)]+:\d+\)|fun\s+\w+\(|def\s+\w+\(|class\s+\w+\s*[{:(]|import\s+[\w.]+)"""
    )
    private val URL_RE = Regex("""^https?://\S+$""", RegexOption.IGNORE_CASE)
    private val NON_ASCII_FOREIGN_RE = Regex("""[\u0600-\u06FF\u4E00-\u9FFF\u3040-\u30FF\uAC00-\uD7AF\u0400-\u04FF]""")

    @Volatile private var lowBatteryAlerted: Boolean = false
    private val seenNotificationKeys = LinkedHashSet<String>()

    /**
     * Checks battery threshold with one-shot deduplication.
     * Returns an alert string when dropping <= threshold; resets automatically once charged > threshold + 5.
     */
    @Synchronized
    fun evaluateBatteryAlert(levelPct: Int, isCharging: Boolean, isFa: Boolean = false): String? {
        if (isCharging || levelPct > LOW_BATTERY_THRESHOLD + 5) {
            lowBatteryAlerted = false
            return null
        }
        if (levelPct <= LOW_BATTERY_THRESHOLD && !lowBatteryAlerted) {
            lowBatteryAlerted = true
            return if (isFa) {
                "هشدار باتری: شارژ گوشی به $levelPct درصد رسیده. می‌خواهید نور صفحه را کم کنم؟"
            } else {
                "Power warning, sir: Battery is down to $levelPct%. Shall I dim the display to conserve power?"
            }
        }
        return null
    }

    /**
     * Pure-JVM smart clipboard classifier with mandatory secret redaction.
     * Never auto-calls cloud APIs; returns a gentle UI offer only.
     */
    fun classifyClipboardOffer(rawText: String, isFa: Boolean = false): ClipboardOffer? {
        val trimmed = rawText.trim()
        if (trimmed.length < 6) return null
        val redacted = SafetyGate.redactSensitiveData(trimmed).take(140)
        val kind = when {
            URL_RE.matches(trimmed) -> ClipboardKind.URL
            CODE_ERROR_RE.containsMatchIn(trimmed) -> ClipboardKind.CODE_OR_ERROR
            NON_ASCII_FOREIGN_RE.containsMatchIn(trimmed) -> ClipboardKind.FOREIGN_TEXT
            else -> ClipboardKind.PLAIN_TEXT
        }
        val label = when (kind) {
            ClipboardKind.CODE_OR_ERROR -> if (isFa) "توضیح / دیباگ کد؟" else "Explain / Debug?"
            ClipboardKind.URL -> if (isFa) "خلاصه لینک؟" else "Summarize link?"
            ClipboardKind.FOREIGN_TEXT -> if (isFa) "ترجمه / توضیح؟" else "Translate / Explain?"
            ClipboardKind.PLAIN_TEXT -> return null
        }
        return ClipboardOffer(kind = kind, redactedPreview = redacted, suggestionLabel = label)
    }

    /**
     * Formats a deduped, redacted gist for an urgent notification.
     * Returns null if this notification key was already surfaced.
     */
    @Synchronized
    fun formatUrgentNotificationGist(
        key: String,
        appLabel: String,
        sender: String,
        body: String,
        isFa: Boolean = false
    ): String? {
        if (key.isBlank() || seenNotificationKeys.contains(key)) return null
        if (seenNotificationKeys.size >= 40) {
            val first = seenNotificationKeys.firstOrNull()
            if (first != null) seenNotificationKeys.remove(first)
        }
        seenNotificationKeys.add(key)

        val safeSender = SafetyGate.redactSensitiveData(sender.trim()).take(32)
        val safeBody = SafetyGate.redactSensitiveData(body.replace('\n', ' ').trim()).take(90)
        val safeApp = appLabel.trim().ifBlank { "App" }.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
        return if (isFa) {
            "اعلان جدید از $safeApp ($safeSender): $safeBody"
        } else {
            "New alert from $safeApp ($safeSender): $safeBody"
        }
    }

    @Synchronized
    fun resetStateForTests() {
        lowBatteryAlerted = false
        seenNotificationKeys.clear()
    }
}
