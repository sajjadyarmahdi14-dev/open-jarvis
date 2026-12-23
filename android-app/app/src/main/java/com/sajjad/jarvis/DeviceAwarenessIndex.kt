package com.sajjad.jarvis

import android.content.Context
import android.content.Intent
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pillar #1 (v8.0.0): Full On-Device Awareness Index (0 cloud tokens).
 * Scans & caches ALL launchable apps locally with inferred categories so app resolution
 * never hardcodes specific vendor apps (e.g. YouTube Music) and always respects JarvisUserMemory.
 */
object DeviceAwarenessIndex {

    data class AppEntry(
        val label: String,
        val packageName: String,
        val category: String
    )

    sealed class ResolutionResult {
        data class Exact(val app: AppEntry) : ResolutionResult()
        data class Ambiguous(val category: String, val options: List<AppEntry>) : ResolutionResult()
        object None : ResolutionResult()
    }

    val CATEGORY_KEYWORDS: Map<String, List<String>> = mapOf(
        "music" to listOf("music", "spotify", "soundcloud", "deezer", "tidal", "audio", "player", "mp3", "radio", "موزیک", "آهنگ", "موسیقی"),
        "video" to listOf("video", "youtube", "netflix", "vimeo", "twitch", "movie", "vlc", "mxplayer", "ویدیو", "فیلم"),
        "browser" to listOf("browser", "chrome", "firefox", "edge", "brave", "opera", "safari", "مرورگر"),
        "messaging" to listOf("telegram", "whatsapp", "signal", "messenger", "messages", "sms", "discord", "slack", "پیام", "تلگرام", "واتساپ"),
        "camera" to listOf("camera", "cam", "دوربین"),
        "gallery" to listOf("gallery", "photos", "album", "media", "گالری", "عکس"),
        "notes" to listOf("notes", "note", "keep", "notion", "obsidian", "یادداشت"),
        "social" to listOf("instagram", "tiktok", "twitter", "threads", "facebook", "reddit", "snapchat", "linkedin", "اینستاگرام", "اجتماعی"),
        "files" to listOf("files", "file", "explorer", "manager", "drive", "فایل"),
        "settings" to listOf("settings", "preferences", "تنظیمات")
    )

    private val CATEGORY_ALIASES: Map<String, String> = mapOf(
        "music" to "music", "songs" to "music", "audio" to "music", "موزیک" to "music", "آهنگ" to "music", "موسیقی" to "music",
        "video" to "video", "videos" to "video", "movies" to "video", "ویدیو" to "video", "فیلم" to "video",
        "browser" to "browser", "web" to "browser", "internet" to "browser", "مرورگر" to "browser",
        "messaging" to "messaging", "messages" to "messaging", "chat" to "messaging", "پیام" to "messaging", "پیام‌رسان" to "messaging",
        "camera" to "camera", "cam" to "camera", "دوربین" to "camera",
        "gallery" to "gallery", "photos" to "gallery", "گالری" to "gallery", "عکس‌ها" to "gallery",
        "notes" to "notes", "note" to "notes", "یادداشت" to "notes",
        "social" to "social", "شبکه اجتماعی" to "social",
        "files" to "files", "file manager" to "files", "فایل" to "files",
        "settings" to "settings", "تنظیمات" to "settings"
    )

    @Volatile
    var cachedApps: List<AppEntry> = emptyList()
        private set

    private val refreshInFlight = AtomicBoolean(false)
    private val bgExecutor = Executors.newSingleThreadExecutor()

    /**
     * Pure-JVM category inference for any installed app based on label & packageName.
     */
    fun inferCategory(label: String, packageName: String): String {
        val hay = "${label.trim().lowercase(Locale.ROOT)} ${packageName.trim().lowercase(Locale.ROOT)}"
        for ((cat, words) in CATEGORY_KEYWORDS) {
            if (words.any { hay.contains(it) }) return cat
        }
        return "other"
    }

    /**
     * Pure-JVM category normalization (e.g. "songs" -> "music", "مرورگر" -> "browser").
     */
    fun normalizeCategory(raw: String): String? {
        val clean = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("""\b(?:app|application|my|the|default|preferred)\b"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (clean.isEmpty()) return null
        CATEGORY_ALIASES[clean]?.let { return it }
        return CATEGORY_ALIASES.entries.firstOrNull { (k, _) -> clean == k || clean.contains(k) }?.value
    }

    /**
     * Pure-JVM smart app resolution across ALL installed apps + JarvisUserMemory preferences.
     * NEVER hardcodes a specific vendor app (e.g. YouTube Music).
     */
    fun resolveBestAppForQuery(
        query: String,
        apps: List<AppEntry>,
        preferredByCategory: Map<String, String> = emptyMap()
    ): ResolutionResult {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty() || apps.isEmpty()) return ResolutionResult.None

        // 1. If query maps directly to a category (e.g. "music", "music app", "browser")
        val cat = normalizeCategory(q)
        val isPureCategoryQuery = cat != null && (
            q == cat ||
            CATEGORY_ALIASES.keys.any { q == it || q == "$it app" || q == "my $it app" || q == "اپ $it" }
        )
        if (isPureCategoryQuery && cat != null) {
            // Check saved user preference first
            val pref = preferredByCategory[cat]?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (pref.isNotEmpty()) {
                val prefMatch = apps.firstOrNull {
                    it.label.equals(pref, ignoreCase = true) ||
                        it.packageName.equals(pref, ignoreCase = true) ||
                        it.label.lowercase(Locale.ROOT).contains(pref)
                }
                if (prefMatch != null) return ResolutionResult.Exact(prefMatch)
            }
            // Exact label match (e.g. an app literally named "Music")
            val exactLabel = apps.firstOrNull { it.label.equals(cat, ignoreCase = true) }
            if (exactLabel != null) return ResolutionResult.Exact(exactLabel)

            // Otherwise check all apps in that category
            val inCat = apps.filter { it.category == cat }
            return when {
                inCat.size == 1 -> ResolutionResult.Exact(inCat.first())
                inCat.size > 1 -> ResolutionResult.Ambiguous(cat, inCat.take(4))
                else -> ResolutionResult.None
            }
        }

        // 2. Exact label match across ALL installed apps
        apps.firstOrNull { it.label.equals(q, ignoreCase = true) }?.let {
            return ResolutionResult.Exact(it)
        }
        // 3. Exact package match
        apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }?.let {
            return ResolutionResult.Exact(it)
        }
        // 4. Starts-with or contains match
        val partial = apps.filter {
            it.label.lowercase(Locale.ROOT).contains(q)
        }
        return when {
            partial.size == 1 -> ResolutionResult.Exact(partial.first())
            partial.size > 1 -> {
                val shortest = partial.minByOrNull { it.label.length } ?: partial.first()
                ResolutionResult.Exact(shortest)
            }
            else -> ResolutionResult.None
        }
    }

    /**
     * Compact device-awareness snippet (max ~40 tokens / ~160 chars) injected ONLY
     * when the goal references a known app category or learned relationship alias.
     */
    fun buildRelevantSnippet(
        goal: String,
        apps: List<AppEntry> = cachedApps,
        preferredApps: Map<String, String> = JarvisUserMemory.getPreferredAppsSnapshot(),
        relationships: Map<String, String> = JarvisUserMemory.getRelationshipsSnapshot()
    ): String {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return ""
        val parts = mutableListOf<String>()

        // Relevant category app choices
        val cat = normalizeCategory(g)
        if (cat != null) {
            val pref = preferredApps[cat]
            val choices = apps.filter { it.category == cat }.map { it.label }.distinct().take(3)
            if (!pref.isNullOrBlank()) {
                parts.add("PREF($cat)=$pref")
            } else if (choices.isNotEmpty()) {
                parts.add("APPS($cat)=${choices.joinToString(",")}")
            }
        }

        // Relevant known contacts/relationships
        val matchedPeople = relationships.entries
            .filter { (alias, _) -> g.contains(alias.lowercase(Locale.ROOT)) }
            .take(2)
            .map { (alias, person) -> "$alias=$person" }
        if (matchedPeople.isNotEmpty()) {
            parts.add("PEOPLE(${matchedPeople.joinToString(",")})")
        }

        val joined = parts.joinToString("; ")
        return if (joined.length > 160) joined.take(160) else joined
    }

    /**
     * Async local scan of ALL launchable apps on device (0 cloud tokens).
     */
    fun refreshAsync(context: Context, force: Boolean = false) {
        if (!force && cachedApps.isNotEmpty()) return
        if (!refreshInFlight.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        bgExecutor.execute {
            try {
                val pm = appCtx.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = pm.queryIntentActivities(intent, 0)
                val entries = resolved.mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty()) return@mapNotNull null
                    val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                    AppEntry(
                        label = label,
                        packageName = pkg,
                        category = inferCategory(label, pkg)
                    )
                }.distinctBy { it.packageName }
                cachedApps = entries
            } catch (_: Throwable) {
            } finally {
                refreshInFlight.set(false)
            }
        }
    }
}
