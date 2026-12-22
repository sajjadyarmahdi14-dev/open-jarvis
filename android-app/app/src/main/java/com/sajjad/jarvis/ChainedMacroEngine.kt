package com.sajjad.jarvis

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Multi-Step Chained Macro Engine (v5.0.0 Phase 2).
 *
 * - Splits sequential EN/FA voice commands joined by "then", "and then", "and",
 *   "after that", "بعد", "بعدش", "و بعد", "سپس" without breaking ordinary nouns.
 * - Provides ultra-fast local macro detectors & Accessibility executors for:
 *     1. YouTube Search & Play First video
 *     2. Camera Open & Shutter tap
 *     3. Calculator Clear (AC / C / Clear)
 *     4. Quick Notes / Create Note
 *     5. Instagram / Social Caption input (safety-gated before final Post/Publish)
 * - Includes Already-Done pre-action checks & SafetyGate confirmation checks.
 */
object ChainedMacroEngine {

    enum class MacroKind {
        YOUTUBE_PLAY_FIRST,
        CAMERA_SHUTTER,
        CALCULATOR_CLEAR,
        QUICK_NOTE,
        SOCIAL_CAPTION
    }

    data class MacroMatch(
        val kind: MacroKind,
        val payload: String = "",
        val requiresConfirmation: Boolean = false
    )

    private val CHAIN_SPLIT_RE = Regex(
        """(?i)\s*(?:,\s*|\s+)(?:and\s+then|after\s+that|then|و\s*بعد(?:ش)?|بعد(?:ش)?|سپس)\s+"""
    )
    private val ACTION_AND_SPLIT_RE = Regex(
        """(?i)\s+\band\b\s+(?=(?:open|launch|go|tap|click|press|take|snap|play|search|clear|write|type|create|note|caption|close|back|home|draw|reply|send|post|delete|pay)\b)"""
    )
    private val FA_ACTION_AND_SPLIT_RE = Regex(
        """\s+و\s+(?=(?:باز|پخش|بگیر|عکس|پاک|بنویس|یادداشت|تایپ|بکش|بفرست|پست|حذف|پرداخت|ببند|برگرد|کپشن))"""
    )

    private val YOUTUBE_PLAY_FIRST_EN = Regex(
        """(?i)(?:open\s+youtube.{0,12}play\s+(?:the\s+)?first\s+(?:video|result)\s+(?:about|for|of)\s+|play\s+(?:the\s+)?first\s+youtube\s+video\s+(?:about|for|of)\s+|youtube\s+play\s+first\s+)(.+)$"""
    )
    private val YOUTUBE_PLAY_FIRST_FA = Regex(
        """(?:اولین\s+ویدیو.{0,8}(?:در\s+یوتیوب|یوتیوب)?\s*(?:درباره|از|برای)?\s*|یوتیوب.{0,16}اولین\s+ویدیو\s*)(.+?)(?:\s+رو\s+پخش\s+کن|\s+پخش\s+کن)?$"""
    )

    private val CAMERA_SHUTTER_RE = Regex(
        """(?i)\b(?:take\s+a?\s*photo|take\s+a?\s*picture|snap\s+a?\s*photo|open\s+camera\s+and\s+snap|camera\s+shutter)\b|(?:عکس\s+بگیر|یه\s+عکس\s+بگیر|دوربین.{0,10}عکس\s+بگیر|شاتر\s+بزن)"""
    )

    private val CALCULATOR_CLEAR_RE = Regex(
        """(?i)\b(?:clear\s+(?:the\s+)?calculator|reset\s+(?:the\s+)?calculator|press\s+ac\s+on\s+calculator)\b|(?:ماشین\s*حساب\s+رو\s+پاک\s+کن|ماشین\s*حساب\s+پاک\s+کن|پاک\s+کردن\s+ماشین\s*حساب)"""
    )

    private val QUICK_NOTE_EN = Regex(
        """(?i)^(?:please\s+)?(?:take\s+a\s+note|create\s+a\s+note|new\s+note|write\s+a\s+note|save\s+note)[:\s]+(.+)$"""
    )
    private val QUICK_NOTE_FA = Regex(
        """^(?:لطفاً\s+)?(?:یادداشت\s+کن|یه\s+یادداشت\s+بنویس|یادداشت\s+جدید|ذخیره\s+کن)[:\s]+(.+)$"""
    )

    private val SOCIAL_CAPTION_EN = Regex(
        """(?i)(?:write\s+a?\s*(?:instagram|social)?\s*caption|caption\s+this|set\s+caption)[:\s]+(.+)$"""
    )
    private val SOCIAL_CAPTION_FA = Regex(
        """(?:کپشن\s+بنویس|کپشن\s+اینستاگرام|کپشن\s+بگذار)[:\s]+(.+)$"""
    )

    private val DESTRUCTIVE_CONFIRM_RE = Regex(
        """(?i)\b(?:pay|purchase|checkout|buy|transfer|delete|remove|post|publish|send)\b|(?:پرداخت|خرید|واریز|حذف|پاک\s*کردن\s*پیام|انتشار|پست\s*کن|ارسال)"""
    )

    /** Normalizes Arabic/Persian character variants and ZWNJ for consistent matching. */
    fun normalize(raw: String): String = raw
        .replace('\u200c', ' ')
        .replace('\u064a', '\u06cc')
        .replace('\u0643', '\u06a9')
        .replace(Regex("""\s+"""), " ")
        .trim()

    /**
     * Splits a multi-step voice utterance into ordered single-step commands.
     * Preserves single-app queries containing non-action "and" (e.g., "Tom and Jerry").
     */
    fun splitChainedCommands(raw: String): List<String> {
        val clean = normalize(raw)
        if (clean.isBlank()) return emptyList()

        val firstPass = CHAIN_SPLIT_RE.split(clean)
            .map { it.trim().trimEnd(',', '.', '،', '؟') }
            .filter { it.isNotBlank() }

        val out = mutableListOf<String>()
        for (segment in firstPass) {
            val enSplit = ACTION_AND_SPLIT_RE.split(segment)
                .map { it.trim().trimEnd(',', '.', '،') }
                .filter { it.isNotBlank() }
            for (sub in enSplit) {
                val faSplit = FA_ACTION_AND_SPLIT_RE.split(sub)
                    .map { it.trim().trimEnd(',', '.', '،') }
                    .filter { it.isNotBlank() }
                out.addAll(faSplit)
            }
        }
        return if (out.isEmpty()) listOf(clean) else out
    }

    /** Detects whether any destructive, financial, or public posting step requires confirmation. */
    fun requiresSafetyConfirmation(rawCommand: String): Boolean {
        val clean = normalize(rawCommand)
        return DESTRUCTIVE_CONFIRM_RE.containsMatchIn(clean)
    }

    /** Already-Done check: skip relaunching an app that is already in the foreground. */
    fun shouldSkipAppLaunch(targetPackage: String?, currentForegroundPackage: String?): Boolean {
        if (targetPackage.isNullOrBlank() || currentForegroundPackage.isNullOrBlank()) return false
        return targetPackage.trim().equals(currentForegroundPackage.trim(), ignoreCase = true)
    }

    /** Already-Done check: skip redundant Clear/Reset when display text is already empty or "0". */
    /**
     * Pure-JVM check indicating whether two macro steps can safely execute concurrently
     * (e.g., launching an app while saving a quick note or memory entry).
     */
    fun areStepsIndependent(stepA: String, stepB: String): Boolean {
        val a = normalize(stepA).lowercase(Locale.ROOT)
        val b = normalize(stepB).lowercase(Locale.ROOT)
        if (a.isBlank() || b.isBlank()) return false
        val uiDependentKeywords = listOf("play first", "scroll", "tap", "click", "clear", "shutter", "type", "پخش", "بزن", "پاک")
        val aUi = uiDependentKeywords.any { a.contains(it) }
        val bUi = uiDependentKeywords.any { b.contains(it) }
        return !(aUi || bUi)
    }

    fun shouldSkipClearCalculator(currentDisplayText: String): Boolean {
        val t = currentDisplayText.trim()
        return t.isEmpty() || t == "0" || t == "۰"
    }

    /** Fast-path detector for Phase 2 built-in macros. */
    fun matchBuiltInMacro(raw: String): MacroMatch? {
        val clean = normalize(raw)
        if (clean.isBlank()) return null

        parseYouTubePlayFirst(clean)?.let { query ->
            return MacroMatch(MacroKind.YOUTUBE_PLAY_FIRST, payload = query)
        }
        if (CAMERA_SHUTTER_RE.containsMatchIn(clean)) {
            return MacroMatch(MacroKind.CAMERA_SHUTTER)
        }
        if (CALCULATOR_CLEAR_RE.containsMatchIn(clean)) {
            return MacroMatch(MacroKind.CALCULATOR_CLEAR)
        }
        parseQuickNote(clean)?.let { noteText ->
            val safeNote = SafetyGate.redactSensitiveData(noteText)
            return MacroMatch(MacroKind.QUICK_NOTE, payload = safeNote)
        }
        parseSocialCaption(clean)?.let { caption ->
            val safeCaption = SafetyGate.redactSensitiveData(caption)
            return MacroMatch(
                MacroKind.SOCIAL_CAPTION,
                payload = safeCaption,
                requiresConfirmation = requiresSafetyConfirmation(clean)
            )
        }
        return null
    }

    fun parseYouTubePlayFirst(raw: String): String? {
        val clean = normalize(raw)
        YOUTUBE_PLAY_FIRST_EN.find(clean)?.let { return it.groupValues[1].trim() }
        YOUTUBE_PLAY_FIRST_FA.find(clean)?.let {
            val candidate = it.groupValues[1].trim()
            if (candidate.isNotBlank()) return candidate
        }
        return null
    }

    fun isCameraShutterCommand(raw: String): Boolean =
        CAMERA_SHUTTER_RE.containsMatchIn(normalize(raw))

    fun isCalculatorClearCommand(raw: String): Boolean =
        CALCULATOR_CLEAR_RE.containsMatchIn(normalize(raw))

    fun parseQuickNote(raw: String): String? {
        val clean = normalize(raw)
        QUICK_NOTE_EN.find(clean)?.let { return it.groupValues[1].trim() }
        QUICK_NOTE_FA.find(clean)?.let { return it.groupValues[1].trim() }
        return null
    }

    fun parseSocialCaption(raw: String): String? {
        val clean = normalize(raw)
        SOCIAL_CAPTION_EN.find(clean)?.let { return it.groupValues[1].trim() }
        SOCIAL_CAPTION_FA.find(clean)?.let { return it.groupValues[1].trim() }
        return null
    }

    // -------------------------------------------------------------------------
    // Live Android Accessibility Executors
    // -------------------------------------------------------------------------

    fun executeYouTubePlayFirst(context: Context, query: String): Boolean {
        return try {
            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, "Opening YouTube...")
            JarvisSfxEngine.playStepTick()
            val encoded = Uri.encode(query)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (_: Throwable) {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun tapCameraShutter(context: Context, service: JarvisAccessibilityService): Boolean {
        val labels = listOf("shutter", "take photo", "take picture", "capture", "دکمه شاتر", "عکس")
        return SelfHealingExecutor.runWithSelfHealing(
            rootProvider = { service.rootInActiveWindow },
            action = {
                val root = service.rootInActiveWindow ?: return@runWithSelfHealing false
                val target = findClickableByLabelsOrIds(
                    root = root,
                    labels = labels,
                    idFragments = listOf("shutter", "btn_capture", "camera_button", "capture_button")
                ) ?: return@runWithSelfHealing false
                tapNodeWithCursor(context, service, target, "Taking photo...")
            }
        )
    }

    fun tapCalculatorClear(context: Context, service: JarvisAccessibilityService): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val target = findClickableByLabelsOrIds(
            root = root,
            labels = listOf("ac", "c", "clear", "clr", "all clear", "پاک کردن"),
            idFragments = listOf("clr", "btn_clear", "op_clr", "clear")
        ) ?: return false
        return tapNodeWithCursor(context, service, target, "Clearing calculator...")
    }

    fun tapFirstYouTubeResult(context: Context, service: JarvisAccessibilityService): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val candidate = findFirstPlayableVideoNode(root) ?: return false
        return tapNodeWithCursor(context, service, candidate, "Playing first video...")
    }

    private fun tapNodeWithCursor(
        context: Context,
        service: JarvisAccessibilityService,
        node: AccessibilityNodeInfo,
        caption: String
    ): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, caption)
        JarvisSfxEngine.playStepTick()
        if (!rect.isEmpty) {
            GhostCursorOverlay.showTap(context, rect.exactCenterX(), rect.exactCenterY())
        }
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked && !rect.isEmpty) {
            return service.tapAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
        }
        return clicked
    }

    private fun findClickableByLabelsOrIds(
        root: AccessibilityNodeInfo,
        labels: List<String>,
        idFragments: List<String>
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val text = (n.text?.toString() ?: "").trim().lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").trim().lowercase(Locale.ROOT)
            val resId = (n.viewIdResourceName ?: "").trim().lowercase(Locale.ROOT)

            val labelMatch = labels.any { lbl -> text == lbl || desc == lbl || desc.contains(lbl) }
            val idMatch = idFragments.any { frag -> resId.contains(frag) }
            if ((labelMatch || idMatch) && (n.isClickable || n.parent?.isClickable == true)) {
                return if (n.isClickable) n else n.parent
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findFirstPlayableVideoNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val resId = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            val looksLikeVideo = desc.contains("minutes") || desc.contains("views") ||
                desc.contains("ago") || resId.contains("video_info") || resId.contains("results")
            if (looksLikeVideo && n.isClickable) {
                return n
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
