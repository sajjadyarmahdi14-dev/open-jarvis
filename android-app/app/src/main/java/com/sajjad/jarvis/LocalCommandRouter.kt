package com.sajjad.jarvis

import android.content.Context
import android.util.Log
import com.sajjad.jarvis.router.NlpNormalizer
import com.sajjad.jarvis.router.domains.CommunicationDomain
import com.sajjad.jarvis.router.domains.MediaDomain
import com.sajjad.jarvis.router.domains.NotificationDomain
import com.sajjad.jarvis.router.domains.PhoneDomain
import com.sajjad.jarvis.router.domains.SystemAndAppDomain
import com.sajjad.jarvis.router.domains.UtilityDomain
import com.sajjad.jarvis.security.SecurityProtocolEngine
import org.json.JSONObject
import java.util.Locale

/**
 * Siri-Grade 3-Tier Multi-Domain Zero-Token Engine Router for J.A.R.V.I.S.
 *
 * Tier 1: Deterministically intercepts and handles all device, system, hardware, camera, media,
 * clock/alarm, communication, notification, telemetry, navigation, protocols, and math operations locally with ZERO tokens
 * and ZERO round-trips to VPS LLM.
 *
 * Tier 2 & 3: Smart Handoff or unhandled conversational/reasoning requests escalate seamlessly
 * to VPS AI Brain (/api/chat, /api/chat/stream) or Universal UI Agent without crashes.
 */
object LocalCommandRouter {

    private const val TAG = "LocalCommandRouter"

    private val COMPOUND_EN_WORD_RE = Regex(
        """\b(?:and|then|after|swipe|scroll|tap|click|press|select|video|photo|mode|switch|flip|type|write|search|play|send|message|email|find|read|explain|where|what|why|how)\b""",
        RegexOption.IGNORE_CASE
    )
    private val COMPOUND_FA_TOKENS = listOf(
        " و ", "بعد", "سپس", "بزن", "بکش", "اسکرول", "سوایپ",
        "ویدیو", "فیلم", "عکس", "تایپ", "بفرست", "ایمیل", "پیام",
        "پیدا", "بگرد", "بگو", "این چیه", "کجام"
    )
    private val CAMERA_GOAL_MODIFIERS = listOf(
        "video", "selfie", "front", "back", "rear", "swipe", "mode",
        "ویدیو", "سلفی", "جلو", "عقب", "سوایپ", "حالت"
    )

    /**
     * Anti-Hijack Guard (v6.1.0):
     * Returns true for ANY compound, multi-step, or screen-interaction goal
     * (e.g. "open camera and swipe to video", "open telegram and send hi to ali")
     * so greedy single-intent local shortcuts never swallow the command.
     */
    fun isCompoundOrGoalCommand(text: String): Boolean {
        val clean = text.trim()
        if (clean.isBlank()) return false
        val low = clean.lowercase(Locale.ROOT)
        // Pure clock / time / date queries stay atomic zero-LLM when no multi-step action verb is present
        val isClockOrDateQuery = Regex("""\b(?:time|clock|date)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low) ||
            clean.contains("ساعت") || clean.contains("تاریخ")
        val hasActionVerb = Regex(
            """\b(?:open|swipe|scroll|tap|click|press|type|write|send|message|email|play|search|camera|alarm|timer|and|then)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(low) || listOf("باز کن", "سوایپ", "اسکرول", "تایپ", "بفرست", "پیام", "دوربین", " و ").any { " $clean ".contains(it) }
        if (isClockOrDateQuery && !hasActionVerb) {
            return false
        }

                // Camera shortcut anti-hijack: never fire open-only camera if any mode/flip/swipe word is present
        val hasCamera = low.contains("camera") || low.contains("دوربین")
        if (hasCamera && CAMERA_GOAL_MODIFIERS.any { low.contains(it) }) {
            return true
        }
        if (COMPOUND_EN_WORD_RE.containsMatchIn(low)) return true
        val padded = " $clean "
        if (COMPOUND_FA_TOKENS.any { padded.contains(it) }) return true
        return false
    }


    data class LocalRouteResult(
        val handled: Boolean,
        val spokenFeedback: String? = null,
        val category: String = "",
        val clientAction: JSONObject? = null,
        val handoffToAi: Boolean = false,
        val suppressFallbackSpeech: Boolean = false,
        val languageHint: String? = null
    )

    fun route(context: Context, rawText: String): LocalRouteResult {
        val clean = rawText.trim()
        if (clean.isBlank()) return LocalRouteResult(handled = false)
        if (SttHallucinationFilter.shouldDropTranscript(clean)) {
            return LocalRouteResult(handled = true, category = "stt_hallucination_dropped", suppressFallbackSpeech = true)
        }

        val isFa = NlpNormalizer.isPersian(clean)
        val lower = clean.lowercase(Locale.ROOT)

        try {
            // Security Protocol Passphrase Interception (Screen Unlock / Stand Down)
            val secState = SecurityProtocolEngine.currentState
            if (secState == SecurityProtocolEngine.SecurityState.AWAITING_PASSPHRASE_FOR_UNLOCK) {
                SecurityProtocolEngine.handlePassphraseForUnlock(context, clean, isFa)
                return LocalRouteResult(handled = true, category = "security_unlock_passphrase", suppressFallbackSpeech = true)
            }
            if (secState == SecurityProtocolEngine.SecurityState.AWAITING_PASSPHRASE_FOR_STANDDOWN) {
                SecurityProtocolEngine.handlePassphraseForStandDown(context, clean, isFa)
                return LocalRouteResult(handled = true, category = "security_standdown_passphrase", suppressFallbackSpeech = true)
            }

            // 0.000 v6.1.0 Anti-Hijack Guard: compound / multi-step / screen goals go straight to the autonomous loop
            if (isCompoundOrGoalCommand(clean)) {
                Log.i(TAG, "ANTI-HIJACK: handing compound/goal command to autonomous loop: '$clean'")
                return LocalRouteResult(
                    handled = false,
                    handoffToAi = true,
                    category = "compound_goal_handoff",
                    languageHint = if (isFa) "fa" else "en"
                )
            }

            // 0.00 v6.0.0 Unified Agent Brain zero-LLM direct screen actions ("where am I", "switch camera", "enter", "type ...")
            val zeroLlm = UnifiedAgentBrain.matchZeroLlmAction(clean)
            if (zeroLlm != null) {
                return UnifiedAgentBrain.executeZeroLlmAction(context, zeroLlm, clean)
            }

            // 0.01 v5.3.0 Live Swarm Status Feedback on Dynamic Island
            val activeAgents = JarvisSwarmOrchestrator.selectAgents(clean)
            if (activeAgents.size > 1) {
                DynamicIslandOverlay.show(
                    context,
                    DynamicIslandOverlay.IslandState.WORKING,
                    JarvisSwarmOrchestrator.formatStatusLabel(activeAgents.size, isFa),
                    isFa
                )
            }

            // 0.02 v5.2.0 Wake-on-LAN PC Control
            if (WakeOnLanHelper.isWakePcCommand(clean)) {
                val profile = WakeOnLanHelper.loadProfile(context)
                val reply = if (profile == null) {
                    if (isFa) "لطفاً ابتدا آدرس MAC کامپیوتر را ذخیره کنید قربان." else "Please save your PC's MAC address first, sir."
                } else {
                    val sent = WakeOnLanHelper.sendMagicPacket(profile)
                    if (sent) {
                        JarvisSfxEngine.playActionDoneChime()
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, if (isFa) "پکت روشن‌کردن ارسال شد" else "WoL packet sent", isFa)
                        if (isFa) "دستور روشن کردن کامپیوتر ارسال شد قربان." else "Wake-on-LAN signal sent to your PC, sir."
                    } else {
                        JarvisSfxEngine.playErrorTone()
                        if (isFa) "ارسال دستور Wake-on-LAN ناموفق بود." else "Couldn't send the Wake-on-LAN packet."
                    }
                }
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "wake_on_lan", languageHint = if (isFa) "fa" else "en")
            }

            // 0.05 v5.1.0 Iron Man Edition: Protocols & Local Memory Fast Paths
            val protocol = ProtocolManager.parseProtocolCommand(clean)
            if (protocol != null) {
                val reply = ProtocolManager.execute(context, protocol, isFa)
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "protocol_${protocol.name.lowercase()}", languageHint = if (isFa) "fa" else "en")
            }
            val memCmd = JarvisMemoryStore.parseMemoryCommand(clean)
            if (memCmd != null) {
                val reply = when (memCmd.kind) {
                    JarvisMemoryStore.MemoryActionKind.REMEMBER -> {
                        val saved = JarvisMemoryStore.remember(memCmd.payload, context)
                        if (isFa) "ذخیره شد قربان: ${saved.text}" else "Remembered, sir: ${saved.text}"
                    }
                    JarvisMemoryStore.MemoryActionKind.RECALL -> {
                        val hits = JarvisMemoryStore.recall(memCmd.payload, context)
                        if (hits.isEmpty()) {
                            if (isFa) "موردی در حافظه محلی پیدا نشد قربان." else "Nothing matching that in local memory, sir."
                        } else {
                            val joined = hits.take(3).joinToString(" | ") { it.text }
                            if (isFa) "این موارد یادم هست: $joined" else "Here is what I recall: $joined"
                        }
                    }
                    JarvisMemoryStore.MemoryActionKind.FORGET -> {
                        val count = JarvisMemoryStore.forget(memCmd.payload, context)
                        if (count > 0) {
                            if (isFa) "$count مورد از حافظه محلی پاک شد قربان." else "Removed $count matching item(s) from local memory, sir."
                        } else {
                            if (isFa) "مورد مشابهی برای حذف پیدا نشد." else "I didn't find anything matching that to forget."
                        }
                    }
                }
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "local_memory_${memCmd.kind.name.lowercase()}", languageHint = if (isFa) "fa" else "en")
            }

            // 0.1 v4.0.0 Instant Fast Paths: Draw Shape & Email/Notification Summaries
            val drawShape = DrawShapeEngine.parseDrawShapeCommand(clean)
            if (drawShape != null) {
                val ok = JarvisAccessibilityService.instance?.performDrawShape(drawShape) == true
                val reply = if (ok) {
                    if (isFa) "یک $drawShape کشیدم قربان." else "Drew a $drawShape for you, sir."
                } else {
                    if (isFa) "برای نقاشی لطفاً دسترسی Accessibility را روشن کنید." else "Please enable Accessibility Service to draw on screen."
                }
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "draw_shape", languageHint = if (isFa) "fa" else "en")
            }
            if (Regex("""\b(?:check|read|show)(?:\s+my)?\s+(?:e?mails?|gmail)\b|(?:ایمیل.{0,6}چیه|ایمیل ها|ایمیل‌هام|جیمیل)""").containsMatchIn(lower)) {
                val summary = JarvisNotificationListener.getRecentEmailsSummary(isFa)
                return LocalRouteResult(handled = true, spokenFeedback = summary, category = "email_summary", languageHint = if (isFa) "fa" else "en")
            }
            if (Regex("""\b(?:read|check|show)(?:\s+(?:my|last|recent))?\s+notifications?\b|(?:اعلان ها|اعلان‌ها|نوتیفیکیشن)""").containsMatchIn(lower)) {
                val summary = JarvisNotificationListener.getRecentNotificationsSummary(isFa)
                return LocalRouteResult(handled = true, spokenFeedback = summary, category = "notification_summary", languageHint = if (isFa) "fa" else "en")
            }

            // 0.2 v5.0.0 Phase 2 Fast Paths: Chained Multi-Step Macros
            val macro = ChainedMacroEngine.matchBuiltInMacro(clean)
            if (macro != null) {
                if (macro.requiresConfirmation) {
                    val msg = if (isFa) "این کار شامل انتشار یا تغییر عمومی است. لطفاً تایید کنید قربان." else "This involves posting or publishing. Please confirm before I proceed, sir."
                    DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.WORKING, if (isFa) "نیازمند تایید" else "Needs confirmation", isFa)
                    return LocalRouteResult(handled = true, spokenFeedback = msg, category = "macro_confirm_required", languageHint = if (isFa) "fa" else "en")
                }
                val acc = JarvisAccessibilityService.instance
                when (macro.kind) {
                    ChainedMacroEngine.MacroKind.YOUTUBE_PLAY_FIRST -> {
                        val launched = ChainedMacroEngine.executeYouTubePlayFirst(context, macro.payload)
                        if (launched) {
                            JarvisSfxEngine.playActionDoneChime()
                            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, if (isFa) "یوتیوب باز شد" else "YouTube ready", isFa)
                        }
                        val reply = if (launched) {
                            if (isFa) "یوتیوب رو برای «${macro.payload}» باز کردم قربان." else "Searching YouTube for ${macro.payload}, sir."
                        } else {
                            if (isFa) "نتونستم یوتیوب رو باز کنم." else "I couldn't open YouTube right now."
                        }
                        return LocalRouteResult(handled = true, spokenFeedback = reply, category = "macro_youtube_play_first", languageHint = if (isFa) "fa" else "en")
                    }
                    ChainedMacroEngine.MacroKind.CAMERA_SHUTTER -> {
                        val ok = if (acc != null) ChainedMacroEngine.tapCameraShutter(context, acc) else false
                        if (ok) {
                            JarvisSfxEngine.playActionDoneChime()
                            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, if (isFa) "عکس گرفته شد" else "Photo taken", isFa)
                            return LocalRouteResult(handled = true, spokenFeedback = if (isFa) "عکس گرفتم قربان." else "Captured the photo, sir.", category = "macro_camera_shutter", languageHint = if (isFa) "fa" else "en")
                        }
                        val camPkg = AppLauncher.resolveAppWithScore(context, "camera", "").first
                        if (camPkg != null) AppLauncher.launchPackageGuaranteed(context, camPkg)
                        return LocalRouteResult(handled = true, spokenFeedback = if (isFa) "دوربین باز شد قربان." else "Camera opened, sir.", category = "macro_camera_open", languageHint = if (isFa) "fa" else "en")
                    }
                    ChainedMacroEngine.MacroKind.CALCULATOR_CLEAR -> {
                        val ok = if (acc != null) ChainedMacroEngine.tapCalculatorClear(context, acc) else false
                        if (ok) {
                            JarvisSfxEngine.playActionDoneChime()
                            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, if (isFa) "پاک شد" else "Cleared", isFa)
                        }
                        val reply = if (ok) {
                            if (isFa) "ماشین‌حساب پاک شد قربان." else "Calculator cleared, sir."
                        } else {
                            if (isFa) "دکمه پاک کردن ماشین‌حساب پیدا نشد." else "Couldn't find the clear button on screen."
                        }
                        return LocalRouteResult(handled = true, spokenFeedback = reply, category = "macro_calculator_clear", languageHint = if (isFa) "fa" else "en")
                    }
                    ChainedMacroEngine.MacroKind.QUICK_NOTE -> {
                        val ok = if (acc != null) acc.typeText(macro.payload) else false
                        JarvisSfxEngine.playActionDoneChime()
                        DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.DONE, if (isFa) "یادداشت ثبت شد" else "Note ready", isFa)
                        val reply = if (ok) {
                            if (isFa) "یادداشت نوشته شد قربان." else "Note written for you, sir."
                        } else {
                            if (isFa) "متن یادداشت آماده شد: ${macro.payload}" else "Noted: ${macro.payload}"
                        }
                        return LocalRouteResult(handled = true, spokenFeedback = reply, category = "macro_quick_note", languageHint = if (isFa) "fa" else "en")
                    }
                    ChainedMacroEngine.MacroKind.SOCIAL_CAPTION -> {
                        val ok = if (acc != null) acc.typeText(macro.payload) else false
                        if (ok) JarvisSfxEngine.playActionDoneChime()
                        val reply = if (ok) {
                            if (isFa) "کپشن وارد شد قربان. قبل از انتشار تایید بفرمایید." else "Caption entered, sir. Ready whenever you confirm posting."
                        } else {
                            if (isFa) "کادر کپشن روی صفحه پیدا نشد." else "Couldn't find a caption field on screen."
                        }
                        return LocalRouteResult(handled = true, spokenFeedback = reply, category = "macro_social_caption", languageHint = if (isFa) "fa" else "en")
                    }
                }
            }

            // 0. Session, Wake Word & Standby Control
            val sessionRes = handleSessionAndWake(context, clean, lower, isFa)
            if (sessionRes.handled) return sessionRes

            // 0.5 Live Multimodal Session Controls (Audio Listening & Screen Watching)
            val liveRes = handleLiveMultimodalControls(context, rawText, clean, lower, isFa)
            if (liveRes.handled) return liveRes

            // 0.8 v2.8.0 Readiness, Undo & Close-App Symmetry
            if (ReadinessChecker.isReadinessQuery(clean)) {
                val report = ReadinessChecker.check(context)
                return LocalRouteResult(
                    handled = true,
                    spokenFeedback = ReadinessChecker.formatSpoken(report, isFa),
                    category = "readiness_check"
                )
            }
            if (ActionSymmetryRegistry.isUndoCommand(clean)) {
                var spoken: String? = null
                ActionDispatcher.dispatchAction(context, JSONObject().put("type", "undo_last_action")) { spoken = it }
                return LocalRouteResult(
                    handled = true,
                    spokenFeedback = spoken ?: (if (isFa) "درخواست بازگشت انجام شد." else "Undo processed, sir."),
                    category = "undo_last_action"
                )
            }
            val closeTarget = ActionSymmetryRegistry.parseCloseAppTarget(clean)
            if (closeTarget != null) {
                val payload = JSONObject().put("type", "close_app")
                if (closeTarget.isNotBlank()) payload.put("target", closeTarget)
                ActionDispatcher.dispatchAction(context, payload)
                return LocalRouteResult(
                    handled = true,
                    spokenFeedback = if (isFa) "در حال بستن برنامه هستم قربان." else "Closing the app, sir.",
                    category = "symmetry_close_app"
                )
            }

            // 0.9 v3.0.2 Direct Zero-Vision "type <text>" / "تایپ کن <text>" fast path
            val directTypeText = InvisibleHandAgent.parseDirectTypeCommand(clean)
            if (directTypeText != null) {
                val svc = JarvisVoiceService.instance
                if (JarvisAccessibilityService.instance == null) {
                    val msg = if (isFa) "سرویس دسترسی‌پذیری برای تایپ فعال نیست قربان." else "Accessibility Service is not enabled for typing, sir."
                    return LocalRouteResult(handled = true, spokenFeedback = msg, category = "direct_type_no_accessibility")
                }
                if (svc != null) {
                    Log.i(TAG, "ROUTE: directType text='$directTypeText' isFa=$isFa")
                    svc.runDirectType(directTypeText, isFa)
                    return LocalRouteResult(
                        handled = true,
                        spokenFeedback = null,
                        category = "direct_type",
                        suppressFallbackSpeech = true
                    )
                }
            }

            // 1. Media Domain (Next, Prev, Pause, Stop, Resume, Seek, Info, Live Device Search)
            val mediaRes = MediaDomain.handle(context, rawText, clean, lower, isFa)
            if (mediaRes.handled) return mediaRes

            // 2. Phone Domain (Emergency 115/110/125/112, Contacts, Redial, Speakerphone, Call Log)
            val phoneRes = PhoneDomain.handle(context, rawText, clean, lower, isFa)
            if (phoneRes.handled) return phoneRes

            // 3. Notification Domain (Dismiss, Clear All, Open, Reply, Read, Mute)
            val notifRes = NotificationDomain.handle(context, rawText, clean, lower, isFa)
            if (notifRes.handled) return notifRes

            // 4. Communication Domain (Email, SMS, Messengers + Smart AI Handoff for Composition)
            val commRes = CommunicationDomain.handle(context, rawText, clean, lower, isFa)
            if (commRes.handled) return commRes
            if (commRes.handoffToAi) {
                Log.i(TAG, "Request flagged for Smart AI Handoff by CommunicationDomain")
                return commRes
            }

            // 5. System & App Domain (All-Apps Launcher, Screen Elements, System Nav, Hardware, Settings)
            val sysRes = SystemAndAppDomain.handle(context, rawText, clean, lower, isFa)
            if (sysRes.handled) return sysRes

            // 6. Utility Domain (CameraX, Clock/Date, Alarms/Timers, Calendar, Maps, Browser, Telemetry, Protocols, Memory, VPS, Math)
            val utilRes = UtilityDomain.handle(context, rawText, clean, lower, isFa)
            if (utilRes.handled) return utilRes

        } catch (e: Exception) {
            Log.e(TAG, "LocalCommandRouter exception while routing '$rawText': ${e.message}", e)
        }

        return LocalRouteResult(handled = false, handoffToAi = true)
    }

    // -------------------------------------------------------------------------
    // Wake Word, Session & Standby Helpers
    // -------------------------------------------------------------------------
    val WAKE_WORDS = setOf(
        "jarvis", "hey jarvis", "hi jarvis", "ok jarvis", "hello jarvis", "dear jarvis",
        "jervis", "javis", "garvis", "charvis", "jarvish", "jarvez", "travis",
        "جارویس", "ای جارویس", "جرویس", "هی جارویس", "سلام جارویس", "چاویس", "چارویس", "چرویس",
        "جارویز", "جرویز", "جاروویس", "جاربیس", "دارویس", "یارویس", "جارو بیس", "سرویس"
    )

    fun levenshtein(s1: String, s2: String): Int {
        return NlpNormalizer.levenshtein(s1, s2)
    }

    fun isWakeToken(token: String): Boolean {
        val clean = token.lowercase(Locale.ROOT).replace(Regex("[^a-zA-Z\\u0600-\\u06FF]"), "")
        if (clean in WAKE_WORDS) return true
        if (clean.length >= 3) {
            if (levenshtein(clean, "jarvis") <= 2) return true
            if (levenshtein(clean, "jervis") <= 2) return true
            if (levenshtein(clean, "garvis") <= 2) return true
            if (levenshtein(clean, "travis") <= 2) return true
            if (levenshtein(clean, "جارویس") <= 1) return true
            if (levenshtein(clean, "جرویس") <= 1) return true
            if (levenshtein(clean, "چارویس") <= 1) return true
        }
        return false
    }

    fun isAllWakeWords(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).replace(Regex("[,.!?،؟]+"), " ").trim()
        val tokens = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return false
        val prefixTokens = setOf("hey", "hi", "ok", "hello", "dear", "ای", "هی", "سلام")
        val mainTokens = tokens.filter { it !in prefixTokens }
        if (mainTokens.isEmpty()) return false
        return tokens.all { token ->
            token in prefixTokens || isWakeToken(token)
        }
    }

    private val STOP_EXACT_PATTERNS = setOf(
        "stop", "shut up", "quiet", "be quiet", "cancel", "silence", "stop listening",
        "go to sleep", "sleep mode", "mute yourself", "standby", "that's all jarvis", "thats all jarvis",
        "بسه", "ساکت شو", "وایسا", "وایستا", "استپ", "صبر کن", "خفه شو",
        "کافیه", "بس کن", "خاموش شو", "گوش نده", "دیگه گوش نده", "برو استندبای",
        "استندبای", "بخواب", "فعلا جارویس", "خداحافظ جارویس", "خداحافظ"
    )

    fun isStandaloneStopCommand(rawText: String, isLiveSessionActive: Boolean = false): Boolean {
        if (isLiveSessionActive) return false
        val norm = NlpNormalizer.cleanLower(rawText)
        if (norm.isBlank()) return false
        val tokens = norm.split(Regex("\\s+")).filter { it.isNotBlank() }
        val withoutLeadingWake = if (tokens.size >= 2 && isWakeToken(tokens.first())) {
            tokens.drop(1).joinToString(" ")
        } else {
            norm
        }
        return STOP_EXACT_PATTERNS.contains(norm) || STOP_EXACT_PATTERNS.contains(withoutLeadingWake)
    }

    private fun handleSessionAndWake(context: Context, clean: String, lower: String, isFa: Boolean): LocalRouteResult {
        val norm = NlpNormalizer.cleanLower(clean)

        // Language Coach / Pocket Live Interpreter Enter/Exit Commands
        val langCmd = LanguageModeManager.parseLanguageCommand(clean, isFa)
        if (langCmd != null) {
            return when (langCmd) {
                is LanguageModeManager.CommandAction.Exit -> {
                    val reply = LanguageModeManager.exitMode(isFa)
                    LocalRouteResult(handled = true, spokenFeedback = reply, category = "language_exit")
                }
                is LanguageModeManager.CommandAction.EnterPractice -> {
                    val reply = LanguageModeManager.activateMode(
                        LanguageModeManager.Mode.PRACTICE,
                        langCmd.targetLanguage,
                        context,
                        langCmd.isFa
                    )
                    JarvisVoiceService.instance?.let { svc ->
                        svc.broadcastUiUpdate(assistantReply = reply, wakeStatus = "speaking")
                        JarvisOverlayManager.instance?.updateText(reply)
                        svc.speakWithLanguage(reply, langCmd.targetLanguage) {
                            svc.keepActiveConversationAlive(45000L)
                        }
                    }
                    LocalRouteResult(
                        handled = true,
                        spokenFeedback = if (JarvisVoiceService.instance == null) reply else null,
                        category = "language_practice_start",
                        suppressFallbackSpeech = true,
                        languageHint = langCmd.targetLanguage
                    )
                }
                is LanguageModeManager.CommandAction.EnterInterpreter -> {
                    val reply = LanguageModeManager.activateMode(
                        LanguageModeManager.Mode.INTERPRETER,
                        langCmd.targetLanguage,
                        context,
                        langCmd.isFa
                    )
                    JarvisVoiceService.instance?.keepActiveConversationAlive(45000L)
                    LocalRouteResult(
                        handled = true,
                        spokenFeedback = reply,
                        category = "language_interpreter_start",
                        languageHint = langCmd.targetLanguage
                    )
                }
            }
        }

        // Standalone wake word or repeated wake-word deduplication ("Jarvis Jarvis Jarvis")
        val normalizedLower = lower.replace(Regex("[,.!?،؟]+"), "").trim()
        if (WAKE_WORDS.contains(normalizedLower) || isAllWakeWords(lower)) {
            val reply = if (isFa) "بفرمایید قربان." else "Yes, sir?"
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "wake_session")
        }

        val isLiveSessionActive = com.sajjad.jarvis.live.LiveAudioSessionManager.isActive ||
                com.sajjad.jarvis.live.LiveScreenWatcher.isActive
        if (isStandaloneStopCommand(clean, isLiveSessionActive)) {
            try {
                if (LanguageModeManager.isActive) LanguageModeManager.exitMode(isFa)
                MediaEngine.handleMediaControl(context, "pause")
                JarvisCameraActivity.instance?.finish()
            } catch (_: Exception) {}
            // Instant hard stop flushes speech queue, cancels streams & increments generation ID
            JarvisVoiceService.instance?.triggerHardStop(speakAck = true, isFa = isFa)
            return LocalRouteResult(handled = true, spokenFeedback = null, category = "session_stop", suppressFallbackSpeech = true)
        }

        // Repeat last reply
        val repeatPatterns = listOf(
            "repeat", "say that again", "what did you say", "repeat that", "say again",
            "تکرار کن", "دوباره بگو", "چی گفتی", "چی شد", "چی گفتی جارویس"
        )
        if (repeatPatterns.any { lower.contains(it) }) {
            val last = JarvisVoiceService.lastSpokenText
            val reply = if (!last.isNullOrBlank()) last else (if (isFa) "پیام قبلی ثبت نشده است قربان." else "No previous message recorded, sir.")
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "repeat_speech")
        }

        // Language Override
        if (lower.contains("speak english") || lower.contains("switch to english") || lower.contains("انگلیسی صحبت کن") || lower.contains("انگلیسی حرف بزن")) {
            return LocalRouteResult(handled = true, spokenFeedback = "Switching to English, sir. How can I assist you?", category = "language_override")
        }
        if (lower.contains("speak persian") || lower.contains("switch to persian") || lower.contains("فارسی صحبت کن") || lower.contains("فارسی حرف بزن") || lower.contains("فارسی بگو")) {
            return LocalRouteResult(handled = true, spokenFeedback = "به زبان فارسی تغییر یافت قربان. در خدمتم.", category = "language_override")
        }

        return LocalRouteResult(handled = false)
    }

    private fun handleLiveMultimodalControls(
        context: Context,
        rawText: String,
        clean: String,
        lower: String,
        isFa: Boolean
    ): LocalRouteResult {
        val norm = NlpNormalizer.cleanLower(rawText)

        // 1. Live Screen Watching Stop
        if (com.sajjad.jarvis.live.LiveScreenWatcher.isActive) {
            val screenStopWords = listOf("دیگه نگاه نکن", "تماشا رو قطع کن", "صفحه رو نببین", "دیگه صفحه رو نگاه نکن", "stop watching", "stop looking at my screen")
            if (screenStopWords.any { norm == it || norm.contains(it) }) {
                com.sajjad.jarvis.live.LiveScreenWatcher.stopWatching(context)
                val reply = if (isFa) "تماشای صفحه متوقف شد قربان." else "Stopped watching screen, sir."
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "live_screen_stop")
            }
        }

        // 2. Live Audio Listening Stop
        if (com.sajjad.jarvis.live.LiveAudioSessionManager.isActive) {
            val audioStopWords = listOf("تموم شد", "کافیه", "بسه", "دیگه گوش نده", "خب بگو", "stop listening", "done listening")
            if (audioStopWords.any { norm == it || norm.contains(it) }) {
                com.sajjad.jarvis.live.LiveAudioSessionManager.stopAndAsk(context)
                return LocalRouteResult(handled = true, spokenFeedback = null, category = "live_audio_stop", suppressFallbackSpeech = true)
            }
        }

        // 3. Live Screen Watching Start (Fix 9)
        val screenStartWords = listOf(
            "صفحه گوشیم رو نگاه کن", "به صفحه گوشیم نگاه کن", "صفحمو ببین", "اسکرینم رو نگاه کن",
            "صفحه رو ببین", "صفحه گوشیمو ببین", "به اسکرینم نگاه کن", "اسکرینم رو ببین",
            "صفحهام رو ببین", "صفحه‌ام رو ببین", "صفحه رو نگاه کن",
            "watch my screen", "look at my screen", "start watching my screen"
        )
        if (screenStartWords.any { norm == it || norm.contains(it) || lower.contains(it) }) {
            var question: String? = null
            for (trigger in screenStartWords) {
                if (norm.contains(trigger)) {
                    val after = norm.substringAfter(trigger).trim().removePrefix("و ").removePrefix("ببین ").trim()
                    if (after.length > 2) {
                        question = after
                    }
                    break
                }
            }
            com.sajjad.jarvis.live.LiveScreenWatcher.startWatching(context, question)
            return LocalRouteResult(handled = true, spokenFeedback = null, category = "live_screen_start", suppressFallbackSpeech = true)
        }

        // 4. Live Audio Listening Start (Fix 9)
        val audioStartWords = listOf(
            "به این گوش کن", "به این آهنگ گوش کن", "به این ویدیو گوش کن", "ببین این چی میگه",
            "گوش کن ببین چه آهنگیه", "گوش کن این چه آهنگیه", "گوش کن ببین چی میگه",
            "گوش کن", "به این گوش بده", "گوش بده ببین چی میگه",
            "listen to this", "listen to this song", "listen to this video", "listen to the audio"
        )
        if (audioStartWords.any { norm == it || norm.contains(it) || lower.contains(it) }) {
            var question: String? = null
            for (trigger in audioStartWords) {
                if (norm.contains(trigger)) {
                    val after = norm.substringAfter(trigger).trim().removePrefix("و ").trim()
                    if (after.length > 2) {
                        question = after
                    }
                    break
                }
            }
            com.sajjad.jarvis.live.LiveAudioSessionManager.startListening(context, question)
            val reply = if (question == null) {
                if (isFa) "در حال گوش دادن به صوت قربان..." else "Listening to audio, sir..."
            } else null
            return LocalRouteResult(
                handled = true,
                spokenFeedback = reply,
                category = "live_audio_start",
                suppressFallbackSpeech = (question != null)
            )
        }

        return LocalRouteResult(handled = false)
    }

    // Gregorian to Jalali delegation
    fun gregorianToJalali(gy: Int, gm: Int, gd: Int): Triple<Int, Int, Int> {
        return UtilityDomain.gregorianToJalali(gy, gm, gd)
    }
}
