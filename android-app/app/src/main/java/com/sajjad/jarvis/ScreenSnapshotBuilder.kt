package com.sajjad.jarvis

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import kotlin.math.abs

/**
 * Spatial UI Tree Serializer & Grid Indexer (v3.0.0 "Invisible Hand").
 *
 * - Walks `rootInActiveWindow` plus all interactive `windows` (dialogs, popups, overlays, keyboards).
 * - Filters hidden/zero-size/redundant wrappers and assigns deterministic top-to-bottom,
 *   left-to-right integer `[id]` indices.
 * - Groups visible nodes into spatial rows (`rowIndex`, `colFromLeft`, `colFromRight`) so
 *   references like "4th photo from the left" or "چهارمین عکس از سمت چپ" resolve deterministically.
 */
object ScreenSnapshotBuilder {

    data class SpatialNode(
        val id: Int,
        val role: String,
        val text: String,
        val contentDesc: String,
        val hint: String,
        val resourceId: String,
        val cx: Int,
        val cy: Int,
        val width: Int,
        val height: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean,
        val focused: Boolean,
        val isPassword: Boolean,
        val rowIndex: Int = 0,
        val colFromLeft: Int = 0,
        val colFromRight: Int = 0
    ) {
        fun safeLabel(): String {
            if (isPassword) return ScreenControlEngine.PASSWORD_MASK
            val rawLabel = when {
                text.isNotBlank() -> text
                contentDesc.isNotBlank() -> contentDesc
                hint.isNotBlank() -> hint
                else -> ""
            }
            return SafetyGate.redactSensitiveData(rawLabel)
        }

        fun toCompactLine(): String {
            val parts = mutableListOf<String>()
            parts.add("[$id] $role")
            val lbl = safeLabel()
            if (lbl.isNotBlank()) parts.add("\"${lbl.replace("\n", " ").take(48)}\"")
            if (resourceId.isNotBlank()) parts.add("id=$resourceId")
            parts.add("row=$rowIndex col=$colFromLeft(r=$colFromRight)")
            parts.add("($cx,$cy ${width}x$height)")
            if (clickable) parts.add("click")
            if (editable) parts.add("edit")
            if (scrollable) parts.add("scroll")
            if (checked) parts.add("checked")
            if (focused) parts.add("focus")
            return parts.joinToString(" ")
        }
    }

    data class SpatialSnapshot(
        val packageName: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val nodes: List<SpatialNode>,
        val screenHash: Int,
        val liveNodeMap: Map<Int, AccessibilityNodeInfo> = emptyMap()
    ) {
        fun toPromptText(maxNodes: Int = 90): String {
            val sb = StringBuilder()
            sb.append("Package: $packageName | Screen: ${screenWidth}x${screenHeight} | Nodes: ${nodes.size}\n")
            for (n in nodes.take(maxNodes)) {
                sb.append(n.toCompactLine()).append('\n')
            }
            return sb.toString().trim()
        }
    }

    private data class RawEntry(
        val role: String,
        val text: String,
        val contentDesc: String,
        val hint: String,
        val resourceId: String,
        val cx: Int,
        val cy: Int,
        val width: Int,
        val height: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean,
        val focused: Boolean,
        val isPassword: Boolean,
        val liveNode: AccessibilityNodeInfo?
    )

    fun mapRole(className: String, clickable: Boolean, editable: Boolean, scrollable: Boolean): String {
        val cls = className.lowercase(Locale.ROOT)
        return when {
            editable || cls.contains("edittext") || cls.contains("textfield") -> "input"
            cls.contains("checkbox") || cls.contains("switch") || cls.contains("toggle") -> "checkbox"
            cls.contains("tab") -> "tab"
            cls.contains("imageview") || cls.contains("imagebutton") || cls.contains("photo") || cls.contains("image") -> {
                if (clickable && cls.contains("button")) "icon" else "image"
            }
            cls.contains("button") -> "button"
            cls.contains("link") -> "link"
            scrollable || cls.contains("recyclerview") || cls.contains("scrollview") || cls.contains("viewpager") -> "list_item"
            cls.contains("textview") -> "text"
            clickable -> "button"
            else -> "text"
        }
    }

    /**
     * Pure-JVM helper assigning deterministic [id] (top-to-bottom, left-to-right)
     * plus spatial rowIndex / colFromLeft / colFromRight groupings.
     */
    fun assignSpatialIndices(
        nodes: List<SpatialNode>,
        rowTolerancePx: Int = 56
    ): List<SpatialNode> {
        if (nodes.isEmpty()) return emptyList()
        val sortedByY = nodes.sortedWith(compareBy<SpatialNode> { it.cy }.thenBy { it.cx })
        val rows = mutableListOf<MutableList<SpatialNode>>()

        for (node in sortedByY) {
            val matchingRow = rows.firstOrNull { row ->
                abs(row.first().cy - node.cy) <= rowTolerancePx
            }
            if (matchingRow != null) {
                matchingRow.add(node)
            } else {
                rows.add(mutableListOf(node))
            }
        }

        val result = mutableListOf<SpatialNode>()
        var nextId = 1
        for ((rowIdx, row) in rows.withIndex()) {
            val sortedRow = row.sortedBy { it.cx }
            val count = sortedRow.size
            for ((colIdx, node) in sortedRow.withIndex()) {
                result.add(
                    node.copy(
                        id = nextId++,
                        rowIndex = rowIdx,
                        colFromLeft = colIdx + 1,
                        colFromRight = count - colIdx
                    )
                )
            }
        }
        return result
    }

    fun computeHash(packageName: String, nodes: List<SpatialNode>): Int {
        var h = 17
        h = 31 * h + packageName.hashCode()
        for (n in nodes) {
            h = 31 * h + n.id
            h = 31 * h + n.role.hashCode()
            h = 31 * h + n.safeLabel().hashCode()
            h = 31 * h + n.cx
            h = 31 * h + n.cy
        }
        return h
    }

    /**
     * Captures a live spatial snapshot across `rootInActiveWindow` and interactive `windows`.
     */
    fun capture(
        service: AccessibilityService,
        maxNodes: Int = 140
    ): SpatialSnapshot {
        val dm = service.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val activeRoot = service.rootInActiveWindow
        val pkgName = activeRoot?.packageName?.toString().orEmpty()

        val roots = mutableListOf<AccessibilityNodeInfo>()
        if (activeRoot != null) roots.add(activeRoot)
        try {
            val winList = service.windows
            if (winList != null) {
                for (w in winList) {
                    val wr = w.root ?: continue
                    if (roots.none { it == wr }) {
                        roots.add(wr)
                    }
                }
            }
        } catch (_: Exception) {}

        val rawEntries = mutableListOf<RawEntry>()
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 26 || rawEntries.size >= maxNodes * 2) return
            if (!node.isVisibleToUser) return
            node.getBoundsInScreen(rect)
            val w = rect.width()
            val h = rect.height()
            if (w > 2 && h > 2) {
                val isPw = node.isPassword
                val txt = if (isPw) ScreenControlEngine.PASSWORD_MASK else node.text?.toString().orEmpty().trim()
                val desc = if (isPw) ScreenControlEngine.PASSWORD_MASK else node.contentDescription?.toString().orEmpty().trim()
                val hint = if (isPw) "" else node.hintText?.toString().orEmpty().trim()
                val resId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
                val role = mapRole(
                    node.className?.toString().orEmpty(),
                    node.isClickable,
                    node.isEditable,
                    node.isScrollable
                )
                val meaningful = node.isClickable || node.isEditable || node.isScrollable ||
                    node.isCheckable || node.isFocused || txt.isNotBlank() || desc.isNotBlank() ||
                    hint.isNotBlank() || role == "image"

                if (meaningful) {
                    rawEntries.add(
                        RawEntry(
                            role = role,
                            text = txt,
                            contentDesc = desc,
                            hint = hint,
                            resourceId = resId,
                            cx = rect.centerX(),
                            cy = rect.centerY(),
                            width = w,
                            height = h,
                            clickable = node.isClickable,
                            editable = node.isEditable,
                            scrollable = node.isScrollable,
                            checked = node.isChecked,
                            focused = node.isFocused,
                            isPassword = isPw,
                            liveNode = node
                        )
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                visit(node.getChild(i), depth + 1)
            }
        }

        for (r in roots) {
            visit(r, 0)
        }

        // Convert to SpatialNode list and assign row/col indices
        val tempNodes = rawEntries.take(maxNodes).mapIndexed { idx, e ->
            SpatialNode(
                id = idx + 1,
                role = e.role,
                text = e.text,
                contentDesc = e.contentDesc,
                hint = e.hint,
                resourceId = e.resourceId,
                cx = e.cx,
                cy = e.cy,
                width = e.width,
                height = e.height,
                clickable = e.clickable,
                editable = e.editable,
                scrollable = e.scrollable,
                checked = e.checked,
                focused = e.focused,
                isPassword = e.isPassword
            )
        }
        val indexed = assignSpatialIndices(tempNodes)

        // Rebuild live node map matching assigned deterministic IDs
        val coordToNode = rawEntries.associateBy { Triple(it.cx, it.cy, it.role) }
        val liveMap = mutableMapOf<Int, AccessibilityNodeInfo>()
        for (sn in indexed) {
            val live = coordToNode[Triple(sn.cx, sn.cy, sn.role)]?.liveNode
            if (live != null) liveMap[sn.id] = live
        }

        return SpatialSnapshot(
            packageName = pkgName,
            screenWidth = sw,
            screenHeight = sh,
            nodes = indexed,
            screenHash = computeHash(pkgName, indexed),
            liveNodeMap = liveMap
        )
    }

    // -------------------------------------------------------------------------
    // Pure-JVM Bilingual Spatial / Ordinal Item Resolver (EN + FA)
    // -------------------------------------------------------------------------
    private val ORDINAL_WORDS_EN = listOf(
        1 to listOf("first", "1st", "one"),
        2 to listOf("second", "2nd", "two"),
        3 to listOf("third", "3rd", "three"),
        4 to listOf("fourth", "4th", "four"),
        5 to listOf("fifth", "5th", "five"),
        6 to listOf("sixth", "6th", "six"),
        7 to listOf("seventh", "7th", "seven"),
        8 to listOf("eighth", "8th", "eight"),
        9 to listOf("ninth", "9th", "nine"),
        10 to listOf("tenth", "10th", "ten")
    )

    private val ORDINAL_WORDS_FA = listOf(
        1 to listOf("اولین", "اول", "یکمین", "یکی"),
        2 to listOf("دومین", "دوم"),
        3 to listOf("سومین", "سوم"),
        4 to listOf("چهارمین", "چهارم"),
        5 to listOf("پنجمین", "پنجم"),
        6 to listOf("ششمین", "ششم"),
        7 to listOf("هفتمین", "هفتم"),
        8 to listOf("هشتمین", "هشتم"),
        9 to listOf("نهمین", "نهم"),
        10 to listOf("دهمین", "دهم")
    )

    /**
     * Resolves ordinal/spatial queries such as:
     * - "4th photo from the left"
     * - "چهارمین عکس از سمت چپ"
     * - "2nd from the right"
     * - "first tab"
     * - "last"
     */
    fun selectOrdinalItem(nodes: List<SpatialNode>, queryRaw: String): SpatialNode? {
        if (nodes.isEmpty()) return null
        val q = ScreenControlEngine.normalizeText(queryRaw)
        if (q.isBlank()) return null

        // Determine optional role filter
        val roleFilter: Set<String>? = when {
            Regex("""\b(?:photo|image|picture|pic|img)\b|(?:عکس|تصویر|پیکچر)""").containsMatchIn(q) -> setOf("image", "icon")
            Regex("""\b(?:video|clip)\b|(?:ویدیو|ویدئو|فیلم)""").containsMatchIn(q) -> setOf("image", "list_item", "button")
            Regex("""\b(?:tab)\b|(?:تب|زبانه)""").containsMatchIn(q) -> setOf("tab", "button")
            Regex("""\b(?:button|btn)\b|(?:دکمه)""").containsMatchIn(q) -> setOf("button", "icon")
            Regex("""\b(?:result|link|item)\b|(?:نتیجه|لینک|مورد)""").containsMatchIn(q) -> setOf("link", "list_item", "button", "text")
            else -> null
        }

        val candidates = if (roleFilter != null) {
            val filtered = nodes.filter { it.role in roleFilter }
            if (filtered.isNotEmpty()) filtered else nodes
        } else {
            nodes
        }

        // Direction detection
        val fromRight = Regex("""\b(?:from the right|from right|on the right|rightmost)\b|(?:از سمت راست|از راست)""").containsMatchIn(q)
        val isLast = Regex("""\b(?:last)\b|(?:اخرین|آخرین|اخر|آخر)""").containsMatchIn(q)

        var targetIndex: Int? = null
        val numericMatch = Regex("""\b(\d+)(?:st|nd|rd|th)?\b""").find(q)
        if (numericMatch != null) {
            targetIndex = numericMatch.groupValues[1].toIntOrNull()
        }
        if (targetIndex == null) {
            for ((idx, words) in ORDINAL_WORDS_EN) {
                if (words.any { Regex("""\b$it\b""").containsMatchIn(q) }) {
                    targetIndex = idx
                    break
                }
            }
        }
        if (targetIndex == null) {
            for ((idx, words) in ORDINAL_WORDS_FA) {
                if (words.any { q.contains(ScreenControlEngine.normalizeText(it)) }) {
                    targetIndex = idx
                    break
                }
            }
        }

        val ordered = if (fromRight) {
            candidates.sortedWith(compareBy<SpatialNode> { it.rowIndex }.thenByDescending { it.cx })
        } else {
            candidates.sortedWith(compareBy<SpatialNode> { it.rowIndex }.thenBy { it.cx })
        }

        if (isLast) return ordered.lastOrNull()
        if (targetIndex == null || targetIndex < 1) return null
        return ordered.getOrNull(targetIndex - 1)
    }
}
