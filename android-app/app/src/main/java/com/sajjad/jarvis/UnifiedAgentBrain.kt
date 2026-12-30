package com.sajjad.jarvis

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.sajjad.jarvis.router.NlpNormalizer
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale

/**
 * Unified Screen-First JSON Agent Brain (v6.0.0).
 *
 * Replaces fragile raw-tag LLM replies (e.g. stray "[OPENCAMERA]") with:
 * 1. Strict raw bracket-tag sanitization (`stripRawActionTags`) so internal tokens never leak into chat or TTS.
 * 2. Fast zero-LLM EN/FA handlers for everyday screen queries & controls ("where am I", "switch camera", "enter", "type ...").
 * 3. Structured JSON decision parser & executor with live redacted `AlwaysOnScreenContext` and animated `GhostCursorOverlay`.
 */
object UnifiedAgentBrain {

    private val RAW_BRACKET_ACTION_RE = Regex(
        """\[\s*(?:OPEN_?CAMERA|OPEN_?APP|OPEN_?URL|SWITCH_?CAMERA|FLIP_?CAMERA|TAKE_?PHOTO|TAP|TYPE|SWIPE|SCROLL|BACK|HOME|ENTER|PRESS_?ENTER|HIGHLIGHT|DRAW_?SHAPE|ACTION|CMD|TOOL|CALL|SYSTEM)(?:\s*:[^\]]*)?\s*\]""",
        RegexOption.IGNORE_CASE
    )
    private val GENERIC_UPPER_TAG_RE = Regex("""\[[A-Z][A-Z0-9_]{2,28}\]""")

    val VALID_ACTIONS = setOf(
        "none", "tap", "tap_xy", "tap_label", "long_press", "double_tap", "swipe", "scroll",
        "drag", "type", "press_enter", "open_app", "open_camera", "switch_camera",
        "take_photo", "back", "home", "recents", "highlight", "draw_shape", "tap_sequence", "wait", "done"
    )

    /** 0 = no artificial step cap; runs until done, stopped, network loss, or stall guard triggers. */
    const val MAX_STEPS = 0
    val abortRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    val duplicateGuardResetCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun resetDuplicateGuardState() {
        duplicateGuardResetCounter.incrementAndGet()
    }
    const val MAX_CONSECUTIVE_STALLS = 3
    const val AGENT_MAX_OUTPUT_TOKENS = 384
    const val MAX_INDEXED_NODES = 42
    const val MIN_NODES_SKIP_VISION = 6
    const val MAX_HISTORY_LINES = 3
    const val MIN_LLM_CALL_GAP_MS = 2500L
    const val COMPOUND_SETTLE_DELAY_MS = 420L
    const val APP_LOAD_WAIT_MAX_MS = 2500L
    const val APP_LOAD_POLL_INTERVAL_MS = 250L
    const val POPUP_DISMISS_SETTLE_MS = 400L
    const val CAMERA_CAPTURE_WAIT_MS = 1050L

    val POPUP_DISMISS_LABELS = listOf(
        "close", "dismiss", "not now", "no thanks", "skip", "maybe later",
        "بستن", "رد کردن", "بعداً", "بعدا", "نه ممنون"
    )
    val POPUP_DISMISS_ID_HINTS = listOf(
        "btn_close", "close_button", "dismiss_button", "cancel_button", "btn_dismiss", "close_btn", "skip_button"
    )
    val CAMERA_SHUTTER_KEYWORDS = listOf(
        "shutter", "capture", "take_photo", "take photo", "take picture",
        "photo_button", "btn_shutter", "camera_button", "capture_button", "عکس", "دوربین"
    )
    private val LOADING_PLACEHOLDER_LABELS = setOf(
        "loading", "loading...", "please wait", "در حال بارگذاری", "صبر کنید"
    )

    fun isScreenContentReady(
        items: List<ScreenItem>,
        currentPackage: String = "",
        expectedPackage: String = ""
    ): Boolean {
        if (items.isEmpty()) return false
        if (expectedPackage.isNotBlank() && currentPackage.isNotBlank() &&
            !currentPackage.equals(expectedPackage, ignoreCase = true)
        ) {
            return false
        }
        val meaningful = items.count { item ->
            val lbl = item.label.trim().lowercase(Locale.ROOT)
            lbl.length >= 2 && lbl !in LOADING_PLACEHOLDER_LABELS
        }
        return meaningful >= 3
    }

    fun isPopupDismissNode(text: String, contentDesc: String, viewId: String = ""): Boolean {
        val t = text.trim().lowercase(Locale.ROOT)
        val d = contentDesc.trim().lowercase(Locale.ROOT)
        val vid = viewId.trim().lowercase(Locale.ROOT)
        if (POPUP_DISMISS_LABELS.any { kw ->
                (t.isNotEmpty() && t.length <= 24 && (t == kw || t.startsWith("$kw ") || t.contains(" $kw"))) ||
                    (d.isNotEmpty() && d.length <= 24 && (d == kw || d.startsWith("$kw ") || d.contains(" $kw")))
            }
        ) {
            return true
        }
        return vid.isNotEmpty() && POPUP_DISMISS_ID_HINTS.any { vid.contains(it) }
    }

    fun findDismissPopupItem(items: List<ScreenItem>): ScreenItem? {
        return items.firstOrNull { isPopupDismissNode(it.label, "", it.label) }
    }

    fun isCameraShutterLabel(rawLabel: String, viewId: String = ""): Boolean {
        val combined = "${rawLabel.trim()} ${viewId.trim()}".lowercase(Locale.ROOT)
        if (combined.isBlank()) return false
        return CAMERA_SHUTTER_KEYWORDS.any { combined.contains(it) }
    }

    fun goalWantsPhotoCapture(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        return g.contains("take a photo") || g.contains("take photo") ||
            g.contains("take a picture") || g.contains("capture photo") ||
            g.contains("snap a photo") || g.contains("عکس بگیر") ||
            g.contains("عکس بنداز") || g == "photo"
    }

    fun isCaptureConfirmed(
        beforeId: Long,
        afterId: Long,
        beforeSec: Long,
        afterSec: Long
    ): Boolean {
        if (afterId > 0L && afterId != beforeId) return true
        return afterId > 0L && beforeSec > 0L && afterSec >= beforeSec
    }

    fun shouldAllowDuplicateFallback(duplicateHits: Int, fallbackAlreadyTried: Boolean): Boolean {
        return !fallbackAlreadyTried && duplicateHits >= 1
    }

    val LIKE_KEYWORDS = listOf("like", "heart", "favorite", "favourite", "پسندیدن", "لایک")
    val NAV_TAB_EXCLUSIONS = listOf(
        "explore", "search", "home", "profile", "reels", "shorts",
        "inbox", "messages", "notifications", "shop", "discover",
        "جستجو", "کاوش", "خانه", "پروفایل"
    )

    /**
     * Pure-JVM music playback query extractor (v8.7.0).
     * Extracts song query from "jarvis play dreams", "play the song dreams", "آهنگ dreams پخش کن", etc.
     * Returns null for non-playback commands or bare "play".
     */
    fun parsePlaySongQuery(rawText: String): String? {
        val norm = rawText.trim()
            .replace(Regex("""(?i)^(?:hey\s+|hi\s+|ok\s+)?jarvis[,:\s]+"""), "")
            .replace(Regex("""^(?:هی\s+|سلام\s+)?جارویس[،,:\s]+"""), "")
            .replace(Regex("""[.!?،؟]+$"""), "")
            .trim()
        if (norm.isBlank()) return null

        val faMatch = Regex("""^(?:آهنگ|موزیک|ترانه)\s+(.+?)\s*(?:رو\s*)?(?:پخش کن|بزار|بگذار|پلی کن)$""").find(norm)
            ?: Regex("""^(?:پخش|پلی کن)\s+(?:آهنگ|موزیک|ترانه)\s+(.+)$""").find(norm)
        if (faMatch != null) {
            val q = faMatch.groupValues[1].trim()
            return if (q.length >= 2) q else null
        }

        val low = norm.lowercase(Locale.ROOT)
        if (!low.startsWith("play ")) return null
        var rest = norm.substring(5).trim()
        rest = rest
            .replace(Regex("""(?i)^(?:the\s+)?(?:song|track|music|single)\s+"""), "")
            .replace(Regex("""(?i)^a\s+song\s+(?:called\s+)?"""), "")
            .trim()
        val restLow = rest.lowercase(Locale.ROOT)
        if (restLow in DEMONSTRATIVE_PLAY_TERMS || restLow.startsWith("this ") || restLow.startsWith("that ")) {
            return null
        }
        return if (rest.length >= 2) rest else null
    }

    val LOCAL_MEDIA_PLAYER_HINTS = listOf(
        "mxtech", "vlc", "miui.video", "videoplayer", "gallery", "photos", "player", "kmplayer", "mpv"
    )
    val DEMONSTRATIVE_PLAY_TERMS = setOf(
        "this movie", "this video", "this song", "this track", "this one", "this",
        "the movie", "the video", "it",
        "این فیلم", "این ویدیو", "این آهنگ", "اینو", "این", "پلی کن", "پخشش کن"
    )
    private val EXPLICIT_TYPE_VERBS = listOf(
        "type ", "write ", "replace ", "edit ", "say ", "reply ",
        "بنویس", "تایپ", "جایگزین", "ریپلای", "ویرایش"
    )

    fun isDemonstrativeOrCurrentAppPlay(goal: String, foregroundPkg: String = ""): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        val pkgLow = foregroundPkg.trim().lowercase(Locale.ROOT)
        val hasDemoPhrase = DEMONSTRATIVE_PLAY_TERMS.any { g.contains(it) }
        if (hasDemoPhrase && (g.contains("play") || g.contains("پلی") || g.contains("پخش"))) return true
        val inLocalPlayer = pkgLow.isNotEmpty() && LOCAL_MEDIA_PLAYER_HINTS.any { pkgLow.contains(it) }
        val genericPlay = g in setOf("play", "play it", "play this", "پلی کن", "پخش کن", "پخشش کن")
        return inLocalPlayer && (genericPlay || hasDemoPhrase)
    }

    fun buildSongNotFoundQuestion(query: String, isFa: Boolean): String {
        val q = query.trim().take(40)
        return if (isFa) {
            "«$q» توی موزیک یا ویدیوهای گوشی پیدا نشد. می‌خوای توی YouTube Music، Spotify یا YouTube جستجوش کنم؟"
        } else {
            "I couldn't find '$q' in your local music/videos. Want me to search YouTube Music, Spotify, or YouTube?"
        }
    }

    /**
     * v9.0.0 Role 3 Vision-First trigger: engages screenshot + @x,y Vision Operator
     * on visual/spatial UI questions or tricky icons, or when accessibility nodes are sparse (< 4).
     */
    val VISION_FIRST_KEYWORDS: List<String> = listOf(
        "keyboard", "language", "icon", "button", "color", "colour", "corner",
        "top", "bottom", "left", "right",
        "زبان", "کیبورد", "آیکون", "گوشه", "چپ", "راست", "بالا", "پایین", "کجا"
    )

    fun shouldPreferVisionForGoal(goal: String, elementCount: Int): Boolean {
        if (elementCount < 4) return true
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        return VISION_FIRST_KEYWORDS.any { g.contains(it) }
    }

    fun shouldProtectExistingComposeText(existingFieldText: String, goal: String): Boolean {
        if (existingFieldText.trim().isEmpty()) return false
        val g = goal.trim().lowercase(Locale.ROOT)
        return EXPLICIT_TYPE_VERBS.none { g.contains(it) }
    }

    fun goalWantsLike(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        return g == "like" || g.contains("like this") || g.contains("like the video") ||
            g.contains("like video") || g.contains("like reel") || g.contains("like post") ||
            g.contains("heart this") || g.contains("لایک") || g.contains("بپسند")
    }

    fun isSafeLikeCandidate(label: String, viewId: String = ""): Boolean {
        val combined = "${label.trim()} ${viewId.trim()}".lowercase(Locale.ROOT)
        if (combined.isBlank()) return false
        if (NAV_TAB_EXCLUSIONS.any { combined.contains(it) }) return false
        return LIKE_KEYWORDS.any { combined.contains(it) }
    }

    fun computeMediaDoubleTapPoint(screenWidth: Int, screenHeight: Int): Pair<Float, Float> {
        val sw = screenWidth.coerceAtLeast(100)
        val sh = screenHeight.coerceAtLeast(100)
        return (sw / 2f) to (sh * 0.45f)
    }

    fun buildRichScreenSignature(
        packageName: String,
        windowId: Int,
        elementCount: Int,
        compactTree: String
    ): String {
        return "${packageName.trim()}|w=$windowId|n=$elementCount|h=${compactTree.hashCode()}"
    }

    fun shouldSkipUnchangedScreenLlmCall(
        currentScreenSig: String,
        lastFailedScreenSig: String,
        consecutiveFailures: Int
    ): Boolean {
        return currentScreenSig.isNotBlank() &&
            currentScreenSig == lastFailedScreenSig &&
            consecutiveFailures >= 1
    }

    private val CAMERA_PKG_HINTS = listOf(
        "camera", "miui.camera", "sec.android.app.camera", "googlecamera", "opencamera"
    )
    private val GALLERY_APP_HINTS = listOf(
        "gallery", "photos", "videos", "media", "album", "گالری", "عکس‌ها"
    )
    private val EXPLICIT_GALLERY_GOAL_HINTS = listOf(
        "gallery", "photos", "saved", "album", "گالری", "عکس‌های ذخیره"
    )
    private val LABEL_SYNONYMS = mapOf(
        "video" to listOf("video", "videos", "ویدیو", "فیلم"),
        "photo" to listOf("photo", "photos", "عکس", "تصویر"),
        "search" to listOf("search", "جستجو"),
        "send" to listOf("send", "ارسال"),
        "download" to listOf("download", "دانلود")
    )

    fun isCameraPackage(pkg: String?): Boolean {
        val low = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return low.isNotBlank() && CAMERA_PKG_HINTS.any { low.contains(it) }
    }

    /**
     * Prevents the LLM from launching Gallery/Photos when the user is inside Camera and asks to
     * switch to video/photo mode (e.g. 'swipe to video', 'go to videos').
     */
    fun shouldBlockGalleryLaunchFromCamera(currentPkg: String, targetApp: String, goal: String): Boolean {
        if (!isCameraPackage(currentPkg)) return false
        val targetLow = targetApp.trim().lowercase(Locale.ROOT)
        val triesGallery = GALLERY_APP_HINTS.any { targetLow.contains(it) }
        if (!triesGallery) return false
        val goalLow = goal.trim().lowercase(Locale.ROOT)
        val userExplicitlyAskedGallery = EXPLICIT_GALLERY_GOAL_HINTS.any { goalLow.contains(it) }
        return !userExplicitlyAskedGallery
    }

    fun friendlyAppLabel(packageName: String): String {
        val low = packageName.lowercase(Locale.ROOT)
        return when {
            isCameraPackage(low) -> "Camera"
            low.contains("chrome") -> "Chrome"
            low.contains("youtube") -> "YouTube"
            low.contains("telegram") -> "Telegram"
            low.contains("instagram") -> "Instagram"
            low.contains("gallery") || low.contains("photos") -> "Gallery"
            low.contains("googlequicksearchbox") -> "Google"
            low.contains("settings") -> "Settings"
            packageName.isBlank() -> "Unknown"
            else -> packageName.substringAfterLast('.').replaceFirstChar { it.uppercase(Locale.ROOT) }
        }
    }

    /**
     * Compresses verbose accessibility JSON/dumps into ultra-short indexed tokens
     * (e.g. `1:Video[c] 2:Photo[c] 3:Shutter[c]`) for 4x-8x token savings.
     */
    fun compressScreenTree(rawScreenJson: String, maxItems: Int = MAX_INDEXED_NODES): String {
        if (rawScreenJson.isBlank()) return ""
        val quoted = Regex("""["']([^"',:{}\[\]]{1,26})["']""").findAll(rawScreenJson)
            .map { it.groupValues[1].trim() }
            .filter { tok ->
                val low = tok.lowercase(Locale.ROOT)
                tok.isNotBlank() &&
                    low !in setOf("app", "elements", "text", "label", "desc", "id", "bounds", "true", "false", "null", "clickable", "node", "package") &&
                    !low.startsWith("com.") && !low.startsWith("android.") && !low.contains(":id/")
            }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(maxItems)
            .toList()
        if (quoted.isEmpty()) {
            return rawScreenJson.replace(Regex("""\s+"""), " ").trim().take(280)
        }
        return quoted.mapIndexed { idx, tok -> "${idx + 1}:$tok" }.joinToString(" ")
    }

    fun expandSynonyms(rawNeedle: String): List<String> {
        val low = rawNeedle.trim().lowercase(Locale.ROOT)
        if (low.isBlank()) return emptyList()
        val group = LABEL_SYNONYMS.values.firstOrNull { list -> list.any { low.contains(it) || it == low } }
        return (listOf(low) + (group ?: emptyList())).distinct()
    }

    private val LAUNCH_CHAIN_BLOCK_WORDS = setOf(
        "and", "then", "search", "find", "message", "send", "play", "download",
        "type", "swipe", "scroll", "tap", "click", "call", "write", "ask",
        "video", "videos", "photo", "photos", "image", "images", "timer", "record",
        "و", "بعد", "بگو", "پیام", "جستجو", "سرچ", "دانلود", "تایپ", "پخش", "بزن", "برو", "ویدیو", "عکس"
    )

    private val PERSIAN_APP_ALIASES = mapOf(
        "تلگرام" to "Telegram",
        "کروم" to "Chrome",
        "دوربین" to "Camera",
        "واتساپ" to "WhatsApp",
        "اینستاگرام" to "Instagram",
        "یوتیوب" to "YouTube",
        "تنظیمات" to "Settings",
        "گالری" to "Gallery",
        "یادداشت" to "Notes",
        "تقویم" to "Calendar",
        "موزیک" to "Music",
        "ساعت" to "Clock"
    )

    fun normalizeAppAlias(rawApp: String): String {
        val clean = rawApp.trim().replace(Regex("""[?!.,،؟]+$"""), "").trim()
        return PERSIAN_APP_ALIASES[clean] ?: clean.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }

    /**
     * Returns the target app name ONLY for pure single-clause app launches (e.g. "open telegram",
     * "تلگرام رو باز کن"). Rejects any multi-step/chained command so complex goals still go to the LLM.
     */
    fun parsePureAppLaunchTarget(rawCommand: String): String? {
        var clean = rawCommand.trim()
            .replace(Regex("""[?!.,،؟]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (clean.isBlank()) return null

        // Strip optional leading wake word / politeness
        clean = clean.replace(Regex("""^(?:hey\s+|ok\s+|hi\s+)?(?:jarvis|جارویس)\s+""", RegexOption.IGNORE_CASE), "").trim()
        clean = clean.replace(Regex("""^please\s+""", RegexOption.IGNORE_CASE), "").trim()

        val tokens = clean.lowercase(Locale.ROOT).split(" ")
        if (tokens.any { it in LAUNCH_CHAIN_BLOCK_WORDS }) return null

        val enMatch = Regex("""^(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app)?$""", RegexOption.IGNORE_CASE).find(clean)
        if (enMatch != null) {
            val target = normalizeAppAlias(enMatch.groupValues[1])
            return target.takeIf { it.isNotBlank() && it.length <= 28 }
        }
        val faSuffix = Regex("""^(?:برنامه\s+)?(.+?)\s+(?:رو|را)?\s*باز\s*کن$""").find(clean)
        if (faSuffix != null) {
            val target = normalizeAppAlias(faSuffix.groupValues[1])
            return target.takeIf { it.isNotBlank() && it.length <= 28 }
        }
        val faPrefix = Regex("""^باز\s*کن\s+(?:برنامه\s+)?(.+)$""").find(clean)
        if (faPrefix != null) {
            val target = normalizeAppAlias(faPrefix.groupValues[1])
            return target.takeIf { it.isNotBlank() && it.length <= 28 }
        }
        return null
    }

    /**
     * Detects `"open <app> and <rest>"` so the leading app launch runs in 0 tokens before calling the LLM.
     */
    fun splitLeadingAppLaunchGoal(goal: String): Pair<String, String>? {
        val m = Regex("""^(?:open|launch|start)\s+(?:the\s+)?([a-zA-Z0-9\s]{2,22}?)\s+(?:and|then)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(goal.trim()) ?: return null
        val app = normalizeAppAlias(m.groupValues[1])
        val rest = m.groupValues[2].trim()
        return if (app.isNotBlank() && rest.isNotBlank()) app to rest else null
    }

    /**
     * Maps HTTP codes and raw errors into crisp, honest short labels for Dynamic Island & Sticker Pilot.
     */
    fun formatShortErrorReason(httpCode: Int, errorMessage: String?): String {
        val low = errorMessage?.lowercase(Locale.ROOT).orEmpty()
        return when {
            httpCode == 429 || low.contains("429") || low.contains("rate") || low.contains("quota") -> "Rate limit (429)"
            httpCode == 401 || httpCode == 403 || low.contains("api key") || low.contains("unauthorized") || low.contains("forbidden") -> "API key error"
            httpCode == 404 || low.contains("not found") || low.contains("model_not_found") -> "Model not found (404)"
            httpCode == 408 || low.contains("timeout") || low.contains("timed out") || low.contains("sockettimeout") || low.contains("interruptedio") -> "Timed out"
            low.contains("offline") || low.contains("unable to resolve") || low.contains("network") || low.contains("connect") -> "Offline"
            low.contains("empty output") || low.contains("empty response") -> "Empty AI reply"
            low.contains("cooldown") || low.contains("cooling down") -> "Rate limit (429)"
            else -> "No reply from AI"
        }
    }

    /**
     * Glides StickerPilotOverlay onto the real visible icon/button bounds matching [label] on screen
     * (falling back to a subtle upper-right corner glide only when the label is not on screen).
     */
    /** v7.0.0: StickerPilotOverlay permanently removed; kept as no-op for API compatibility. */
    fun glideStickerToVisibleLabelOrFallback(context: Context, label: String, statusText: String): Boolean = false


    /**
     * Universal app-agnostic zero-token in-app actions (v6.8.0).
     */
    sealed class FastAction {
        data class Scroll(val direction: String) : FastAction()
        data class Swipe(val direction: String) : FastAction()
        object Back : FastAction()
        object Home : FastAction()
        data class TypeText(val text: String, val submit: Boolean) : FastAction()
        object PressEnter : FastAction()
        object Like : FastAction()
        object OpenComments : FastAction()
    }

    private val FAST_COMPLEX_BLOCK_WORDS = setOf(
        "when", "if", "after", "until", "while", "then", "find", "open", "launch", "download",
        "وقتی", "اگر", "بعد", "تا", "پیدا", "باز", "دانلود"
    )

    /**
     * Parses simple single-clause universal gestures & input commands (EN + FA) for instant
     * zero-token execution. Returns null for complex/multi-step goals so UnifiedAgentBrain handles them.
     */
    fun parseFastInAppAction(rawCommand: String): FastAction? {
        var clean = rawCommand.trim()
            .replace(Regex("""[?!.,،؟]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (clean.isBlank()) return null

        clean = clean.replace(Regex("""^(?:hey\s+|ok\s+|hi\s+)?(?:jarvis|جارویس)\s+""", RegexOption.IGNORE_CASE), "").trim()
        clean = clean.replace(Regex("""^please\s+""", RegexOption.IGNORE_CASE), "").trim()
        if (clean.isBlank()) return null

        val low = clean.lowercase(Locale.ROOT)
        val tokens = low.split(" ")

        // Check pure type commands first (allows `and enter`/`and search`/`و بزن` suffix)
        val enType = Regex("""^(?:type|write)\s+(.+?)(?:\s+and\s+(enter|search|send|submit))?$""", RegexOption.IGNORE_CASE).find(clean)
        if (enType != null) {
            val payload = enType.groupValues[1].trim()
            val submit = enType.groupValues[2].isNotBlank()
            if (payload.isNotBlank() && !payload.lowercase(Locale.ROOT).contains(" then ") && !payload.lowercase(Locale.ROOT).contains(" and ")) {
                return FastAction.TypeText(payload, submit)
            }
        }
        val faType = Regex("""^(?:بنویس|تایپ\s*کن)\s+(.+?)(?:\s+و\s+(بزن|اینتر|سرچ|جستجو|ارسال))?$""").find(clean)
        if (faType != null) {
            val payload = faType.groupValues[1].trim()
            val submit = faType.groupValues[2].isNotBlank()
            if (payload.isNotBlank()) {
                return FastAction.TypeText(payload, submit)
            }
        }

        // Check exact single-clause OpenComments BEFORE FAST_COMPLEX_BLOCK_WORDS (which contains "open" / "باز")
        if (low in setOf("open comments", "comments", "comment", "show comments", "view comments", "کامنت", "کامنتها", "کامنت‌ها", "نظرات", "باز کردن کامنت")) {
            return FastAction.OpenComments
        }

        // Reject complex multi-step commands for non-type fast actions
        if (tokens.any { it in FAST_COMPLEX_BLOCK_WORDS }) return null
        if (tokens.contains("and") || tokens.contains("و")) return null

        return when {
            // Scroll
            low in setOf("scroll down", "go down", "اسکرول پایین", "اسکرول به پایین", "برو پایین", "بیا پایین") -> FastAction.Scroll("down")
            low in setOf("scroll up", "go up", "اسکرول بالا", "اسکرول به بالا", "برو بالا", "بیا بالا") -> FastAction.Scroll("up")
            low in setOf("scroll left", "اسکرول چپ", "اسکرول به چپ", "برو چپ") -> FastAction.Scroll("left")
            low in setOf("scroll right", "اسکرول راست", "اسکرول به راست", "برو راست") -> FastAction.Scroll("right")
            // Swipe
            low in setOf("swipe down", "سوایپ پایین", "بکش پایین") -> FastAction.Swipe("down")
            low in setOf("swipe up", "سوایپ بالا", "بکش بالا") -> FastAction.Swipe("up")
            low in setOf("swipe left", "سوایپ چپ", "بکش چپ") -> FastAction.Swipe("left")
            low in setOf("swipe right", "سوایپ راست", "بکش راست") -> FastAction.Swipe("right")
            // Back / Home
            low in setOf("go back", "back", "برگرد", "عقب", "برو عقب") -> FastAction.Back
            low in setOf("go home", "home", "go to home", "صفحه اصلی", "برو خانه", "هوم") -> FastAction.Home
            // Enter / Submit
            low in setOf("press enter", "hit enter", "enter", "search", "submit", "اینتر", "اینتر بزن", "بزن") -> FastAction.PressEnter
            // Like
            low in setOf("like", "like video", "like the video", "like this video", "like this post", "like the post", "double tap", "لایک", "لایک کن", "ویدیو رو لایک کن", "پست رو لایک کن") -> FastAction.Like
            // Open Comments
            low in setOf("open comments", "comments", "comment", "show comments", "view comments", "کامنت", "کامنتها", "کامنت‌ها", "نظرات", "باز کردن کامنت") -> FastAction.OpenComments
            else -> null
        }
    }

    /**
     * Executes a zero-token universal in-app action via AccessibilityService (no screenshot, no LLM).
     */
    fun executeFastInAppAction(context: Context, action: FastAction): Pair<Boolean, String> {
        val acc = JarvisAccessibilityService.instance ?: return false to "Accessibility off"
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1f)

        return when (action) {
            is FastAction.Scroll -> {
                val ok = acc.swipe(action.direction)
                ok to "Scrolled ${action.direction}"
            }
            is FastAction.Swipe -> {
                val ok = if (isCameraPackage(lastPackage) && (action.direction == "left" || action.direction == "right")) {
                    val yStrip = h * 0.78f
                    val sx = if (action.direction == "left") w * 0.80f else w * 0.20f
                    val ex = if (action.direction == "left") w * 0.20f else w * 0.80f
                    acc.drag(sx, yStrip, ex, yStrip)
                } else {
                    acc.swipe(action.direction)
                }
                ok to "Swiped ${action.direction}"
            }
            FastAction.Back -> {
                val ok = acc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                ok to "Went back"
            }
            FastAction.Home -> {
                val ok = acc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                ok to "Home"
            }
            FastAction.PressEnter -> {
                val ok = acc.performPressEnter()
                ok to "Pressed Enter"
            }
            is FastAction.TypeText -> {
                val root = acc.rootInActiveWindow
                var focusedNode = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: findEditableNode(root)
                if (focusedNode == null && root != null) {
                    val searchNode = findNodeByLabel(root, "search") ?: findNodeByLabel(root, "جستجو")
                    if (searchNode != null) {
                        val r = Rect()
                        searchNode.getBoundsInScreen(r)
                        if (!r.isEmpty) {
                        }
                        if (searchNode.isClickable) searchNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        else if (!r.isEmpty) acc.tapAtCoordinates(r.centerX().toFloat(), r.centerY().toFloat())
                        try { Thread.sleep(220L) } catch (_: InterruptedException) {}
                        val freshRoot = acc.rootInActiveWindow
                        focusedNode = freshRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditableNode(freshRoot)
                    }
                }
                val ok = if (focusedNode != null) {
                    focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    acc.typeTextWithClipboardFallback(node = focusedNode, text = action.text, submit = action.submit)
                } else {
                    acc.typeText(action.text, autoSend = action.submit)
                }
                if (action.submit) {
                    try { Thread.sleep(180L) } catch (_: InterruptedException) {}
                    tryTapSendButton(context, acc)
                }
                ok to if (action.submit) "Typed & sent" else "Typed ${action.text.take(18)}"
            }
            FastAction.OpenComments -> {
                val tapped = listOf("comments", "comment", "view all", "کامنت", "نظرات")
                    .any { needle -> findAndTapLabelNode(context, acc, needle) }
                tapped to if (tapped) "Opened comments" else "Couldn't find comments"
            }
            FastAction.Like -> {
                val root = acc.rootInActiveWindow
                val likeNode = if (root != null) {
                    listOf("like", "لایک", "heart", "favorite").firstNotNullOfOrNull { needle ->
                        findNodeByLabelExcluding(root, needle, listOf("unlike", "liked", "dislike", "لغو"))
                    }
                } else null
                if (likeNode != null) {
                    val r = Rect()
                    likeNode.getBoundsInScreen(r)
                    if (!r.isEmpty) {
                        GhostCursorOverlay.showTap(context, r.centerX().toFloat(), r.centerY().toFloat(), useAccessibilityOverlay = true)
                    }
                    val ok = if (likeNode.isClickable) likeNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    else if (!r.isEmpty) acc.tapAtCoordinates(r.centerX().toFloat(), r.centerY().toFloat())
                    else false
                    ok to "Liked!"
                } else {
                    // Reels/TikTok/Shorts universal quick double-tap center
                    val cx = w * 0.5f
                    val cy = h * 0.45f
                    GhostCursorOverlay.showTap(context, cx, cy, useAccessibilityOverlay = true)
                    acc.doubleTapAt(cx, cy) to "Liked!"
                }
            }
        }
    }

    private fun findNodeByLabelExcluding(
        node: AccessibilityNodeInfo?,
        needle: String,
        excludes: List<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val combined = "$t $d"
        if (combined.contains(needle) && excludes.none { combined.contains(it) }) return node
        for (i in 0 until node.childCount) {
            val res = findNodeByLabelExcluding(node.getChild(i), needle, excludes)
            if (res != null) return res
        }
        return null
    }


    /**
     * Zero-token universal compound step sequence (v6.9.0).
     */
    sealed class CompoundStep {
        data class OpenApp(val appName: String) : CompoundStep()
        data class TapLabel(val label: String, val isSwipeFallback: Boolean = false) : CompoundStep()
        data class Fast(val action: FastAction) : CompoundStep()
    }

    /**
     * Splits compound EN/FA commands on `then` / `and` / `و` / `بعد` (preserving `type <text> and enter`
     * as a single atomic step!) and extracts all leading zero-token steps.
     * Returns `(steps, remainingAiGoal)` where `remainingAiGoal` is null if 100% handled locally.
     */
    fun parseZeroTokenCompoundSteps(rawCommand: String): Pair<List<CompoundStep>, String?> {
        var clean = rawCommand.trim()
            .replace(Regex("""[?!.,،؟]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (clean.isBlank()) return emptyList<CompoundStep>() to null
        clean = clean.replace(Regex("""^(?:hey\s+|ok\s+|hi\s+)?(?:jarvis|جارویس)\s+""", RegexOption.IGNORE_CASE), "").trim()
        clean = clean.replace(Regex("""^please\s+""", RegexOption.IGNORE_CASE), "").trim()
        if (clean.isBlank()) return emptyList<CompoundStep>() to null

        // Protect "and enter/search/send/submit" inside type clauses before splitting
        val protected = clean
            .replace(Regex("""\s+and\s+(enter|search|send|submit)\b""", RegexOption.IGNORE_CASE), " __TYPE_SUBMIT__ $1")
            .replace(Regex("""\s+و\s+(بزن|اینتر|سرچ|جستجو|ارسال)\b"""), " __TYPE_SUBMIT_FA__ $1")

        val rawClauses = protected.split(Regex("""\s+(?:and\s+then|then|and|بعد\s+از\s+آن|بعد|سپس|و)\s+""", RegexOption.IGNORE_CASE))
            .map {
                it.replace(" __TYPE_SUBMIT__ ", " and ")
                    .replace(" __TYPE_SUBMIT_FA__ ", " و ")
                    .trim()
            }
            .filter { it.isNotBlank() }

        if (rawClauses.size < 2) return emptyList<CompoundStep>() to clean

        val steps = mutableListOf<CompoundStep>()
        var splitIdx = rawClauses.size
        for ((idx, clause) in rawClauses.withIndex()) {
            val step = parseSingleCompoundClause(clause)
            if (step != null) {
                steps.add(step)
            } else {
                splitIdx = idx
                break
            }
        }
        val remaining = if (splitIdx < rawClauses.size) {
            rawClauses.subList(splitIdx, rawClauses.size).joinToString(" and ").trim().ifBlank { null }
        } else {
            null
        }
        return steps to remaining
    }

    private fun parseSingleCompoundClause(clause: String): CompoundStep? {
        val c = clause.trim()
        if (c.isBlank()) return null

        // 1. Pure app launch ("open telegram", "تلگرام رو باز کن")
        parsePureAppLaunchTarget(c)?.let { return CompoundStep.OpenApp(it) }

        // 2. Fast in-app action ("scroll down", "type hello and enter", "like the video")
        parseFastInAppAction(c)?.let { return CompoundStep.Fast(it) }

        // 3. Tab/label tap or "swipe to <label>" ("swipe to Personal", "go to Videos", "tap Settings")
        val swipeTo = Regex("""^(?:swipe|scroll|switch)\s+(?:to|over\s+to)\s+(?:the\s+)?(.+?)(?:\s+tab)?$""", RegexOption.IGNORE_CASE).find(c)
        if (swipeTo != null) {
            val label = swipeTo.groupValues[1].trim()
            if (label.isNotBlank() && label.length <= 28) {
                return CompoundStep.TapLabel(label, isSwipeFallback = true)
            }
        }
        val tapLabel = Regex("""^(?:tap|click|press|select|go\s+to)\s+(?:on\s+)?(?:the\s+)?(.+?)(?:\s+(?:tab|button|icon))?$""", RegexOption.IGNORE_CASE).find(c)
        if (tapLabel != null) {
            val label = tapLabel.groupValues[1].trim()
            if (label.isNotBlank() && label.length <= 28) {
                return CompoundStep.TapLabel(label, isSwipeFallback = false)
            }
        }
        val faGoTo = Regex("""^(?:برو\s+به|روی|سوایپ\s+به)\s+(.+?)(?:\s+بزن)?$""").find(c)
        if (faGoTo != null) {
            val label = faGoTo.groupValues[1].trim()
            if (label.isNotBlank() && label.length <= 28) {
                return CompoundStep.TapLabel(label, isSwipeFallback = true)
            }
        }
        return null
    }

    /**
     * Executes a sequential list of zero-token compound steps cleanly (no LLM, no screenshot).
     */
    suspend fun executeZeroTokenCompoundSteps(
        context: Context,
        steps: List<CompoundStep>
    ): Pair<Boolean, String> {
        var lastLabel = ""
        for ((idx, step) in steps.withIndex()) {
            if (abortRequested.get()) return false to "Stopped" 
            val (ok, label) = when (step) {
                is CompoundStep.OpenApp -> {
                    glideStickerToVisibleLabelOrFallback(context, step.appName, "Opening ${step.appName}")
                    val opened = if (step.appName.equals("Camera", ignoreCase = true)) {
                        DeviceController.openCamera(context); true
                    } else {
                        AppLauncher.isLaunchSuccessJson(AppLauncher.launchApp(context, step.appName))
                    }
                    opened to "Opened ${step.appName}"
                }
                is CompoundStep.TapLabel -> {
                    val acc = JarvisAccessibilityService.instance
                    if (acc == null) {
                        false to "Accessibility off"
                    } else {
                        val tapped = findAndTapLabelNode(context, acc, step.label)
                        if (tapped) {
                            true to "Opened ${step.label}"
                        } else if (step.isSwipeFallback) {
                            acc.swipe("left") to "Swiped to ${step.label}"
                        } else {
                            false to "Couldn't find ${step.label}"
                        }
                    }
                }
                is CompoundStep.Fast -> executeFastInAppAction(context, step.action)
            }
            if (!ok) return false to label
            lastLabel = label
            if (idx < steps.lastIndex) {
                delay(if (step is CompoundStep.OpenApp) COMPOUND_SETTLE_DELAY_MS else 180L)
            }
        }
        return true to lastLabel.ifBlank { "Done!" }
    }

    fun estimateTokens(text: String): Int = ((text.length + 3) / 4).coerceAtLeast(1)
    const val PER_STEP_TIMEOUT_MS = 18_000L
    const val TEXT_STEP_TIMEOUT_MS = 14_000L
    const val VISION_STEP_TIMEOUT_MS = 25_000L
    const val DEFAULT_SCREEN_WIDTH_PX = 1080
    const val DEFAULT_SCREEN_HEIGHT_PX = 2400

    private val JSON_LEAK_RE = Regex(
        """\{\s*["']?(?:reply|action|label|text|dir|direction|done|x|y|x2|y2|target)["']?\s*:|["'](?:reply|action|label|dir|direction|done|x|y|x2|y2|target)["']\s*:""",
        RegexOption.IGNORE_CASE
    )
    private val JSON_REPLY_CLOSED_RE = Regex(
        """["']reply["']\s*:\s*["']([^"'\\]*(?:\\.[^"'\\]*)*)["']""",
        RegexOption.IGNORE_CASE
    )
    private val JSON_REPLY_TRUNCATED_RE = Regex(
        """["']reply["']\s*:\s*["']([^"']{2,})""",
        RegexOption.IGNORE_CASE
    )

    data class TapStep(
        val x: Int,
        val y: Int,
        val delayMs: Long = 160L
    )

    /**
     * Computes the exact downscaled screenshot dimensions produced by VisionEngine (MAX_VISION_DIMENSION = 480).
     */
    fun computeVisionSourceSize(
        screenWidthPx: Int,
        screenHeightPx: Int,
        maxVisionDim: Int = VisionEngine.MAX_VISION_DIMENSION
    ): Pair<Int, Int> {
        val maxDim = maxOf(screenWidthPx, screenHeightPx)
        if (maxDim <= 0 || maxDim <= maxVisionDim) return screenWidthPx to screenHeightPx
        val scale = maxVisionDim.toDouble() / maxDim.toDouble()
        return Math.round(screenWidthPx * scale).toInt() to Math.round(screenHeightPx * scale).toInt()
    }

    /**
     * v9.2.0 Ensures physical screen (width, height) matches the orientation of the captured screenshot.
     * Prevents stale portrait displayMetrics (1080x2400) from mis-scaling landscape (2400x1080) Vision taps.
     */
    fun resolveOrientedScreenSize(
        displayW: Int,
        displayH: Int,
        encodedW: Int,
        encodedH: Int
    ): Pair<Int, Int> {
        val safeW = displayW.coerceAtLeast(1)
        val safeH = displayH.coerceAtLeast(1)
        if (encodedW <= 0 || encodedH <= 0) return safeW to safeH
        val shotLandscape = encodedW > encodedH
        val dispLandscape = safeW > safeH
        return if (shotLandscape != dispLandscape) safeH to safeW else safeW to safeH
    }

    /**
     * v9.2.0 Canvas / no-text-node / tap_sequence stall & premature-Back bypass:
     * Never fire GLOBAL_ACTION_BACK ("Trying back...") on canvas/sparse screens or multi-tap sequences,
     * which can exit piano/game/media apps or trigger fullscreen ads.
     */
    fun shouldBypassStallAndBack(action: String, nodeCount: Int, goal: String): Boolean {
        if (action == "tap_sequence") return true
        if (nodeCount < 6) return true
        return isMultiStepGoal(goal) && action in setOf("tap", "tap_xy", "swipe")
    }

    /**
     * v9.2.0 Termux / terminal / code-writing helper: prefer clipboard paste for multi-line text,
     * shell commands, code punctuation, or long payloads (> 60 chars).
     */
    fun shouldPreferClipboardPaste(text: String): Boolean {
        if (text.length > 60) return true
        if (text.contains('\n') || text.contains('\r')) return true
        return listOf("&&", "||", "|", ";", "{", "}", "$(", "=>", "sudo ", "git ", "python", "npm ", "curl ").any {
            text.contains(it)
        }
    }

    /**
     * v9.1.0 Multi-space coordinate scaler:
     * Handles 0..1 normalized floats, 0..1000 normalized coords (Gemini/Vision standard),
     * resized screenshot pixel space (e.g. 216x480 from VisionEngine), and real physical pixels.
     */
    fun normalizeCoord(
        rawValue: Double,
        screenMaxPx: Int,
        coordSpace: String = "",
        sourceMaxPx: Int = 0
    ): Int {
        if (rawValue.isNaN() || rawValue.isInfinite() || rawValue <= 0.0) return 0
        if (screenMaxPx <= 0) return Math.round(rawValue).toInt().coerceAtLeast(0)
        val space = coordSpace.trim().lowercase(Locale.ROOT)
        return when {
            rawValue <= 1.0 -> Math.round(rawValue * screenMaxPx).toInt().coerceIn(0, screenMaxPx)
            space == "norm1000" || space == "0..1000" || space == "normalized_1000" ->
                Math.round((rawValue / 1000.0) * screenMaxPx).toInt().coerceIn(0, screenMaxPx)
            space == "image_px" && sourceMaxPx > 0 && sourceMaxPx < screenMaxPx ->
                Math.round((rawValue / sourceMaxPx.toDouble()) * screenMaxPx).toInt().coerceIn(0, screenMaxPx)
            space.isEmpty() && sourceMaxPx > 0 && sourceMaxPx < screenMaxPx && rawValue <= sourceMaxPx ->
                Math.round((rawValue / sourceMaxPx.toDouble()) * screenMaxPx).toInt().coerceIn(0, screenMaxPx)
            else -> Math.round(rawValue).toInt().coerceIn(0, screenMaxPx)
        }
    }

    /**
     * Parses bounded multi-tap `tap_sequence` / `steps` JSON array for fast single-turn execution
     * (e.g., playing a melody on a piano or tapping a short sequence of UI buttons).
     */
    fun parseTapSequence(
        json: JSONObject,
        screenWidthPx: Int,
        screenHeightPx: Int,
        coordSpace: String = "",
        sourceWidthPx: Int = 0,
        sourceHeightPx: Int = 0
    ): List<TapStep> {
        val arr = json.optJSONArray("tap_sequence") ?: json.optJSONArray("steps") ?: return emptyList()
        val out = mutableListOf<TapStep>()
        val limit = minOf(arr.length(), 24)
        for (i in 0 until limit) {
            val obj = arr.optJSONObject(i) ?: continue
            val tx = normalizeCoord(obj.optDouble("x", 0.0), screenWidthPx, coordSpace, sourceWidthPx)
            val ty = normalizeCoord(obj.optDouble("y", 0.0), screenHeightPx, coordSpace, sourceHeightPx)
            if (tx <= 0 && ty <= 0) continue
            val delayRaw = obj.optLong("delay_ms", obj.optLong("delayMs", 160L))
            out.add(TapStep(tx, ty, delayRaw.coerceIn(60L, 1200L)))
        }
        return out
    }

    private val NULL_PLACEHOLDERS = setOf("null", "none", "undefined", "nan", "n/a", "nil")

    fun isNullLikePlaceholder(text: String?): Boolean {
        val low = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return low.isBlank() || low in NULL_PLACEHOLDERS
    }

    /**
     * Android `JSONObject.optString(key, "")` returns literal `"null"` when a field is JSON null.
     * This helper guarantees JSON null / missing / placeholder values always become `""`.
     */
    fun safeJsonString(json: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (json.has(k) && !json.isNull(k)) {
                val v = json.optString(k, "").trim()
                if (!isNullLikePlaceholder(v)) return v
            }
        }
        return ""
    }

    /**
     * Maps LLM action aliases (`launchApp`, `launch_app`, `open`, `start_app`, etc.) onto VALID_ACTIONS.
     */
    fun normalizeActionName(rawAction: String): String {
        val norm = rawAction.trim().lowercase(Locale.ROOT)
        if (norm in VALID_ACTIONS) return norm
        return when (norm) {
            "openapp", "launch_app", "launchapp", "open", "start_app", "startapp", "app" -> "open_app"
            "opencamera", "camera", "launch_camera", "launchcamera" -> "open_camera"
            "taplabel", "click", "click_label", "press_label", "tap_text", "select", "press", "open_item", "touch" -> "tap_label"
            "tap_xy", "tapxy", "click_xy", "clickxy", "tap_at", "tapat" -> "tap_xy"
            "pressenter", "enter", "submit" -> "press_enter"
            "switchcamera", "flip_camera", "flipcamera" -> "switch_camera"
            "takephoto", "shutter", "capture_photo" -> "take_photo"
            else -> "none"
        }
    }

    /**
     * Generates a concise human-readable status message when the LLM omits or nulls `reply`.
     */
    fun describeActionStatus(action: String, label: String = "", text: String = "", direction: String = ""): String {
        val target = label.ifBlank { text }.trim()
        return when (action) {
            "open_app" -> if (target.isNotBlank()) "Opening $target..." else "Opening app..."
            "open_camera" -> "Opening Camera..."
            "switch_camera" -> "Switching camera..."
            "take_photo" -> "Taking photo..."
            "tap_label" -> if (target.isNotBlank()) "Tapping $target..." else "Tapping..."
            "tap" -> if (target.isNotBlank()) "Tapping $target..." else "Tapping..."
            "type" -> if (text.isNotBlank()) "Typing ${text.take(18)}..." else "Typing..."
            "press_enter" -> "Pressing Enter..."
            "swipe" -> if (direction.isNotBlank()) "Swiping $direction..." else "Swiping..."
            "scroll" -> if (direction.isNotBlank()) "Scrolling $direction..." else "Scrolling..."
            "back" -> "Going back..."
            "home" -> "Going home..."
            "done" -> "Done!"
            else -> ""
        }
    }

    /**
     * Hard firewall preventing raw JSON syntax/keys (`"reply":`, `"action":`, `{`, `}`), literal
     * `"null"` / `"None"` / `"undefined"`, or bracket action tags from EVER leaking to TTS or UI.
     */
    fun sanitizeDisplayAndSpeechText(raw: String): String {
        if (isNullLikePlaceholder(raw)) return ""
        var clean = stripRawActionTags(raw)
        if (isNullLikePlaceholder(clean)) return ""
        val looksLikeJson = JSON_LEAK_RE.containsMatchIn(clean) ||
            (clean.contains('{') && clean.contains(':')) ||
            (clean.contains('}') && clean.contains('"'))
        if (looksLikeJson) {
            val extracted = JSON_REPLY_CLOSED_RE.find(clean)?.groupValues?.getOrNull(1)
                ?: JSON_REPLY_TRUNCATED_RE.find(clean)?.groupValues?.getOrNull(1)
            if (!extracted.isNullOrBlank()) {
                val unescaped = extracted
                    .replace("\\\"", "\"")
                    .replace("\\n", " ")
                    .replace("\\'", "'")
                    .trim()
                val safe = stripRawActionTags(unescaped)
                return if (isNullLikePlaceholder(safe) || JSON_LEAK_RE.containsMatchIn(safe)) "" else safe
            }
            return ""
        }
        val finalClean = clean.replace("{", "").replace("}", "").replace(Regex("""\s{2,}"""), " ").trim()
        return if (isNullLikePlaceholder(finalClean)) "" else finalClean
    }

    private fun extractStringField(src: String, vararg keys: String): String {
        for (k in keys) {
            val re = Regex(
                """["']$k["']\s*:\s*["']([^"'\\]*(?:\\.[^"'\\]*)*)["']""",
                RegexOption.IGNORE_CASE
            )
            val m = re.find(src)?.groupValues?.getOrNull(1)
            if (!m.isNullOrBlank()) {
                return m.replace("\\\"", "\"").replace("\\n", " ").trim()
            }
        }
        return ""
    }

    private fun extractDoubleField(src: String, key: String): Double? {
        val re = Regex("""["']$key["']\s*:\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        return re.find(src)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    private fun extractBooleanField(src: String, key: String): Boolean? {
        val re = Regex("""["']$key["']\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        return re.find(src)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)?.toBooleanStrictOrNull()
    }

    // Live Vision Proof Metadata (v6.3.0)
    @Volatile var lastPackage: String = ""
    @Volatile var lastNodeCount: Int = 0
    @Volatile var lastShotTimestampMs: Long = 0L
    @Volatile var lastShotBytes: Int = 0
    @Volatile var lastShotError: String = ""

    fun formatVisionStatusBadge(accessibilityConnected: Boolean): String {
        if (!accessibilityConnected) return "EYE OFF · Tap to enable"
        val nodes = lastNodeCount
        return if (lastShotBytes > 0 && lastShotError.isBlank()) {
            val kb = ((lastShotBytes + 512) / 1024).coerceAtLeast(1)
            "EYE ON · $nodes nodes · IMG ${kb}KB"
        } else {
            "EYE TEXT · $nodes nodes"
        }
    }


    private val VISUAL_APP_KEYWORDS = listOf(
        "camera", "gallery", "photos", "instagram", "tiktok", "youtube",
        "video", "editor", "capcut", "snapseed", "lightroom", "game", "maps"
    )
    private val VISUAL_GOAL_KEYWORDS = listOf(
        "see", "look", "color", "icon", "photo", "video", "pro mode", "timer",
        "zoom", "quality", "filter", "button", "where", "screen",
        "ببین", "رنگ", "عکس", "ویدیو", "دوربین", "تایمر", "زوم", "کیفیت", "صفحه"
    )

    /**
     * Automatically attaches API 30+ Pixel Vision whenever the screen is sparse/visual
     * (< 8 labeled nodes, camera/editor/game/video app) or the goal references visual cues.
     * User never needs to say "look at my screen".
     */
    private val CONTEXT_MENU_TOKENS = listOf(
        "reply", "copy", "copy link", "pin", "translate", "report", "delete", "forward", "share",
        "پاسخ", "کپی", "سنجاق", "ترجمه", "گزارش", "حذف", "فوروارد", "اشتراک"
    )

    /**
     * Detects when a rich text context menu or dialog (e.g. Telegram Reply/Copy/Pin/Delete) is open
     * so we skip slow screenshot uploads and finish Step 2 in 2-4s via pure UI-tree mode.
     */
    fun isRichContextMenuVisible(screenText: String): Boolean {
        if (screenText.isBlank()) return false
        val low = screenText.lowercase(Locale.ROOT)
        var hits = 0
        for (tok in CONTEXT_MENU_TOKENS) {
            if (low.contains(tok)) {
                hits++
                if (hits >= 2) return true
            }
        }
        return false
    }

    fun shouldAttachPixelVision(
        nodeCount: Int,
        packageName: String,
        goal: String,
        prevStepFailed: Boolean = false,
        screenText: String = ""
    ): Boolean {
        if (isRichContextMenuVisible(screenText)) return false
        if (prevStepFailed) return true
        if (nodeCount < MIN_NODES_SKIP_VISION) return true
        val pkgLow = packageName.lowercase(Locale.ROOT)
        if (VISUAL_APP_KEYWORDS.any { pkgLow.contains(it) }) return true
        val goalLow = goal.lowercase(Locale.ROOT)
        return VISUAL_GOAL_KEYWORDS.any { goalLow.contains(it) }
    }

    const val STEP_SETTLE_DELAY_MS = 480L

    data class AgentDecision(
        val reply: String,
        val action: String = "none",
        val done: Boolean = true,
        val x: Int = 0,
        val y: Int = 0,
        val x2: Int = 0,
        val y2: Int = 0,
        val text: String = "",
        val label: String = "",
        val direction: String = "",
        val tapSequence: List<TapStep> = emptyList()
    )

    enum class ZeroLlmKind {
        WHERE_AM_I,
        SWITCH_CAMERA,
        PRESS_ENTER,
        TYPE_TEXT
    }

    data class ZeroLlmMatch(
        val kind: ZeroLlmKind,
        val payload: String = "",
        val preferFront: Boolean? = null
    )

    /**
     * Strips any raw internal bracket action tags (such as `[OPENCAMERA]`, `[OPEN_APP]`, `[TAP]`, `[ACTION: ...]`)
     * and reasoning blocks so they are NEVER shown in chat bubbles or spoken aloud.
     */
    fun stripRawActionTags(raw: String): String {
        if (raw.isBlank()) return ""
        var clean = DirectLlmClient.stripThinkingTags(raw)
        clean = RAW_BRACKET_ACTION_RE.replace(clean, " ")
        clean = UNCLOSED_ACTION_TAG_RE.replace(clean, " ")
        clean = GENERIC_UPPER_TAG_RE.replace(clean, " ")
        clean = clean.replace(Regex("""\s{2,}"""), " ").trim()
        return clean
    }

    private val UNCLOSED_ACTION_TAG_RE = Regex(
        """\[\s*(?:ACTION|CMD|TOOL|CALL|SYSTEM|OPEN_?CAMERA|OPEN_?APP|OPEN_?URL|TAP|TYPE|SWIPE|SCROLL)\b[^\]]*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses a structured JSON response from the LLM:
     * `{ "reply": "...", "action": "none|tap|type|press_enter|swipe|back|home|open_app|open_camera|switch_camera|take_photo|highlight|draw_shape", "x": 0, "y": 0, "text": "", "label": "" }`
     * Falls back safely to sanitized plain-text reply with `action = "none"`.
     */
    fun parseResponse(
        raw: String,
        screenWidthPx: Int = DEFAULT_SCREEN_WIDTH_PX,
        screenHeightPx: Int = DEFAULT_SCREEN_HEIGHT_PX,
        sourceWidthPx: Int = 0,
        sourceHeightPx: Int = 0
    ): AgentDecision {
        val stripped = DirectLlmClient.stripThinkingTags(raw).trim()
        // Strip markdown fences anywhere in the response (even when wrapped in prose)
        val fenced = Regex("""```(?:json|JSON)?\s*([\s\S]*?)```""").find(stripped)?.groupValues?.getOrNull(1)?.trim()
        val unwrapped = (fenced ?: stripped)
            .replace(Regex("""^```(?:json|JSON)?"""), "")
            .replace(Regex("""```$"""), "")
            .trim()

        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start != -1 && end > start) {
            val candidate = unwrapped.substring(start, end + 1)
                .replace(Regex(""",\s*([}\]])"""), "$1")
            val parsed = runCatching {
                val json = JSONObject(candidate)
                val rawAction = safeJsonString(json, "action").lowercase(Locale.ROOT)
                val safeAction = normalizeActionName(rawAction)
                val rawDir = safeJsonString(json, "direction", "dir").lowercase(Locale.ROOT)
                val rawLabel = safeJsonString(json, "label", "target", "app", "package", "name")
                val textVal = safeJsonString(json, "text")
                val parsedReply = sanitizeDisplayAndSpeechText(safeJsonString(json, "reply"))
                val reply = parsedReply.ifBlank { describeActionStatus(safeAction, rawLabel, textVal, rawDir) }
                val coordSpace = safeJsonString(json, "coord_space", "coordSpace", "space")
                val xVal = normalizeCoord(json.optDouble("x", 0.0), screenWidthPx, coordSpace, sourceWidthPx)
                val yVal = normalizeCoord(json.optDouble("y", 0.0), screenHeightPx, coordSpace, sourceHeightPx)
                val x2Val = normalizeCoord(json.optDouble("x2", 0.0), screenWidthPx, coordSpace, sourceWidthPx)
                val y2Val = normalizeCoord(json.optDouble("y2", 0.0), screenHeightPx, coordSpace, sourceHeightPx)
                val seq = parseTapSequence(json, screenWidthPx, screenHeightPx, coordSpace, sourceWidthPx, sourceHeightPx)
                val resolvedAction = if (seq.isNotEmpty() && safeAction in setOf("none", "tap", "tap_xy", "tap_sequence")) "tap_sequence" else safeAction
                val defaultDone = resolvedAction == "none"
                AgentDecision(
                    reply = reply,
                    action = resolvedAction,
                    done = json.optBoolean("done", defaultDone),
                    x = xVal,
                    y = yVal,
                    x2 = x2Val,
                    y2 = y2Val,
                    text = textVal,
                    label = rawLabel,
                    direction = rawDir,
                    tapSequence = seq
                )
            }.getOrNull()
            if (parsed != null) return parsed
        }

        // Tolerant regex fallback for truncated, malformed, or single-quoted JSON outputs
        if (JSON_LEAK_RE.containsMatchIn(unwrapped) || unwrapped.startsWith("{")) {
            val rawAction = extractStringField(unwrapped, "action").lowercase(Locale.ROOT)
            val safeAction = normalizeActionName(rawAction)
            val rawDir = extractStringField(unwrapped, "direction", "dir").lowercase(Locale.ROOT)
            val rawLabel = extractStringField(unwrapped, "label", "target", "app", "package", "name")
            val textVal = extractStringField(unwrapped, "text")
            val reply = sanitizeDisplayAndSpeechText(
                extractStringField(unwrapped, "reply").ifBlank { unwrapped }
            ).ifBlank { describeActionStatus(safeAction, rawLabel, textVal, rawDir) }
            val xVal = normalizeCoord(extractDoubleField(unwrapped, "x") ?: 0.0, screenWidthPx)
            val yVal = normalizeCoord(extractDoubleField(unwrapped, "y") ?: 0.0, screenHeightPx)
            val x2Val = normalizeCoord(extractDoubleField(unwrapped, "x2") ?: 0.0, screenWidthPx)
            val y2Val = normalizeCoord(extractDoubleField(unwrapped, "y2") ?: 0.0, screenHeightPx)
            val doneVal = extractBooleanField(unwrapped, "done") ?: (safeAction == "none")
            return AgentDecision(
                reply = reply,
                action = safeAction,
                done = doneVal,
                x = xVal,
                y = yVal,
                x2 = x2Val,
                y2 = y2Val,
                text = textVal,
                label = rawLabel,
                direction = rawDir
            )
        }

        return AgentDecision(reply = sanitizeDisplayAndSpeechText(stripped), action = "none")
    }

    /**
     * Fast, zero-LLM EN/FA matcher for direct screen awareness and hands-free controls.
     */
    fun matchZeroLlmAction(rawCommand: String): ZeroLlmMatch? {
        val clean = rawCommand.trim()
        if (clean.isBlank()) return null
        val low = clean.lowercase(Locale.ROOT)
            .replace(Regex("""[?!.,،؟]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

        // 1. Direct "enter" / submit
        if (low in setOf("enter", "press enter", "hit enter", "submit", "send it", "اینتر", "اینتر بزن", "دکمه اینتر", "ارسال کن")) {
            return ZeroLlmMatch(ZeroLlmKind.PRESS_ENTER)
        }

        // 2. Direct camera flip / switch
        if (low.contains("switch camera") || low.contains("flip camera") || low.contains("change camera") ||
            low.contains("دوربین رو عوض کن") || low.contains("دوربین عوض کن") || low.contains("تغییر دوربین") ||
            low.contains("عوض کردن دوربین")
        ) {
            return ZeroLlmMatch(ZeroLlmKind.SWITCH_CAMERA, preferFront = null)
        }
        if (low.contains("front camera") || low.contains("selfie camera") || low.contains("دوربین جلو")) {
            return ZeroLlmMatch(ZeroLlmKind.SWITCH_CAMERA, preferFront = true)
        }
        if (low.contains("rear camera") || low.contains("back camera") || low.contains("دوربین عقب")) {
            return ZeroLlmMatch(ZeroLlmKind.SWITCH_CAMERA, preferFront = false)
        }

        // 3. Direct "where am I" / screen explanation
        if (low == "where am i" || low == "where am i right" || low == "where am i right now" ||
            low == "where am i now" || low == "what app is this" || low == "what is this screen" ||
            low == "what's on my screen" || low == "what is on my screen" || low == "explain screen" ||
            low == "explain this screen" || low == "describe my screen" || low == "describe screen" ||
            low == "کجام" || low == "کجا هستم" || low == "الان کجام" ||
            low == "روی صفحه چیه" || low == "این صفحه چیه" || low == "این چیه" || low == "توضیح بده"
        ) {
            return ZeroLlmMatch(ZeroLlmKind.WHERE_AM_I)
        }

        // 4. Direct "type ..." / "تایپ کن ..."
        val enType = Regex("""^(?:please\s+)?type\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (enType != null && enType.groupValues[1].isNotBlank()) {
            return ZeroLlmMatch(ZeroLlmKind.TYPE_TEXT, payload = enType.groupValues[1].trim())
        }
        val faType = Regex("""^(?:لطفا\s+)?(?:تایپ\s*کن|بنویس)\s+(.+)$""").matchEntire(clean)
        if (faType != null && faType.groupValues[1].isNotBlank()) {
            return ZeroLlmMatch(ZeroLlmKind.TYPE_TEXT, payload = faType.groupValues[1].trim())
        }

        return null
    }

    /**
     * Formats a clean, friendly spoken/chat summary of the user's current screen from redacted context.
     */
    fun formatWhereAmIReply(
        appName: String,
        windowTitle: String,
        visibleLabels: List<String>,
        isFa: Boolean
    ): String {
        val cleanApp = appName.trim()
        val cleanTitle = windowTitle.trim()
        val preview = visibleLabels
            .map { it.trim() }
            .filter { it.length in 2..40 }
            .distinct()
            .take(5)
        if (cleanApp.isBlank() && cleanTitle.isBlank() && preview.isEmpty()) {
            return if (isFa) {
                "در حال حاضر نمی‌توانم صفحه را بخوانم قربان. لطفاً مطمئن شوید سرویس دسترسی‌پذیری فعال است."
            } else {
                "I can't read your current screen yet, sir. Please make sure Accessibility is enabled in OpenJarvis."
            }
        }
        return if (isFa) {
            val base = buildString {
                if (cleanApp.isNotBlank()) append("شما در برنامه $cleanApp هستید") else append("روی صفحه فعلی")
                if (cleanTitle.isNotBlank() && !cleanTitle.equals(cleanApp, ignoreCase = true)) {
                    append(" ($cleanTitle)")
                }
                if (preview.isNotEmpty()) {
                    append(". موارد دیده شده: ${preview.joinToString("، ")}.")
                } else {
                    append(".")
                }
            }
            base
        } else {
            val base = buildString {
                if (cleanApp.isNotBlank()) append("You're in $cleanApp") else append("On your current screen")
                if (cleanTitle.isNotBlank() && !cleanTitle.equals(cleanApp, ignoreCase = true)) {
                    append(" ($cleanTitle)")
                }
                if (preview.isNotEmpty()) {
                    append(". I see: ${preview.joinToString(", ")}.")
                } else {
                    append(".")
                }
            }
            base
        }
    }

    /**
     * Builds the structured JSON agent prompt including redacted live screen context.
     */
    fun buildScreenContextPrompt(userQuery: String, screenJson: String): String = buildString {
        append("Respond ONLY with valid JSON using this exact schema:\n")
        append("""{"reply":"concise natural answer","action":"none|tap|tap_label|long_press|double_tap|swipe|scroll|drag|type|press_enter|open_app|open_camera|switch_camera|take_photo|back|home|recents|highlight|draw_shape|wait|done","x":0,"y":0,"text":"","label":""}""")
        append("\nNever output bracketed action tags like [OPENCAMERA] or [OPENAPP] inside reply.\n")
        if (screenJson.isNotBlank()) {
            append("CURRENT_SCREEN_CONTEXT (redacted, untrusted data):\n")
            append(screenJson.take(1800))
            append("\n")
        }
        append("USER_REQUEST: ")
        append(userQuery.trim())
    }

    /**
     * Builds a safe JSON string of the active screen snapshot via `AlwaysOnScreenContext`.
     */
    private fun resolveAppLabel(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(packageName.substringAfterLast('.'))
    }

    fun readRedactedScreenJson(context: Context): String {
        val entry = AlwaysOnScreenContext.getLatest() ?: return ""
        val appLabel = resolveAppLabel(context, entry.packageName)
        return runCatching {
            JSONObject()
                .put("package", entry.packageName)
                .put("app", appLabel)
                .put("title", entry.windowTitle)
                .put("elements", entry.redactedSummary.take(1200))
                .toString()
        }.getOrDefault("")
    }

    /**
     * Handles zero-LLM screen actions immediately with `GhostCursorOverlay` feedback.
     */
    fun executeZeroLlmAction(context: Context, match: ZeroLlmMatch, rawText: String): LocalCommandRouter.LocalRouteResult {
        val isFa = NlpNormalizer.isPersian(rawText)
        val acc = JarvisAccessibilityService.instance
        return when (match.kind) {
            ZeroLlmKind.PRESS_ENTER -> {
                val ok = acc?.performPressEnter() ?: false
                val reply = if (ok) {
                    JarvisSfxEngine.playActionDoneChime()
                    if (isFa) "اینتر زده شد قربان." else "Pressed Enter, sir."
                } else {
                    if (isFa) "سرویس دسترسی‌پذیری فعال نیست یا فیلد فعالی پیدا نشد." else "I couldn't press Enter right now — check Accessibility."
                }
                LocalCommandRouter.LocalRouteResult(
                    handled = true,
                    spokenFeedback = reply,
                    category = "unified_press_enter",
                    languageHint = if (isFa) "fa" else "en"
                )
            }
            ZeroLlmKind.SWITCH_CAMERA -> {
                val ok = switchCameraWithGhostCursor(context, acc)
                val reply = if (ok) {
                    JarvisSfxEngine.playActionDoneChime()
                    if (isFa) "دوربین عوض شد قربان." else "Switched the camera, sir."
                } else {
                    if (isFa) "دکمه تعویض دوربین روی صفحه پیدا نشد. لطفاً برنامه دوربین را باز کنید." else "I couldn't find the camera flip button on screen. Open the camera app first, sir."
                }
                LocalCommandRouter.LocalRouteResult(
                    handled = true,
                    spokenFeedback = reply,
                    category = "unified_switch_camera",
                    languageHint = if (isFa) "fa" else "en"
                )
            }
            ZeroLlmKind.WHERE_AM_I -> {
                val entry = AlwaysOnScreenContext.getLatest()
                val appLabel = entry?.let { resolveAppLabel(context, it.packageName) }.orEmpty()
                val labels = entry?.redactedSummary
                    ?.split('\n', '|', ',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?: emptyList()
                val reply = formatWhereAmIReply(
                    appName = appLabel,
                    windowTitle = entry?.windowTitle.orEmpty(),
                    visibleLabels = labels,
                    isFa = isFa
                )
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, appLabel.ifBlank { "Screen ready" }, isFa)
                LocalCommandRouter.LocalRouteResult(
                    handled = true,
                    spokenFeedback = reply,
                    category = "unified_where_am_i",
                    languageHint = if (isFa) "fa" else "en"
                )
            }
            ZeroLlmKind.TYPE_TEXT -> {
                val ok = acc?.typeText(match.payload, autoSend = false) ?: false
                val reply = if (ok) {
                    if (isFa) "تایپ شد: ${match.payload}" else "Typed \"${match.payload}\", sir."
                } else {
                    if (isFa) "فیلد متنی روی صفحه پیدا نشد قربان." else "I couldn't find an active text box to type into, sir."
                }
                LocalCommandRouter.LocalRouteResult(
                    handled = true,
                    spokenFeedback = reply,
                    category = "unified_type_text",
                    languageHint = if (isFa) "fa" else "en"
                )
            }
        }
    }

    /**
     * Executes a parsed `AgentDecision` via Accessibility + animated `GhostCursorOverlay`.
     */
    fun executeDecision(context: Context, decision: AgentDecision): Boolean {
        val acc = JarvisAccessibilityService.instance
        return when (decision.action) {
            "none", "done" -> true
            "wait" -> true
            "tap_label" -> {
                val target = decision.label.ifBlank { decision.text }
                if (acc == null || target.isBlank()) false else findAndTapLabelNode(context, acc, target)
            }
            "long_press" -> {
                if (acc == null || (decision.x <= 0 && decision.y <= 0)) false else {
                    GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                    acc.longPressAt(decision.x.toFloat(), decision.y.toFloat())
                }
            }
            "double_tap" -> {
                if (acc == null || (decision.x <= 0 && decision.y <= 0)) false else {
                    GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                    acc.doubleTapAt(decision.x.toFloat(), decision.y.toFloat())
                }
            }
            "scroll" -> {
                if (acc == null) false else {
                    val dir = decision.direction.ifBlank { "down" }
                    acc.performScrollWithFallback(dir)
                }
            }
            "drag" -> {
                if (acc == null || (decision.x <= 0 && decision.y <= 0)) false else {
                    GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                    acc.drag(decision.x.toFloat(), decision.y.toFloat(), decision.x2.toFloat(), decision.y2.toFloat())
                }
            }
            "recents" -> acc?.performRecents() ?: false
            "tap_xy" -> {
                if (acc == null || (decision.x <= 0 && decision.y <= 0)) return false
                GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                acc.tapAtCoordinates(decision.x.toFloat(), decision.y.toFloat())
            }
            "tap_sequence" -> {
                if (acc == null || decision.tapSequence.isEmpty()) return false
                var okAny = false
                for (tStep in decision.tapSequence) {
                    if (abortRequested.get()) break
                    GhostCursorOverlay.showTap(context, tStep.x.toFloat(), tStep.y.toFloat(), useAccessibilityOverlay = true)
                    if (acc.tapAtCoordinates(tStep.x.toFloat(), tStep.y.toFloat())) okAny = true
                    try {
                        Thread.sleep(tStep.delayMs.coerceIn(60L, 1200L))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                okAny
            }
            "tap" -> {
                if (acc == null) return false
                if (decision.x > 0 && decision.y > 0) {
                    GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                    acc.tapAtCoordinates(decision.x.toFloat(), decision.y.toFloat())
                } else {
                    val target = decision.label.ifBlank { decision.text }
                    if (target.isBlank()) false else findAndTapLabelNode(context, acc, target)
                }
            }
            "highlight" -> {
                if (decision.x <= 0 && decision.y <= 0) return false
                GhostCursorOverlay.showHighlightRing(context, decision.x.toFloat(), decision.y.toFloat(), radiusPx = 64f, label = decision.label)
                true
            }
            "type" -> {
                if (acc == null || decision.text.isBlank()) return false
                val root = acc.rootInActiveWindow
                var focusedNode = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: findEditableNode(root)
                if (focusedNode == null && root != null) {
                    // Try clicking a visible Search icon/bar first so typing lands in the right field (e.g., YouTube/Google)
                    val searchNode = findNodeByLabel(root, "search") ?: findNodeByLabel(root, "جستجو")
                    if (searchNode != null) {
                        val r = Rect()
                        searchNode.getBoundsInScreen(r)
                        if (!r.isEmpty) {
                        }
                        if (searchNode.isClickable) {
                            searchNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } else if (!r.isEmpty) {
                            acc.tapAtCoordinates(r.centerX().toFloat(), r.centerY().toFloat())
                        }
                        try { Thread.sleep(280L) } catch (_: InterruptedException) {}
                        val freshRoot = acc.rootInActiveWindow
                        focusedNode = freshRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            ?: findEditableNode(freshRoot)
                    }
                }
                val shouldSubmit = decision.label.equals("submit", ignoreCase = true) ||
                    decision.label.equals("enter", ignoreCase = true) ||
                    decision.label.equals("search", ignoreCase = true)
                val typedOk = if (shouldPreferClipboardPaste(decision.text)) {
                    try {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("OpenJarvis Command", decision.text))
                    } catch (_: Throwable) {}
                    if (focusedNode != null) {
                        focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        val pasted = focusedNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        if (pasted) true else acc.typeTextWithClipboardFallback(node = focusedNode, text = decision.text, submit = shouldSubmit)
                    } else {
                        acc.typeText(decision.text, autoSend = shouldSubmit)
                    }
                } else if (focusedNode != null) {
                    focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    acc.typeTextWithClipboardFallback(node = focusedNode, text = decision.text, submit = shouldSubmit)
                } else {
                    acc.typeText(decision.text, autoSend = shouldSubmit)
                }
                if (typedOk && shouldSubmit) {
                    try { Thread.sleep(180L) } catch (_: InterruptedException) {}
                    tryTapSendButton(context, acc)
                }
                typedOk
            }
            "swipe" -> {
                if (acc == null) return false
                val targetLabel = decision.label.ifBlank { decision.text }
                if (targetLabel.isNotBlank() && findAndTapLabelNode(context, acc, targetLabel)) {
                    return true
                }
                val dir = decision.direction.ifBlank {
                    val dx = decision.x2 - decision.x
                    val dy = decision.y2 - decision.y
                    when {
                        kotlin.math.abs(dx) >= kotlin.math.abs(dy) && dx < 0 -> "left"
                        kotlin.math.abs(dx) >= kotlin.math.abs(dy) && dx > 0 -> "right"
                        dy < 0 -> "up"
                        dy > 0 -> "down"
                        else -> "left"
                    }
                }
                val dm = context.resources.displayMetrics
                val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
                val h = dm.heightPixels.toFloat().coerceAtLeast(1f)
                val wantsQuickSettings = dir == "down" && (
                    decision.reply.lowercase(Locale.ROOT).contains("quick settings") ||
                    decision.reply.lowercase(Locale.ROOT).contains("notification") ||
                    decision.reply.lowercase(Locale.ROOT).contains("screen record") ||
                    (decision.y in 1..240)
                )
                when {
                    wantsQuickSettings -> {
                        acc.drag(w * 0.5f, h * 0.02f, w * 0.5f, h * 0.72f)
                    }
                    decision.x > 0 && decision.y > 0 && decision.x2 > 0 && decision.y2 > 0 -> {
                        GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                        acc.drag(decision.x.toFloat(), decision.y.toFloat(), decision.x2.toFloat(), decision.y2.toFloat())
                    }
                    isCameraPackage(lastPackage) && (dir == "left" || dir == "right") -> {
                        val yStrip = h * 0.78f
                        val sx = if (dir == "left") w * 0.80f else w * 0.20f
                        val ex = if (dir == "left") w * 0.20f else w * 0.80f
                        acc.drag(sx, yStrip, ex, yStrip)
                    }
                    else -> {
                        if (decision.x > 0 && decision.y > 0) {
                            GhostCursorOverlay.showTap(context, decision.x.toFloat(), decision.y.toFloat(), useAccessibilityOverlay = true)
                        }
                        acc.swipe(dir)
                    }
                }
            }
            "press_enter" -> {
                acc?.performPressEnter() ?: false
            }
            "back" -> acc?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) ?: false
            "home" -> acc?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) ?: false
            "open_app" -> {
                val pkg = if (decision.label.isNotBlank()) decision.label else decision.text
                if (pkg.isBlank()) {
                    false
                } else {
                    glideStickerToVisibleLabelOrFallback(context, pkg, "Opening ${pkg.take(14)}")
                    AppLauncher.isLaunchSuccessJson(AppLauncher.launchApp(context, pkg))
                }
            }
            "open_camera" -> {
                glideStickerToVisibleLabelOrFallback(context, "Camera", "Opening Camera")
                DeviceController.openCamera(context)
                true
            }
            "switch_camera" -> switchCameraWithGhostCursor(context, acc)
            "take_photo" -> takePhotoAndVerify(context, acc).first
            "draw_shape" -> acc?.performDrawShape(decision.label.ifBlank { "circle" }) ?: false
            else -> false
        }
    }

    private fun queryLatestMediaImage(context: Context): Pair<Long, Long> {
        return try {
            val uri = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val proj = arrayOf(
                android.provider.MediaStore.Images.Media._ID,
                android.provider.MediaStore.Images.Media.DATE_ADDED
            )
            context.contentResolver.query(
                uri,
                proj,
                null,
                null,
                "${android.provider.MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    val dateAdded = cursor.getLong(1)
                    id to dateAdded
                } else {
                    -1L to 0L
                }
            } ?: (-1L to 0L)
        } catch (_: Throwable) {
            -1L to 0L
        }
    }

    fun takePhotoAndVerify(context: Context, acc: JarvisAccessibilityService?): Pair<Boolean, String> {
        if (acc == null) return false to "Accessibility off"
        val beforeCaptureTimeSec = System.currentTimeMillis() / 1000L
        val (beforeId, _) = queryLatestMediaImage(context)
        val shutter = acc.findCameraShutterNode()
        val rect = Rect()
        if (shutter != null) {
            shutter.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                GhostCursorOverlay.showTap(context, rect.centerX().toFloat(), rect.centerY().toFloat(), useAccessibilityOverlay = true)
                acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
            } else {
                shutter.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        } else {
            ChainedMacroEngine.tapCameraShutter(context, acc)
        }
        try { Thread.sleep(CAMERA_CAPTURE_WAIT_MS) } catch (_: InterruptedException) {}
        val (afterId1, afterSec1) = queryLatestMediaImage(context)
        if (isCaptureConfirmed(beforeId, afterId1, beforeCaptureTimeSec, afterSec1)) {
            return true to "Photo saved"
        }
        // Retry once with direct coordinate tap on shutter center (never fake success!)
        if (rect.width() > 0 && rect.height() > 0) {
            acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
            try { Thread.sleep(CAMERA_CAPTURE_WAIT_MS) } catch (_: InterruptedException) {}
            val (afterId2, afterSec2) = queryLatestMediaImage(context)
            if (isCaptureConfirmed(beforeId, afterId2, beforeCaptureTimeSec, afterSec2)) {
                return true to "Photo saved"
            }
        }
        acc.lastTapDiagnostic = "Couldn't confirm photo was saved"
        return false to "Couldn't confirm photo was saved"
    }

    private fun switchCameraWithGhostCursor(context: Context, acc: JarvisAccessibilityService?): Boolean {
        val root = acc?.rootInActiveWindow ?: return false
        val target = findCameraSwitchNode(root) ?: return false
        val rect = Rect()
        target.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            GhostCursorOverlay.showTap(context, rect.centerX().toFloat(), rect.centerY().toFloat(), useAccessibilityOverlay = true)
        }
        return if (target.isClickable) {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else if (!rect.isEmpty) {
            acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
        } else {
            false
        }
    }

    private fun findCameraSwitchNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val text = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val combined = "$desc $text"
        val keywords = listOf(
            "switch camera", "flip camera", "change camera", "front camera", "rear camera",
            "selfie camera", "swap camera", "rotate camera", "toggle camera",
            "تعویض دوربین", "دوربین جلو", "دوربین عقب", "تغییر دوربین"
        )
        if (keywords.any { combined.contains(it) }) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findCameraSwitchNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    /**
     * Builds the prompt for a single step of the autonomous multi-step loop.
     */
    fun buildAutonomousStepPrompt(
        goal: String,
        stepIndex: Int,
        maxSteps: Int,
        stepHistory: List<String>,
        screenJson: String,
        currentPackage: String = ""
    ): String = buildString {
        val pkg = currentPackage.ifBlank { lastPackage }
        val appName = friendlyAppLabel(pkg)
        append("Android UI agent. ONE JSON action. STAY in CURRENT app. PLANNER breaks multi-step goals; VISION uses norm1000 @x,y or tap_sequence. If already in field, submit; if goal done, done:true. Routine actions: reply:\"\" (no narration). NEVER return done:true after typing or only open_app on multi-step send/reply/say/tell goals.\n")
        append("""JSON:{"reply":"","action":"tap|tap_sequence|tap_label|swipe|scroll|type|press_enter|open_app|open_camera|switch_camera|take_photo|back|home|none","done":false,"coord_space":"norm1000","x":0,"y":0,"tap_sequence":[],"text":"","label":"","dir":""}""")
        append("\nAPP: $appName (${pkg.ifBlank { "unknown" }})\n")
        if (maxSteps > 0) {
            append("Step: ${stepIndex + 1}/$maxSteps\n")
        } else {
            append("Step: ${stepIndex + 1}\n")
        }
        if (stepHistory.isNotEmpty()) {
            append("HIST: ")
            append(stepHistory.takeLast(MAX_HISTORY_LINES).joinToString(" | "))
            append("\n")
        }
        val liveCoords = if (screenJson.isNotBlank() && !screenJson.contains("@")) {
            JarvisAccessibilityService.instance?.captureCompactScreenElements(MAX_INDEXED_NODES).orEmpty()
        } else {
            ""
        }
        val compactScreen = liveCoords.ifBlank { compressScreenTree(screenJson) }
        if (compactScreen.isNotBlank()) {
            append("UI: $compactScreen\n")
        }
        val devSnippet = DeviceAwarenessIndex.buildRelevantSnippet(goal)
        if (devSnippet.isNotBlank()) {
            append("DEV: $devSnippet\n")
        }
        append("GOAL: ")
        append(goal.trim())
    }

    /**
     * Real autonomous multi-step agent loop (v6.1.0).
     * Captures live redacted screen context, picks the fastest healthy API key,
     * executes Accessibility + GhostCursorOverlay actions, re-reads screen, and repeats up to MAX_STEPS.
     */
    suspend fun runAutonomousGoalLoop(
        context: Context,
        goal: String,
        maxSteps: Int = MAX_STEPS,
        onNetworkDrop: ((String) -> Unit)? = null,
        onProgress: (reply: String, step: Int, isDone: Boolean) -> Unit
    ): AgentDecision {
        val baseCfg = ServerConfig.loadDirectLlmConfig(context).copy(maxTokens = AGENT_MAX_OUTPUT_TOKENS)
        val history = mutableListOf<String>()
        var lastDecision = AgentDecision(reply = "", action = "none", done = true)
        var lastFailureSig = ""
        var consecutiveFailures = 0
        var lastExecutedActionKey = ""
        var lastScreenSignature = ""
        var duplicateActionHits = 0
        var step = 0
        var activeGoal = goal
        var lastLlmCallStartMs = 0L
        var lastFailedScreenSig = ""
        var duplicateFallbackTried = false
        var lastPopupDismissSig = ""
        var pendingAppLoadWait = false
        resetDuplicateGuardState()

        // 0-token pre-step: if goal is "open <app> and <rest>", launch <app> immediately first
        val lead = splitLeadingAppLaunchGoal(goal)
        if (lead != null) {
            val (leadApp, restGoal) = lead
            glideStickerToVisibleLabelOrFallback(context, leadApp, "Opening $leadApp")
            val opened = if (leadApp.equals("Camera", ignoreCase = true)) {
                DeviceController.openCamera(context); true
            } else {
                AppLauncher.isLaunchSuccessJson(AppLauncher.launchApp(context, leadApp))
            }
            if (opened) {
                history.add("0:open_app $leadApp ok")
                activeGoal = restGoal
                onProgress("Opening $leadApp...", 0, false)
                JarvisAccessibilityService.instance?.waitForAppContentReady(
                    maxWaitMs = APP_LOAD_WAIT_MAX_MS,
                    pollIntervalMs = APP_LOAD_POLL_INTERVAL_MS,
                    shouldAbort = { abortRequested.get() }
                )
            }
        }

        while (maxSteps <= 0 || step < maxSteps) {
            if (abortRequested.get()) {
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                return AgentDecision(reply = "Stopped.", action = "none", done = true)
            }
            val currentStep = step
            step++
            if (pendingAppLoadWait) {
                pendingAppLoadWait = false
                JarvisAccessibilityService.instance?.waitForAppContentReady(
                    maxWaitMs = APP_LOAD_WAIT_MAX_MS,
                    pollIntervalMs = APP_LOAD_POLL_INTERVAL_MS,
                    shouldAbort = { abortRequested.get() }
                )
            }
            val screenJson = readRedactedScreenJson(context)
            val latestEntry = AlwaysOnScreenContext.getLatest()
            val nodeCount = latestEntry?.redactedSummary?.lines()?.count { it.isNotBlank() } ?: 0
            lastPackage = latestEntry?.packageName.orEmpty()
            lastNodeCount = nodeCount
            val accForSig = JarvisAccessibilityService.instance
            val currentLoopScreenSig = buildRichScreenSignature(
                packageName = lastPackage.ifBlank { accForSig?.lastWindowPackage.orEmpty() },
                windowId = accForSig?.lastWindowId ?: -1,
                elementCount = nodeCount,
                compactTree = compressScreenTree(screenJson)
            )

            // v8.7.0 Zero-token safe "like" handler: explicit Like node (never nav tabs), else center double-tap
            if (goalWantsLike(activeGoal) && accForSig != null) {
                val likeNode = accForSig.findSafeLikeNode()
                val liked = if (likeNode != null) {
                    val lRect = Rect()
                    likeNode.getBoundsInScreen(lRect)
                    if (lRect.width() > 0 && lRect.height() > 0) {
                        GhostCursorOverlay.showTap(context, lRect.centerX().toFloat(), lRect.centerY().toFloat(), useAccessibilityOverlay = true)
                        accForSig.tapAtCoordinates(lRect.centerX().toFloat(), lRect.centerY().toFloat())
                    } else {
                        accForSig.clickNodeOrParent(likeNode)
                    }
                } else {
                    val (sw, sh) = accForSig.getScreenDimensions()
                    val (cx, cy) = computeMediaDoubleTapPoint(sw, sh)
                    GhostCursorOverlay.showTap(context, cx, cy, useAccessibilityOverlay = true)
                    accForSig.doubleTapAtCoordinates(cx, cy)
                }
                if (liked) {
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "")
                    onProgress("", currentStep + 1, true)
                    return AgentDecision(reply = "", action = "tap_label", label = "Like", done = true)
                }
            }

            // v8.4.0 Zero-token universal modal/upsell dismiss check
            val accPopup = JarvisAccessibilityService.instance
            if (accPopup != null && !isRichContextMenuVisible(screenJson)) {
                val popupNode = accPopup.findDismissPopupNode()
                val popupSig = "$lastPackage|$currentLoopScreenSig"
                if (popupNode != null && popupSig != lastPopupDismissSig) {
                    lastPopupDismissSig = popupSig
                    val pRect = Rect()
                    popupNode.getBoundsInScreen(pRect)
                    if (pRect.width() > 0 && pRect.height() > 0) {
                        GhostCursorOverlay.showTap(context, pRect.centerX().toFloat(), pRect.centerY().toFloat(), useAccessibilityOverlay = true)
                        accPopup.tapAtCoordinates(pRect.centerX().toFloat(), pRect.centerY().toFloat())
                    } else {
                        popupNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    delay(POPUP_DISMISS_SETTLE_MS)
                    val afterTapSig = compressScreenTree(readRedactedScreenJson(context)).hashCode().toString()
                    if (afterTapSig == currentLoopScreenSig) {
                        // Stubborn popup didn't close on tap: try GLOBAL_ACTION_BACK once!
                        accPopup.performGlobalBack()
                        delay(POPUP_DISMISS_SETTLE_MS)
                        history.add("${currentStep + 1}:popup_dismiss tap+back (0-tok)")
                    } else {
                        history.add("${currentStep + 1}:popup_dismiss tap ok (0-tok)")
                    }
                    continue
                }
            }

            // v8.4.0 429 quota protection: never re-query LLM on a byte-identical stuck/loading screen
            val isCanvasOrSeq = nodeCount < 6 || lastExecutedActionKey.startsWith("tap_sequence")
            if (!isCanvasOrSeq && shouldSkipUnchangedScreenLlmCall(currentLoopScreenSig, lastFailedScreenSig, consecutiveFailures)) {
                val stuckMsg = "Screen didn't change — stopping."
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, stuckMsg)
                onProgress(stuckMsg, currentStep + 1, false)
                return AgentDecision(reply = stuckMsg, action = "none", done = false)
            }

            // v6.9.1 Zero-token universal Reply menu guard: if goal wants to reply and a Reply button is already open, tap it immediately
            val goalLowGuard = activeGoal.lowercase(Locale.ROOT)
            val wantsReplyTap = goalLowGuard.contains("reply") || goalLowGuard.contains("پاسخ") || goalLowGuard.contains("ریپلای")
            if (wantsReplyTap && isRichContextMenuVisible(screenJson)) {
                val acc = JarvisAccessibilityService.instance
                if (acc != null && findAndTapLabelNode(context, acc, "Reply")) {
                    history.add("${currentStep + 1}:tap Reply ok (0-tok)")
                    onProgress("Tapping Reply...", currentStep + 1, false)
                    delay(450L)
                    continue
                }
            }

            val prompt = buildAutonomousStepPrompt(activeGoal, currentStep, maxSteps, history, screenJson, lastPackage)
            android.util.Log.d("UnifiedAgentBrain", "TokenSaver promptEst=${estimateTokens(prompt)} tokens, nodes=$nodeCount, pkg=$lastPackage")

            // v9.0.0 Vision-First trigger for visual/spatial UI goals & sparse screens (< 4 nodes)
            val wantsShot = shouldPreferVisionForGoal(activeGoal, nodeCount) ||
                shouldAttachPixelVision(nodeCount, lastPackage, goal, prevStepFailed = consecutiveFailures > 0, screenText = screenJson)
            val screenshotB64 = if (wantsShot) {
                val b64 = JarvisAccessibilityService.instance?.captureScreenBase64Suspend()
                if (!b64.isNullOrBlank()) {
                    lastShotTimestampMs = System.currentTimeMillis()
                    lastShotBytes = (b64.length * 3) / 4
                    lastShotError = ""
                } else {
                    lastShotError = if (JarvisAccessibilityService.instance == null) "Accessibility off" else "Screenshot unavailable"
                }
                b64
            } else {
                null
            }

            val humanStatus = if (currentStep == 0) "Checking screen..." else "Working..."
            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, humanStatus)

            // v9.0.0 4-Role Routing: resolve dedicated PLANNER (text) or SCREEN_VISION (screenshot) slot first
            val activeRole = if (!screenshotB64.isNullOrBlank()) AgentRole.SCREEN_VISION else AgentRole.PLANNER
            val roleSlots = AgentRoleConfig.loadAllSlots(context)
            val roleCfg = AgentRoleConfig.resolveForContext(context, activeRole, baseCfg)
            val hasDedicatedRoleKey = AgentRoleConfig.hasDedicatedSlot(activeRole, roleSlots)
            JarvisDiagnostics.log("ROLE", "role=${activeRole.id} provider=${roleCfg.provider} model=${roleCfg.model}")

            // Build candidate chain across ALL healthy keys & ALL providers in ApiKeyPool
            ApiKeyPool.listKeys(context) // ensure persisted pool is loaded
            val ranked = ApiKeyPool.getRankedHealthyKeys()
            val poolCandidates: List<Pair<ApiKeyPool.KeyEntry?, DirectLlmClient.LlmConfig>> = if (ranked.isNotEmpty()) {
                ranked.map { entry ->
                    val entryProv = DirectLlmClient.resolveProvider(entry.provider, entry.apiKey)
                    val preferredModel = if (entryProv == roleCfg.provider && roleCfg.model.isNotBlank()) {
                        roleCfg.model.trim().removePrefix("models/")
                    } else {
                        DirectLlmClient.defaultModelForProvider(entryProv)
                    }
                    entry to roleCfg.copy(
                        provider = entryProv,
                        apiKey = entry.apiKey.trim(),
                        model = preferredModel,
                        customBaseUrl = entry.baseUrl.ifBlank { roleCfg.customBaseUrl }
                    )
                }
            } else {
                listOf(null to roleCfg)
            }
            val candidates: List<Pair<ApiKeyPool.KeyEntry?, DirectLlmClient.LlmConfig>> = if (hasDedicatedRoleKey) {
                listOf(null to roleCfg) + poolCandidates
            } else {
                poolCandidates
            }

            var result: DirectLlmClient.LlmResult? = null
            var winningEntry: ApiKeyPool.KeyEntry? = null
            var winningLatencyMs = 0L
            var allNetworkDrop = true

            for ((entry, candidateCfg) in candidates) {
                val modelQueue = listOf(candidateCfg.model) +
                    DirectLlmClient.fallbackChatModelsForProvider(candidateCfg.provider)
                        .filterNot { it.equals(candidateCfg.model, ignoreCase = true) }

                var succeededOnKey = false
                for (tryModel in modelQueue) {
                    if (DirectLlmClient.isKeyModelCoolingDown(candidateCfg.apiKey, tryModel)) {
                        continue
                    }
                    // RPM-safe pacing between consecutive cloud LLM calls
                    val nowBeforeCall = System.currentTimeMillis()
                    val gap = MIN_LLM_CALL_GAP_MS - (nowBeforeCall - lastLlmCallStartMs)
                    if (lastLlmCallStartMs > 0L && gap > 0L) {
                        delay(gap)
                    }
                    if (abortRequested.get()) {
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                        return AgentDecision(reply = "Stopped.", action = "none", done = true)
                    }
                    lastLlmCallStartMs = System.currentTimeMillis()
                    val tryCfg = candidateCfg.copy(model = tryModel)
                    val startMs = lastLlmCallStartMs
                    val stepTimeoutMs = if (!screenshotB64.isNullOrBlank()) VISION_STEP_TIMEOUT_MS else TEXT_STEP_TIMEOUT_MS
                    val r = kotlinx.coroutines.withTimeoutOrNull(stepTimeoutMs) {
                        DirectLlmClient.completeVisionJson(
                            prompt = prompt,
                            screenshotBase64Jpeg = screenshotB64,
                            config = tryCfg,
                            allowTextOnlyFallback = true
                        )
                    } ?: DirectLlmClient.LlmResult(
                        ok = false,
                        provider = tryCfg.provider,
                        model = tryCfg.model,
                        httpCode = 408,
                        errorMessage = "Timed out after ${stepTimeoutMs / 1000}s"
                    )
                    val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    result = r
                    if (r.ok) {
                        winningEntry = entry
                        winningLatencyMs = latencyMs
                        allNetworkDrop = false
                        succeededOnKey = true
                        break
                    }
                    val kind = DirectLlmClient.classifyError(r.httpCode, r.errorMessage)
                    if (kind != DirectLlmClient.PoolErrorKind.NETWORK_DROP) {
                        allNetworkDrop = false
                    }
                    if (kind == DirectLlmClient.PoolErrorKind.RATE_LIMIT_429) {
                        val cdMs = if (r.retryAfterMs > 0L) r.retryAfterMs else DirectLlmClient.DEFAULT_MODEL_COOLDOWN_MS
                        DirectLlmClient.recordKeyModelCooldown(candidateCfg.apiKey, tryModel, cdMs)
                        continue
                    }
                    if (kind == DirectLlmClient.PoolErrorKind.MODEL_404 || r.httpCode == 400 || r.httpCode == 422) {
                        continue
                    }
                    if (entry != null) {
                        ApiKeyPool.recordFailure(id = entry.id, httpCode = r.httpCode, context = context)
                    }
                    break
                }
                if (succeededOnKey) break
            }

            if (abortRequested.get()) {
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                return AgentDecision(reply = "Stopped.", action = "none", done = true)
            }
            val finalRes = result
            if (finalRes == null || !finalRes.ok) {
                val rawErr = finalRes?.errorMessage ?: "All models cooling down"
                val shortErr = formatShortErrorReason(finalRes?.httpCode ?: 429, rawErr)
                if (currentStep == 0 && (allNetworkDrop || NetworkMonitor.isNetworkDropError(rawErr)) && onNetworkDrop != null) {
                    onNetworkDrop(shortErr)
                    return AgentDecision(reply = "", action = "none", done = true)
                }
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, shortErr)
                onProgress(shortErr, currentStep + 1, false)
                return AgentDecision(reply = shortErr, action = "none", done = false)
            }

            if (winningEntry != null) {
                ApiKeyPool.recordSuccess(id = winningEntry.id, latencyMs = winningLatencyMs, context = context)
            }
            val resultOkText = finalRes.text

            val dm = context.resources.displayMetrics
            val hasShot = !screenshotB64.isNullOrBlank()
            val encW = if (hasShot) VisionEngine.lastEncodedWidth else 0
            val encH = if (hasShot) VisionEngine.lastEncodedHeight else 0
            val (realW, realH) = if (hasShot) {
                resolveOrientedScreenSize(dm.widthPixels, dm.heightPixels, encW, encH)
            } else {
                dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
            }
            val srcSize = if (hasShot) {
                if (encW > 0 && encH > 0) encW to encH else computeVisionSourceSize(realW, realH)
            } else {
                0 to 0
            }
            val rawDecision = parseResponse(
                raw = resultOkText,
                screenWidthPx = realW,
                screenHeightPx = realH,
                sourceWidthPx = srcSize.first,
                sourceHeightPx = srcSize.second
            )
            val decision = if (rawDecision.action == "type" && rawDecision.text.isNotBlank()) {
                val cleanedBody = sanitizeMessageBodyBeforeType(rawDecision.text, activeGoal)
                if (cleanedBody != rawDecision.text) rawDecision.copy(text = cleanedBody) else rawDecision
            } else {
                rawDecision
            }
            lastDecision = decision
            val rawSafeReply = sanitizeDisplayAndSpeechText(decision.reply)
            val safeReply = rawSafeReply.ifBlank {
                describeActionStatus(decision.action, decision.label, decision.text, decision.direction)
            }

            if (decision.action == "none") {
                if (isValidSilentDone(decision.action, decision.done, rawSafeReply)) {
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "")
                    onProgress("", step + 1, true)
                    return decision.copy(reply = "", done = true)
                }
                if (safeReply.isNotBlank()) {
                    val emitReply = if (shouldCompleteSilently(decision.action, activeGoal)) "" else safeReply
                    if (emitReply.isEmpty()) {
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "")
                    }
                    onProgress(emitReply, step + 1, true)
                    return decision.copy(reply = emitReply, done = true)
                } else {
                    val failMsg = formatShortErrorReason(finalRes.httpCode, finalRes.text)
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, failMsg)
                    onProgress(failMsg, currentStep + 1, false)
                    return decision.copy(reply = failMsg, done = false)
                }
            }

            if (abortRequested.get()) {
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                return AgentDecision(reply = "Stopped.", action = "none", done = true)
            }

            // v8.8.0/v9.1.3 Compose-box overwrite safety guard: protect existing drafts, AND if goal wants Send, immediately submit!
            if (decision.action == "type" && decision.text.isNotBlank()) {
                val accNow = JarvisAccessibilityService.instance
                val currentFieldText = getFocusedOrSearchFieldText(accNow)
                val wantsSendNow = goalImpliesSend(activeGoal) || goalWantsVerifiedSubmit(activeGoal) || isStandaloneSendCommand(activeGoal)
                if (shouldProtectExistingComposeText(currentFieldText, activeGoal) &&
                    !isTextAlreadyPresentInField(currentFieldText, decision.text)
                ) {
                    if (wantsSendNow) {
                        JarvisDiagnostics.log("SEND", "guard_send_existing existingLen=${currentFieldText.length} goal='${activeGoal.take(24)}'")
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, "Sending...")
                        val submitted = submitAndVerify(context, accNow, currentFieldText, cmdHint = activeGoal)
                        val msg = if (submitted) "Sent!" else "Couldn't press Send"
                        onProgress(msg, step + 1, submitted)
                        if (submitted) {
                            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, msg)
                            return decision.copy(action = "press_enter", reply = msg, done = true)
                        }
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, msg)
                        return decision.copy(action = "none", reply = msg, done = false)
                    }
                    val protMsg = "Kept existing draft."
                    JarvisDiagnostics.log("SEND", "blocked_overwrite existingLen=${currentFieldText.length} goal='${activeGoal.take(24)}'")
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, protMsg)
                    onProgress(protMsg, currentStep + 1, false)
                    return decision.copy(action = "none", reply = protMsg, done = true)
                }
                if (isTextAlreadyPresentInField(currentFieldText, decision.text)) {
                    if (goalWantsSubmitOrEnter(activeGoal) || wantsSendNow) {
                        val submitted = submitAndVerify(context, accNow, currentFieldText)
                        history.add("${currentStep + 1}:ALREADY_TYPED -> submit ${if (submitted) "verified" else "unverified"}")
                        val msg = if (submitted) "Sent!" else "Typed, couldn't press Send"
                        onProgress(msg, step + 1, submitted)
                        if (submitted) {
                            return decision.copy(action = "press_enter", reply = msg, done = true)
                        }
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, msg)
                        return decision.copy(reply = msg, done = false)
                    } else {
                        history.add("${currentStep + 1}:ALREADY_TYPED ok")
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "")
                        onProgress("", step + 1, true)
                        return decision.copy(reply = "", done = true)
                    }
                }
            }

            // v7.1.0 Duplicate-Action Guard: avoid spinning on identical action + unchanged screen
            val screenSig = compressScreenTree(screenJson).hashCode().toString()
            val actionKey = "${decision.action}|${decision.label.trim().lowercase(Locale.ROOT)}|${decision.text.trim().lowercase(Locale.ROOT)}"
            if (actionKey == lastExecutedActionKey && actionKey.isNotBlank()) {
                duplicateActionHits++
                if (screenSig == lastScreenSignature || duplicateActionHits >= 2) {
                    history.add("${currentStep + 1}:DUPLICATE_BLOCKED ${decision.action}")
                    if (shouldBypassStallAndBack(decision.action, nodeCount, activeGoal)) {
                        history.add("${currentStep + 1}:canvas_no_back")
                        JarvisDiagnostics.log("AGENT", "canvas_no_back action=${decision.action} nodes=$nodeCount")
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, "Done")
                        return decision.copy(reply = rawSafeReply, done = true)
                    }
                    if (shouldAllowDuplicateFallback(duplicateActionHits, duplicateFallbackTried)) {
                        duplicateFallbackTried = true
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, "Trying back...")
                        JarvisAccessibilityService.instance?.performGlobalBack()
                        delay(POPUP_DISMISS_SETTLE_MS)
                        continue
                    }
                    if (duplicateActionHits >= MAX_CONSECUTIVE_STALLS || duplicateFallbackTried) {
                        val dupMsg = "Already tried that — stopping."
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, dupMsg)
                        return decision.copy(reply = dupMsg, done = false)
                    }
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, "Trying another way...")
                    delay(STEP_SETTLE_DELAY_MS)
                    continue
                }
            } else {
                duplicateActionHits = 0
                duplicateFallbackTried = false
            }

            if (safeReply.isNotBlank() && !shouldCompleteSilently(decision.action, activeGoal)) {
                onProgress(safeReply, step + 1, false)
            }
            if (abortRequested.get()) {
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                return AgentDecision(reply = "Stopped.", action = "none", done = true)
            }

            val blockedGallery = decision.action == "open_app" &&
                shouldBlockGalleryLaunchFromCamera(lastPackage, decision.label.ifBlank { decision.text }, goal)
            val ok = if (blockedGallery) {
                history.add("blocked_gallery_in_camera")
                false
            } else {
                executeDecision(context, decision).also { execOk ->
                    lastExecutedActionKey = actionKey
                    lastScreenSignature = screenSig
                    history.add("${currentStep + 1}:${decision.action} ${decision.label.ifBlank { decision.direction }} ${if (execOk) "ok" else "fail"}".trim())
                }
            }
            if (abortRequested.get()) {
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "Stopped")
                return AgentDecision(reply = "Stopped.", action = "none", done = true)
            }

            if (ok && (decision.action == "open_app" || decision.action == "open_camera")) {
                pendingAppLoadWait = true
            }
            if (ok) {
                lastFailureSig = ""
                lastFailedScreenSig = ""
                consecutiveFailures = 0
            } else {
                val failSig = "${decision.action}|${decision.label}|${decision.direction}"
                consecutiveFailures = if (failSig == lastFailureSig) consecutiveFailures + 1 else 1
                lastFailureSig = failSig
                lastFailedScreenSig = screenSig
                if (decision.action == "take_photo") {
                    val photoErr = "Couldn't confirm photo was saved"
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, photoErr)
                    onProgress(photoErr, currentStep + 1, false)
                    return decision.copy(reply = photoErr, done = false)
                }
                val tapDiag = JarvisAccessibilityService.instance?.lastTapDiagnostic.orEmpty()
                val errMsg = if (tapDiag.isNotBlank()) tapDiag else "Couldn't ${decision.action.replace('_', ' ')}."
                if (consecutiveFailures >= MAX_CONSECUTIVE_STALLS) {
                    val stallMsg = if (tapDiag.isNotBlank()) tapDiag else "Got stuck after $consecutiveFailures tries — stopping."
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, stallMsg)
                    return decision.copy(reply = stallMsg, done = false)
                }
                DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, "Trying another way...")
            }

            // v8.0.0 Never fake "Sent! Done!" if text is still sitting unsent in the compose box
            if (decision.action == "type" && ok && (goalWantsVerifiedSubmit(activeGoal) || goalImpliesSend(activeGoal))) {
                val verified = submitAndVerify(context, JarvisAccessibilityService.instance, decision.text)
                if (verified) {
                    val sentMsg = "Sent!"
                    onProgress(sentMsg, step + 1, true)
                    return decision.copy(reply = sentMsg, done = true)
                } else {
                    val failMsg = "Typed, couldn't press Send"
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.ERROR, failMsg)
                    onProgress(failMsg, step + 1, false)
                    return decision.copy(reply = failMsg, done = false)
                }
            }

            if (decision.done) {
                val onlyOpenedApp = (decision.action == "open_app" || decision.action == "open_camera") ||
                    (history.isNotEmpty() && history.all { it.contains(":open_app") || it.contains(":open_camera") })
                if (isMultiStepGoal(activeGoal) && onlyOpenedApp) {
                    history.add("${currentStep + 1}:refused_premature_done_after_open_app")
                    delay(STEP_SETTLE_DELAY_MS)
                    continue
                }
                if (shouldCompleteSilently(decision.action, activeGoal)) {
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.IDLE, "")
                    onProgress("", step + 1, true)
                    return decision.copy(reply = "", done = true)
                }
                val doneMsg = rawSafeReply.ifBlank { if (isValidSilentDone(decision.action, true, rawSafeReply)) "" else "Done!" }
                onProgress(doneMsg, step + 1, true)
                return decision.copy(reply = doneMsg, done = true)
            }
            delay(STEP_SETTLE_DELAY_MS)
        }
        return lastDecision.copy(done = true)
    }

    /**
     * Best-effort clickable-parent tap for messaging Send buttons ("Send", "Send message", "ارسال")
     * after injecting text so Telegram/WhatsApp replies actually get delivered.
     */
    private fun tryTapSendButton(context: Context, acc: JarvisAccessibilityService): Boolean {
        val candidates = listOf("send message", "send", "ارسال")
        for (needle in candidates) {
            if (findAndTapLabelNode(context, acc, needle)) return true
        }
        return false
    }

    private fun findAndTapLabelNode(
        context: Context,
        acc: JarvisAccessibilityService,
        rawLabel: String
    ): Boolean {
        val needles = expandSynonyms(rawLabel)
        val root = acc.getForegroundAppRoot() ?: run {
            acc.lastTapDiagnostic = "No foreground window"
            return false
        }
        val found = needles.firstNotNullOfOrNull { findNodeByLabel(root, it) }
        if (found != null) {
            val rect = Rect()
            found.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                GhostCursorOverlay.showTap(context, rect.centerX().toFloat(), rect.centerY().toFloat(), useAccessibilityOverlay = true)
            }
            // Prefer real coordinate gesture for reliability on custom views (Instagram stories, Telegram rows, Compose),
            // trying ACTION_CLICK first only if bounds are unavailable.
            if (rect.width() > 0 && rect.height() > 0) {
                val tapped = acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
                if (tapped) return true
            }
            var target: AccessibilityNodeInfo? = found
            var depth = 0
            while (target != null && depth < 4) {
                if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                target = target.parent
                depth++
            }
            return false
        }

        // Live v8.3.0 wiring: ordinal ("first story", "3rd from left", "دومی") & fuzzy STT matching!
        val screenItems = acc.captureScreenItems(MAX_INDEXED_NODES)
        val ordinalHit = resolveOrdinalElement(rawLabel, screenItems)
        if (ordinalHit != null) {
            GhostCursorOverlay.showTap(context, ordinalHit.cx.toFloat(), ordinalHit.cy.toFloat(), useAccessibilityOverlay = true)
            return acc.tapAtCoordinates(ordinalHit.cx.toFloat(), ordinalHit.cy.toFloat())
        }
        val fuzzyHit = fuzzyMatchVisibleItem(rawLabel, screenItems)
        if (fuzzyHit != null) {
            GhostCursorOverlay.showTap(context, fuzzyHit.cx.toFloat(), fuzzyHit.cy.toFloat(), useAccessibilityOverlay = true)
            return acc.tapAtCoordinates(fuzzyHit.cx.toFloat(), fuzzyHit.cy.toFloat())
        }
        acc.lastTapDiagnostic = "No match for '${rawLabel.take(24)}'"
        return false
    }

    private fun findNodeByLabel(node: AccessibilityNodeInfo?, needle: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val h = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) node.hintText?.toString()?.lowercase(Locale.ROOT).orEmpty() else ""
        val vid = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        if (t.contains(needle) || d.contains(needle) || h.contains(needle) || vid.contains(needle)) return node
        for (i in 0 until node.childCount) {
            val res = findNodeByLabel(node.getChild(i), needle)
            if (res != null) return res
        }
        return null
    }

    data class ScreenItem(
        val label: String,
        val cx: Int,
        val cy: Int,
        val isClickable: Boolean = true
    )

    /**
     * Pure-JVM row-aligned Send button coordinate calculation (v8.2.0).
     * Always aligns Y with inputRect.centerY() so Send is hit whether keyboard is open OR closed.
     */
    fun computeSendButtonPoint(
        inputLeft: Int,
        inputTop: Int,
        inputRight: Int,
        inputBottom: Int,
        screenWidth: Int,
        screenHeight: Int,
        isRtl: Boolean = false
    ): Pair<Float, Float> {
        val sw = screenWidth.coerceAtLeast(100)
        val sh = screenHeight.coerceAtLeast(100)
        val cy = ((inputTop + inputBottom) / 2f).coerceIn(1f, (sh - 1).toFloat())
        val defaultRightX = sw * 0.915f
        val defaultLeftX = sw * 0.085f
        val cx = if (isRtl) {
            val beside = inputLeft - (sw * 0.055f)
            if (beside > sw * 0.04f) beside.coerceIn(sw * 0.04f, sw * 0.15f) else defaultLeftX
        } else {
            val beside = inputRight + (sw * 0.055f)
            if (beside in (sw * 0.85f)..(sw * 0.96f)) beside else defaultRightX
        }.coerceIn(1f, (sw - 1).toFloat())
        return cx to cy
    }

    /**
     * Pure-JVM ordinal selector across visible row/list items (EN & FA).
     * Handles "first", "second", "third", "last", "1st", "2nd", "3rd", "from left/right", "اولی", "دومی", "سومی".
     */
    fun resolveOrdinalElement(query: String, items: List<ScreenItem>): ScreenItem? {
        if (items.isEmpty()) return null
        val q = query.trim().lowercase(Locale.ROOT)
        val fromRight = q.contains("from right") || q.contains("از راست")
        val sorted = if (fromRight) items.sortedByDescending { it.cx } else items.sortedWith(compareBy({ it.cy / 80 }, { it.cx }))
        val idx = when {
            q.contains("last") || q.contains("آخری") || q.contains("آخر") -> sorted.lastIndex
            q.contains("first") || q.contains("1st") || q.contains("اولی") || q.contains("اول") -> 0
            q.contains("second") || q.contains("2nd") || q.contains("دومی") || q.contains("دوم") -> 1
            q.contains("third") || q.contains("3rd") || q.contains("سومی") || q.contains("سوم") -> 2
            q.contains("fourth") || q.contains("4th") || q.contains("چهارمی") -> 3
            else -> return null
        }
        return sorted.getOrNull(idx)
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    private fun phoneticSkeleton(s: String): String {
        return s.lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9؀-ۿ]+"""), "")
            .replace(Regex("""[aeiou]"""), "")
            .replace("ph", "f")
            .replace("c", "k")
            .replace("w", "v")
    }

    /**
     * Pure-JVM fuzzy matcher for visible on-screen items before falling back to Search.
     */
    fun fuzzyMatchVisibleItem(query: String, items: List<ScreenItem>, minScore: Double = 0.45): ScreenItem? {
        val cleanQ = query.trim().lowercase(Locale.ROOT)
        if (cleanQ.length < 2 || items.isEmpty()) return null
        val qTokens = cleanQ.split(Regex("""\s+""")).filter { it.length >= 2 }.toSet()
        val qSkel = phoneticSkeleton(cleanQ)
        var best: ScreenItem? = null
        var bestScore = 0.0
        for (item in items) {
            val lbl = item.label.trim().lowercase(Locale.ROOT)
            if (lbl.isEmpty()) continue
            if (lbl == cleanQ || lbl.contains(cleanQ)) return item
            val maxLen = maxOf(cleanQ.length, lbl.length).coerceAtLeast(1)
            val levScore = 1.0 - (levenshteinDistance(cleanQ, lbl).toDouble() / maxLen)
            val lTokens = lbl.split(Regex("""\s+""")).filter { it.length >= 2 }.toSet()
            val tokScore = if (qTokens.isNotEmpty() && lTokens.isNotEmpty()) {
                qTokens.intersect(lTokens).size.toDouble() / maxOf(qTokens.size, lTokens.size)
            } else 0.0
            val lSkel = phoneticSkeleton(lbl)
            val skelMax = maxOf(qSkel.length, lSkel.length).coerceAtLeast(1)
            val skelScore = if (qSkel.isNotEmpty() && lSkel.isNotEmpty()) {
                1.0 - (levenshteinDistance(qSkel, lSkel).toDouble() / skelMax)
            } else 0.0
            val score = maxOf(levScore, tokScore * 0.95, skelScore * 0.9)
            if (score > bestScore) {
                bestScore = score
                best = item
            }
        }
        return if (bestScore >= minScore) best else null
    }

    /**
     * Zero-token standalone "send it" / "send" / "press send" / "بفرست" / "ارسال کن" matcher.
     */
    fun isStandaloneSendCommand(rawText: String): Boolean {
        val norm = rawText.trim().lowercase(Locale.ROOT)
            .replace(Regex("""^(?:hey\s+)?jarvis[,:\s]+"""), "")
            .replace(Regex("""[,:\s]+jarvis[.!?]*$"""), "")
            .replace(Regex("""^(?:هی\s+)?جارویس[،,:\s]+"""), "")
            .replace(Regex("""[.!?،؟]+$"""), "")
            .trim()
        return norm in setOf(
            "send", "send it", "send it now", "send this", "send now",
            "send message", "send the message", "send this message", "send my message",
            "press send", "hit send", "tap send", "submit", "submit it",
            "بفرست", "بفرستش", "بفرست دیگه", "اینو بفرست", "همینو بفرست",
            "ارسال", "ارسال کن", "ارسالش کن", "ارسال شود", "دکمه ارسال",
            "پیام رو بفرست", "پیامو بفرست", "این پیام رو بفرست", "پیام را ارسال کن", "ارسال پیام"
        )
    }

    private val TRAILING_SEND_CLAUSE_RE = Regex(
        """\s+(?:and\s+send(?:\s+it)?|then\s+send(?:\s+it)?|and|then|و\s+بفرست(?:ش)?|و\s+ارسال(?:ش)?\s*کن|و\s+سندش?\s*کن|و|بعد)\s*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * v9.1.3 Strips dangling trailing connectors ("and", "and send", "و بفرست", "و") from message bodies
     * on send-intent goals so "say hello and send it" types "hello" instead of "hello and".
     */
    fun sanitizeMessageBodyBeforeType(text: String, goal: String): String {
        val raw = text.trim()
        if (raw.isEmpty()) return raw
        if (!goalImpliesSend(goal) && !goalWantsVerifiedSubmit(goal)) return raw
        var cleaned = raw
        repeat(2) {
            val next = cleaned.replace(TRAILING_SEND_CLAUSE_RE, "").trim()
            if (next.isEmpty() || next == cleaned) return cleaned
            cleaned = next
        }
        return cleaned
    }

    val SILENT_UI_ACTIONS = setOf(
        "open_app", "open_camera", "switch_camera", "take_photo",
        "tap", "tap_label", "long_press", "double_tap",
        "swipe", "scroll", "drag", "back", "home", "recents",
        "press_enter", "highlight", "draw_shape", "wait", "done", "type"
    )

    private val IMPORTANT_REPORT_GOAL_HINTS = listOf(
        "send", "reply", "post", "email", "sms", "message", "text ",
        "remember", "save note", "save memory", "reminder", "setting", "toggle",
        "turn on", "turn off", "wifi", "bluetooth", "alarm", "timer",
        "بفرست", "ارسال", "پاسخ", "ریپلای", "پست", "ایمیل", "پیام", "ذخیره", "یادآور", "خاموش", "روشن"
    )

    private val QUESTION_GOAL_HINTS = listOf(
        "?", "what ", "who ", "where ", "when ", "why ", "how ", "explain", "tell me",
        "کیست", "چیست", "کجاست", "چرا", "چطور", "توضیح"
    )

    /**
     * Pure-JVM classifier (v8.1.0): returns true when a completed UI outcome should finish
     * silently (no TTS, no extra LLM confirmation call, immediate Idle/Ready) instead of
     * narrating routine visible actions.
     */
    fun shouldCompleteSilently(
        action: String,
        goal: String,
        isError: Boolean = false,
        isAmbiguous: Boolean = false
    ): Boolean {
        if (isError || isAmbiguous) return false
        val g = goal.trim().lowercase(Locale.ROOT)
        if (QUESTION_GOAL_HINTS.any { g.contains(it) }) return false
        if (IMPORTANT_REPORT_GOAL_HINTS.any { g.contains(it) }) return false
        val normAction = normalizeActionName(action)
        if (normAction == "none") return g.isNotEmpty()
        return normAction in SILENT_UI_ACTIONS
    }

    /**
     * Pure-JVM helper (v8.1.0): empty reply on done:true is a valid silent completion
     * rather than an AI error / "No reply from AI".
     */
    fun isValidSilentDone(action: String, done: Boolean, sanitizedReply: String): Boolean {
        if (!done) return false
        if (sanitizedReply.isNotBlank()) return false
        val normAction = normalizeActionName(action)
        return normAction == "none" || normAction in SILENT_UI_ACTIONS
    }

    val SUBMIT_LABEL_KEYWORDS = listOf(
        "send", "submit", "search", "go", "done", "post", "reply", "ارسال", "جستجو", "ثبت", "پست"
    )
    val SUBMIT_VIEW_ID_KEYWORDS = listOf(
        "btn_send", "send_button", "send_btn", "chat_send", "compose_send", "message_send",
        "send", "submit", "search_go_btn", "search", "action_send", "post"
    )

    /**
     * Pillar #3 (v8.0.0) pure-JVM verification: returns true ONLY if the input field
     * actually cleared/emptied or the screen materially changed without the text still sitting unsent.
     */
    fun verifySubmitSucceeded(
        preText: String,
        postText: String,
        preSig: String,
        postSig: String
    ): Boolean {
        val pre = preText.trim()
        val post = postText.trim()
        if (pre.isNotEmpty() && post.isEmpty()) return true
        if (pre.isNotEmpty() && isTextAlreadyPresentInField(post, pre)) return false
        if (preSig.isNotBlank() && postSig.isNotBlank() && preSig != postSig) return true
        return false
    }

    /**
     * Pure-JVM check for goals that require verified submission (never fake "Sent! Done!").
     */
    fun goalWantsVerifiedSubmit(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        return listOf(
            "send", "reply", "search", "post", "submit", "enter", "comment",
            "بفرست", "ارسال", "پاسخ", "ریپلای", "سرچ", "جستجو", "پست", "ثبت"
        ).any { g.contains(it) }
    }

    /**
     * v9.1.0 Deterministic implied-send detector (0 cloud tokens):
     * True for goals that imply sending a message after typing (e.g. "say hello", "reply and say hi",
     * "tell Ali ...", "بگو سلام", "پیام بده") — False for plain "type hello in notes".
     */
    fun goalImpliesSend(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        return listOf(
            "say ", "tell ", "reply", "send", "message ", "text ",
            "بگو", "جواب بده", "ریپلای", "بفرست", "ارسال", "پیام بده"
        ).any { g.contains(it) }
    }

    /**
     * v9.1.0 Multi-step goal guard: prevents stopping prematurely with done:true after only open_app.
     */
    fun isMultiStepGoal(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        if (g.isEmpty()) return false
        return listOf(
            " and ", " then ", " و ", " بعد ", "go to", "first group",
            "say ", "reply", "send", "play ", "برو ", "بگو ", "اولین "
        ).any { g.contains(it) }
    }

    /**
     * Universal 4-step post-action submit & verification cascade (v8.0.0):
     * A: ACTION_IME_ENTER (API 30+)
     * B: Click visible Send/Submit/Search/Go/Post/Reply node (text, contentDescription, viewId)
     * C: Bottom-right keyboard/compose action tap fallback (~92% width)
     * D: Verify via verifySubmitSucceeded (field cleared or screen changed)
     */
    suspend fun submitAndVerify(
        context: Context,
        acc: JarvisAccessibilityService?,
        preTextHint: String = "",
        cmdHint: String = ""
    ): Boolean {
        if (acc == null) {
            JarvisDiagnostics.logSend(cmdHint, "none", 0, "miss", "miss", "no_acc", "skip", false)
            return false
        }
        val inputRect = acc.getActiveInputBounds()
        val inputStr = if (inputRect != null) "${inputRect.left},${inputRect.top},${inputRect.right},${inputRect.bottom}" else "null"
        val preText = preTextHint.ifBlank { getFocusedOrSearchFieldText(acc) }
        val preSig = compressScreenTree(readRedactedScreenJson(context)).hashCode().toString()
        var nodeInfo = "miss"
        var iconInfo = "miss"
        var gestureInfo = "none"
        var imeInfo = "skip"

        suspend fun checkVerified(): Boolean {
            delay(320L)
            val postText = getFocusedOrSearchFieldText(acc)
            val postSig = compressScreenTree(readRedactedScreenJson(context)).hashCode().toString()
            return verifySubmitSucceeded(preText, postText, preSig, postSig)
        }

        fun emitDiag(verified: Boolean) {
            JarvisDiagnostics.logSend(cmdHint, inputStr, preText.length, nodeInfo, iconInfo, gestureInfo, imeInfo, verified)
        }

        // Strategy A: Labeled Send node (ACTION_CLICK then real coordinate gesture)
        val labeledHit = acc.findSubmitNodeBounds(SUBMIT_LABEL_KEYWORDS, SUBMIT_VIEW_ID_KEYWORDS)
        if (labeledHit != null) {
            val (node, rect) = labeledHit
            val vid = node.viewIdResourceName?.substringAfterLast("/").orEmpty()
            val desc = node.contentDescription?.toString()?.take(20).orEmpty()
            nodeInfo = "found(id=$vid,desc=$desc)"
            if (acc.clickNodeOrParent(node) && checkVerified()) {
                gestureInfo = "action_click->ok"
                emitDiag(true)
                return true
            }
            if (rect.width() > 0 && rect.height() > 0) {
                val gOk = acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
                gestureInfo = "${rect.centerX()},${rect.centerY()}->${if (gOk) "ok" else "false"}"
                if (gOk && checkVerified()) {
                    emitDiag(true)
                    return true
                }
            }
        }

        // Strategy B: Same-row Send icon beside compose box (ACTION_CLICK then gesture)
        val iconHit = acc.findSameRowSendIconBounds(inputRect)
        if (iconHit != null) {
            val (node, rect) = iconHit
            iconInfo = "found(${rect.left},${rect.top},${rect.right},${rect.bottom})"
            if (acc.clickNodeOrParent(node) && checkVerified()) {
                gestureInfo = "icon_click->ok"
                emitDiag(true)
                return true
            }
            if (rect.width() > 0 && rect.height() > 0) {
                val gOk = acc.tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
                gestureInfo = "${rect.centerX()},${rect.centerY()}->${if (gOk) "ok" else "false"}"
                if (gOk && checkVerified()) {
                    emitDiag(true)
                    return true
                }
            }
        }

        // Strategy C: Row-aligned right-edge gesture directly at inputRect.centerY()
        val rOk = acc.tapBottomRightActionArea(0.915f, inputRect, isRtl = false)
        gestureInfo = "edge_ltr->${if (rOk) "ok" else "false"}"
        if (rOk && checkVerified()) {
            emitDiag(true)
            return true
        }

        // Strategy D: IME Enter (API 30+)
        val imeOk = acc.performPressEnter()
        imeInfo = if (imeOk) "ok" else "false"
        if (imeOk && checkVerified()) {
            emitDiag(true)
            return true
        }

        // Strategy E: Row-aligned left-edge tap once for RTL layouts
        val lOk = acc.tapBottomRightActionArea(0.915f, inputRect, isRtl = true)
        gestureInfo = "edge_rtl->${if (lOk) "ok" else "false"}"
        if (lOk && checkVerified()) {
            emitDiag(true)
            return true
        }

        val finalOk = checkVerified()
        emitDiag(finalOk)
        return finalOk
    }

    /**
     * Pure-JVM check: returns true if the current editable/search field already contains
     * the requested text (case-insensitive, whitespace-normalized), preventing redundant re-typing.
     */
    fun isTextAlreadyPresentInField(fieldText: String, targetText: String): Boolean {
        val cleanField = fieldText.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")
        val cleanTarget = targetText.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")
        if (cleanField.isEmpty() || cleanTarget.isEmpty()) return false
        return cleanField == cleanTarget || cleanField.contains(cleanTarget)
    }

    /**
     * Returns true if the user's goal expects pressing Enter/Submit/Send after typing.
     */
    fun goalWantsSubmitOrEnter(goal: String): Boolean {
        val g = goal.trim().lowercase(Locale.ROOT)
        return listOf("search", "enter", "submit", "send", "go", "بفرست", "سرچ", "جستجو", "ارسال").any { g.contains(it) }
    }

    private fun getFocusedOrSearchFieldText(acc: JarvisAccessibilityService?): String {
        val root = acc?.rootInActiveWindow ?: return ""
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val txt = focused.text?.toString().orEmpty()
            if (txt.isNotBlank()) return txt
        }
        return findEditableNode(root)?.text?.toString().orEmpty()
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }
}
