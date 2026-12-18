package com.sajjad.jarvis

import java.util.Locale

/**
 * Freefall-inspired layered risk gate with an un-overridable Risk Floor.
 *
 * CRITICAL actions (delete/remove, uninstall, pay/checkout/transfer money,
 * broadcast/send-to-all, factory reset, emergency numbers, financial/password
 * form submission) ALWAYS require explicit verbal confirmation even if the
 * caller/LLM supplies `riskScore = 0.0f`.
 */
object SafetyGate {

    enum class RiskLevel {
        SAFE,
        CAUTION,
        CRITICAL
    }

    data class SafetyDecision(
        val level: RiskLevel,
        val requiresConfirmation: Boolean,
        val allowedWithoutPrompt: Boolean,
        val reason: String,
        val matchedRule: String? = null
    )

    private val CRITICAL_PATTERNS: List<Pair<String, Regex>> = listOf(
        "delete_or_wipe" to Regex("""\b(?:delete|remove|erase|wipe|format|clear all|purge|destroy|trash)\b|(?:حذف|پاک کن|پاک کردن|پاکسازی|فرمت)"""),
        "uninstall_app" to Regex("""\b(?:uninstall)\b|(?:حذف نصب|آن‌اینستال|ان اینستال|حذف برنامه)"""),
        "financial_transaction" to Regex("""\b(?:pay|checkout|purchase|buy now|transfer money|wire money|send money|bank transfer|confirm order|place order|crypto transfer)\b|(?:پرداخت|خرید نهایی|کارت به کارت|انتقال وجه|واریز|تسویه حساب)"""),
        "broadcast_message" to Regex("""\b(?:send to all|broadcast|message everyone|email everyone|post to all)\b|(?:ارسال به همه|برای همه بفرست|همگانی)"""),
        "factory_reset" to Regex("""\b(?:factory reset|reset device|reset phone|erase all data)\b|(?:بازگشت به تنظیمات کارخانه|ریست فکتوری)"""),
        "emergency_call" to Regex("""\b(?:110|112|115|125|911|999)\b"""),
        "sensitive_form_submit" to Regex("""\b(?:submit password|enter password|confirm password|change password|submit card|cvv|pin code)\b|(?:رمز عبور|تغییر رمز|کد امنیتی|شماره کارت)""")
    )

    private val CAUTION_PATTERNS: List<Pair<String, Regex>> = listOf(
        "external_send" to Regex("""\b(?:send sms|send email|send message|reply|submit|post|publish|confirm)\b|(?:ارسال پیام|ارسال ایمیل|بفرست|تایید|ثبت نهایی)"""),
        "system_toggle_restrict" to Regex("""\b(?:airplane mode|disable wifi|turn off mobile data|lock screen)\b|(?:حالت پرواز|قفل صفحه|خاموش کردن دیتای)"""),
        "call_action" to Regex("""\b(?:call|dial|phone call)\b|(?:تماس|زنگ بزن)""")
    )

    private val CRITICAL_ACTION_TYPES = setOf(
        "delete", "delete_file", "delete_message", "uninstall", "uninstall_app",
        "factory_reset", "pay", "checkout", "transfer_money", "broadcast_message",
        "submit_password", "submit_financial_form"
    )

    private val SAFE_SCREEN_ACTIONS = setOf(
        "swipe", "scroll", "scroll_up", "scroll_down", "tap", "click",
        "long_press", "go_back", "back", "go_home", "home", "open_recents",
        "recents", "snapshot", "find", "wait", "read_screen"
    )

    /**
     * Evaluates risk for an action with un-overridable risk floors.
     *
     * @param actionType Action identifier (e.g., "swipe", "tap", "delete", "pay").
     * @param targetText Target element text, command text, or payload summary.
     * @param llmRiskScore Optional caller/LLM score in [0.0, 1.0]. Never lowers a floor.
     * @param userConfirmed Whether the user has already verbally confirmed this step.
     */
    fun evaluate(
        actionType: String,
        targetText: String = "",
        llmRiskScore: Float = 0.0f,
        userConfirmed: Boolean = false
    ): SafetyDecision {
        val cleanType = actionType.trim().lowercase(Locale.ROOT)
        val combined = "$cleanType $targetText".trim().lowercase(Locale.ROOT)

        // 1. Un-overridable CRITICAL floor
        if (cleanType in CRITICAL_ACTION_TYPES) {
            return buildCriticalDecision(
                matchedRule = "action_type:$cleanType",
                userConfirmed = userConfirmed,
                reason = "Critical action type '$cleanType' always requires explicit confirmation."
            )
        }
        for ((ruleName, regex) in CRITICAL_PATTERNS) {
            if (regex.containsMatchIn(combined)) {
                return buildCriticalDecision(
                    matchedRule = ruleName,
                    userConfirmed = userConfirmed,
                    reason = "Critical risk floor triggered by rule '$ruleName'."
                )
            }
        }

        // 2. High LLM risk score escalates to CAUTION/CRITICAL even for generic actions
        if (llmRiskScore >= 0.85f) {
            return buildCriticalDecision(
                matchedRule = "llm_risk_score_critical",
                userConfirmed = userConfirmed,
                reason = "Risk score ($llmRiskScore) meets critical confirmation threshold."
            )
        }

        // 3. CAUTION rules
        for ((ruleName, regex) in CAUTION_PATTERNS) {
            if (regex.containsMatchIn(combined)) {
                return SafetyDecision(
                    level = RiskLevel.CAUTION,
                    requiresConfirmation = false,
                    allowedWithoutPrompt = true,
                    reason = "Caution action matched '$ruleName'.",
                    matchedRule = ruleName
                )
            }
        }
        if (llmRiskScore >= 0.5f) {
            return SafetyDecision(
                level = RiskLevel.CAUTION,
                requiresConfirmation = false,
                allowedWithoutPrompt = true,
                reason = "Elevated risk score ($llmRiskScore).",
                matchedRule = "llm_risk_score_caution"
            )
        }

        // 4. Safe navigation / read / screen primitives
        val safeReason = if (cleanType in SAFE_SCREEN_ACTIONS) {
            "Safe screen primitive '$cleanType'."
        } else {
            "Action passed safety policy."
        }
        return SafetyDecision(
            level = RiskLevel.SAFE,
            requiresConfirmation = false,
            allowedWithoutPrompt = true,
            reason = safeReason
        )
    }

    private fun buildCriticalDecision(
        matchedRule: String,
        userConfirmed: Boolean,
        reason: String
    ): SafetyDecision {
        return SafetyDecision(
            level = RiskLevel.CRITICAL,
            requiresConfirmation = !userConfirmed,
            allowedWithoutPrompt = userConfirmed,
            reason = if (userConfirmed) "$reason (User confirmed.)" else reason,
            matchedRule = matchedRule
        )
    }

    fun spokenConfirmationPrompt(decision: SafetyDecision, isFa: Boolean): String {
        val ruleLabel = decision.matchedRule ?: "sensitive_action"
        return if (isFa) {
            "این اقدام حساس است ($ruleLabel). آیا برای انجامش مطمئن هستید و تایید می‌کنید؟"
        } else {
            "This action is sensitive ($ruleLabel). Please confirm verbally before I proceed."
        }
    }
}
