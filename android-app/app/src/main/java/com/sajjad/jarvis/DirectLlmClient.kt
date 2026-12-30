package com.sajjad.jarvis

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Direct BYOK Serverless LLM Client (v2.9.0-android).
 *
 * Calls Google AI Studio, OpenRouter, or any Custom OpenAI-compatible endpoint
 * directly from Android via OkHttp — zero VPS required.
 *
 * Features:
 * - Dynamic live date, day-of-week, and exact time injection in Asia/Tehran (or configured TZ).
 * - Strips <thought>...</thought>, <think>...</think>, <thinking>...</thinking>, Gemini
 *   `thought: true` parts, and OpenAI `reasoning_content` so internal reasoning is never spoken.
 * - Live free model discovery via /v1beta/models (Google AI Studio) and /api/v1/models (OpenRouter).
 * - Exposes a cancelable active OkHttp Call reference for instant barge-in cancellation.
 */
object DirectLlmClient {

    const val PROVIDER_GOOGLE_AI_STUDIO = "google_ai_studio"
    const val PROVIDER_OPENROUTER = "openrouter"
    const val PROVIDER_GROQ = "groq"
    const val PROVIDER_CUSTOM_OPENAI = "custom_openai"

    const val DEFAULT_TIMEZONE_ID = "Asia/Tehran"
    const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    const val DEFAULT_OPENROUTER_MODEL = "meta-llama/llama-3.3-70b-instruct:free"
    const val DEFAULT_GROQ_MODEL = "llama-3.3-70b-versatile"

    private const val GOOGLE_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    private const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
    private const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val THOUGHT_BLOCK_RE = Regex("""<(?:thought|think|thinking)\b[^>]*>[\s\S]*?</(?:thought|think|thinking)>""", RegexOption.IGNORE_CASE)
    private val UNCLOSED_THOUGHT_RE = Regex("""<(?:thought|think|thinking)\b[^>]*>[\s\S]*$""", RegexOption.IGNORE_CASE)
    private val MULTI_BLANK_RE = Regex("""\n{3,}""")

    private val sharedConnectionPool = okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES)

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Pre-warms the OkHttp client pool in the background for snappier first-token latency. */
    /** Resolves fastest healthy API key from ApiKeyPool for the requested provider (falls back to provided key). */
    fun resolveFastestPoolKey(provider: String, fallbackKey: String): Pair<String?, String> {
        val ranked = ApiKeyPool.getRankedHealthyKeys(providerFilter = provider)
        val best = ranked.firstOrNull()
        return if (best != null && best.apiKey.isNotBlank()) best.id to best.apiKey else null to fallbackKey
    }

    fun preWarmConnectionPool() {
        try {
            httpClient.dispatcher.maxRequestsPerHost = 8
        } catch (_: Throwable) {}
    }

    private val activeCallRef = AtomicReference<Call?>(null)

    data class LlmConfig(
        val provider: String = PROVIDER_GOOGLE_AI_STUDIO,
        val apiKey: String = "",
        val model: String = DEFAULT_GEMINI_MODEL,
        val customBaseUrl: String = "",
        val timezoneId: String = DEFAULT_TIMEZONE_ID,
        val maxTokens: Int = 512,
        val temperature: Double = 0.65
    )

    data class LlmResult(
        val ok: Boolean,
        val text: String = "",
        val provider: String = "",
        val model: String = "",
        val httpCode: Int = 0,
        val errorMessage: String? = null,
        val retryAfterMs: Long = 0L
    )

    const val DEFAULT_MODEL_COOLDOWN_MS = 45_000L
    const val MIN_GLOBAL_PACING_GAP_MS = 2_000L
    @Volatile private var lastGlobalCallStartMs: Long = 0L

    fun shouldThrottleCall(
        lastCallMs: Long,
        nowMs: Long,
        minGapMs: Long = MIN_GLOBAL_PACING_GAP_MS
    ): Boolean = lastCallMs > 0L && (nowMs - lastCallMs) < minGapMs
    private val keyModelCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun keyModelCooldownKey(apiKey: String, model: String): String {
        val keyHint = apiKey.trim().takeLast(8)
        return "${keyHint}::${model.trim().lowercase(Locale.ROOT)}"
    }

    /**
     * Parses HTTP Retry-After header (integer seconds) clamped to 1s..60s.
     * Falls back to DEFAULT_MODEL_COOLDOWN_MS (15s) when absent or unparseable.
     */
    fun parseRetryAfterMs(headerValue: String?): Long {
        val secs = headerValue?.trim()?.toLongOrNull()
        return if (secs != null && secs > 0L) (secs * 1000L).coerceIn(1_000L, 90_000L) else DEFAULT_MODEL_COOLDOWN_MS
    }

    fun recordKeyModelCooldown(
        apiKey: String,
        model: String,
        cooldownMs: Long = DEFAULT_MODEL_COOLDOWN_MS,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (apiKey.isBlank() || model.isBlank()) return
        keyModelCooldowns[keyModelCooldownKey(apiKey, model)] = nowMs + cooldownMs.coerceIn(1_000L, 120_000L)
    }

    fun isKeyModelCoolingDown(
        apiKey: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (apiKey.isBlank() || model.isBlank()) return false
        val key = keyModelCooldownKey(apiKey, model)
        val until = keyModelCooldowns[key] ?: return false
        if (nowMs >= until) {
            keyModelCooldowns.remove(key)
            return false
        }
        return true
    }

    fun clearKeyModelCooldowns() {
        keyModelCooldowns.clear()
    }

    /**
     * Cancels any in-flight BYOK LLM request immediately (used by instant Barge-In).
     */
    fun cancelActiveCall(): Boolean {
        val call = activeCallRef.getAndSet(null) ?: return false
        return try {
            call.cancel()
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns whether an LLM HTTP call is currently in flight.
     */
    fun hasActiveCall(): Boolean = activeCallRef.get() != null

    /**
     * Strips <thought>...</thought>, <think>...</think>, <thinking>...</thinking>,
     * and any unclosed reasoning tags so internal chain-of-thought is never spoken or shown.
     */
    fun stripThinkingTags(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(THOUGHT_BLOCK_RE, "")
            .replace(UNCLOSED_THOUGHT_RE, "")
            .replace(MULTI_BLANK_RE, "\n\n")
            .trim()
    }

    /**
     * Builds the system prompt with live injected date, weekday, and exact time
     * in the configured timezone (default: Asia/Tehran).
     */
    fun buildSystemPrompt(
        timezoneId: String = DEFAULT_TIMEZONE_ID,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val safeTzId = timezoneId.trim().ifBlank { DEFAULT_TIMEZONE_ID }
        val tz = TimeZone.getTimeZone(safeTzId)
        val dateFmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.ENGLISH).apply { timeZone = tz }
        val timeFmt = SimpleDateFormat("HH:mm", Locale.ENGLISH).apply { timeZone = tz }
        val dateStr = dateFmt.format(Date(nowMs))
        val timeStr = timeFmt.format(Date(nowMs))

        return buildString {
            append("You are J.A.R.V.I.S., a concise, calm, capable personal assistant running natively on Android.\n")
            append("Current local date and time ($safeTzId): $dateStr at $timeStr.\n")
            append("Reply directly in the user's language (English or Persian). Keep spoken answers brief, clear, and natural.\n")
            append(JarvisPersona.personaPromptDirective()).append("\n")
            val memCtx = JarvisMemoryStore.buildCompactMemoryContext()
            if (memCtx.isNotBlank()) append(memCtx).append("\n")
            append("Never output <thought>, <think>, or internal reasoning tags.")
        }
    }

    /**
     * Infers provider from API key prefix when user hasn't explicitly chosen one.
     */
    enum class PoolErrorKind {
        OK,
        RATE_LIMIT_429,
        AUTH_401_403,
        MODEL_404,
        NETWORK_DROP,
        OTHER
    }

    data class KeyProbeResult(
        val ok: Boolean,
        val httpCode: Int,
        val provider: String,
        val model: String,
        val latencyMs: Long,
        val errorMessage: String = ""
    )

    /**
     * Supports BOTH classic Google AI Studio keys (`AIza...`) AND new Google Auth keys (`AQ....`).
     */
    fun isGoogleApiKey(apiKey: String): Boolean {
        val clean = apiKey.trim()
        return clean.startsWith("AIza") || clean.startsWith("AQ.")
    }

    fun normalizeProviderId(rawProvider: String): String {
        return when (rawProvider.trim().lowercase(Locale.ROOT)) {
            PROVIDER_GOOGLE_AI_STUDIO, "google", "google_ai", "gemini", "go" -> PROVIDER_GOOGLE_AI_STUDIO
            PROVIDER_OPENROUTER, "or" -> PROVIDER_OPENROUTER
            PROVIDER_GROQ, "gr" -> PROVIDER_GROQ
            PROVIDER_CUSTOM_OPENAI, "custom", "cu" -> PROVIDER_CUSTOM_OPENAI
            else -> ""
        }
    }

    fun resolveProvider(configuredProvider: String, apiKey: String): String {
        val cleanKey = apiKey.trim()
        val norm = normalizeProviderId(configuredProvider)
        return when {
            norm == PROVIDER_CUSTOM_OPENAI -> PROVIDER_CUSTOM_OPENAI
            norm == PROVIDER_GROQ -> PROVIDER_GROQ
            norm == PROVIDER_OPENROUTER -> PROVIDER_OPENROUTER
            norm == PROVIDER_GOOGLE_AI_STUDIO -> PROVIDER_GOOGLE_AI_STUDIO
            isGoogleApiKey(cleanKey) -> PROVIDER_GOOGLE_AI_STUDIO
            cleanKey.startsWith("sk-or-") -> PROVIDER_OPENROUTER
            cleanKey.startsWith("gsk_") -> PROVIDER_GROQ
            else -> PROVIDER_GOOGLE_AI_STUDIO
        }
    }

    fun defaultModelForProvider(provider: String): String = when (normalizeProviderId(provider)) {
        PROVIDER_GOOGLE_AI_STUDIO -> DEFAULT_GEMINI_MODEL
        PROVIDER_OPENROUTER -> DEFAULT_OPENROUTER_MODEL
        PROVIDER_GROQ -> DEFAULT_GROQ_MODEL
        else -> DEFAULT_OPENROUTER_MODEL
    }

    fun fallbackChatModelsForProvider(provider: String): List<String> = when (normalizeProviderId(provider)) {
        PROVIDER_GOOGLE_AI_STUDIO -> listOf("gemini-2.5-flash", "gemini-2.5-flash-lite")
        PROVIDER_OPENROUTER -> listOf("meta-llama/llama-3.3-70b-instruct:free", "google/gemma-3-27b-it:free")
        PROVIDER_GROQ -> listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
        else -> listOf(DEFAULT_OPENROUTER_MODEL)
    }

    fun classifyError(httpCode: Int, errorMessage: String?): PoolErrorKind {
        if (httpCode in 200..299) return PoolErrorKind.OK
        if (httpCode == 429) return PoolErrorKind.RATE_LIMIT_429
        if (httpCode == 401 || httpCode == 403) return PoolErrorKind.AUTH_401_403
        if (httpCode == 404) return PoolErrorKind.MODEL_404
        val msg = errorMessage?.lowercase(Locale.ROOT).orEmpty()
        if (msg.contains("quota") || msg.contains("rate limit")) return PoolErrorKind.RATE_LIMIT_429
        if (NetworkMonitor.isNetworkDropError(msg)) return PoolErrorKind.NETWORK_DROP
        return PoolErrorKind.OTHER
    }

    /**
     * Minimal live probe for a single key+provider (shows exact HTTP code, model, latency, error).
     */
    /**
     * Pure-JVM persistent summary formatter for the Settings "Test AI Connection" card.
     * Always shows exact status code, provider, model, latency, error/reply, and optional fallback key.
     */
    fun formatConnectionTestSummary(
        res: LlmResult,
        elapsedMs: Long,
        fallbackReadyLabel: String = ""
    ): String {
        val providerLabel = when (normalizeProviderId(res.provider)) {
            PROVIDER_GOOGLE_AI_STUDIO -> "google_ai"
            PROVIDER_OPENROUTER -> "openrouter"
            PROVIDER_GROQ -> "groq"
            PROVIDER_CUSTOM_OPENAI -> "custom"
            else -> res.provider.ifBlank { "ai" }
        }
        val modelLabel = res.model.ifBlank { defaultModelForProvider(res.provider) }
        val base = if (res.ok) {
            val preview = res.text.trim().replace("\n", " ").take(48).ifBlank { "OK" }
            "OK 200 · $providerLabel · $modelLabel · ${elapsedMs}ms · \"$preview\""
        } else {
            val status = when {
                res.httpCode == 429 -> "COOLDOWN 429"
                res.httpCode == 401 || res.httpCode == 403 || res.httpCode == 404 -> "ERROR ${res.httpCode}"
                NetworkMonitor.isNetworkDropError(res.errorMessage) -> "OFFLINE"
                res.httpCode > 0 -> "ERROR ${res.httpCode}"
                else -> "ERROR"
            }
            val rawErr = (res.errorMessage ?: "Connection failed").replace("\n", " ").trim().take(90)
            "$status · $providerLabel · $modelLabel · ${elapsedMs}ms · $rawErr"
        }
        return if (!res.ok && fallbackReadyLabel.isNotBlank()) {
            "$base\nFallback ready: $fallbackReadyLabel"
        } else {
            base
        }
    }

    fun probeKeyConnection(
        provider: String,
        apiKey: String,
        model: String = "",
        baseUrl: String = ""
    ): KeyProbeResult {
        val resolved = resolveProvider(provider, apiKey)
        val cleanModel = model.trim().ifBlank { defaultModelForProvider(resolved) }
        val cfg = LlmConfig(
            provider = resolved,
            apiKey = apiKey.trim(),
            model = cleanModel,
            customBaseUrl = baseUrl.trim(),
            maxTokens = 8,
            temperature = 0.0
        )
        val startMs = System.currentTimeMillis()
        val res = sendChat(userMessage = "ping", config = cfg)
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        return KeyProbeResult(
            ok = res.ok,
            httpCode = res.httpCode,
            provider = resolved,
            model = cleanModel,
            latencyMs = latencyMs,
            errorMessage = if (res.ok) "" else (res.errorMessage ?: "HTTP ${res.httpCode}")
        )
    }

    /**
     * Redacts any API key-like tokens (AIza..., sk-..., gsk_...) before surfacing error text.
     */
    fun redactApiKeys(raw: String): String {
        return raw
            .replace(Regex("""AIza[0-9A-Za-z_\-]{16,}"""), "[KEY]")
            .replace(Regex("""sk-[0-9A-Za-z_\-]{16,}"""), "[KEY]")
            .replace(Regex("""gsk_[0-9A-Za-z_\-]{16,}"""), "[KEY]")
    }

    /**
     * Extracts a compact human-readable error message from Google/OpenAI JSON error bodies.
     */
    fun extractShortApiErrorDetail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = try {
            val root = JSONObject(trimmed)
            val errObj = root.optJSONObject("error")
            errObj?.optString("message")?.trim()
                ?: root.optString("message").trim()
        } catch (_: Throwable) {
            ""
        }
        val raw = parsed.ifBlank { trimmed.replace("\n", " ") }
        return redactApiKeys(raw).replace(Regex("""\s+"""), " ").trim().take(110)
    }

    /**
     * Pure-JVM Gemini model ID normalizer: trims whitespace and strips optional "models/" prefix.
     */
    fun normalizeGeminiModelId(rawModel: String): String {
        return rawModel.trim().removePrefix("models/").ifBlank { DEFAULT_GEMINI_MODEL }
    }

    fun formatHttpError(code: Int, bodySnippet: String, provider: String): String {
        val detail = extractShortApiErrorDetail(bodySnippet)
        val suffix = if (detail.isNotBlank()) " ($detail)" else ""
        return when (code) {
            400 -> "HTTP 400 / Bad request for $provider$suffix"
            401, 403 -> "HTTP $code / API key error for $provider$suffix. Please verify your API key in Engine Settings."
            404 -> "HTTP 404 / Model or endpoint not found for $provider$suffix"
            429 -> "HTTP 429 / Rate limit reached for $provider$suffix. Try again shortly or pick another free model."
            in 500..599 -> "HTTP $code / $provider server error$suffix. Please retry."
            else -> if (detail.isNotBlank()) "HTTP $code / $detail" else "HTTP $code / Request failed."
        }
    }

    /**
     * Extracts clean assistant text from a Google AI Studio generateContent JSON response,
     * skipping any `thought: true` parts and stripping reasoning tags.
     */
    fun parseGoogleResponse(jsonStr: String): String {
        val root = JSONObject(jsonStr)
        val candidates = root.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        val fallbackSb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val t = part.optString("text", "")
            if (t.isNotBlank()) fallbackSb.append(t)
            if (part.optBoolean("thought", false)) continue
            if (t.isNotBlank()) sb.append(t)
        }
        val clean = stripThinkingTags(sb.toString())
        if (clean.isNotBlank()) return clean
        return stripThinkingTags(fallbackSb.toString())
    }

    /**
     * Extracts clean assistant text from an OpenRouter / OpenAI-compatible chat/completions JSON response,
     * ignoring `reasoning_content` unless `content` is completely blank, and stripping reasoning tags.
     */
    fun parseOpenAiResponse(jsonStr: String): String {
        val root = JSONObject(jsonStr)
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""

        // Support BOTH string content AND array-of-parts content ([{type:"text", text:"..."}])
        val rawContent = when (val c = msg.opt("content")) {
            is String -> c
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until c.length()) {
                    val part = c.optJSONObject(i) ?: continue
                    val t = part.optString("text", "")
                    if (t.isNotBlank()) sb.append(t)
                }
                sb.toString()
            }
            else -> ""
        }
        val clean = stripThinkingTags(rawContent)
        if (clean.isNotBlank()) return clean

        // Fallback to reasoning_content or reasoning if content is completely blank
        val reasoning = msg.optString("reasoning_content", "")
            .ifBlank { msg.optString("reasoning", "") }
        if (reasoning.isNotBlank()) {
            val jsonMatch = Regex("\\{[\\s\\S]*\"action\"[\\s\\S]*\\}").find(reasoning)?.value
            if (!jsonMatch.isNullOrBlank()) return jsonMatch.trim()
        }
        return ""
    }

    /**
     * Returns true for Gemini models that support `thinkingConfig: { thinkingBudget: 0 }`.
     */
    fun shouldDisableGeminiThinking(model: String): Boolean {
        val low = model.trim().lowercase(Locale.ROOT)
        return low.contains("gemini-2.5") || low.contains("thinking")
    }

    /**
     * Returns true for OpenRouter / OpenAI-compatible reasoning models where hidden reasoning tokens
     * can consume max_tokens and leave `content` empty.
     */
    fun shouldDisableOpenAiReasoning(model: String): Boolean {
        val low = model.trim().lowercase(Locale.ROOT)
        return low.contains("reasoning") || low.contains("think") || low.contains("nemotron") || low.contains("r1")
    }

    /**
     * Extracts finishReason / finish_reason and a short raw snippet for blank-reply diagnostics.
     */
    fun extractBlankResponseDiagnostics(body: String, provider: String): String {
        return try {
            val root = JSONObject(body)
            val finish = if (provider == PROVIDER_GOOGLE_AI_STUDIO) {
                root.optJSONArray("candidates")?.optJSONObject(0)?.optString("finishReason", "") ?: ""
            } else {
                root.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason", "") ?: ""
            }
            val snippet = body.replace("\n", " ").trim().take(180)
            "finish=${finish.ifBlank { "none" }} body=$snippet"
        } catch (_: Throwable) {
            "body=${body.replace("\n", " ").trim().take(180)}"
        }
    }

    /**
     * Parses free/usable models from Google AI Studio GET /v1beta/models JSON.
     */

    private val NON_CHAT_MODEL_SUBSTRINGS = listOf(
        "lyria", "tts", "embed", "embedding", "whisper", "veo", "imagen",
        "image-", "-image", "video", "audio", "music", "realtime",
        "transcribe", "moderation", "aqa"
    )

    /**
     * Strictly excludes non-chat models (lyria, tts, embedding, whisper, veo, imagen, video, audio, music, etc.).
     */
    fun isChatCapableModel(modelId: String): Boolean {
        val id = modelId.trim().lowercase(Locale.ROOT)
        if (id.isBlank()) return false
        return NON_CHAT_MODEL_SUBSTRINGS.none { id.contains(it) }
    }

    /**
     * Lower score = higher priority. Proven fast chat/vision models rank first.
     */
    fun modelPriorityScore(modelId: String): Int {
        val id = modelId.trim().lowercase(Locale.ROOT)
        return when {
            id.contains("gemma-4") -> 1
            id.contains("gemini-2.5-flash") -> 2
            id.contains("gemini-2.0-flash") -> 3
            id.contains("gemini-1.5-flash") -> 4
            id.contains("gemini") -> 5
            id.contains("flash") -> 6
            else -> 10
        }
    }

    fun rankChatModels(models: List<DiscoveredModelItem>): List<DiscoveredModelItem> =
        models.filter { isChatCapableModel(it.id) }.sortedBy { modelPriorityScore(it.id) }

    fun parseGoogleModelsList(jsonStr: String): List<DiscoveredModelItem> {
        val root = JSONObject(jsonStr)
        val arr = root.optJSONArray("models") ?: return emptyList()
        val out = mutableListOf<DiscoveredModelItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val methods = obj.optJSONArray("supportedGenerationMethods")
            var supportsGenerate = false
            if (methods != null) {
                for (j in 0 until methods.length()) {
                    if (methods.optString(j) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
            }
            if (!supportsGenerate) continue
            val fullName = obj.optString("name", "")
            val id = fullName.removePrefix("models/").trim()
            if (id.isBlank()) continue
            val display = obj.optString("displayName", id).ifBlank { id }
            if (!isChatCapableModel(id)) continue
            out.add(
                DiscoveredModelItem(
                    id = id,
                    name = display,
                    contextLength = obj.optInt("inputTokenLimit", 32768),
                    description = obj.optString("description", "").take(120),
                    provider = PROVIDER_GOOGLE_AI_STUDIO,
                    verified = true,
                    pricing = "free"
                )
            )
        }
        return rankChatModels(out)
    }

    /**
     * Parses free models from OpenRouter GET /api/v1/models JSON.
     */
    fun parseOpenRouterFreeModelsList(jsonStr: String): List<DiscoveredModelItem> {
        val root = JSONObject(jsonStr)
        val arr = root.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<DiscoveredModelItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isBlank()) continue
            val pricing = obj.optJSONObject("pricing")
            val promptPrice = pricing?.optString("prompt", "")?.trim() ?: ""
            val isFree = id.endsWith(":free") || promptPrice == "0" || promptPrice == "0.0"
            if (!isFree || !isChatCapableModel(id)) continue
            out.add(
                DiscoveredModelItem(
                    id = id,
                    name = obj.optString("name", id).ifBlank { id },
                    contextLength = obj.optInt("context_length", 32768),
                    description = obj.optString("description", "").take(120),
                    provider = PROVIDER_OPENROUTER,
                    verified = true,
                    pricing = "free"
                )
            )
        }
        return out
    }

    /**
     * Sends a single-turn chat completion directly to the configured BYOK provider.
     * Blocking — invoke from Dispatchers.IO or a background thread.
     */
    fun sendChat(
        userMessage: String,
        config: LlmConfig,
        conversationHistory: List<Pair<String, String>> = emptyList()
    ): LlmResult {
        val provider = resolveProvider(config.provider, config.apiKey)
        val cleanKey = ServerConfig.sanitizeApiKey(config.apiKey)
        if (cleanKey.isBlank() && provider != PROVIDER_CUSTOM_OPENAI) {
            return LlmResult(
                ok = false,
                provider = provider,
                model = config.model,
                errorMessage = "API key missing. Please add your API key in Engine Settings."
            )
        }

        val systemPrompt = buildSystemPrompt(config.timezoneId)
        val request: Request = when (provider) {
            PROVIDER_GOOGLE_AI_STUDIO -> buildGoogleRequest(userMessage, config, systemPrompt, conversationHistory)
            PROVIDER_OPENROUTER -> buildOpenAiRequest(
                url = "$OPENROUTER_BASE_URL/chat/completions",
                userMessage = userMessage,
                config = config.copy(model = config.model.ifBlank { DEFAULT_OPENROUTER_MODEL }),
                systemPrompt = systemPrompt,
                history = conversationHistory,
                extraHeaders = mapOf(
                    "HTTP-Referer" to "https://github.com/sajjadyarmahdi14-dev/open-jarvis",
                    "X-Title" to "OpenJarvis Android"
                )
            )
            PROVIDER_GROQ -> buildOpenAiRequest(
                url = "$GROQ_BASE_URL/chat/completions",
                userMessage = userMessage,
                config = config.copy(model = config.model.ifBlank { DEFAULT_GROQ_MODEL }),
                systemPrompt = systemPrompt,
                history = conversationHistory,
                extraHeaders = emptyMap()
            )
            PROVIDER_CUSTOM_OPENAI -> {
                val base = config.customBaseUrl.trim().removeSuffix("/")
                if (base.isBlank()) {
                    return LlmResult(
                        ok = false,
                        provider = provider,
                        model = config.model,
                        errorMessage = "Custom OpenAI Base URL is empty in Engine Settings."
                    )
                }
                val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
                buildOpenAiRequest(
                    url = endpoint,
                    userMessage = userMessage,
                    config = config,
                    systemPrompt = systemPrompt,
                    history = conversationHistory,
                    extraHeaders = emptyMap()
                )
            }
            else -> buildGoogleRequest(userMessage, config, systemPrompt, conversationHistory)
        }

        val call = httpClient.newCall(request)
        activeCallRef.set(call)
        return try {
            call.execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (provider == PROVIDER_GOOGLE_AI_STUDIO &&
                        shouldDisableGeminiThinking(config.model) &&
                        (resp.code == 400 || resp.code == 422)
                    ) {
                        logWarn("sendChat retrying $provider/${config.model} cleanly WITHOUT thinkingConfig (HTTP ${resp.code})")
                        val retryReq = buildGoogleRequest(userMessage, config, systemPrompt, conversationHistory, includeThinkingFlags = false)
                        httpClient.newCall(retryReq).execute().use { r2 ->
                            val b2 = r2.body?.string().orEmpty()
                            if (r2.isSuccessful) {
                                val t2 = parseGoogleResponse(b2)
                                if (t2.isNotBlank()) {
                                    return LlmResult(ok = true, text = t2, provider = provider, model = config.model, httpCode = r2.code)
                                }
                            } else {
                                return LlmResult(ok = false, provider = provider, model = config.model, httpCode = r2.code, errorMessage = formatHttpError(r2.code, b2, provider))
                            }
                        }
                    }
                    return LlmResult(
                        ok = false,
                        provider = provider,
                        model = config.model,
                        httpCode = resp.code,
                        errorMessage = formatHttpError(resp.code, body, provider)
                    )
                }
                val text = if (provider == PROVIDER_GOOGLE_AI_STUDIO) {
                    parseGoogleResponse(body)
                } else {
                    parseOpenAiResponse(body)
                }
                if (text.isBlank()) {
                    val diag = extractBlankResponseDiagnostics(body, provider)
                    logWarn("sendChat empty reply ($provider/${config.model}, HTTP ${resp.code}): $diag")
                    LlmResult(
                        ok = false,
                        provider = provider,
                        model = config.model,
                        httpCode = resp.code,
                        errorMessage = "Provider returned an empty response ($diag)."
                    )
                } else {
                    LlmResult(
                        ok = true,
                        text = text,
                        provider = provider,
                        model = config.model,
                        httpCode = resp.code
                    )
                }
            }
        } catch (e: Exception) {
            if (call.isCanceled()) {
                LlmResult(
                    ok = false,
                    provider = provider,
                    model = config.model,
                    errorMessage = "Request cancelled."
                )
            } else {
                LlmResult(
                    ok = false,
                    provider = provider,
                    model = config.model,
                    errorMessage = "Network error: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        } finally {
            activeCallRef.compareAndSet(call, null)
        }
    }

    data class ModelsRequestSpec(
        val ok: Boolean,
        val provider: String,
        val providerLabel: String,
        val url: String = "",
        val authHeader: String? = null,
        val errorMessage: String? = null
    )

    /**
     * Pure-JVM helper resolving the live models discovery endpoint & auth header for the
     * explicitly selected provider using that provider's own trimmed API key.
     */
    fun buildModelsDiscoveryRequestSpec(
        provider: String,
        apiKey: String,
        customBaseUrl: String = ""
    ): ModelsRequestSpec {
        val resolved = when (provider.trim().lowercase(Locale.ROOT)) {
            PROVIDER_GOOGLE_AI_STUDIO, "google_ai", "gemini" -> PROVIDER_GOOGLE_AI_STUDIO
            PROVIDER_OPENROUTER -> PROVIDER_OPENROUTER
            PROVIDER_CUSTOM_OPENAI, "custom" -> PROVIDER_CUSTOM_OPENAI
            else -> resolveProvider(provider, apiKey)
        }
        val cleanKey = ServerConfig.sanitizeApiKey(apiKey)
        val label = when (resolved) {
            PROVIDER_GOOGLE_AI_STUDIO -> "Google AI Studio"
            PROVIDER_OPENROUTER -> "OpenRouter"
            else -> "Custom OpenAI"
        }
        return when (resolved) {
            PROVIDER_GOOGLE_AI_STUDIO -> {
                if (cleanKey.isBlank()) {
                    ModelsRequestSpec(false, resolved, label, errorMessage = "Enter a Google AI Studio API key (AIza... or AQ....) first.")
                } else {
                    ModelsRequestSpec(true, resolved, label, url = "$GOOGLE_BASE_URL/models?key=$cleanKey")
                }
            }
            PROVIDER_OPENROUTER -> {
                ModelsRequestSpec(
                    ok = true,
                    provider = resolved,
                    providerLabel = label,
                    url = "$OPENROUTER_BASE_URL/models",
                    authHeader = if (cleanKey.isNotBlank()) "Bearer $cleanKey" else null
                )
            }
            else -> {
                val base = customBaseUrl.trim().removeSuffix("/")
                if (base.isBlank()) {
                    ModelsRequestSpec(false, resolved, label, errorMessage = "Enter a Custom OpenAI Base URL first.")
                } else {
                    val modelsUrl = if (base.endsWith("/models")) base else "$base/models"
                    ModelsRequestSpec(
                        ok = true,
                        provider = resolved,
                        providerLabel = label,
                        url = modelsUrl,
                        authHeader = if (cleanKey.isNotBlank()) "Bearer $cleanKey" else null
                    )
                }
            }
        }
    }

    /**
     * Searches live free models directly from the selected provider using its own API key.
     */
    fun discoverFreeModels(provider: String, apiKey: String, customBaseUrl: String = ""): ModelDiscoveryOutcome {
        val spec = buildModelsDiscoveryRequestSpec(provider, apiKey, customBaseUrl)
        val resolved = spec.provider
        val label = spec.providerLabel
        if (!spec.ok) {
            return ModelDiscoveryOutcome(false, resolved, label, false, 0, emptyList(), spec.errorMessage)
        }
        val reqBuilder = Request.Builder().url(spec.url).get()
        if (!spec.authHeader.isNullOrBlank()) {
            reqBuilder.header("Authorization", spec.authHeader)
        }
        val req = reqBuilder.build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return ModelDiscoveryOutcome(
                        ok = false,
                        provider = resolved,
                        providerLabel = label,
                        verified = false,
                        verifiedCount = 0,
                        models = emptyList(),
                        errorMessage = formatHttpError(resp.code, body, label)
                    )
                }
                val items = if (resolved == PROVIDER_GOOGLE_AI_STUDIO) {
                    parseGoogleModelsList(body)
                } else {
                    parseOpenRouterFreeModelsList(body)
                }
                ModelDiscoveryOutcome(
                    ok = true,
                    provider = resolved,
                    providerLabel = label,
                    verified = true,
                    verifiedCount = items.size,
                    models = items,
                    errorMessage = if (items.isEmpty()) "No free models returned by $label." else null
                )
            }
        } catch (e: Exception) {
            ModelDiscoveryOutcome(
                ok = false,
                provider = resolved,
                providerLabel = label,
                verified = false,
                verifiedCount = 0,
                models = emptyList(),
                errorMessage = "Model discovery failed: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private const val TAG = "DirectLlmClient"

    private fun logWarn(message: String) {
        try {
            android.util.Log.w(TAG, message)
        } catch (_: Throwable) {
            // Safe no-op in pure JVM unit tests where android.util.Log is stubbed.
        }
    }

    /**
     * Pure-JVM helper building a Google AI Studio generateContent JSON payload
     * with optional JPEG base64 inline_data for multimodal vision requests.
     */
    fun buildGoogleVisionPayload(
        prompt: String,
        screenshotBase64Jpeg: String?,
        temperature: Double = 0.2,
        maxOutputTokens: Int = 384,
        disableThinking: Boolean = false
    ): JSONObject {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (!screenshotBase64Jpeg.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", screenshotBase64Jpeg)
                )
            )
        }
        val genCfg = JSONObject()
            .put("temperature", temperature)
            .put("maxOutputTokens", maxOutputTokens)
        if (disableThinking) {
            genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genCfg)
    }

    /**
     * Pure-JVM helper building an OpenRouter / OpenAI-compatible chat/completions JSON payload
     * with optional JPEG base64 image_url data URI inside the content array.
     */
    fun buildOpenAiVisionPayload(
        model: String,
        prompt: String,
        screenshotBase64Jpeg: String?,
        temperature: Double = 0.2,
        maxTokens: Int = 384,
        disableReasoning: Boolean = shouldDisableOpenAiReasoning(model)
    ): JSONObject {
        val contentArr = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        if (!screenshotBase64Jpeg.isNullOrBlank()) {
            contentArr.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64Jpeg"))
            )
        }
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", contentArr)))
            .put("temperature", temperature)
            .put("max_tokens", maxTokens)
        if (disableReasoning) {
            payload.put("reasoning", JSONObject().put("max_tokens", 0).put("exclude", true))
        }
        return payload
    }

    /**
     * Pure-JVM classifier identifying responses where the provider/model rejected image input,
     * timed out, or returned empty output so InvisibleHandAgent can retry in Text-Only UI-Tree mode.
     */
    fun isVisionRejectedError(httpCode: Int, errorMessage: String?): Boolean {
        if (httpCode == 400 || httpCode == 404 || httpCode == 415 || httpCode == 422) return true
        val msg = errorMessage?.lowercase(Locale.ROOT).orEmpty()
        return msg.contains("vision") ||
            msg.contains("image") ||
            msg.contains("multimodal") ||
            msg.contains("inline_data") ||
            msg.contains("unsupported") ||
            msg.contains("not support") ||
            msg.contains("empty") ||
            msg.contains("timeout") ||
            msg.contains("timed out")
    }

    /**
     * Multimodal BYOK planner call (v3.0.1 "Invisible Hand" Fix).
     *
     * Sends text prompt + optional JPEG base64 screenshot using Gemini inline_data
     * or OpenAI/OpenRouter image_url data URI. If an image request fails or is rejected
     * by a text-only model, automatically and silently retries in Text-Only UI-Tree Mode
     * (logging the exact HTTP status / exception message to Log.w).
     */
    /**
     * Pure-JVM check: true when a failure warrants automatic failover to the next
     * configured provider/model (HTTP 429, 5xx, timeout, or transient network error).
     */
    fun isRetryableFailoverError(httpCode: Int, errorMessage: String?): Boolean {
        if (errorMessage == "Cancelled.") return false
        if (httpCode == 429 || httpCode in 500..599) return true
        val msg = errorMessage?.lowercase(Locale.ROOT).orEmpty()
        return msg.contains("timeout") ||
            msg.contains("timed out") ||
            msg.contains("rate limit") ||
            msg.contains("overloaded") ||
            msg.contains("connection") ||
            msg.contains("unreachable") ||
            msg.contains("unable to resolve host")
    }

    /**
     * Pure-JVM builder returning a deduplicated failover chain with primary first.
     */
    fun buildFailoverChain(primary: LlmConfig, backups: List<LlmConfig>): List<LlmConfig> {
        val seen = mutableSetOf<Pair<String, String>>()
        val chain = mutableListOf<LlmConfig>()
        for (cfg in listOf(primary) + backups) {
            val key = cfg.provider.trim().lowercase(Locale.ROOT) to cfg.model.trim().lowercase(Locale.ROOT)
            if (seen.add(key)) {
                chain.add(cfg)
            }
        }
        return chain
    }

    /**
     * Runs completeVisionJson across the configured provider/model failover chain.
     * Moves to the next configured provider automatically on HTTP 429, 5xx, or timeout.
     */
    fun completeVisionJsonWithFailover(
        prompt: String,
        screenshotBase64Jpeg: String?,
        primary: LlmConfig,
        backups: List<LlmConfig> = emptyList(),
        allowTextOnlyFallback: Boolean = true
    ): LlmResult {
        val chain = buildFailoverChain(primary, backups)
        var lastResult = LlmResult(ok = false, provider = primary.provider, model = primary.model, errorMessage = "No provider configured.")
        val attemptsSummary = mutableListOf<String>()
        for ((idx, cfg) in chain.withIndex()) {
            val res = completeVisionJson(prompt, screenshotBase64Jpeg, cfg, allowTextOnlyFallback)
            if (res.ok) return res
            lastResult = res
            attemptsSummary.add("${cfg.provider}/${cfg.model}: HTTP ${res.httpCode}")
            if (idx < chain.lastIndex && isRetryableFailoverError(res.httpCode, res.errorMessage)) {
                logWarn("Failover triggered from ${cfg.provider}/${cfg.model} (${res.httpCode}: ${res.errorMessage}); trying next provider.")
                continue
            }
            break
        }
        return if (attemptsSummary.size > 1) {
            lastResult.copy(errorMessage = "${lastResult.errorMessage ?: "Failed"} (tried: ${attemptsSummary.joinToString(" -> ")})")
        } else {
            lastResult
        }
    }

    /**
     * v9.0.0 Role-aware LLM entry point: resolves the effective role slot config
     * (falling back to primaryConfig when blank), logs non-secret [ROLE] routing,
     * and dispatches to completeVisionJson.
     */
    fun completeForRole(
        role: AgentRole,
        context: android.content.Context,
        prompt: String,
        screenshotBase64Jpeg: String?,
        primaryConfig: LlmConfig,
        allowTextOnlyFallback: Boolean = true
    ): LlmResult {
        val roleCfg = AgentRoleConfig.resolveForContext(context, role, primaryConfig)
        JarvisDiagnostics.log("ROLE", "role=${role.id} provider=${roleCfg.provider} model=${roleCfg.model}")
        return completeVisionJson(
            prompt = prompt,
            screenshotBase64Jpeg = screenshotBase64Jpeg,
            config = roleCfg,
            allowTextOnlyFallback = allowTextOnlyFallback
        )
    }

    fun completeVisionJson(
        prompt: String,
        screenshotBase64Jpeg: String?,
        config: LlmConfig,
        allowTextOnlyFallback: Boolean = true
    ): LlmResult {
        val provider = resolveProvider(config.provider, config.apiKey)
        val cleanKey = ServerConfig.sanitizeApiKey(config.apiKey)
        if (cleanKey.isBlank() && provider != PROVIDER_CUSTOM_OPENAI) {
            return LlmResult(
                ok = false,
                provider = provider,
                model = config.model,
                errorMessage = "API key missing. Please add your API key in Engine Settings."
            )
        }

        if (isKeyModelCoolingDown(cleanKey, config.model)) {
            JarvisDiagnostics.log("LLM", "Skipped cooling-down model $provider/${config.model}")
            return LlmResult(
                ok = false,
                provider = provider,
                model = config.model,
                httpCode = 429,
                errorMessage = "Model cooling down after 429"
            )
        }
        val nowPacing = System.currentTimeMillis()
        if (shouldThrottleCall(lastGlobalCallStartMs, nowPacing, MIN_GLOBAL_PACING_GAP_MS)) {
            val waitMs = (MIN_GLOBAL_PACING_GAP_MS - (nowPacing - lastGlobalCallStartMs)).coerceIn(50L, MIN_GLOBAL_PACING_GAP_MS)
            try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
        }
        lastGlobalCallStartMs = System.currentTimeMillis()
        val primary = executeVisionRequest(prompt, screenshotBase64Jpeg, provider, cleanKey, config)
        if (primary.httpCode == 429) {
            val cd = if (primary.retryAfterMs > 0L) primary.retryAfterMs else DEFAULT_MODEL_COOLDOWN_MS
            recordKeyModelCooldown(cleanKey, config.model, cd)
            JarvisDiagnostics.log("LLM", "429 cooldown ${cd}ms on $provider/${config.model}")
        }
        if (primary.ok) return primary

        val hadImage = !screenshotBase64Jpeg.isNullOrBlank()
        if (hadImage && allowTextOnlyFallback && primary.errorMessage != "Cancelled.") {
            logWarn(
                "Vision request failed (provider=$provider, model=${config.model}, " +
                    "http=${primary.httpCode}, err=${primary.errorMessage}); retrying in Text-Only UI-Tree mode."
            )
            val fallback = executeVisionRequest(prompt, null, provider, cleanKey, config)
            if (fallback.ok) return fallback
            logWarn(
                "Text-Only UI-Tree retry also failed (provider=$provider, model=${config.model}, " +
                    "http=${fallback.httpCode}, err=${fallback.errorMessage})."
            )
            return fallback
        }
        return primary
    }

    private fun executeVisionRequest(
        prompt: String,
        screenshotBase64Jpeg: String?,
        provider: String,
        cleanKey: String,
        config: LlmConfig,
        includeThinkingFlags: Boolean = true
    ): LlmResult {
        val usedOptionalFlag = if (provider == PROVIDER_GOOGLE_AI_STUDIO) {
            includeThinkingFlags && shouldDisableGeminiThinking(config.model)
        } else {
            includeThinkingFlags && (provider == PROVIDER_OPENROUTER || shouldDisableOpenAiReasoning(config.model))
        }
        val request: Request = if (provider == PROVIDER_GOOGLE_AI_STUDIO) {
            val model = config.model.trim().removePrefix("models/").ifBlank { DEFAULT_GEMINI_MODEL }
            val payload = buildGoogleVisionPayload(
                prompt = prompt,
                screenshotBase64Jpeg = screenshotBase64Jpeg,
                maxOutputTokens = config.maxTokens.coerceAtLeast(320),
                disableThinking = usedOptionalFlag
            )
            Request.Builder()
                .url("$GOOGLE_BASE_URL/models/$model:generateContent")
                .header("x-goog-api-key", cleanKey)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
        } else {
            val url = if (provider == PROVIDER_OPENROUTER) {
                "$OPENROUTER_BASE_URL/chat/completions"
            } else if (provider == PROVIDER_GROQ) {
                "$GROQ_BASE_URL/chat/completions"
            } else {
                val base = config.customBaseUrl.trim().removeSuffix("/")
                if (base.isBlank()) {
                    return LlmResult(false, provider = provider, model = config.model, errorMessage = "Custom OpenAI Base URL is empty.")
                }
                if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
            }
            val model = config.model.trim().ifBlank { DEFAULT_OPENROUTER_MODEL }
            val payload = buildOpenAiVisionPayload(
                model = model,
                prompt = prompt,
                screenshotBase64Jpeg = screenshotBase64Jpeg,
                maxTokens = config.maxTokens.coerceAtLeast(320),
                disableReasoning = usedOptionalFlag
            )
            val b = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
            if (cleanKey.isNotBlank()) b.header("Authorization", "Bearer $cleanKey")
            if (provider == PROVIDER_OPENROUTER) {
                b.header("HTTP-Referer", "https://github.com/sajjadyarmahdi14-dev/open-jarvis")
                b.header("X-Title", "OpenJarvis Android")
            }
            b.build()
        }

        val call = httpClient.newCall(request)
        activeCallRef.set(call)
        val rawResult = try {
            call.execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val retryAfterMs = if (resp.code == 429) {
                        val ms = parseRetryAfterMs(resp.header("Retry-After"))
                        recordKeyModelCooldown(cleanKey, config.model, ms)
                        ms
                    } else 0L
                    val errMsg = formatHttpError(resp.code, body, provider)
                    logWarn("completeVisionJson HTTP ${resp.code} ($provider/${config.model}): ${body.take(200)}")
                    LlmResult(false, provider = provider, model = config.model, httpCode = resp.code, errorMessage = errMsg, retryAfterMs = retryAfterMs)
                } else {
                    val text = if (provider == PROVIDER_GOOGLE_AI_STUDIO) parseGoogleResponse(body) else parseOpenAiResponse(body)
                    if (text.isBlank()) {
                        val diag = extractBlankResponseDiagnostics(body, provider)
                        logWarn("completeVisionJson empty body ($provider/${config.model}, HTTP ${resp.code}): $diag")
                        LlmResult(false, provider = provider, model = config.model, httpCode = resp.code, errorMessage = "Planner returned empty output ($diag).")
                    } else {
                        LlmResult(true, text = text, provider = provider, model = config.model, httpCode = resp.code)
                    }
                }
            }
        } catch (e: Exception) {
            val cancelled = call.isCanceled()
            if (!cancelled) {
                logWarn("completeVisionJson exception ($provider/${config.model}): ${e.message ?: e.javaClass.simpleName}")
            }
            LlmResult(false, provider = provider, model = config.model, errorMessage = if (cancelled) "Cancelled." else (e.message ?: "Network error"))
        } finally {
            activeCallRef.compareAndSet(call, null)
        }

        // Clean retry WITHOUT optional thinkingConfig/reasoning flags if provider rejected (400/422) or returned empty output
        val shouldRetryWithoutFlags = !rawResult.ok && usedOptionalFlag &&
            (rawResult.httpCode == 400 || rawResult.httpCode == 422 || rawResult.errorMessage?.contains("empty output") == true)
        if (shouldRetryWithoutFlags) {
            logWarn("Retrying $provider/${config.model} cleanly WITHOUT thinking/reasoning flags...")
            return executeVisionRequest(prompt, screenshotBase64Jpeg, provider, cleanKey, config, includeThinkingFlags = false)
        }
        return rawResult
    }

    private fun buildGoogleRequest(
        userMessage: String,
        config: LlmConfig,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        includeThinkingFlags: Boolean = true
    ): Request {
        val model = normalizeGeminiModelId(config.model)
        val url = "$GOOGLE_BASE_URL/models/$model:generateContent"
        val contents = JSONArray()
        for ((role, text) in history.takeLast(8)) {
            if (text.isBlank()) continue
            contents.put(
                JSONObject()
                    .put("role", if (role == "assistant") "model" else "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
        )

        val payload = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", config.temperature)
                    .put("maxOutputTokens", config.maxTokens)
                    .apply {
                        if (includeThinkingFlags && shouldDisableGeminiThinking(model)) {
                            put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                        }
                    }
            )

        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey.trim())
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    private fun buildOpenAiRequest(
        url: String,
        userMessage: String,
        config: LlmConfig,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        extraHeaders: Map<String, String>
    ): Request {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        for ((role, text) in history.takeLast(8)) {
            if (text.isBlank()) continue
            val mappedRole = if (role == "assistant" || role == "model") "assistant" else "user"
            messages.put(JSONObject().put("role", mappedRole).put("content", text))
        }
        messages.put(JSONObject().put("role", "user").put("content", userMessage))

        val payload = JSONObject()
            .put("model", config.model.trim())
            .put("messages", messages)
            .put("temperature", config.temperature)
            .put("max_tokens", config.maxTokens)
            .apply {
                if (shouldDisableOpenAiReasoning(config.model)) {
                    put("reasoning", JSONObject().put("max_tokens", 0).put("exclude", true))
                }
            }

        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (config.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        for ((k, v) in extraHeaders) {
            builder.header(k, v)
        }
        return builder.build()
    }
}
