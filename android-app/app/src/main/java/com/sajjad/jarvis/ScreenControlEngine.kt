package com.sajjad.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Universal Invisible On-Screen Control Engine (v2.8.0).
 *
 * Design principles:
 * - Zero visible cursor overlay (uses AccessibilityService.dispatchGesture & performAction).
 * - Strict Privacy: masks `isPassword` fields so password text NEVER enters snapshots or logs.
 * - Bilingual Fuzzy Matching (EN + FA): normalizes ي->ی, ك->ک, ZWNJ, Arabic diacritics,
 *   common Persian plural suffixes (ها/های/ات), and cross-language synonym groups.
 * - Guarded multi-step execution checking SafetyGate and StreamGuard before every step.
 */
object ScreenControlEngine {

    const val PASSWORD_MASK = "***REDACTED***"

    enum class SwipeDirection {
        UP, DOWN, LEFT, RIGHT;

        companion object {
            fun parse(raw: String): SwipeDirection = when (raw.trim().lowercase(Locale.ROOT)) {
                "up", "بالا" -> UP
                "down", "پایین" -> DOWN
                "left", "چپ" -> LEFT
                "right", "راست" -> RIGHT
                else -> DOWN
            }
        }
    }

    data class NodeBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    /**
     * Compact, privacy-safe UI node snapshot.
     */
    data class ScreenNodeSnapshot(
        val id: String,
        val packageName: String,
        val className: String,
        val text: String,
        val contentDesc: String,
        val bounds: NodeBounds,
        val clickable: Boolean,
        val scrollable: Boolean,
        val editable: Boolean,
        val isPassword: Boolean,
        val focused: Boolean,
        val selected: Boolean,
        val checked: Boolean
    ) {
        fun safeText(): String = if (isPassword && text.isNotEmpty()) PASSWORD_MASK else text
        fun safeDesc(): String = if (isPassword && contentDesc.isNotEmpty()) PASSWORD_MASK else contentDesc

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("pkg", packageName)
            put("cls", className.substringAfterLast('.'))
            if (text.isNotEmpty()) put("text", safeText())
            if (contentDesc.isNotEmpty()) put("desc", safeDesc())
            put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            if (clickable) put("clickable", true)
            if (scrollable) put("scrollable", true)
            if (editable) put("editable", true)
            if (isPassword) put("isPassword", true)
            if (focused) put("focused", true)
            if (selected) put("selected", true)
            if (checked) put("checked", true)
        }
    }

    data class ScreenStep(
        val action: String,
        val target: String = "",
        val text: String = "",
        val direction: String = "down",
        val submit: Boolean = false,
        val clearFirst: Boolean = true,
        val llmRiskScore: Float = 0.0f,
        val userConfirmed: Boolean = false
    )

    data class ScreenStepResult(
        val stepIndex: Int,
        val action: String,
        val success: Boolean,
        val message: String,
        val blockedBySafety: Boolean = false,
        val suppressedByStreamGuard: Boolean = false,
        val screenChanged: Boolean = false
    )

    data class MultiStepResult(
        val completed: Boolean,
        val stepResults: List<ScreenStepResult>,
        val needsConfirmationPrompt: String? = null,
        val visionFallbackNeeded: Boolean = false
    )

    /**
     * Hybrid vision fallback hook: invoked ONLY when the node tree cannot locate a target.
     */
    fun interface VisionFallbackProvider {
        suspend fun captureScreenshotBase64(service: AccessibilityService): String?
    }

    private val DIACRITICS_REGEX = Regex("""[\u064B-\u065F\u0670\u0640]""")
    private val PUNCT_REGEX = Regex("""[^\p{L}\p{N}\s]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    // Bilingual synonym groups for smarter fuzzy target resolution
    private val SYNONYM_GROUPS: List<Set<String>> = listOf(
        setOf("personal", "folders", "شخصی", "شخصیها", "پوشه شخصی", "فولدر شخصی"),
        setOf("search", "find", "جستجو", "سرچ", "پیدا کردن"),
        setOf("send", "ارسال", "بفرست"),
        setOf("back", "بازگشت", "عقب", "برگرد"),
        setOf("settings", "تنظیمات", "ستینگ"),
        setOf("home", "خانه", "صفحه اصلی", "هوم"),
        setOf("close", "dismiss", "cancel", "بستن", "ببند", "لغو", "انصراف"),
        setOf("save", "ذخیره", "سیو"),
        setOf("next", "بعدی", "ادامه"),
        setOf("previous", "prev", "قبلی"),
        setOf("reply", "پاسخ", "جواب", "ریپلای"),
        setOf("all", "همه", "تمام"),
        setOf("unread", "خوانده نشده", "نخوانده")
    )

    /**
     * Normalizes Persian/Arabic/English UI text for reliable bilingual fuzzy matching.
     * - ي -> ی, ك -> ک
     * - Strips ZWNJ (\u200c) and Arabic diacritics/tatweel
     * - Lowercases English, strips punctuation, collapses whitespace
     */
    fun normalizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace('ؤ', 'و')
            .replace('إ', 'ا')
            .replace('أ', 'ا')
            .replace('ة', 'ه')
            .replace("\u200c", "")
            .replace("\u200f", "")
            .replace("\u200e", "")
            .replace(DIACRITICS_REGEX, "")
            .lowercase(Locale.ROOT)
            .replace(PUNCT_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * Strips common Persian plural suffixes (e.g., "شخصیها" -> "شخصی").
     */
    fun stemPersianPlural(normalized: String): String {
        return when {
            normalized.length > 4 && normalized.endsWith("های") -> normalized.dropLast(3)
            normalized.length > 3 && normalized.endsWith("ها") -> normalized.dropLast(2)
            normalized.length > 4 && normalized.endsWith("ات") -> normalized.dropLast(2)
            else -> normalized
        }.trim()
    }

    /**
     * Masks password node text so secrets never leak into logs or snapshots.
     */
    fun maskIfPassword(rawText: String, isPassword: Boolean): String {
        return if (isPassword && rawText.isNotEmpty()) PASSWORD_MASK else rawText
    }

    /**
     * Computes a deterministic content hash for a snapshot list to detect UI state changes.
     */
    fun computeScreenHash(nodes: List<ScreenNodeSnapshot>): Int {
        var hash = 17
        for (n in nodes) {
            hash = 31 * hash + n.packageName.hashCode()
            hash = 31 * hash + n.safeText().hashCode()
            hash = 31 * hash + n.safeDesc().hashCode()
            hash = 31 * hash + n.bounds.left
            hash = 31 * hash + n.bounds.top
            hash = 31 * hash + (if (n.selected) 1 else 0)
            hash = 31 * hash + (if (n.checked) 2 else 0)
        }
        return hash
    }

    /**
     * Scores how well a candidate label matches a user query (0 = no match, 100 = exact match).
     */
    fun scoreMatch(queryRaw: String, candidateRaw: String): Int {
        val query = normalizeText(queryRaw)
        val cand = normalizeText(candidateRaw)
        if (query.isEmpty() || cand.isEmpty()) return 0

        val qStem = stemPersianPlural(query)
        val cStem = stemPersianPlural(cand)

        if (cand == query) return 100
        if (cStem == qStem && qStem.isNotEmpty()) return 95
        if (cand.contains(query) || query.contains(cand)) return 85
        if (qStem.isNotEmpty() && cStem.isNotEmpty() && (cStem.contains(qStem) || qStem.contains(cStem))) return 80

        // Synonym group match
        for (group in SYNONYM_GROUPS) {
            val normGroup = group.map { stemPersianPlural(normalizeText(it)) }.toSet()
            if (qStem in normGroup && cStem in normGroup) return 78
        }

        // Token overlap
        val qTokens = query.split(" ").filter { it.isNotBlank() }.map { stemPersianPlural(it) }.toSet()
        val cTokens = cand.split(" ").filter { it.isNotBlank() }.map { stemPersianPlural(it) }.toSet()
        if (qTokens.isNotEmpty() && cTokens.isNotEmpty()) {
            val overlap = qTokens.intersect(cTokens).size
            if (overlap > 0) {
                val ratio = overlap.toFloat() / maxOf(qTokens.size, cTokens.size)
                return (40 + (ratio * 35)).toInt()
            }
        }

        return 0
    }

    /**
     * Pure snapshot-level fuzzy element finder (usable in JVM unit tests).
     */
    fun findBestSnapshotMatch(
        nodes: List<ScreenNodeSnapshot>,
        query: String,
        minScore: Int = 55
    ): ScreenNodeSnapshot? {
        var bestNode: ScreenNodeSnapshot? = null
        var bestScore = minScore - 1
        for (node in nodes) {
            if (node.isPassword) continue // Never blindly target masked password text
            val textScore = scoreMatch(query, node.text)
            val descScore = scoreMatch(query, node.contentDesc)
            var score = maxOf(textScore, descScore)
            if (score > 0 && node.clickable) score += 4
            if (score > bestScore) {
                bestScore = score
                bestNode = node
            }
        }
        return bestNode
    }

    /**
     * Traverses `rootInActiveWindow` into a privacy-safe compact snapshot list.
     */
    fun captureSnapshot(service: AccessibilityService, maxNodes: Int = 180): List<ScreenNodeSnapshot> {
        val root = service.rootInActiveWindow ?: return emptyList()
        val result = mutableListOf<ScreenNodeSnapshot>()
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || result.size >= maxNodes) return
            node.getBoundsInScreen(rect)
            val isPw = node.isPassword
            val rawText = node.text?.toString().orEmpty()
            val rawDesc = node.contentDescription?.toString().orEmpty()
            val keep = node.isClickable || node.isScrollable || node.isEditable ||
                rawText.isNotBlank() || rawDesc.isNotBlank() || node.isFocused

            if (keep && rect.width() > 0 && rect.height() > 0) {
                result.add(
                    ScreenNodeSnapshot(
                        id = "n${result.size}",
                        packageName = node.packageName?.toString().orEmpty(),
                        className = node.className?.toString().orEmpty(),
                        text = maskIfPassword(rawText, isPw),
                        contentDesc = maskIfPassword(rawDesc, isPw),
                        bounds = NodeBounds(rect.left, rect.top, rect.right, rect.bottom),
                        clickable = node.isClickable,
                        scrollable = node.isScrollable,
                        editable = node.isEditable,
                        isPassword = isPw,
                        focused = node.isFocused,
                        selected = node.isSelected,
                        checked = node.isChecked
                    )
                )
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
            }
        }

        visit(root, 0)
        return result
    }

    fun captureSnapshotJson(service: AccessibilityService, maxNodes: Int = 180): JSONArray {
        val arr = JSONArray()
        captureSnapshot(service, maxNodes).forEach { arr.put(it.toJson()) }
        return arr
    }

    fun getCurrentScreenHash(service: AccessibilityService): Int {
        return computeScreenHash(captureSnapshot(service))
    }

    /**
     * Finds the best matching live `AccessibilityNodeInfo` using bilingual fuzzy scoring.
     */
    fun findBestLiveNode(
        service: AccessibilityService,
        query: String,
        minScore: Int = 55
    ): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = minScore - 1

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            val text = if (node.isPassword) "" else node.text?.toString().orEmpty()
            val desc = if (node.isPassword) "" else node.contentDescription?.toString().orEmpty()
            val score = maxOf(scoreMatch(query, text), scoreMatch(query, desc))
            val weighted = if (score > 0 && node.isClickable) score + 4 else score
            if (weighted > bestScore) {
                bestScore = weighted
                bestNode = node
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i), depth + 1)
            }
        }

        visit(root, 0)
        return bestNode
    }

    fun tapNode(service: AccessibilityService, query: String): Boolean {
        val node = findBestLiveNode(service, query) ?: return false
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 5) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            hops++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return if (rect.width() > 0 && rect.height() > 0) {
            tapAt(service, rect.exactCenterX(), rect.exactCenterY())
        } else {
            false
        }
    }

    fun tapAt(service: AccessibilityService, x: Float, y: Float, durationMs: Long = 55L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }

    fun longPressNode(service: AccessibilityService, query: String): Boolean {
        val node = findBestLiveNode(service, query) ?: return false
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 5) {
            if (current.isLongClickable && current.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                return true
            }
            current = current.parent
            hops++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return if (rect.width() > 0 && rect.height() > 0) {
            longPressAt(service, rect.exactCenterX(), rect.exactCenterY())
        } else {
            false
        }
    }

    fun longPressAt(service: AccessibilityService, x: Float, y: Float, durationMs: Long = 650L): Boolean {
        return tapAt(service, x, y, durationMs)
    }

    fun swipe(
        service: AccessibilityService,
        direction: SwipeDirection,
        distanceFraction: Float = 0.55f
    ): Boolean {
        val dm = service.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val frac = distanceFraction.coerceIn(0.2f, 0.85f)
        val half = frac / 2f

        val (startX, startY, endX, endY) = when (direction) {
            SwipeDirection.UP -> Quad(w * 0.5f, h * (0.5f + half), w * 0.5f, h * (0.5f - half))
            SwipeDirection.DOWN -> Quad(w * 0.5f, h * (0.5f - half), w * 0.5f, h * (0.5f + half))
            SwipeDirection.LEFT -> Quad(w * (0.5f + half), h * 0.5f, w * (0.5f - half), h * 0.5f)
            SwipeDirection.RIGHT -> Quad(w * (0.5f - half), h * 0.5f, w * (0.5f + half), h * 0.5f)
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }

    private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

    suspend fun scrollToFind(
        service: AccessibilityService,
        query: String,
        maxScrolls: Int = 5,
        scrollDown: Boolean = true
    ): AccessibilityNodeInfo? {
        repeat(maxScrolls + 1) { attempt ->
            val found = findBestLiveNode(service, query)
            if (found != null) return found
            if (attempt >= maxScrolls) return null

            val beforeHash = getCurrentScreenHash(service)
            val direction = if (scrollDown) SwipeDirection.UP else SwipeDirection.DOWN
            swipe(service, direction, 0.55f)
            delay(450L)
            val afterHash = getCurrentScreenHash(service)
            if (beforeHash == afterHash) return null // Reached end of scrollable view
        }
        return null
    }

    fun typeText(
        service: AccessibilityService,
        targetQueryOrFocused: String?,
        text: String,
        submit: Boolean = false,
        clearFirst: Boolean = true
    ): Boolean {
        val targetNode = if (!targetQueryOrFocused.isNullOrBlank()) {
            findBestLiveNode(service, targetQueryOrFocused) ?: findFocusedEditable(service.rootInActiveWindow)
        } else {
            findFocusedEditable(service.rootInActiveWindow)
        } ?: return false

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        var typed = false
        if (clearFirst) {
            val emptyArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
        }

        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

        if (!typed) {
            // ClipboardManager paste fallback
            try {
                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("jarvis_input", text))
                typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
                typed = false
            }
        }

        if (typed && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return typed
    }

    private fun findFocusedEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        var firstEditable: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            if (node.isEditable && node.isFocused) {
                firstEditable = node
                return
            }
            if (firstEditable == null && node.isEditable) {
                firstEditable = node
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i), depth + 1)
                if (firstEditable?.isFocused == true) return
            }
        }
        visit(root, 0)
        return firstEditable
    }

    fun goBack(service: AccessibilityService): Boolean =
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    fun goHome(service: AccessibilityService): Boolean =
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    fun openRecents(service: AccessibilityService): Boolean =
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)

    /**
     * Honestly minimizes via Home and attempts Recents card swipe-dismiss when Accessibility is active.
     * Never claims force-stop (Android blocks third-party force-stop).
     */
    suspend fun dismissCurrentAppFromRecents(
        service: AccessibilityService,
        targetLabelOrPackage: String? = null
    ): Pair<Boolean, String> {
        val recentsOpened = openRecents(service)
        if (!recentsOpened) {
            val homeOk = goHome(service)
            return homeOk to if (homeOk) "minimized" else "failed"
        }
        delay(550L)

        // If a specific label/package was requested, try to locate it before swiping up
        if (!targetLabelOrPackage.isNullOrBlank()) {
            val node = findBestLiveNode(service, targetLabelOrPackage, minScore = 50)
            if (node != null) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val x = rect.exactCenterX()
                val y = rect.exactCenterY()
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo(x, (y - service.resources.displayMetrics.heightPixels * 0.45f).coerceAtLeast(80f))
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
                    .build()
                val swiped = service.dispatchGesture(gesture, null, null)
                delay(350L)
                goHome(service)
                return swiped to if (swiped) "dismissed_from_recents" else "minimized"
            }
        }

        // Fallback: swipe center card upward to dismiss current app, then return Home
        val swiped = swipe(service, SwipeDirection.UP, 0.50f)
        delay(300L)
        goHome(service)
        return true to if (swiped) "dismissed_from_recents" else "minimized"
    }

    suspend fun postActionVerify(
        service: AccessibilityService,
        beforeHash: Int,
        timeoutMs: Long = 1200L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val afterHash = getCurrentScreenHash(service)
            if (afterHash != beforeHash) return true
            delay(180L)
        }
        return false
    }

    /**
     * Multi-step screen loop guarded by SafetyGate and StreamGuard on every step.
     */
    suspend fun executeScreenSteps(
        service: AccessibilityService,
        sessionId: String,
        steps: List<ScreenStep>,
        safetyGate: SafetyGate = SafetyGate,
        streamGuard: StreamGuard = StreamGuard.shared,
        isFa: Boolean = false,
        visionFallback: VisionFallbackProvider? = null
    ): MultiStepResult {
        val results = mutableListOf<ScreenStepResult>()
        var visionNeeded = false

        for ((index, step) in steps.withIndex()) {
            val decision = safetyGate.evaluate(
                actionType = step.action,
                targetText = "${step.target} ${step.text}".trim(),
                llmRiskScore = step.llmRiskScore,
                userConfirmed = step.userConfirmed
            )
            if (decision.requiresConfirmation) {
                val prompt = safetyGate.spokenConfirmationPrompt(decision, isFa)
                results.add(
                    ScreenStepResult(
                        stepIndex = index,
                        action = step.action,
                        success = false,
                        message = prompt,
                        blockedBySafety = true
                    )
                )
                return MultiStepResult(
                    completed = false,
                    stepResults = results,
                    needsConfirmationPrompt = prompt,
                    visionFallbackNeeded = visionNeeded
                )
            }

            val fp = streamGuard.fingerprint(step.action, step.target, step.direction, step.text)
            val guardDecision = streamGuard.checkAndRecord(sessionId, index, fp)
            if (!guardDecision.allowed) {
                results.add(
                    ScreenStepResult(
                        stepIndex = index,
                        action = step.action,
                        success = false,
                        message = guardDecision.reason,
                        suppressedByStreamGuard = true
                    )
                )
                continue
            }

            val beforeHash = getCurrentScreenHash(service)
            val ok = when (step.action.trim().lowercase(Locale.ROOT)) {
                "tap", "click" -> tapNode(service, step.target)
                "long_press" -> longPressNode(service, step.target)
                "swipe" -> swipe(service, SwipeDirection.parse(step.direction))
                "scroll", "scroll_down" -> swipe(service, SwipeDirection.UP)
                "scroll_up" -> swipe(service, SwipeDirection.DOWN)
                "scroll_to_find" -> scrollToFind(service, step.target) != null
                "type", "input_text" -> typeText(service, step.target.ifBlank { null }, step.text, step.submit, step.clearFirst)
                "back", "go_back" -> goBack(service)
                "home", "go_home" -> goHome(service)
                "recents", "open_recents" -> openRecents(service)
                else -> false
            }

            if (!ok && step.target.isNotBlank() && visionFallback != null) {
                visionNeeded = true
                visionFallback.captureScreenshotBase64(service)
            }

            val changed = if (ok) postActionVerify(service, beforeHash, 700L) else false
            results.add(
                ScreenStepResult(
                    stepIndex = index,
                    action = step.action,
                    success = ok,
                    message = if (ok) "Executed ${step.action}" else "Failed ${step.action}",
                    screenChanged = changed
                )
            )

            if (!ok) {
                return MultiStepResult(
                    completed = false,
                    stepResults = results,
                    visionFallbackNeeded = visionNeeded
                )
            }
        }

        return MultiStepResult(
            completed = true,
            stepResults = results,
            visionFallbackNeeded = visionNeeded
        )
    }
}
