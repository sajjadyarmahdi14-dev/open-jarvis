package com.sajjad.jarvis

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * Canonical Server URL Configuration & Live-Sync Manager (v2.6.6-android).
 *
 * Ensures every Android subsystem (MainActivity, JarvisVoiceService, ProVoiceEngine,
 * TTS/STT clients, Watchdog, Vision) immediately observes the updated server URL cleanly
 * without stale hardcoded IPs or delayed async SharedPreferences drift.
 */
object ServerConfig {
    const val DEFAULT_SERVER_URL = "http://31.57.63.41:8765"
    const val LEGACY_DEPRECATED_SERVER_URL = "http://104.252.175.159:8765"
    private const val PREF_MIGRATED_DEFAULT_V266 = "migrated_server_url_v266"

    // v2.9.0 Standalone Serverless Mode preference keys
    const val PREF_STANDALONE_MODE = "standalone_mode_enabled"
    const val PREF_LEGACY_VPS_ENABLED = "legacy_vps_enabled"
    const val PREF_CUSTOM_EDGE_TTS_VPS_ENABLED = "custom_edge_tts_vps_enabled"
    const val PREF_BYOK_PROVIDER = "byok_llm_provider"
    const val PREF_BYOK_API_KEY = "byok_llm_api_key"
    // v3.0.4: Independent per-provider key & model slots
    const val PREF_KEY_GOOGLE_AI = "api_key_google_ai"
    const val PREF_MODEL_GOOGLE_AI = "model_google_ai"
    const val PREF_KEY_OPENROUTER = "api_key_openrouter"
    const val PREF_MODEL_OPENROUTER = "model_openrouter"
    const val PREF_KEY_CUSTOM = "api_key_custom"
    const val PREF_MODEL_CUSTOM = "model_custom"
    const val PREF_BASE_URL_CUSTOM = "base_url_custom"
    const val PREF_BYOK_MODEL = "byok_llm_model"
    const val PREF_BYOK_CUSTOM_BASE_URL = "byok_custom_base_url"
    const val PREF_TIMEZONE_ID = "standalone_timezone_id"
    const val PREF_STT_LANGUAGE = "standalone_stt_language"
    const val PREF_STT_PREFER_OFFLINE = "standalone_stt_prefer_offline"
    // v3.0.5: Direct serverless Microsoft Edge-TTS (en-GB-RyanNeural / fa-IR-FaridNeural)
    const val PREF_DIRECT_EDGE_TTS_ENABLED = "direct_edge_tts_enabled"
    const val DEFAULT_DIRECT_EDGE_TTS_ENABLED = true
    // v3.0.6: Silent internal Edge-TTS audio synthesis backend (never exposed in UI)
    internal const val SILENT_TTS_BACKEND_URL = "http://31.57.63.41:8765"

    fun buildSilentTtsEndpointUrl(baseUrl: String = SILENT_TTS_BACKEND_URL): String =
        "${baseUrl.trim().removeSuffix("/")}/api/tts"
    const val PREF_V291_STANDALONE_MIGRATED = "v291_standalone_migrated"

    data class StandaloneMigrationState(
        val standaloneMode: Boolean,
        val legacyVpsEnabled: Boolean,
        val customEdgeTtsVpsEnabled: Boolean,
        val markMigrated: Boolean
    )

    /**
     * Pure-JVM testable one-time v2.9.1 migration:
     * Force-sets Pure Standalone Mode ON and both VPS toggles OFF once on upgrade.
     */
    fun computeV291StandaloneMigration(
        alreadyMigrated: Boolean,
        currentStandalone: Boolean,
        currentLegacyVps: Boolean,
        currentCustomEdgeTts: Boolean
    ): StandaloneMigrationState {
        return if (!alreadyMigrated) {
            StandaloneMigrationState(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                markMigrated = true
            )
        } else {
            StandaloneMigrationState(
                standaloneMode = currentStandalone,
                legacyVpsEnabled = currentLegacyVps,
                customEdgeTtsVpsEnabled = currentCustomEdgeTts,
                markMigrated = true
            )
        }
    }

    fun runV291StandaloneMigration(context: Context) {
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val already = prefs.getBoolean(PREF_V291_STANDALONE_MIGRATED, false)
        if (already) return
        val target = computeV291StandaloneMigration(
            alreadyMigrated = false,
            currentStandalone = prefs.getBoolean(PREF_STANDALONE_MODE, true),
            currentLegacyVps = prefs.getBoolean(PREF_LEGACY_VPS_ENABLED, false),
            currentCustomEdgeTts = prefs.getBoolean(PREF_CUSTOM_EDGE_TTS_VPS_ENABLED, false)
        )
        prefs.edit()
            .putBoolean(PREF_STANDALONE_MODE, target.standaloneMode)
            .putBoolean(PREF_LEGACY_VPS_ENABLED, target.legacyVpsEnabled)
            .putBoolean(PREF_CUSTOM_EDGE_TTS_VPS_ENABLED, target.customEdgeTtsVpsEnabled)
            .putBoolean(PREF_V291_STANDALONE_MIGRATED, true)
            .commit()
    }

    /**
     * Formats the top status bar host text — shows STANDALONE • LOCAL when Legacy VPS is OFF.
     */
    fun formatHeaderHostLabel(
        standaloneMode: Boolean,
        legacyVpsEnabled: Boolean,
        serverUrl: String
    ): String {
        return if (standaloneMode && !legacyVpsEnabled) {
            "STANDALONE • TAP MIC"
        } else {
            serverUrl.removePrefix("http://").removePrefix("https://").trimEnd('/')
                .ifBlank { "STANDALONE • TAP MIC" }
        }
    }

    fun saveUnifiedModel(context: Context, model: String) {
        val clean = model.trim()
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_BYOK_MODEL, clean)
            .apply()
    }

    @Volatile
    private var liveServerUrl: String? = null

    /**
     * Pure-JVM testable gate ensuring Standalone Mode makes ZERO HTTP calls
     * to /api/stt, /api/tts, or any legacy VPS URL unless explicitly enabled.
     */
    fun shouldHitVpsEndpoint(
        standaloneMode: Boolean,
        legacyVpsEnabled: Boolean,
        customEdgeTtsVpsEnabled: Boolean,
        endpointPath: String,
        serverUrl: String = ""
    ): Boolean {
        val norm = endpointPath.trim().lowercase()
        val hasUrl = serverUrl.trim().startsWith("http://") || serverUrl.trim().startsWith("https://")
        if (!standaloneMode) return hasUrl
        if (norm.contains("/api/tts")) {
            return customEdgeTtsVpsEnabled && hasUrl
        }
        return legacyVpsEnabled && hasUrl
    }

    fun isStandaloneMode(context: Context): Boolean =
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_STANDALONE_MODE, true)

    fun setStandaloneMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_STANDALONE_MODE, enabled).apply()
    }

    /**
     * Pure-JVM API key sanitizer: strips BOM, leading/trailing spaces, tabs, and newlines.
     */
    fun sanitizeApiKey(raw: String?): String =
        raw.orEmpty().replace("\uFEFF", "").replace("\r", "").replace("\n", "").trim()

    /**
     * Pure-JVM unified API key resolver checking primary BYOK key first, then legacy pref keys.
     */
    fun resolveUnifiedApiKey(
        byokKey: String?,
        legacyApiKey: String?,
        openRouterKey: String? = null
    ): String {
        val k1 = sanitizeApiKey(byokKey)
        if (k1.isNotBlank()) return k1
        val k2 = sanitizeApiKey(legacyApiKey)
        if (k2.isNotBlank()) return k2
        return sanitizeApiKey(openRouterKey)
    }

    fun apiKeyPrefForProvider(provider: String): String = when (provider.trim().lowercase()) {
        DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "google_ai", "gemini" -> PREF_KEY_GOOGLE_AI
        DirectLlmClient.PROVIDER_OPENROUTER, "openrouter" -> PREF_KEY_OPENROUTER
        else -> PREF_KEY_CUSTOM
    }

    fun modelPrefForProvider(provider: String): String = when (provider.trim().lowercase()) {
        DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "google_ai", "gemini" -> PREF_MODEL_GOOGLE_AI
        DirectLlmClient.PROVIDER_OPENROUTER, "openrouter" -> PREF_MODEL_OPENROUTER
        else -> PREF_MODEL_CUSTOM
    }

    fun defaultModelForProvider(provider: String): String = when (provider.trim().lowercase()) {
        DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "google_ai", "gemini" -> DirectLlmClient.DEFAULT_GEMINI_MODEL
        DirectLlmClient.PROVIDER_OPENROUTER, "openrouter" -> DirectLlmClient.DEFAULT_OPENROUTER_MODEL
        else -> DirectLlmClient.DEFAULT_OPENROUTER_MODEL
    }

    fun inferProviderFromKeyPrefix(rawKey: String?): String {
        val clean = sanitizeApiKey(rawKey)
        return when {
            clean.startsWith("AIza") -> DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO
            clean.startsWith("sk-or-") -> DirectLlmClient.PROVIDER_OPENROUTER
            else -> DirectLlmClient.PROVIDER_CUSTOM_OPENAI
        }
    }

    /**
     * Pure-JVM per-provider key resolver with smooth prefix-based migration from legacy unified slots.
     */
    fun resolveProviderApiKey(
        provider: String,
        perProviderKey: String?,
        legacyByokKey: String?,
        legacyApiKey: String?
    ): String {
        val direct = sanitizeApiKey(perProviderKey)
        if (direct.isNotBlank()) return direct
        val targetSlot = apiKeyPrefForProvider(provider)
        for (candidateRaw in listOf(legacyByokKey, legacyApiKey)) {
            val cand = sanitizeApiKey(candidateRaw)
            if (cand.isNotBlank() && apiKeyPrefForProvider(inferProviderFromKeyPrefix(cand)) == targetSlot) {
                return cand
            }
        }
        return ""
    }

    fun getApiKeyForProvider(context: Context, provider: String): String {
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val slot = apiKeyPrefForProvider(provider)
        val resolved = resolveProviderApiKey(
            provider = provider,
            perProviderKey = prefs.getString(slot, ""),
            legacyByokKey = prefs.getString(PREF_BYOK_API_KEY, ""),
            legacyApiKey = prefs.getString("api_key", "")
        )
        if (resolved.isNotBlank() && prefs.getString(slot, "") != resolved) {
            prefs.edit().putString(slot, resolved).apply()
        }
        return resolved
    }

    fun saveApiKeyForProvider(context: Context, provider: String, rawKey: String): String {
        val clean = sanitizeApiKey(rawKey)
        val slot = apiKeyPrefForProvider(provider)
        val editor = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE).edit()
            .putString(slot, clean)
        // Mirror active provider's key to legacy slots so every reader stays in sync.
        if (apiKeyPrefForProvider(getLlmProvider(context)) == slot) {
            editor.putString(PREF_BYOK_API_KEY, clean).putString("api_key", clean)
        }
        editor.commit()
        return clean
    }

    fun getModelForProvider(context: Context, provider: String): String {
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val slot = modelPrefForProvider(provider)
        val perProv = prefs.getString(slot, "")?.trim().orEmpty()
        if (perProv.isNotBlank()) return perProv
        if (apiKeyPrefForProvider(getLlmProvider(context)) == apiKeyPrefForProvider(provider)) {
            val legacy = prefs.getString(PREF_BYOK_MODEL, "")?.trim().orEmpty()
            if (legacy.isNotBlank()) return legacy
        }
        return defaultModelForProvider(provider)
    }

    fun saveModelForProvider(context: Context, provider: String, rawModel: String): String {
        val clean = rawModel.trim()
        val slot = modelPrefForProvider(provider)
        val editor = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE).edit()
            .putString(slot, clean)
        if (apiKeyPrefForProvider(getLlmProvider(context)) == apiKeyPrefForProvider(provider)) {
            editor.putString(PREF_BYOK_MODEL, clean)
        }
        editor.commit()
        return clean
    }

    fun getApiKey(context: Context): String = getApiKeyForProvider(context, getLlmProvider(context))

    fun saveUnifiedApiKey(context: Context, rawKey: String): String =
        saveApiKeyForProvider(context, getLlmProvider(context), rawKey)

    fun isLegacyVpsEnabled(context: Context): Boolean {
        if (isStandaloneMode(context)) return false
        return context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_LEGACY_VPS_ENABLED, false)
    }

    fun setLegacyVpsEnabled(context: Context, enabled: Boolean) {
        val locked = if (isStandaloneMode(context)) false else enabled
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_LEGACY_VPS_ENABLED, locked).apply()
    }

    fun isCustomEdgeTtsVpsEnabled(context: Context): Boolean {
        if (isStandaloneMode(context)) return false
        return context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_CUSTOM_EDGE_TTS_VPS_ENABLED, false)
    }

    fun setCustomEdgeTtsVpsEnabled(context: Context, enabled: Boolean) {
        val locked = if (isStandaloneMode(context)) false else enabled
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_CUSTOM_EDGE_TTS_VPS_ENABLED, locked).apply()
    }

    fun isDirectEdgeTtsEnabled(context: Context): Boolean {
        return context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_DIRECT_EDGE_TTS_ENABLED, DEFAULT_DIRECT_EDGE_TTS_ENABLED)
    }

    fun setDirectEdgeTtsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_DIRECT_EDGE_TTS_ENABLED, enabled).apply()
    }

    fun getLlmProvider(context: Context): String =
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getString(PREF_BYOK_PROVIDER, DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO)
            ?.trim()
            ?.ifBlank { DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO }
            ?: DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO

    fun getLlmApiKey(context: Context): String = getApiKey(context)

    fun getLlmModel(context: Context): String = getModelForProvider(context, getLlmProvider(context))

    fun getCustomBaseUrl(context: Context): String {
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val custom = prefs.getString(PREF_BASE_URL_CUSTOM, "")?.trim().orEmpty()
        if (custom.isNotBlank()) return custom
        return prefs.getString(PREF_BYOK_CUSTOM_BASE_URL, "")?.trim().orEmpty()
    }

    fun getTimezoneId(context: Context): String =
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getString(PREF_TIMEZONE_ID, DirectLlmClient.DEFAULT_TIMEZONE_ID)
            ?: DirectLlmClient.DEFAULT_TIMEZONE_ID

    fun getSttLanguage(context: Context): String =
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getString(PREF_STT_LANGUAGE, "en-US") ?: "en-US"

    fun isSttPreferOffline(context: Context): Boolean =
        context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_STT_PREFER_OFFLINE, false)

    fun loadDirectLlmConfig(context: Context): DirectLlmClient.LlmConfig {
        return DirectLlmClient.LlmConfig(
            provider = getLlmProvider(context),
            apiKey = getLlmApiKey(context),
            model = getLlmModel(context),
            customBaseUrl = getCustomBaseUrl(context),
            timezoneId = getTimezoneId(context)
        )
    }

    /**
     * Returns all configured BYOK provider configs ordered with the active provider first,
     * enabling automatic failover on HTTP 429, 5xx, or timeout (zero VPS dependency).
     */
    fun loadFailoverConfigs(context: Context): List<DirectLlmClient.LlmConfig> {
        val active = loadDirectLlmConfig(context)
        val tz = getTimezoneId(context)
        val allProviders = listOf(
            DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO,
            DirectLlmClient.PROVIDER_OPENROUTER,
            DirectLlmClient.PROVIDER_CUSTOM_OPENAI
        )
        val backups = allProviders
            .filter { it != active.provider }
            .mapNotNull { prov ->
                val key = getApiKeyForProvider(context, prov)
                val base = if (prov == DirectLlmClient.PROVIDER_CUSTOM_OPENAI) getCustomBaseUrl(context) else ""
                val usable = if (prov == DirectLlmClient.PROVIDER_CUSTOM_OPENAI) base.isNotBlank() else key.isNotBlank()
                if (!usable) null else DirectLlmClient.LlmConfig(
                    provider = prov,
                    apiKey = key,
                    model = getModelForProvider(context, prov),
                    customBaseUrl = base,
                    timezoneId = tz
                )
            }
        return DirectLlmClient.buildFailoverChain(active, backups)
    }

    /**
     * Pure-JVM testable normalization + one-time legacy IP migration helper.
     */
    fun migrateOrNormalizeServerUrl(rawUrl: String?, migratedBefore: Boolean): Pair<String, Boolean> {
        val clean = rawUrl?.trim()?.removeSuffix("/") ?: ""
        if (clean.isBlank() || clean == "http://127.0.0.1:8765" || clean == "http://localhost:8765") {
            return DEFAULT_SERVER_URL to true
        }
        if (!migratedBefore && clean == LEGACY_DEPRECATED_SERVER_URL) {
            return DEFAULT_SERVER_URL to true
        }
        return clean to true
    }

    fun getServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val raw = prefs.getString("server_url", null)
        val migratedBefore = prefs.getBoolean(PREF_MIGRATED_DEFAULT_V266, false)
        val (resolved, shouldMarkMigrated) = migrateOrNormalizeServerUrl(raw, migratedBefore)

        if (raw?.trim()?.removeSuffix("/") != resolved || (shouldMarkMigrated && !migratedBefore)) {
            prefs.edit()
                .putString("server_url", resolved)
                .putBoolean(PREF_MIGRATED_DEFAULT_V266, true)
                .commit()
        }
        liveServerUrl = resolved
        return resolved
    }

    fun getFastLiveUrl(context: Context): String {
        return liveServerUrl?.takeIf { it.isNotBlank() } ?: getServerUrl(context)
    }

    fun setServerUrl(context: Context, newUrl: String): String {
        val clean = newUrl.trim().removeSuffix("/").ifBlank { DEFAULT_SERVER_URL }
        liveServerUrl = clean
        val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("server_url", clean)
            .putBoolean(PREF_MIGRATED_DEFAULT_V266, true)
            .commit()
        return clean
    }

    fun buildPingUrl(serverUrl: String): String {
        val base = serverUrl.trim().removeSuffix("/").ifBlank { DEFAULT_SERVER_URL }
        return "$base/api/ping"
    }

    fun pingServerHealth(serverUrl: String, timeoutMs: Int = 3000): Boolean {
        val base = serverUrl.trim().removeSuffix("/").ifBlank { DEFAULT_SERVER_URL }
        for (path in arrayOf("/api/ping", "/api/health")) {
            var conn: HttpURLConnection? = null
            try {
                val u = URL("$base$path")
                conn = (u.openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    requestMethod = "GET"
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    return true
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return false
    }
}

/**
 * Provider-aware Model Discovery Client & Helper (v2.6.6-android).
 * Sends the active API key from the Settings input directly to POST /api/models/discover
 * so Google AI Studio (AIza...), Groq (gsk_...), OpenRouter (sk-or-...), etc. are probed
 * accurately and NEVER replaced with fake OpenRouter lists.
 */
data class DiscoveredModelItem(
    val id: String,
    val name: String,
    val contextLength: Int = 32768,
    val description: String = "",
    val provider: String = "openrouter",
    val verified: Boolean = false,
    val pricing: String = "free"
)

data class ModelDiscoveryOutcome(
    val ok: Boolean,
    val provider: String,
    val providerLabel: String,
    val verified: Boolean,
    val verifiedCount: Int,
    val models: List<DiscoveredModelItem>,
    val errorMessage: String? = null
)

object ModelDiscoveryHelper {
    fun detectLocalProviderLabel(apiKey: String): Pair<String, String> {
        val k = apiKey.trim()
        return when {
            k.startsWith("AIza") -> "google_ai_studio" to "Google AI Studio"
            k.startsWith("sk-or-") -> "openrouter" to "OpenRouter"
            k.startsWith("gsk_") -> "groq" to "Groq"
            k.startsWith("xai-") -> "xai" to "xAI"
            k.startsWith("sk-") -> "openai" to "OpenAI"
            else -> "openrouter" to "OpenRouter"
        }
    }

    fun shouldAllowCuratedOpenRouterFallback(apiKey: String, provider: String, hadError: Boolean): Boolean {
        if (hadError && apiKey.trim().isNotEmpty()) return false
        val k = apiKey.trim()
        if (k.startsWith("AIza") || k.startsWith("gsk_") || k.startsWith("xai-")) return false
        if (k.startsWith("sk-") && !k.startsWith("sk-or-")) return false
        return provider == "openrouter" && !hadError
    }

    fun buildDiscoverRequestJson(apiKey: String, refresh: Boolean = true, verify: Boolean = true): String {
        val escKey = escapeJsonString(apiKey.trim())
        return "{\"api_key\":\"$escKey\",\"refresh\":$refresh,\"verify\":$verify}"
    }

    fun buildDiscoverHeaders(apiKey: String): Map<String, String> {
        val k = apiKey.trim()
        val headers = linkedMapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json; charset=UTF-8"
        )
        if (k.isNotBlank()) {
            headers["Authorization"] = "Bearer $k"
            headers["X-OpenJarvis-Api-Key"] = k
            headers["X-OpenJarvis-Provider"] = detectLocalProviderLabel(k).first
        }
        return headers
    }

    fun discoverModels(serverUrl: String, apiKey: String, timeoutMs: Int = 15000): ModelDiscoveryOutcome {
        val base = serverUrl.trim().removeSuffix("/").ifBlank { ServerConfig.DEFAULT_SERVER_URL }
        val cleanKey = apiKey.trim()
        val (fallbackProv, fallbackLabel) = detectLocalProviderLabel(cleanKey)
        val payload = buildDiscoverRequestJson(cleanKey, refresh = true, verify = true)
        val headers = buildDiscoverHeaders(cleanKey)

        var lastCode = 0
        var lastOutcome: ModelDiscoveryOutcome? = null

        // 1. Primary endpoint: POST /api/models/discover with X-OpenJarvis-Api-Key + JSON body
        var conn: HttpURLConnection? = null
        try {
            val u = URL("$base/api/models/discover")
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                connectTimeout = 7000
                readTimeout = timeoutMs
                for ((hk, hv) in headers) {
                    setRequestProperty(hk, hv)
                }
            }
            conn.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload) }
            lastCode = conn.responseCode
            val stream = if (lastCode in 200..299) conn.inputStream else conn.errorStream
            val respStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (lastCode !in listOf(404, 405)) {
                lastOutcome = parseDiscoveryResponse(respStr, lastCode, fallbackProv, fallbackLabel)
            }
        } catch (e: Exception) {
            lastOutcome = ModelDiscoveryOutcome(
                ok = false,
                provider = fallbackProv,
                providerLabel = fallbackLabel,
                verified = false,
                verifiedCount = 0,
                models = emptyList(),
                errorMessage = "Discovery failed: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }

        // 2. Legacy VPS fallback: GET /api/models/free with X-OpenJarvis-Api-Key header + query param
        if (lastOutcome == null && lastCode in listOf(404, 405)) {
            var getConn: HttpURLConnection? = null
            try {
                val encKey = java.net.URLEncoder.encode(cleanKey, "UTF-8")
                val encProv = java.net.URLEncoder.encode(fallbackProv, "UTF-8")
                val qUrl = "$base/api/models/free?refresh=true&provider=$encProv" +
                    if (cleanKey.isNotBlank()) "&api_key=$encKey" else ""
                getConn = (URL(qUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    useCaches = false
                    connectTimeout = 7000
                    readTimeout = timeoutMs
                    for ((hk, hv) in headers) {
                        if (!hk.equals("Content-Type", ignoreCase = true)) {
                            setRequestProperty(hk, hv)
                        }
                    }
                }
                val code = getConn.responseCode
                val stream = if (code in 200..299) getConn.inputStream else getConn.errorStream
                val respStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                lastOutcome = parseDiscoveryResponse(respStr, code, fallbackProv, fallbackLabel)
            } catch (e: Exception) {
                lastOutcome = ModelDiscoveryOutcome(
                    ok = false,
                    provider = fallbackProv,
                    providerLabel = fallbackLabel,
                    verified = false,
                    verifiedCount = 0,
                    models = emptyList(),
                    errorMessage = "Discovery failed: ${e.message ?: e.javaClass.simpleName}"
                )
            } finally {
                try { getConn?.disconnect() } catch (_: Exception) {}
            }
        }

        val outcome = lastOutcome ?: ModelDiscoveryOutcome(
            ok = false,
            provider = fallbackProv,
            providerLabel = fallbackLabel,
            verified = false,
            verifiedCount = 0,
            models = emptyList(),
            errorMessage = "Discovery endpoint unreachable."
        )

        // 3. Strict anti-OpenRouter contamination guard:
        // If user entered AIza... / gsk_... / xai-..., NEVER return OpenRouter ':free' lists!
        val isExplicitNonOpenRouterKey = cleanKey.isNotBlank() && fallbackProv != "openrouter"
        val contaminatedWithOpenRouter = isExplicitNonOpenRouterKey && (
            outcome.provider == "openrouter" ||
                outcome.models.any { it.id.endsWith(":free") || it.id == "openrouter/free" }
            )

        if (contaminatedWithOpenRouter || (isExplicitNonOpenRouterKey && !outcome.ok && lastCode in listOf(0, 404, 405))) {
            return when (fallbackProv) {
                "google_ai_studio" -> discoverGoogleAiStudioDirect(cleanKey, timeoutMs)
                "groq" -> discoverOpenAiCompatDirect("groq", "Groq", "https://api.groq.com/openai/v1/models", cleanKey, timeoutMs)
                else -> outcome.copy(
                    ok = false,
                    provider = fallbackProv,
                    providerLabel = fallbackLabel,
                    models = emptyList(),
                    errorMessage = outcome.errorMessage ?: "Server returned mismatched provider ($fallbackLabel expected)."
                )
            }
        }

        return if (isExplicitNonOpenRouterKey) {
            outcome.copy(provider = fallbackProv, providerLabel = fallbackLabel)
        } else {
            outcome
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun discoverGoogleAiStudioDirect(apiKey: String, timeoutMs: Int = 10000): ModelDiscoveryOutcome {
        val k = apiKey.trim()
        if (k.length < 12) {
            return ModelDiscoveryOutcome(
                ok = false,
                provider = "google_ai_studio",
                providerLabel = "Google AI Studio",
                verified = false,
                verifiedCount = 0,
                models = emptyList(),
                errorMessage = "Google AI Studio API key is too short."
            )
        }
        var conn: HttpURLConnection? = null
        try {
            val enc = java.net.URLEncoder.encode(k, "UTF-8")
            val u = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$enc")
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 7000
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val root = try { MiniJsonParser(respStr).parseValue() as? Map<String, Any?> } catch (_: Exception) { null }
            if (code !in 200..299) {
                val errMap = root?.get("error") as? Map<String, Any?>
                val msg = (errMap?.get("message") as? String)?.takeIf { it.isNotBlank() } ?: "Google API HTTP $code"
                return ModelDiscoveryOutcome(
                    ok = false,
                    provider = "google_ai_studio",
                    providerLabel = "Google AI Studio",
                    verified = false,
                    verifiedCount = 0,
                    models = emptyList(),
                    errorMessage = "Google AI Studio key error (HTTP $code): $msg"
                )
            }
            val rawModels = root?.get("models") as? List<Any?> ?: emptyList()
            val excludedTokens = listOf("embedding", "aqa", "imagen", "veo", "tts", "robotics", "computer-use", "bisheng")
            val items = mutableListOf<DiscoveredModelItem>()
            for (entry in rawModels) {
                val map = entry as? Map<String, Any?> ?: continue
                val methods = (map["supportedGenerationMethods"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()
                if ("generateContent" !in methods) continue
                val rawName = (map["name"] as? String)?.trim() ?: ""
                val mid = if (rawName.startsWith("models/")) rawName.removePrefix("models/") else rawName
                if (mid.isBlank()) continue
                val low = mid.lowercase()
                if (excludedTokens.any { low.contains(it) }) continue
                val disp = (map["displayName"] as? String)?.trim()?.ifBlank { mid } ?: mid
                val inTok = (map["inputTokenLimit"] as? Number)?.toInt() ?: 1048576
                val desc = (map["description"] as? String)?.trim() ?: "Google AI Studio ($mid)"
                items.add(
                    DiscoveredModelItem(
                        id = mid,
                        name = disp,
                        contextLength = inTok,
                        description = desc,
                        provider = "google_ai_studio",
                        verified = true,
                        pricing = "free_tier"
                    )
                )
            }
            val sorted = items.sortedWith(compareBy({
                val l = it.id.lowercase()
                when {
                    l == "gemini-2.5-flash" -> 0
                    l.startsWith("gemini-2.5-flash-lite") -> 1
                    l.startsWith("gemini-2.5-") -> 2
                    l.startsWith("gemini-2.0-flash") -> 3
                    l.startsWith("gemini-2.0-") -> 4
                    else -> 5
                }
            }, { it.id }))
            return ModelDiscoveryOutcome(
                ok = sorted.isNotEmpty(),
                provider = "google_ai_studio",
                providerLabel = "Google AI Studio",
                verified = sorted.isNotEmpty(),
                verifiedCount = sorted.size,
                models = sorted,
                errorMessage = if (sorted.isEmpty()) "No chat-capable Gemini models found for this key." else null
            )
        } catch (e: Exception) {
            return ModelDiscoveryOutcome(
                ok = false,
                provider = "google_ai_studio",
                providerLabel = "Google AI Studio",
                verified = false,
                verifiedCount = 0,
                models = emptyList(),
                errorMessage = "Google AI Studio discovery error: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun discoverOpenAiCompatDirect(
        provider: String,
        providerLabel: String,
        modelsEndpoint: String,
        apiKey: String,
        timeoutMs: Int
    ): ModelDiscoveryOutcome {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(modelsEndpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 7000
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val root = try { MiniJsonParser(respStr).parseValue() as? Map<String, Any?> } catch (_: Exception) { null }
            if (code !in 200..299) {
                val errMap = root?.get("error") as? Map<String, Any?>
                val msg = (errMap?.get("message") as? String)?.takeIf { it.isNotBlank() } ?: "$providerLabel HTTP $code"
                return ModelDiscoveryOutcome(
                    ok = false,
                    provider = provider,
                    providerLabel = providerLabel,
                    verified = false,
                    verifiedCount = 0,
                    models = emptyList(),
                    errorMessage = "$providerLabel key error (HTTP $code): $msg"
                )
            }
            val rawData = root?.get("data") as? List<Any?> ?: emptyList()
            val items = rawData.mapNotNull { entry ->
                val map = entry as? Map<String, Any?> ?: return@mapNotNull null
                val id = (map["id"] as? String)?.trim() ?: return@mapNotNull null
                val ctx = (map["context_window"] as? Number)?.toInt() ?: 32768
                DiscoveredModelItem(
                    id = id,
                    name = id,
                    contextLength = ctx,
                    description = "$providerLabel ($id)",
                    provider = provider,
                    verified = true,
                    pricing = "free_tier"
                )
            }
            return ModelDiscoveryOutcome(
                ok = items.isNotEmpty(),
                provider = provider,
                providerLabel = providerLabel,
                verified = items.isNotEmpty(),
                verifiedCount = items.size,
                models = items,
                errorMessage = if (items.isEmpty()) "No models returned for $providerLabel." else null
            )
        } catch (e: Exception) {
            return ModelDiscoveryOutcome(
                ok = false,
                provider = provider,
                providerLabel = providerLabel,
                verified = false,
                verifiedCount = 0,
                models = emptyList(),
                errorMessage = "$providerLabel discovery error: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseDiscoveryResponse(
        jsonText: String,
        httpCode: Int,
        defaultProvider: String,
        defaultProviderLabel: String
    ): ModelDiscoveryOutcome {
        val root = try {
            MiniJsonParser(jsonText).parseValue() as? Map<String, Any?>
        } catch (_: Exception) {
            null
        } ?: return ModelDiscoveryOutcome(
            ok = false,
            provider = defaultProvider,
            providerLabel = defaultProviderLabel,
            verified = false,
            verifiedCount = 0,
            models = emptyList(),
            errorMessage = "Invalid response from server (HTTP $httpCode)"
        )

        val status = (root["status"] as? String) ?: if (httpCode in 200..299) "success" else "error"
        val provider = (root["provider"] as? String)?.takeIf { it.isNotBlank() } ?: defaultProvider
        val providerLabel = (root["provider_label"] as? String)?.takeIf { it.isNotBlank() } ?: defaultProviderLabel
        val verified = (root["verified"] as? Boolean) ?: false
        val verifiedCount = (root["verified_count"] as? Number)?.toInt() ?: 0
        val errorMsg = (root["error"] as? String)?.takeIf { it.isNotBlank() }
        val rawModels = root["models"] as? List<Any?> ?: emptyList()

        val parsed = mutableListOf<DiscoveredModelItem>()
        for (entry in rawModels) {
            val map = entry as? Map<String, Any?> ?: continue
            val id = (map["id"] as? String)?.trim() ?: ""
            if (id.isBlank()) continue
            val name = (map["name"] as? String)?.trim()?.ifBlank { id } ?: id
            val ctx = (map["context_length"] as? Number)?.toInt() ?: 32768
            val desc = (map["description"] as? String)?.trim() ?: ""
            val itemProv = (map["provider"] as? String)?.trim()?.ifBlank { provider } ?: provider
            val itemVerified = (map["verified"] as? Boolean) ?: false
            val pricing = (map["pricing"] as? String)?.trim()?.ifBlank { "free" } ?: "free"
            parsed.add(
                DiscoveredModelItem(
                    id = id,
                    name = name,
                    contextLength = ctx,
                    description = desc,
                    provider = itemProv,
                    verified = itemVerified,
                    pricing = pricing
                )
            )
        }

        val ok = status == "success" && httpCode in 200..299 && parsed.isNotEmpty()
        return ModelDiscoveryOutcome(
            ok = ok,
            provider = provider,
            providerLabel = providerLabel,
            verified = verified,
            verifiedCount = verifiedCount,
            models = parsed,
            errorMessage = errorMsg ?: if (!ok && parsed.isEmpty()) "No models returned for $providerLabel." else null
        )
    }

    private fun escapeJsonString(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (val c = s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                else -> if (c == '-' || c.isDigit()) parseNumber() else throw IllegalArgumentException("Unexpected char $c")
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                val v = parseValue()
                map[key] = v
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == '}') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == ']') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return list
        }

        private fun parseString(): String {
            if (s[pos] == '"') pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < s.length) {
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (pos + 4 <= s.length) {
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseBoolean(): Boolean {
            return if (s.startsWith("true", pos)) {
                pos += 4
                true
            } else {
                pos += 5
                false
            }
        }

        private fun parseNull(): Any? {
            pos += 4
            return null
        }

        private fun parseNumber(): Number {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "-+.eE")) pos++
            val raw = s.substring(start, pos)
            return if ('.' in raw || 'e' in raw || 'E' in raw) raw.toDoubleOrNull() ?: 0.0 else raw.toLongOrNull() ?: 0L
        }
    }
}
