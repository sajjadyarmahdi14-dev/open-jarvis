package com.sajjad.jarvis

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * Pillar #2 (v8.0.0): Persistent Learning Memory (0 cloud tokens).
 * Stores preferred apps by category & people/relationship aliases in SharedPreferences JSON.
 */
object JarvisUserMemory {

    private const val PREFS_NAME = "jarvis_user_memory_prefs"
    private const val KEY_JSON = "memory_json"

    sealed class TeachingIntent {
        data class SetPreferredApp(val category: String, val appName: String) : TeachingIntent()
        data class SetRelationship(val alias: String, val personName: String) : TeachingIntent()
    }

    private val preferredApps: MutableMap<String, String> = LinkedHashMap()
    private val relationships: MutableMap<String, String> = LinkedHashMap()

    @Volatile
    private var loaded = false

    private val EN_ALWAYS_USE_RE = Regex(
        """^(?:always\s+)?use\s+(.+?)\s+for\s+(?:my\s+)?(.+?)(?:\s+app)?$""",
        RegexOption.IGNORE_CASE
    )
    private val EN_MY_CAT_APP_RE = Regex(
        """^(?:my\s+)?(.+?)\s+app\s+is\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val EN_NOT_OPEN_RE = Regex(
        """^not\s+.+?,\s*(?:open|use)\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val EN_REL_RE = Regex(
        """^(?:my\s+)?(boss|mom|mother|dad|father|brother|sister|wife|husband|partner|friend|girlfriend|boyfriend|manager|doctor)\s+is\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val FA_CAT_APP_RE = Regex(
        """^(?:اپ\s+)?(.+?)\s+(?:من\s+)?(.+?)\s+(?:هست|است)$"""
    )
    private val FA_USE_FOR_RE = Regex(
        """^برای\s+(.+?)\s+(?:همیشه\s+)?از\s+(.+?)\s+استفاده\s+کن$"""
    )
    private val FA_REL_RE = Regex(
        """^(رئیسم|رئیس\s+من|مادرم|مامانم|پدرم|بابام|برادرم|خواهرم|همسرم|دوستم)\s+(.+?)\s+(?:هست|است)$"""
    )

    private val FA_REL_CANONICAL = mapOf(
        "رئیسم" to "boss",
        "رئیس من" to "boss",
        "مادرم" to "mom",
        "مامانم" to "mom",
        "پدرم" to "dad",
        "بابام" to "dad",
        "برادرم" to "brother",
        "خواهرم" to "sister",
        "همسرم" to "partner",
        "دوستم" to "friend"
    )

    @Synchronized
    fun load(context: Context, force: Boolean = false) {
        if (loaded && !force) return
        try {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = sp.getString(KEY_JSON, "").orEmpty()
            if (raw.isNotBlank()) {
                loadFromJsonString(raw)
            }
        } catch (_: Throwable) {
        }
        loaded = true
    }

    @Synchronized
    fun save(context: Context) {
        try {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            sp.edit().putString(KEY_JSON, toJsonString()).apply()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun clearAll(context: Context? = null) {
        preferredApps.clear()
        relationships.clear()
        context?.let { save(it) }
    }

    @Synchronized
    fun setPreferredApp(category: String, appName: String, context: Context? = null) {
        val cat = DeviceAwarenessIndex.normalizeCategory(category) ?: category.trim().lowercase(Locale.ROOT)
        val app = appName.trim()
        if (cat.isEmpty() || app.isEmpty()) return
        preferredApps[cat] = app
        context?.let { save(it) }
    }

    @Synchronized
    fun setRelationship(alias: String, personName: String, context: Context? = null) {
        val key = alias.trim().lowercase(Locale.ROOT)
        val person = personName.trim()
        if (key.isEmpty() || person.isEmpty()) return
        relationships[key] = person
        context?.let { save(it) }
    }

    @Synchronized
    fun getPreferredApp(category: String): String? {
        val cat = DeviceAwarenessIndex.normalizeCategory(category) ?: category.trim().lowercase(Locale.ROOT)
        return preferredApps[cat]
    }

    @Synchronized
    fun getPreferredAppsSnapshot(): Map<String, String> = LinkedHashMap(preferredApps)

    @Synchronized
    fun getRelationshipsSnapshot(): Map<String, String> = LinkedHashMap(relationships)

    @Synchronized
    fun totalCount(): Int = preferredApps.size + relationships.size

    @Synchronized
    fun toJsonString(): String {
        val root = JSONObject()
        val appsObj = JSONObject()
        for ((k, v) in preferredApps) appsObj.put(k, v)
        val relObj = JSONObject()
        for ((k, v) in relationships) relObj.put(k, v)
        root.put("preferredApps", appsObj)
        root.put("relationships", relObj)
        return root.toString()
    }

    @Synchronized
    fun loadFromJsonString(json: String) {
        preferredApps.clear()
        relationships.clear()
        val root = JSONObject(json)
        val appsObj = root.optJSONObject("preferredApps")
        if (appsObj != null) {
            val keys = appsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = appsObj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) preferredApps[k.lowercase(Locale.ROOT)] = v
            }
        }
        val relObj = root.optJSONObject("relationships")
        if (relObj != null) {
            val keys = relObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = relObj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) relationships[k.lowercase(Locale.ROOT)] = v
            }
        }
    }

    /**
     * Zero-token parser for teaching commands such as:
     * - "always use Spotify for music"
     * - "my music app is Spotify"
     * - "my boss is Ali"
     * - "رئیسم علی هست"
     */
    fun parseTeachingCommand(rawText: String): TeachingIntent? {
        val clean = rawText.trim()
            .replace(Regex("""^(?:hey\s+)?jarvis[,:\s]+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:هی\s+)?جارویس[،,:\s]+"""), "")
            .trim()
        if (clean.isEmpty()) return null

        EN_ALWAYS_USE_RE.matchEntire(clean)?.let { m ->
            val app = m.groupValues[1].trim()
            val catRaw = m.groupValues[2].trim()
            val cat = DeviceAwarenessIndex.normalizeCategory(catRaw) ?: return@let
            return TeachingIntent.SetPreferredApp(cat, app)
        }
        EN_MY_CAT_APP_RE.matchEntire(clean)?.let { m ->
            val catRaw = m.groupValues[1].trim()
            val app = m.groupValues[2].trim()
            val cat = DeviceAwarenessIndex.normalizeCategory(catRaw) ?: return@let
            return TeachingIntent.SetPreferredApp(cat, app)
        }
        EN_REL_RE.matchEntire(clean)?.let { m ->
            val alias = m.groupValues[1].trim().lowercase(Locale.ROOT)
            val person = m.groupValues[2].trim()
            if (person.isNotBlank()) return TeachingIntent.SetRelationship(alias, person)
        }
        FA_USE_FOR_RE.matchEntire(clean)?.let { m ->
            val catRaw = m.groupValues[1].trim()
            val app = m.groupValues[2].trim()
            val cat = DeviceAwarenessIndex.normalizeCategory(catRaw) ?: return@let
            return TeachingIntent.SetPreferredApp(cat, app)
        }
        FA_REL_RE.matchEntire(clean)?.let { m ->
            val rawAlias = m.groupValues[1].trim()
            val person = m.groupValues[2].trim()
            val canonical = FA_REL_CANONICAL[rawAlias] ?: rawAlias
            if (person.isNotBlank()) return TeachingIntent.SetRelationship(canonical, person)
        }
        FA_CAT_APP_RE.matchEntire(clean)?.let { m ->
            val catRaw = m.groupValues[1].trim()
            val app = m.groupValues[2].trim()
            val cat = DeviceAwarenessIndex.normalizeCategory(catRaw) ?: return@let
            return TeachingIntent.SetPreferredApp(cat, app)
        }
        EN_NOT_OPEN_RE.matchEntire(clean)?.let { m ->
            val app = m.groupValues[1].trim()
            if (app.isNotBlank()) {
                val cat = DeviceAwarenessIndex.inferCategory(app, app)
                if (cat != "other") return TeachingIntent.SetPreferredApp(cat, app)
            }
        }
        return null
    }

    /**
     * Resolves learned relationship aliases inside a user goal:
     * e.g. "message my boss" -> "message Ali"
     */
    fun resolveAliasesInGoal(
        goal: String,
        aliasMap: Map<String, String> = getRelationshipsSnapshot()
    ): String {
        if (goal.isBlank() || aliasMap.isEmpty()) return goal
        var out = goal
        for ((alias, person) in aliasMap) {
            val escaped = Regex.escape(alias.trim())
            out = out.replace(Regex("""\bmy\s+$escaped\b""", RegexOption.IGNORE_CASE), person)
            out = out.replace(Regex("""\b$escaped\b""", RegexOption.IGNORE_CASE), person)
            // Also resolve common Persian possessive aliases when canonical key is stored
            val faWords = FA_REL_CANONICAL.entries.filter { it.value.equals(alias, ignoreCase = true) }.map { it.key }
            for (fw in faWords) {
                out = out.replace(fw, person)
            }
        }
        return out
    }
}
