package com.sajjad.jarvis

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Multi-Agent Swarm Orchestrator (v5.2.0).
 *
 * Classifies bilingual EN/FA queries and selects ONLY the specialist agents
 * actually needed (never firing all 4 for trivial requests!).
 * Runs selected agents in parallel with per-agent timeouts & clean cancellation.
 */
object JarvisSwarmOrchestrator {

    const val DEFAULT_AGENT_TIMEOUT_MS = 6_000L

    enum class AgentRole {
        FAST_CHAT,
        SCREEN_ACTION,
        CODE_TERMUX,
        RESEARCH_MEMORY
    }

    data class AgentResult(
        val role: AgentRole,
        val output: String,
        val latencyMs: Long,
        val timedOut: Boolean = false
    )

    private val SCREEN_RE = Regex(
        """(?i)\b(?:screen|tap|click|open|draw|shutter|photo|camera|youtube|calculator|scroll|button|what'?s on my screen)\b|(?:صفحه|بکش|باز کن|عکس|دوربین|یوتیوب|ماشین\s*حساب|این چیه|روی صفحه)"""
    )
    private val CODE_RE = Regex(
        """(?i)\b(?:termux|bash|python|kotlin|gradle|git|compile|debug|stacktrace|exception|script|code|linux|ssh|pip|npm)\b|(?:ترمکس|کد|دیباگ|خطا|اسکریپت|پایتون|گیت|کامپایل)"""
    )
    private val MEMORY_RE = Regex(
        """(?i)\b(?:remember|recall|forget|memory|notification|email|gmail|inbox|unread|briefing)\b|(?:یادت|حافظه|فراموش|ایمیل|جیمیل|اعلان|نوتیفیکیشن|گزارش)"""
    )

    /**
     * Pure-JVM selective intent router.
     * Always returns at least 1 agent and never fires unrelated agents.
     */
    fun selectAgents(rawQuery: String): Set<AgentRole> {
        val norm = rawQuery
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
        if (norm.isBlank()) return setOf(AgentRole.FAST_CHAT)

        val roles = LinkedHashSet<AgentRole>()
        if (SCREEN_RE.containsMatchIn(norm)) roles.add(AgentRole.SCREEN_ACTION)
        if (CODE_RE.containsMatchIn(norm)) roles.add(AgentRole.CODE_TERMUX)
        if (MEMORY_RE.containsMatchIn(norm)) roles.add(AgentRole.RESEARCH_MEMORY)

        if (roles.isEmpty()) {
            roles.add(AgentRole.FAST_CHAT)
        }
        return roles
    }

    /** Formats a crisp Dynamic Island caption indicating active agent count. */
    fun formatStatusLabel(agentCount: Int, isFa: Boolean): String {
        val n = agentCount.coerceAtLeast(1)
        return if (isFa) {
            if (n == 1) "1 ایجنت فعال..." else "$n ایجنت فعال..."
        } else {
            if (n == 1) "1 agent working..." else "$n agents working..."
        }
    }

    /**
     * Executes selected specialist agents concurrently with per-agent timeout.
     */
    suspend fun executeParallel(
        roles: Set<AgentRole>,
        timeoutMs: Long = DEFAULT_AGENT_TIMEOUT_MS,
        runner: suspend (AgentRole) -> String
    ): List<AgentResult> = coroutineScope {
        val safeTimeout = timeoutMs.coerceAtLeast(50L)
        val jobs = roles.map { role ->
            async {
                val start = System.currentTimeMillis()
                val res = withTimeoutOrNull(safeTimeout) {
                    runner(role)
                }
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(0L)
                AgentResult(
                    role = role,
                    output = res.orEmpty(),
                    latencyMs = elapsed,
                    timedOut = res == null
                )
            }
        }
        jobs.map { it.await() }
    }

    /** Combines parallel agent outputs concisely, skipping empty/timed-out entries. */
    fun synthesizeResults(results: List<AgentResult>): String {
        val valid = results.filter { !it.timedOut && it.output.isNotBlank() }
        if (valid.isEmpty()) return ""
        if (valid.size == 1) return valid[0].output.trim()
        return valid.joinToString("\n") { it.output.trim() }
    }
}
