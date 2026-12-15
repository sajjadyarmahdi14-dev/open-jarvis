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

    @Volatile
    private var liveServerUrl: String? = null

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
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return parseDiscoveryResponse(respStr, code, fallbackProv, fallbackLabel)
        } catch (e: Exception) {
            return ModelDiscoveryOutcome(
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
