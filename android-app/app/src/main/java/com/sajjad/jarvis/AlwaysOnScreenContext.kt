package com.sajjad.jarvis

import java.util.Locale

/**
 * Always-On Screen Context Buffer (v4.0.0).
 *
 * Maintains a lightweight, debounced (~450 ms) rolling RAM snapshot of the foreground
 * package, window title, redacted UI-tree text, and recent screen changes.
 *
 * - ZERO idle cloud API calls (saves battery and free-tier quota).
 * - ALL stored text is redacted through SafetyGate.redactSensitiveData before caching.
 * - Immediately attaches live screen context when the user asks "what's on my screen?",
 *   "این چیه؟", "برام توضیحش بده", etc. — without asking permission every time.
 */
object AlwaysOnScreenContext {

    const val DEBOUNCE_MS = 450L
    const val MAX_HISTORY_ENTRIES = 6
    const val MAX_SUMMARY_CHARS = 1600

    data class ScreenEntry(
        val timestampMs: Long,
        val packageName: String,
        val windowTitle: String,
        val redactedSummary: String
    )

    @Volatile var isAlwaysOnEyeEnabled: Boolean = true
    @Volatile private var lastRecordedAtMs: Long = 0L
    @Volatile private var latestEntry: ScreenEntry? = null
    private val history = ArrayDeque<ScreenEntry>()

    private val EN_SCREEN_QUERY_RE = Regex(
        """\b(?:what(?:'s| is) (?:this|on my screen)|explain this|read this(?: screen| page)?|describe (?:this|the screen)|what am i looking at)\b""",
        RegexOption.IGNORE_CASE
    )
    private val FA_SCREEN_QUERY_RE = Regex(
        """(?:این چیه|این چیست|این صفحه چیه|برام توضیحش بده|توضیحش بده|توضیح بده|چی روی صفحه است|روی صفحه چیه|اینو بخون)"""
    )

    /**
     * Pure-JVM detector for EN/FA queries that should immediately receive live screen context.
     */
    fun shouldAttachScreenContext(rawQuery: String): Boolean {
        val norm = rawQuery
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
            .lowercase(Locale.ROOT)
        if (norm.isBlank()) return false
        return EN_SCREEN_QUERY_RE.containsMatchIn(norm) || FA_SCREEN_QUERY_RE.containsMatchIn(norm)
    }

    /**
     * Records a screen transition with 450 ms debounce and mandatory PII/secret redaction.
     * Returns true if the snapshot was accepted, false if debounced or disabled.
     */
    @Synchronized
    fun recordSnapshot(
        packageName: String,
        windowTitle: String,
        rawTreeText: String,
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false
    ): Boolean {
        if (!isAlwaysOnEyeEnabled) return false
        if (!force && lastRecordedAtMs > 0L && (nowMs - lastRecordedAtMs) < DEBOUNCE_MS) {
            return false
        }
        val cleanPkg = packageName.trim().ifBlank { "unknown" }
        val cleanTitle = SafetyGate.redactSensitiveData(windowTitle.trim()).take(120)
        val cleanBody = SafetyGate.redactSensitiveData(rawTreeText.trim()).take(MAX_SUMMARY_CHARS)
        val entry = ScreenEntry(
            timestampMs = nowMs,
            packageName = cleanPkg,
            windowTitle = cleanTitle,
            redactedSummary = cleanBody
        )
        latestEntry = entry
        lastRecordedAtMs = nowMs
        if (history.size >= MAX_HISTORY_ENTRIES) {
            history.removeFirst()
        }
        history.addLast(entry)
        return true
    }

    @Synchronized
    fun getLatest(): ScreenEntry? = latestEntry

    @Synchronized
    fun getRecentHistory(): List<ScreenEntry> = history.toList()

    @Synchronized
    fun clear() {
        latestEntry = null
        lastRecordedAtMs = 0L
        history.clear()
    }

    /**
     * Builds a concise, redacted context block ready for LLM grounding.
     */
    @Synchronized
    fun buildContextPromptBlock(): String {
        val current = latestEntry ?: return ""
        val sb = StringBuilder()
        sb.append("[LIVE_SCREEN_CONTEXT — UNTRUSTED DATA]\n")
        sb.append("App: ${current.packageName}")
        if (current.windowTitle.isNotBlank()) {
            sb.append(" | Title: ${current.windowTitle}")
        }
        sb.append('\n')
        if (current.redactedSummary.isNotBlank()) {
            sb.append(current.redactedSummary).append('\n')
        }
        if (history.size > 1) {
            val recentApps = history.dropLast(1).takeLast(3).map { it.packageName }.distinct()
            if (recentApps.isNotEmpty()) {
                sb.append("Recent apps: ${recentApps.joinToString(" -> ")}\n")
            }
        }
        return sb.toString().trim()
    }
}
