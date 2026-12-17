package com.sajjad.jarvis.router.domains

import android.content.Context
import android.content.Intent
import android.util.Log
import com.sajjad.jarvis.AppLauncher
import com.sajjad.jarvis.DeviceController
import com.sajjad.jarvis.JarvisNotificationListener
import com.sajjad.jarvis.JarvisVoiceService
import com.sajjad.jarvis.LocalCommandRouter.LocalRouteResult
import com.sajjad.jarvis.router.NlpNormalizer

/**
 * CommunicationDomain (Tier 1 Zero-Token Engine + Smart AI Handoff):
 *
 * 1. Silent headless reply-in-app via NotificationListenerService + RemoteInput.
 * 2. Silent headless email (contact name or email address; NEVER launches Gmail/mailto:).
 * 3. Silent headless SMS via SmsManager (with RemoteInput fallback; NEVER launches ACTION_SENDTO).
 * 4. Explicit messenger quick-launch only when user says "open <app>" / "<app> رو باز کن".
 * 5. Smart Handoff: Escalates composition, drafting, formal wording, or complex reasoning to Tier 2 AI.
 */
object CommunicationDomain {

    private const val TAG = "CommunicationDomain"

    fun handle(context: Context, rawText: String, clean: String, lower: String, isFa: Boolean): LocalRouteResult {
        val norm = NlpNormalizer.cleanLower(rawText)

        // ---------------------------------------------------------------------
        // SMART HANDOFF CHECK: Drafting, Formal Composition, Creative Writing
        // ---------------------------------------------------------------------
        val draftingIndicators = listOf(
            "بنویس", "متن بنویس", "تنظیم نامه", "تنظیم متن", "تنظیم ایمیل", "پیش نویس", "پیش‌نویس", "عذرخواهی",
            "رسمی", "محترمانه", "توضیح بده چرا", "بگو که چرا", "دلیلش رو بگو",
            "draft", "compose", "write an email", "write a message", "formal email",
            "apologize", "apology", "explain why", "generate text"
        )
        val isQuickNote = com.sajjad.jarvis.ClipboardAndNotesEngine.extractQuickNoteText(clean, isFa) != null
        val isClipboardCmd = com.sajjad.jarvis.ClipboardAndNotesEngine.detectClipboardAction(norm) != null
        if (!isQuickNote && !isClipboardCmd && draftingIndicators.any { norm.contains(it) }) {
            Log.i(TAG, "Request contains drafting/composition indicators -> Handoff to AI")
            return LocalRouteResult(handled = false, handoffToAi = true, category = "smart_handoff_ai")
        }

        // ---------------------------------------------------------------------
        // 1. Explicit Email App Open (allowLaunchUi = true)
        // ---------------------------------------------------------------------
        if (norm in listOf("open email", "open gmail", "check emails", "ایمیلام رو باز کن", "ایمیل‌ها رو باز کن", "جیمیل رو باز کن", "ایمیل من")) {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_EMAIL)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            AppLauncher.launchWithOverlayFallback(context, intent)
            val reply = if (isFa) "صندوق ایمیل شما باز شد قربان." else "Opening email inbox, sir."
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "email_open")
        }

        // ---------------------------------------------------------------------
        // 1b. Silent Headless Reply-In-App via RemoteInput
        //     e.g. "reply to Ali in WhatsApp and say hi"
        // ---------------------------------------------------------------------
        val replyInAppEn = Regex("^reply\\s+to\\s+(.+?)\\s+(?:in|on)\\s+(.+?)\\s+(?:and\\s+say|saying|say)\\s+(.+)$").find(lower)
        val replyInAppFa = Regex("^(?:به\\s+)?(.+?)\\s+(?:در|تو|توی)\\s+(.+?)\\s+(?:جواب بده|پاسخ بده)\\s+(?:و\\s*بگو|بگو|که)?\\s*(.+)$").find(clean)
        if (replyInAppEn != null || replyInAppFa != null) {
            val target = replyInAppEn?.groupValues?.get(1)?.trim() ?: replyInAppFa?.groupValues?.get(1)?.trim() ?: ""
            val app = replyInAppEn?.groupValues?.get(2)?.trim() ?: replyInAppFa?.groupValues?.get(2)?.trim() ?: ""
            val message = replyInAppEn?.groupValues?.get(3)?.trim() ?: replyInAppFa?.groupValues?.get(3)?.trim() ?: ""
            if (target.isNotBlank() && message.isNotBlank()) {
                if (!JarvisNotificationListener.isConnected()) {
                    val msg = if (isFa) {
                        "دسترسی به اعلان‌ها خاموش است قربان؛ برای پاسخ بی‌صدا به $target در $app بدون باز کردن برنامه آن را فعال کنید."
                    } else {
                        "Notification Listener access is off, sir, so I couldn't reply silently to $target in $app without opening the app."
                    }
                    return LocalRouteResult(handled = true, spokenFeedback = msg, category = "reply_in_app_headless")
                }
                val (ok, sender) = JarvisNotificationListener.replyToNotification(
                    context = context,
                    targetQuery = target,
                    messageText = message,
                    appFilter = app
                )
                val reply = if (ok) {
                    if (isFa) "پاسخ به ${sender ?: target} در $app ارسال شد قربان." else "Replied to ${sender ?: target} in $app, sir."
                } else {
                    if (isFa) "اعلان فعالی از $target در $app برای پاسخ بی‌صدا پیدا نشد قربان." else "No active replyable notification from $target in $app, sir, so I didn't open the app."
                }
                return LocalRouteResult(handled = true, spokenFeedback = reply, category = "reply_in_app_headless")
            }
        }

        // ---------------------------------------------------------------------
        // 1c. Silent Headless Email (contact name OR email address; NEVER Gmail/mailto:)
        // ---------------------------------------------------------------------
        val emailMatch = Regex("^(?:send\\s+an?\\s+email\\s+to|send\\s+email\\s+to|email\\s+to|email)\\s+(.+?)\\s+(?:and\\s+say|saying|say|about|with\\s+body|body|text)\\s+(.+)$").find(lower)
            ?: Regex("(?:ایمیل بزن به|ایمیل بفرست به|ارسال ایمیل به)\\s+(.+?)\\s+(?:و\\s*بگو|با متن|بگو|متن|پیام)\\s+(.+)$").find(clean)
        if (emailMatch != null) {
            val recipient = emailMatch.groupValues[1].trim()
            val body = emailMatch.groupValues[2].trim()
            var immediateFeedback: String? = null
            DeviceController.sendEmail(
                context = context,
                recipient = recipient,
                subject = "Jarvis Message",
                body = body,
                autoSend = false,
                allowLaunchUi = false
            ) { _, feedbackMsg ->
                immediateFeedback = feedbackMsg
                JarvisVoiceService.instance?.speakBritish(feedbackMsg)
            }
            val reply = immediateFeedback ?: if (isFa) {
                "در حال ارسال بی‌صدای ایمیل به $recipient قربان..."
            } else {
                "Dispatching email to $recipient silently in the background, sir."
            }
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "email_headless")
        }

        // ---------------------------------------------------------------------
        // 2. Direct Silent SMS / Message (Background-First, NEVER ACTION_SENDTO)
        // ---------------------------------------------------------------------
        val smsMatchFa = Regex("^(?:پیامک بزن به|اس ام اس بده به|پیام بده به)\\s+(.+?)\\s+(?:و\\s*بگو|بگو|که)\\s+(.+)$").find(clean)
        val smsMatchEn = Regex("^(?:send\\s+a\\s+message\\s+to|send\\s+message\\s+to|send\\s+sms\\s+to|message|text)\\s+(.+?)\\s+(?:and\\s+say|saying|say)\\s+(.+)$").find(lower)
        if (smsMatchFa != null || smsMatchEn != null) {
            val target = smsMatchFa?.groupValues?.get(1)?.trim() ?: smsMatchEn?.groupValues?.get(1)?.trim() ?: ""
            val message = smsMatchFa?.groupValues?.get(2)?.trim() ?: smsMatchEn?.groupValues?.get(2)?.trim() ?: ""
            if (target.isNotBlank() && message.isNotBlank()) {
                val sentSilently = DeviceController.sendSmsDirect(context, target, message, isFa = isFa)
                if (sentSilently) {
                    val reply = if (isFa) "پیام به $target ارسال شد قربان." else "Message sent to $target, sir."
                    return LocalRouteResult(handled = true, spokenFeedback = reply, category = "sms_sent_silent")
                }
                if (JarvisNotificationListener.isConnected()) {
                    val (replied, sender) = JarvisNotificationListener.replyToNotification(context, target, message)
                    if (replied) {
                        val reply = if (isFa) "پاسخ به ${sender ?: target} در پس‌زمینه ارسال شد قربان." else "Replied silently to ${sender ?: target}, sir."
                        return LocalRouteResult(handled = true, spokenFeedback = reply, category = "sms_remote_input_silent")
                    }
                }
                val failReply = if (isFa) {
                    "ارسال بی‌صدای پیام به $target انجام نشد قربان (مجوز SEND_SMS یا شماره تماس در دسترس نیست)."
                } else {
                    "I couldn't send a message to $target silently, sir. Please check SEND_SMS permission or contact number."
                }
                return LocalRouteResult(handled = true, spokenFeedback = failReply, category = "sms_headless_blocked")
            }
        }

        // ---------------------------------------------------------------------
        // 3. Explicit Quick Launch Messengers (allowLaunchUi = true)
        // ---------------------------------------------------------------------
        if (norm in listOf("open telegram", "launch telegram", "تلگرام رو باز کن", "برو تلگرام")) {
            AppLauncher.launchApp(context, "telegram")
            val reply = if (isFa) "تلگرام باز شد قربان." else "Opening Telegram, sir."
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "comm_messenger")
        }
        if (norm in listOf("open whatsapp", "launch whatsapp", "واتساپ رو باز کن", "برو واتساپ")) {
            AppLauncher.launchApp(context, "whatsapp")
            val reply = if (isFa) "واتساپ باز شد قربان." else "Opening WhatsApp, sir."
            return LocalRouteResult(handled = true, spokenFeedback = reply, category = "comm_messenger")
        }

        return LocalRouteResult(handled = false)
    }
}
