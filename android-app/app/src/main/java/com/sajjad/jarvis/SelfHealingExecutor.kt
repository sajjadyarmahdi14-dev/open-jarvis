package com.sajjad.jarvis

import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Self-Healing Step Loop Executor (v5.1.0).
 *
 * - Detects benign transient blockers (Dismiss, Not now, Skip, Allow, بعداً, رد شدن, بستن).
 * - STRICTLY REFUSES to auto-tap destructive, payment, purchase, delete, or password confirmations!
 * - Uses smart exponential backoff (250 ms -> 600 ms -> 1100 ms, capped at 3 retries).
 */
object SelfHealingExecutor {

    const val MAX_RETRIES = 3
    private val BACKOFF_SCHEDULE_MS = longArrayOf(250L, 600L, 1_100L)

    private val BENIGN_BLOCKER_LABELS = setOf(
        "dismiss", "not now", "skip", "close", "no thanks", "maybe later", "allow", "while using the app",
        "بعداً", "بعدا", "رد شدن", "بستن", "الان نه", "فعلاً نه"
    )

    private val FORBIDDEN_DANGEROUS_RE = Regex(
        """(?i)\b(?:pay|purchase|buy|confirm\s+payment|checkout|transfer|delete|remove|uninstall|erase|password|pin|otp|send\s+money)\b|(?:پرداخت|خرید|واریز|حذف|رمز|پاک\s*کردن\s*همه|تایید\s*پرداخت)"""
    )

    /** Pure-JVM exponential backoff schedule: 250 -> 600 -> 1100 ms. */
    fun getBackoffDelayMs(attemptIndex: Int): Long {
        val idx = attemptIndex.coerceIn(0, BACKOFF_SCHEDULE_MS.lastIndex)
        return BACKOFF_SCHEDULE_MS[idx]
    }

    /**
     * Pure-JVM safety classifier: returns true ONLY for benign transient popups,
     * and ALWAYS false for destructive/payment/password labels.
     */
    fun isSafeTransientBlocker(label: String): Boolean {
        val clean = label
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
            .lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        if (FORBIDDEN_DANGEROUS_RE.containsMatchIn(clean)) return false
        return BENIGN_BLOCKER_LABELS.contains(clean)
    }

    /** Attempts to dismiss a single benign popup blocker in the active window. */
    fun dismissSafeBlockerIfPresent(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            if ((isSafeTransientBlocker(text) || isSafeTransientBlocker(desc)) &&
                (n.isClickable || n.parent?.isClickable == true)
            ) {
                val target = if (n.isClickable) n else n.parent
                if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    return true
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    /**
     * Runs [action] with up to [MAX_RETRIES] retries, dismissing safe popups and
     * sleeping along the exponential backoff schedule between attempts.
     */
    fun runWithSelfHealing(
        rootProvider: () -> AccessibilityNodeInfo?,
        action: () -> Boolean
    ): Boolean {
        for (attempt in 0 until MAX_RETRIES) {
            if (action()) return true
            dismissSafeBlockerIfPresent(rootProvider())
            if (attempt < MAX_RETRIES - 1) {
                try {
                    Thread.sleep(getBackoffDelayMs(attempt))
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }
}
