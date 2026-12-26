package com.sajjad.jarvis

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * OpenJarvis v9.0.0 — 4-Role Specialized AI Pipeline configuration.
 *
 * Each role can optionally use its own Provider, API Key, Model, and Base URL
 * for independent rate-limit (429) quotas and model specialization.
 * Leaving a role's API Key blank seamlessly inherits the primary configuration
 * (while still preserving any role-specific model override).
 */
enum class AgentRole(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val description: String
) {
    VOICE_STT_TTS(
        id = "voice_stt_tts",
        displayName = "Role 1 · Voice Engine",
        shortLabel = "Voice",
        description = "Speech-to-text & spoken replies"
    ),
    PLANNER(
        id = "planner",
        displayName = "Role 2 · Brain / Planner",
        shortLabel = "Planner",
        description = "Intent, routing & conversational questions"
    ),
    SCREEN_VISION(
        id = "screen_vision",
        displayName = "Role 3 · Vision Operator",
        shortLabel = "Vision",
        description = "Screenshot + @x,y visual analysis & tapping"
    ),
    DEVICE_CONTEXT(
        id = "device_context",
        displayName = "Role 4 · Device Context",
        shortLabel = "Context",
        description = "Local media index & semantic memory fallback"
    );

    companion object {
        fun fromId(raw: String): AgentRole? =
            values().firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) }
    }
}

data class RoleSlotConfig(
    val provider: String = "",
    val apiKey: String = "",
    val model: String = "",
    val baseUrl: String = ""
)

object AgentRoleConfig {
    private const val PREFS_NAME = "openjarvis_role_slots_prefs"
    private const val KEY_SLOTS_JSON = "role_slots_json"

    @Volatile
    private var cachedSlots: Map<AgentRole, RoleSlotConfig>? = null

    /**
     * Pure-JVM helper: masks an API key so raw secrets are never shown in UI or diagnostics.
     */
    fun maskApiKey(apiKey: String): String {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return ""
        return if (clean.length > 4) "...${clean.takeLast(4)}" else "****"
    }

    /**
     * Pure-JVM helper: trims model name and strips leading "models/" prefix for Gemini/Google providers.
     */
    fun normalizeModelForProvider(provider: String, rawModel: String): String {
        val clean = rawModel.trim()
        if (clean.isEmpty()) return ""
        val prov = provider.trim().lowercase(Locale.ROOT)
        val isGemini = prov.isEmpty() ||
            prov == DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO ||
            prov.contains("gemini") ||
            prov.contains("google")
        return if (isGemini) clean.removePrefix("models/").removePrefix("MODELS/") else clean
    }

    /**
     * Pure-JVM helper: resolves the effective config for [role].
     * - When the role's custom `apiKey` is non-blank, uses the custom slot (inheriting blank fields from primary).
     * - When the role's custom `apiKey` is blank, inherits `primaryConfig`'s key/baseUrl while still honoring
     *   any role-specific `model` (or `provider`) override.
     */
    fun resolveRoleConfig(
        role: AgentRole,
        slots: Map<AgentRole, RoleSlotConfig>,
        primaryConfig: RoleSlotConfig
    ): RoleSlotConfig {
        val primaryProv = primaryConfig.provider.trim()
        val primaryClean = RoleSlotConfig(
            provider = primaryProv,
            apiKey = primaryConfig.apiKey.trim(),
            model = normalizeModelForProvider(primaryProv, primaryConfig.model),
            baseUrl = primaryConfig.baseUrl.trim()
        )
        val slot = slots[role] ?: return primaryClean
        val customKey = slot.apiKey.trim()
        val customProv = slot.provider.trim()
        val customModel = slot.model.trim()
        val customBaseUrl = slot.baseUrl.trim()

        return if (customKey.isNotEmpty()) {
            val effProv = customProv.ifEmpty { primaryClean.provider }
            val effModelRaw = customModel.ifEmpty {
                if (effProv.equals(primaryClean.provider, ignoreCase = true)) primaryClean.model else ""
            }
            val effBaseUrl = customBaseUrl.ifEmpty {
                if (effProv.equals(primaryClean.provider, ignoreCase = true)) primaryClean.baseUrl else ""
            }
            RoleSlotConfig(
                provider = effProv,
                apiKey = customKey,
                model = normalizeModelForProvider(effProv, effModelRaw),
                baseUrl = effBaseUrl
            )
        } else {
            val effProv = customProv.ifEmpty { primaryClean.provider }
            val effModelRaw = customModel.ifEmpty { primaryClean.model }
            RoleSlotConfig(
                provider = effProv,
                apiKey = primaryClean.apiKey,
                model = normalizeModelForProvider(effProv, effModelRaw),
                baseUrl = primaryClean.baseUrl
            )
        }
    }

    /**
     * Pure-JVM helper: true when [role] has its own non-blank API key configured.
     */
    fun hasDedicatedSlot(role: AgentRole, slots: Map<AgentRole, RoleSlotConfig>): Boolean {
        return slots[role]?.apiKey?.trim()?.isNotEmpty() == true
    }

    /**
     * Pure-JVM helper: concise display summary for [role] with masked key (never exposes raw keys).
     */
    fun activeSlotSummary(
        role: AgentRole,
        slots: Map<AgentRole, RoleSlotConfig>,
        primaryConfig: RoleSlotConfig
    ): String {
        val resolved = resolveRoleConfig(role, slots, primaryConfig)
        val slot = slots[role]
        val hasCustomKey = hasDedicatedSlot(role, slots)
        val hasModelOverride = !hasCustomKey && slot?.model?.trim()?.isNotEmpty() == true
        val provLabel = resolved.provider.ifBlank { "auto" }
        val modelLabel = resolved.model.ifBlank { "default" }
        return when {
            hasCustomKey -> "Custom · $provLabel / $modelLabel (${maskApiKey(resolved.apiKey)})"
            hasModelOverride -> "Primary + model · $provLabel / $modelLabel"
            else -> "Primary · $provLabel / $modelLabel"
        }
    }

    /**
     * Converts a resolved [RoleSlotConfig] into a [DirectLlmClient.LlmConfig], preserving runtime options.
     */
    fun toLlmConfig(slot: RoleSlotConfig, base: DirectLlmClient.LlmConfig): DirectLlmClient.LlmConfig {
        val effProv = DirectLlmClient.resolveProvider(slot.provider.ifBlank { base.provider }, slot.apiKey)
        val effModel = normalizeModelForProvider(
            effProv,
            slot.model.ifBlank { DirectLlmClient.defaultModelForProvider(effProv) }
        )
        return base.copy(
            provider = effProv,
            apiKey = slot.apiKey.trim(),
            model = effModel,
            customBaseUrl = slot.baseUrl.ifBlank { base.customBaseUrl }
        )
    }

    fun loadAllSlots(context: Context): Map<AgentRole, RoleSlotConfig> {
        cachedSlots?.let { return it }
        val loaded = try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_SLOTS_JSON, null).orEmpty()
            if (raw.isBlank()) {
                emptyMap()
            } else {
                val obj = JSONObject(raw)
                val map = mutableMapOf<AgentRole, RoleSlotConfig>()
                for (role in AgentRole.values()) {
                    val entry = obj.optJSONObject(role.id) ?: continue
                    val cfg = RoleSlotConfig(
                        provider = entry.optString("provider", "").trim(),
                        apiKey = entry.optString("apiKey", "").trim(),
                        model = entry.optString("model", "").trim(),
                        baseUrl = entry.optString("baseUrl", "").trim()
                    )
                    if (cfg.provider.isNotEmpty() || cfg.apiKey.isNotEmpty() || cfg.model.isNotEmpty() || cfg.baseUrl.isNotEmpty()) {
                        map[role] = cfg
                    }
                }
                map
            }
        } catch (_: Throwable) {
            emptyMap()
        }
        cachedSlots = loaded
        return loaded
    }

    fun saveSlot(context: Context, role: AgentRole, slot: RoleSlotConfig) {
        val clean = RoleSlotConfig(
            provider = slot.provider.trim(),
            apiKey = slot.apiKey.trim(),
            model = slot.model.trim(),
            baseUrl = slot.baseUrl.trim()
        )
        val next = loadAllSlots(context).toMutableMap()
        if (clean.provider.isEmpty() && clean.apiKey.isEmpty() && clean.model.isEmpty() && clean.baseUrl.isEmpty()) {
            next.remove(role)
        } else {
            next[role] = clean
        }
        persistSlots(context, next)
    }

    fun clearSlot(context: Context, role: AgentRole) {
        val next = loadAllSlots(context).toMutableMap()
        next.remove(role)
        persistSlots(context, next)
    }

    fun resolveForContext(
        context: Context,
        role: AgentRole,
        primary: DirectLlmClient.LlmConfig
    ): DirectLlmClient.LlmConfig {
        val primarySlot = RoleSlotConfig(
            provider = primary.provider,
            apiKey = primary.apiKey,
            model = primary.model,
            baseUrl = primary.customBaseUrl
        )
        val resolved = resolveRoleConfig(role, loadAllSlots(context), primarySlot)
        return toLlmConfig(resolved, primary)
    }

    private fun persistSlots(context: Context, slots: Map<AgentRole, RoleSlotConfig>) {
        cachedSlots = slots.toMap()
        try {
            val root = JSONObject()
            for ((role, cfg) in slots) {
                root.put(
                    role.id,
                    JSONObject()
                        .put("provider", cfg.provider)
                        .put("apiKey", cfg.apiKey)
                        .put("model", cfg.model)
                        .put("baseUrl", cfg.baseUrl)
                )
            }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_SLOTS_JSON, root.toString()).apply()
        } catch (_: Throwable) {}
    }
}
