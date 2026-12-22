package com.sajjad.jarvis

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure-Local Long-Term Memory Store (v5.1.0).
 *
 * Zero cloud leakage: persists memories locally as JSON in SharedPreferences,
 * always redacts secrets via SafetyGate.redactSensitiveData before storing, and
 * supports EN/FA commands:
 * - "remember that ..." / "یادت باشه ..."
 * - "what do you remember about ..." / "چی یادت هست ..."
 * - "forget ..." / "فراموش کن ..."
 */
object JarvisMemoryStore {

    private const val PREFS_NAME = "jarvis_local_memory_v51"
    private const val KEY_ITEMS = "memory_items_json"
    const val MAX_ITEMS = 50
    const val MAX_CONTEXT_CHARS = 700

    enum class MemoryActionKind {
        REMEMBER,
        RECALL,
        FORGET
    }

    data class MemoryCommand(
        val kind: MemoryActionKind,
        val payload: String
    )

    data class MemoryEntry(
        val id: Long,
        val text: String,
        val createdAtMs: Long
    )

    private val REMEMBER_EN = Regex("""(?i)^(?:please\s+)?remember\s+(?:that\s+)?(.+)$""")
    private val REMEMBER_FA = Regex("""^(?:لطفاً\s+)?(?:یادت\s+باشه|به\s+خاطر\s+بسپار)\s+(?:که\s+)?(.+)$""")
    private val RECALL_EN = Regex("""(?i)^(?:what\s+do\s+you\s+remember(?:\s+about)?|recall)\s*(.*)$""")
    private val RECALL_FA = Regex("""^(?:چی\s+یادت\s+هست(?:\s+درباره)?|چی\s+میدونی\s+درباره)\s*(.*)$""")
    private val FORGET_EN = Regex("""(?i)^(?:please\s+)?forget\s+(?:about\s+|that\s+)?(.+)$""")
    private val FORGET_FA = Regex("""^(?:لطفاً\s+)?(?:فراموش\s+کن|از\s+حافظه\s+پاک\s+کن)\s+(.+)$""")

    private val inMemoryCache = mutableListOf<MemoryEntry>()

    /** Pure-JVM EN/FA memory command parser. */
    fun parseMemoryCommand(raw: String): MemoryCommand? {
        val norm = raw
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
        if (norm.isBlank()) return null

        REMEMBER_EN.find(norm)?.let { return MemoryCommand(MemoryActionKind.REMEMBER, it.groupValues[1].trim()) }
        REMEMBER_FA.find(norm)?.let { return MemoryCommand(MemoryActionKind.REMEMBER, it.groupValues[1].trim()) }
        FORGET_EN.find(norm)?.let { return MemoryCommand(MemoryActionKind.FORGET, it.groupValues[1].trim()) }
        FORGET_FA.find(norm)?.let { return MemoryCommand(MemoryActionKind.FORGET, it.groupValues[1].trim()) }
        RECALL_EN.find(norm)?.let { return MemoryCommand(MemoryActionKind.RECALL, it.groupValues[1].trim().trimEnd('?')) }
        RECALL_FA.find(norm)?.let { return MemoryCommand(MemoryActionKind.RECALL, it.groupValues[1].trim().trimEnd('؟', '?')) }
        return null
    }

    @Synchronized
    fun remember(rawText: String, context: Context? = null, nowMs: Long = System.currentTimeMillis()): MemoryEntry {
        val redacted = SafetyGate.redactSensitiveData(rawText.trim()).take(220)
        val entry = MemoryEntry(id = nowMs, text = redacted, createdAtMs = nowMs)
        if (inMemoryCache.size >= MAX_ITEMS) {
            inMemoryCache.removeAt(0)
        }
        inMemoryCache.add(entry)
        context?.let { persist(it) }
        return entry
    }

    @Synchronized
    fun recall(query: String, context: Context? = null): List<MemoryEntry> {
        context?.let { loadIfNeeded(it) }
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return inMemoryCache.takeLast(5).reversed()
        return inMemoryCache
            .filter { it.text.lowercase(Locale.ROOT).contains(q) }
            .reversed()
    }

    @Synchronized
    fun forget(query: String, context: Context? = null): Int {
        context?.let { loadIfNeeded(it) }
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return 0
        val before = inMemoryCache.size
        inMemoryCache.removeAll { it.text.lowercase(Locale.ROOT).contains(q) }
        val removed = before - inMemoryCache.size
        if (removed > 0 && context != null) persist(context)
        return removed
    }

    @Synchronized
    fun buildCompactMemoryContext(maxChars: Int = MAX_CONTEXT_CHARS): String {
        if (inMemoryCache.isEmpty()) return ""
        val sb = StringBuilder("User Local Notes:\n")
        for (item in inMemoryCache.takeLast(8)) {
            val line = "- ${item.text}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trim()
    }

    @Synchronized
    fun clearForTests() {
        inMemoryCache.clear()
    }

    private fun loadIfNeeded(context: Context) {
        if (inMemoryCache.isNotEmpty()) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val jsonStr = prefs.getString(KEY_ITEMS, null) ?: return
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                inMemoryCache.add(
                    MemoryEntry(
                        id = obj.optLong("id", 0L),
                        text = obj.optString("text", ""),
                        createdAtMs = obj.optLong("createdAtMs", 0L)
                    )
                )
            }
        } catch (_: Throwable) {}
    }

    private fun persist(context: Context) {
        try {
            val arr = JSONArray()
            for (item in inMemoryCache) {
                arr.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("text", item.text)
                        .put("createdAtMs", item.createdAtMs)
                )
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ITEMS, arr.toString())
                .apply()
        } catch (_: Throwable) {}
    }
}
