package com.sajjad.jarvis

import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Multi-Key Pool, Fastest-Key Routing & Hedged Racing (v5.2.0).
 *
 * - Supports multiple API keys per provider (google_ai, openrouter, groq, custom).
 * - Tracks rolling latency (avgLatencyMs), success/failure counts, and automatic
 *   cooldown timers on HTTP 429 / 5xx / timeout.
 * - Optional hedged racing (default 1200 ms) fires a healthy backup key only if
 *   the primary stalls, returning the winner and cancelling the loser cleanly.
 */
object ApiKeyPool {

    private const val PREFS_NAME = "jarvis_api_key_pool_v52"
    private const val KEY_ENTRIES = "pool_entries_json"
    const val DEFAULT_COOLDOWN_MS = 45_000L
    const val DEFAULT_HEDGE_DELAY_MS = 1_200L

    data class KeyEntry(
        val id: String,
        val provider: String,
        val label: String,
        val apiKey: String,
        val baseUrl: String = "",
        val avgLatencyMs: Long = 800L,
        val successCount: Int = 0,
        val failureCount: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val lastErrorCode: Int = 0,
        val lastErrorMsg: String = "",
        val lastModel: String = "",
        val lastTestedAtMs: Long = 0L
    ) {
        fun isHealthy(nowMs: Long = System.currentTimeMillis()): Boolean =
            apiKey.isNotBlank() && nowMs >= cooldownUntilMs && lastErrorCode != 401 && lastErrorCode != 403

        fun statusBadge(nowMs: Long = System.currentTimeMillis()): String = when {
            lastErrorCode == 401 || lastErrorCode == 403 -> "ERROR $lastErrorCode"
            lastErrorCode == 404 -> "MODEL 404"
            nowMs < cooldownUntilMs -> if (lastErrorCode == 429) "COOLDOWN 429" else "COOLDOWN"
            isHealthy(nowMs) -> "READY"
            else -> "ERROR"
        }
    }

    private val pool = mutableListOf<KeyEntry>()

    @Synchronized
    fun addKey(
        provider: String,
        label: String,
        apiKey: String,
        baseUrl: String = "",
        context: Context? = null,
        id: String = UUID.randomUUID().toString()
    ): KeyEntry {
        val cleanKey = apiKey.trim()
        val cleanProvider = DirectLlmClient.resolveProvider(provider, cleanKey)
        val entry = KeyEntry(
            id = id,
            provider = cleanProvider,
            label = label.trim().ifBlank { "$cleanProvider key" },
            apiKey = cleanKey,
            baseUrl = baseUrl.trim()
        )
        pool.removeAll { it.id == id }
        pool.add(entry)
        context?.let { persist(it) }
        return entry
    }

    @Synchronized
    fun removeKey(id: String, context: Context? = null): Boolean {
        val removed = pool.removeAll { it.id == id }
        if (removed && context != null) persist(context)
        return removed
    }

    @Synchronized
    fun listKeys(context: Context? = null): List<KeyEntry> {
        context?.let { loadIfNeeded(it) }
        return pool.toList()
    }

    @Synchronized
    fun recordSuccess(id: String, latencyMs: Long, context: Context? = null) {
        val idx = pool.indexOfFirst { it.id == id }
        if (idx < 0) return
        val cur = pool[idx]
        val safeLatency = latencyMs.coerceAtLeast(1L)
        val nextAvg = if (cur.successCount == 0) safeLatency else ((cur.avgLatencyMs * 3L) + safeLatency) / 4L
        pool[idx] = cur.copy(
            avgLatencyMs = nextAvg,
            successCount = cur.successCount + 1,
            cooldownUntilMs = 0L
        )
        context?.let { persist(it) }
    }

    @Synchronized
    fun recordFailure(
        id: String,
        httpCode: Int,
        nowMs: Long = System.currentTimeMillis(),
        cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        context: Context? = null
    ) {
        val idx = pool.indexOfFirst { it.id == id }
        if (idx < 0) return
        val cur = pool[idx]
        val shouldCooldown = httpCode == 429 || httpCode >= 500 || httpCode == 0
        pool[idx] = cur.copy(
            failureCount = cur.failureCount + 1,
            cooldownUntilMs = if (shouldCooldown) nowMs + cooldownMs.coerceAtLeast(1_000L) else cur.cooldownUntilMs,
            lastErrorCode = httpCode,
            lastTestedAtMs = nowMs
        )
        context?.let { persist(it) }
    }


    @Synchronized
    fun recordProbeResult(
        id: String,
        ok: Boolean,
        httpCode: Int,
        model: String,
        latencyMs: Long,
        errorMsg: String,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ) {
        val idx = pool.indexOfFirst { it.id == id }
        if (idx < 0) return
        val cur = pool[idx]
        pool[idx] = if (ok) {
            cur.copy(
                avgLatencyMs = latencyMs.coerceAtLeast(1L),
                successCount = cur.successCount + 1,
                cooldownUntilMs = 0L,
                lastErrorCode = 0,
                lastErrorMsg = "",
                lastModel = model,
                lastTestedAtMs = nowMs
            )
        } else {
            val shouldCooldown = httpCode == 429 || httpCode >= 500 || httpCode == 0
            cur.copy(
                failureCount = cur.failureCount + 1,
                cooldownUntilMs = if (shouldCooldown) nowMs + DEFAULT_COOLDOWN_MS else cur.cooldownUntilMs,
                lastErrorCode = httpCode,
                lastErrorMsg = errorMsg.take(140),
                lastModel = model,
                lastTestedAtMs = nowMs
            )
        }
        context?.let { persist(it) }
    }

    @Synchronized
    fun hasHealthyKey(context: Context? = null, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (context != null) loadIfNeeded(context)
        return pool.any { it.isHealthy(nowMs) }
    }

    /** Returns healthy keys ranked fastest-first (lowest avgLatencyMs). */
    @Synchronized
    fun getRankedHealthyKeys(
        providerFilter: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<KeyEntry> {
        val filter = providerFilter?.trim()?.lowercase(Locale.ROOT)
        return pool
            .filter { entry ->
                entry.isHealthy(nowMs) && (filter.isNullOrBlank() || entry.provider == filter)
            }
            .sortedWith(compareBy<KeyEntry> { it.avgLatencyMs }.thenBy { it.failureCount })
    }

    /**
     * Hedged Race executor: launches [primary], and only if it hasn't finished after
     * [hedgeDelayMs], launches [backup]. Returns the first winner and cancels the loser.
     */
    suspend fun <T> raceWithHedge(
        primary: KeyEntry,
        backup: KeyEntry?,
        hedgeDelayMs: Long = DEFAULT_HEDGE_DELAY_MS,
        block: suspend (KeyEntry) -> T
    ): Pair<KeyEntry, T> = coroutineScope {
        if (backup == null || backup.id == primary.id) {
            return@coroutineScope primary to block(primary)
        }
        val winner = CompletableDeferred<Pair<KeyEntry, T>>()
        val primaryJob = launch {
            try {
                winner.complete(primary to block(primary))
            } catch (t: Throwable) {
                winner.completeExceptionally(t)
            }
        }
        val backupJob = launch {
            delay(hedgeDelayMs.coerceAtLeast(10L))
            if (!winner.isCompleted) {
                try {
                    winner.complete(backup to block(backup))
                } catch (_: Throwable) {}
            }
        }
        val result = winner.await()
        primaryJob.cancel()
        backupJob.cancel()
        coroutineContext.cancelChildren()
        result
    }

    @Synchronized
    fun clearForTests() {
        pool.clear()
    }

    private fun loadIfNeeded(context: Context) {
        if (pool.isNotEmpty()) return
        try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ENTRIES, null) ?: return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pool.add(
                    KeyEntry(
                        id = o.optString("id"),
                        provider = o.optString("provider", "google_ai"),
                        label = o.optString("label", "Key"),
                        apiKey = o.optString("apiKey", ""),
                        baseUrl = o.optString("baseUrl", ""),
                        avgLatencyMs = o.optLong("avgLatencyMs", 800L),
                        successCount = o.optInt("successCount", 0),
                        failureCount = o.optInt("failureCount", 0),
                        cooldownUntilMs = o.optLong("cooldownUntilMs", 0L),
                        lastErrorCode = o.optInt("lastErrorCode", 0),
                        lastErrorMsg = o.optString("lastErrorMsg", ""),
                        lastModel = o.optString("lastModel", ""),
                        lastTestedAtMs = o.optLong("lastTestedAtMs", 0L)
                    )
                )
            }
        } catch (_: Throwable) {}
    }

    private fun persist(context: Context) {
        try {
            val arr = JSONArray()
            for (e in pool) {
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("provider", e.provider)
                        .put("label", e.label)
                        .put("apiKey", e.apiKey)
                        .put("baseUrl", e.baseUrl)
                        .put("avgLatencyMs", e.avgLatencyMs)
                        .put("successCount", e.successCount)
                        .put("failureCount", e.failureCount)
                        .put("cooldownUntilMs", e.cooldownUntilMs)
                        .put("lastErrorCode", e.lastErrorCode)
                        .put("lastErrorMsg", e.lastErrorMsg)
                        .put("lastModel", e.lastModel)
                        .put("lastTestedAtMs", e.lastTestedAtMs)
                )
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENTRIES, arr.toString())
                .apply()
        } catch (_: Throwable) {}
    }
}
