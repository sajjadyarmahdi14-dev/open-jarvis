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

    const val REDACTED_PLACEHOLDER = "[hidden]"

    private val SECRET_TOKEN_PATTERNS = listOf(
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$)"""),
        Regex("""\b(?:sk|rk|pk)-[A-Za-z0-9_-]{16,}"""),
        Regex("""\bnvapi-[A-Za-z0-9_-]{20,}"""),
        Regex("""\bAIza[0-9A-Za-z_-]{30,}"""),
        Regex("""\b(?:ghp|gho|ghu|ghs|github_pat)_[A-Za-z0-9_]{20,}"""),
        Regex("""\bAKIA[0-9A-Z]{16}\b"""),
        Regex("""\bxox[abpr]-[A-Za-z0-9-]{10,}"""),
        Regex("""\b\d{8,10}:AA[A-Za-z0-9_-]{30,}"""),
        Regex("""\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}""")
    )

    private val LABELED_SECRET_RE = Regex(
        """(?i)(?:\b(?:password|passcode|passwd|pwd|pin|cvv|cvc|secret|api[ _-]?key|access[ _-]?token|auth[ _-]?token)\b|(?:رمز\s*عبور|رمز|کد\s*تایید|کد\s*تأیید|کد\s*امنیتی|پین))(\s*(?:is|است|:|=|-)\s*)(\S+)"""
    )

    private val OTP_CODE_RE = Regex(
        """(?i)(?:\b(?:otp|one[- ]time|verification|security|login|sign[- ]?in|auth\w*|confirmation|code)\b|(?:کد\s*تایید|کد\s*تأیید|کد\s*ورود|کد\s*امنیتی|رمز\s*یکبار\s*مصرف))([^.\n\d]{0,36}?)\b(\d{4,8})\b"""
    )

    private val CARD_CANDIDATE_RE = Regex("""\b(?:\d[ -]?){13,19}\b""")

    /** Pure-JVM Luhn checksum validation for credit/debit card detection. */
    fun passesLuhn(rawDigits: String): Boolean {
        val digits = rawDigits.filter { it.isDigit() }
        if (digits.length !in 13..19) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }

    /**
     * Redacts API keys, private keys, JWTs, bot tokens, labeled secrets (EN/FA),
     * OTP codes (4-8 digits), and valid Luhn credit card numbers before sending
     * any screen snapshot or clipboard text to cloud LLMs.
     */
    fun redactSensitiveData(raw: String): String {
        if (raw.isBlank()) return raw
        var out = raw
        for (re in SECRET_TOKEN_PATTERNS) {
            out = out.replace(re, REDACTED_PLACEHOLDER)
        }
        out = out.replace(LABELED_SECRET_RE) { mr ->
            val labelEnd = mr.value.substring(0, mr.value.indexOf(mr.groupValues[1]) + mr.groupValues[1].length)
            "$labelEnd$REDACTED_PLACEHOLDER"
        }
        out = out.replace(OTP_CODE_RE) { mr ->
            val prefixLen = mr.value.lastIndexOf(mr.groupValues[2])
            if (prefixLen >= 0) mr.value.substring(0, prefixLen) + REDACTED_PLACEHOLDER else REDACTED_PLACEHOLDER
        }
        out = out.replace(CARD_CANDIDATE_RE) { mr ->
            if (passesLuhn(mr.value)) REDACTED_PLACEHOLDER else mr.value
        }
        return out
    }
}
