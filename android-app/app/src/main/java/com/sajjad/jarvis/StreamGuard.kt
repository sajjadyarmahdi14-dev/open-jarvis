package com.sajjad.jarvis

import java.util.concurrent.ConcurrentHashMap

/**
 * Freefall-inspired idempotent guard for streamed or retried LLM actions.
 *
 * Tracks `(sessionId, chunkOffset, actionFingerprint)` within a configurable TTL
 * so duplicate deltas, reconnects, or retry streams never double-tap, double-send
 * messages, or double-dismiss apps. Also detects diverged retry streams.
 */
class StreamGuard(
    private val dedupTtlMs: Long = DEFAULT_DEDUP_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_DEDUP_TTL_MS = 15_000L
        val shared: StreamGuard by lazy { StreamGuard() }
    }

    enum class DecisionStatus {
        ALLOW,
        DUPLICATE_SUPPRESSED,
        DIVERGED_RETRY
    }

    data class GuardDecision(
        val status: DecisionStatus,
        val allowed: Boolean,
        val reason: String
    )

    private data class SessionRecord(
        var lastOffset: Int,
        val executedFingerprints: MutableMap<String, Long> = ConcurrentHashMap(),
        val offsetFingerprints: MutableMap<Int, String> = ConcurrentHashMap()
    )

    private val sessions = ConcurrentHashMap<String, SessionRecord>()

    /**
     * Evaluates whether an incoming action should execute.
     *
     * @param sessionId Logical turn/stream identifier.
     * @param chunkOffset Monotonic stream chunk/step index.
     * @param actionFingerprint Stable fingerprint representing action type + key args.
     */
    @Synchronized
    fun checkAndRecord(
        sessionId: String,
        chunkOffset: Int,
        actionFingerprint: String
    ): GuardDecision {
        val now = clockMs()
        val safeSession = sessionId.ifBlank { "default" }
        val safeFingerprint = actionFingerprint.trim().lowercase()
        val record = sessions.getOrPut(safeSession) { SessionRecord(lastOffset = -1) }

        // Prune expired fingerprints
        val iter = record.executedFingerprints.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value > dedupTtlMs) {
                iter.remove()
            }
        }

        // Detect retry stream divergence at an already-seen offset
        val previousAtOffset = record.offsetFingerprints[chunkOffset]
        if (previousAtOffset != null && previousAtOffset != safeFingerprint) {
            return GuardDecision(
                status = DecisionStatus.DIVERGED_RETRY,
                allowed = false,
                reason = "Stream '$safeSession' diverged at offset $chunkOffset (expected '$previousAtOffset', got '$safeFingerprint')."
            )
        }

        // Suppress duplicate action fingerprint inside TTL window
        val lastExecutedAt = record.executedFingerprints[safeFingerprint]
        if (lastExecutedAt != null && now - lastExecutedAt <= dedupTtlMs) {
            return GuardDecision(
                status = DecisionStatus.DUPLICATE_SUPPRESSED,
                allowed = false,
                reason = "Duplicate action '$safeFingerprint' suppressed within ${dedupTtlMs}ms TTL."
            )
        }

        // Record accepted action
        record.executedFingerprints[safeFingerprint] = now
        record.offsetFingerprints[chunkOffset] = safeFingerprint
        if (chunkOffset > record.lastOffset) {
            record.lastOffset = chunkOffset
        }

        return GuardDecision(
            status = DecisionStatus.ALLOW,
            allowed = true,
            reason = "Action allowed."
        )
    }

    /**
     * Checks whether a fingerprint is currently suppressed without recording it.
     */
    @Synchronized
    fun isRecentlyExecuted(sessionId: String, actionFingerprint: String): Boolean {
        val now = clockMs()
        val record = sessions[sessionId.ifBlank { "default" }] ?: return false
        val ts = record.executedFingerprints[actionFingerprint.trim().lowercase()] ?: return false
        return (now - ts) <= dedupTtlMs
    }

    /**
     * Builds a deterministic fingerprint from action type and key string fields.
     */
    fun fingerprint(actionType: String, vararg parts: String?): String {
        val normalized = buildList {
            add(actionType.trim().lowercase())
            parts.forEach { p ->
                val clean = p?.trim()?.lowercase().orEmpty()
                if (clean.isNotEmpty()) add(clean)
            }
        }
        return normalized.joinToString("|")
    }

    @Synchronized
    fun clearSession(sessionId: String) {
        sessions.remove(sessionId.ifBlank { "default" })
    }

    @Synchronized
    fun clearAll() {
        sessions.clear()
    }
}
