package com.sajjad.jarvis

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object DeviceController {

    private const val TAG = "DeviceController"
    const val ACTION_JARVIS_SMS_SENT = "com.sajjad.jarvis.ACTION_JARVIS_SMS_SENT"
    private const val EXTRA_SMS_TARGET = "extra_sms_target"
    private const val EXTRA_SMS_IS_FA = "extra_sms_is_fa"
    private val smsRequestId = AtomicInteger(1000)
    @Volatile private var smsReceiverRegistered = false
    @Volatile var isTorchOn: Boolean = false
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val mailHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_JARVIS_SMS_SENT) return
            val target = intent.getStringExtra(EXTRA_SMS_TARGET).orEmpty().ifBlank { "contact" }
            val isFa = intent.getBooleanExtra(EXTRA_SMS_IS_FA, false)
            val ok = resultCode == Activity.RESULT_OK
            val spoken = if (ok) {
                if (isFa) "پیام برای $target ارسال شد قربان." else "Message sent to $target, sir."
            } else {
                if (isFa) "ارسال پیام برای $target ناموفق بود قربان." else "Failed to send message to $target, sir."
            }
            Log.i(TAG, "SMS sent callback: ok=$ok target=$target resultCode=$resultCode")
            JarvisVoiceService.instance?.speakBritish(spoken)
        }
    }

    private fun ensureSmsReceiverRegistered(context: Context) {
        if (smsReceiverRegistered) return
        synchronized(this) {
            if (smsReceiverRegistered) return
            try {
                val appCtx = context.applicationContext
                val filter = IntentFilter(ACTION_JARVIS_SMS_SENT)
                ContextCompat.registerReceiver(
                    appCtx,
                    smsSentReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                smsReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering SMS sent receiver: ${e.message}")
            }
        }
    }

    /** Pure helper for unit testing SMS headless routing. */
    fun resolveSmsRoute(hasSendSmsPermission: Boolean, hasPhoneNumber: Boolean, allowLaunchUi: Boolean): String {
        return when {
            hasSendSmsPermission && hasPhoneNumber -> "headless_sms_manager"
            allowLaunchUi -> "launch_sms_ui"
            !hasSendSmsPermission -> "blocked_missing_permission"
            else -> "blocked_no_number"
        }
    }

    /** Pure helper for unit testing Email headless routing. */
    fun resolveEmailRoute(hasResolvedEmail: Boolean, hasBackendMailUrl: Boolean, allowLaunchUi: Boolean): String {
        return when {
            hasResolvedEmail && hasBackendMailUrl -> "headless_backend_email"
            allowLaunchUi -> "launch_email_ui"
            !hasResolvedEmail -> "blocked_no_email_address"
            else -> "blocked_no_backend_mail"
        }
    }

    /** Pure helper for unit testing screen-off hands-free speakerphone behavior. */
    fun shouldEnableSpeakerForCall(explicitSpeakerOn: Boolean, isScreenInteractive: Boolean): Boolean {
        return explicitSpeakerOn || !isScreenInteractive
    }

    // -------------------------------------------------------------------------
    // 1. Music & Media Playback Control (delegated to MediaEngine)
    // -------------------------------------------------------------------------

    fun playMusic(context: Context) {
        MediaEngine.handleMediaPlay(context, "audio", "", null, "local", false)
    }

    fun pauseMusic(context: Context) {
        MediaEngine.handleMediaControl(context, "pause")
    }

    fun nextTrack(context: Context) {
        MediaEngine.handleMediaControl(context, "next")
    }

    fun previousTrack(context: Context) {
        MediaEngine.handleMediaControl(context, "previous")
    }

    private fun dispatchMediaKey(am: AudioManager, keyCode: Int) {
        try {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            Log.i(TAG, "Dispatched media key code: $keyCode")
        } catch (e: Exception) {
            Log.e(TAG, "dispatchMediaKey failed: ${e.message}")
        }
    }

    fun playSong(context: Context, query: String) {
        MediaEngine.handleMediaPlay(context, "audio", query, null, null, false)
    }

    // -------------------------------------------------------------------------
    // 2. Contacts & Communication
    // -------------------------------------------------------------------------

    fun findContactNumber(context: Context, contactName: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cleanQuery = contactName.trim().lowercase(Locale.ROOT)
        var matchedNumber: String? = null
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                var exactMatch: String? = null
                var partialMatch: String? = null
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.lowercase(Locale.ROOT) ?: continue
                    val number = cursor.getString(numIdx) ?: continue
                    if (name == cleanQuery) {
                        exactMatch = number
                        break
                    } else if (name.contains(cleanQuery) || cleanQuery.contains(name)) {
                        if (partialMatch == null) {
                            partialMatch = number
                        }
                    }
                }
                matchedNumber = exactMatch ?: partialMatch
            }
        } catch (e: Exception) {
            Log.w(TAG, "Contacts query exception: ${e.message}")
        }
        return matchedNumber
    }

    fun findContactEmail(context: Context, contactName: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cleanQuery = contactName.trim().lowercase(Locale.ROOT)
        if (cleanQuery.isBlank()) return null
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Email.ADDRESS
        )
        return try {
            var exactMatch: String? = null
            var partialMatch: String? = null
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME)
                val emailIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.lowercase(Locale.ROOT) ?: continue
                    val email = cursor.getString(emailIdx)?.trim() ?: continue
                    if (!email.contains("@")) continue
                    if (name == cleanQuery) {
                        exactMatch = email
                        break
                    } else if (partialMatch == null && (name.contains(cleanQuery) || cleanQuery.contains(name))) {
                        partialMatch = email
                    }
                }
            }
            exactMatch ?: partialMatch
        } catch (e: Exception) {
            Log.w(TAG, "Contacts email query exception: ${e.message}")
            null
        }
    }

    fun sendSmsDirect(
        context: Context,
        contactOrNumber: String,
        message: String,
        isFa: Boolean = false
    ): Boolean {
        val displayTarget = contactOrNumber.trim()
        var num = displayTarget
        val isDigits = num.replace(" ", "").replace("-", "").replace("+", "").all { it.isDigit() }
        if (!isDigits) {
            num = findContactNumber(context, num) ?: num
        }
        val cleanPhone = num.replace(" ", "").replace("-", "")

        val hasSendSmsPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        if (hasSendSmsPermission && cleanPhone.any { it.isDigit() }) {
            try {
                ensureSmsReceiverRegistered(context)
                @Suppress("DEPRECATION")
                val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    SmsManager.getDefault()
                }
                val sentIntent = Intent(ACTION_JARVIS_SMS_SENT).apply {
                    setPackage(context.packageName)
                    putExtra(EXTRA_SMS_TARGET, displayTarget)
                    putExtra(EXTRA_SMS_IS_FA, isFa)
                }
                val sentPendingIntent = PendingIntent.getBroadcast(
                    context.applicationContext,
                    smsRequestId.incrementAndGet(),
                    sentIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val parts = smsManager.divideMessage(message)
                if (parts.size > 1) {
                    val sentIntents = ArrayList<PendingIntent?>(parts.size).apply {
                        repeat(parts.size) { idx ->
                            add(if (idx == parts.lastIndex) sentPendingIntent else null)
                        }
                    }
                    smsManager.sendMultipartTextMessage(cleanPhone, null, parts, sentIntents, null)
                } else {
                    smsManager.sendTextMessage(cleanPhone, null, message, sentPendingIntent, null)
                }
                Log.i(TAG, "SMS sent silently in background via SmsManager to $cleanPhone")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Direct SmsManager failed: ${e.message}")
            }
        }
        return false
    }

    fun sendSms(
        context: Context,
        contactOrNumber: String,
        message: String,
        allowLaunchUi: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val isFa = JarvisVoiceService.isPersianOrArabic("$contactOrNumber $message")
        val sent = sendSmsDirect(context, contactOrNumber, message, isFa = isFa)
        if (sent) {
            onResult?.invoke(true, if (isFa) "پیام برای $contactOrNumber ارسال شد قربان." else "Message sent to $contactOrNumber, sir.")
            return
        }

        if (!allowLaunchUi) {
            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
            val msg = if (!hasPerm) {
                if (isFa) "مجوز ارسال پیامک (SEND_SMS) داده نشده است قربان؛ برنامه پیام‌رسان باز نشد."
                else "SMS permission is not granted, sir, so I didn't open the messaging app."
            } else {
                if (isFa) "شماره تماس $contactOrNumber پیدا نشد قربان."
                else "I couldn't find a phone number for $contactOrNumber, sir."
            }
            Log.i(TAG, "Silent SMS blocked without UI hijack: $msg")
            onResult?.invoke(false, msg)
            return
        }

        // Only launch SMS UI when allowLaunchUi == true
        var num = contactOrNumber.trim()
        val isDigits = num.replace(" ", "").replace("-", "").replace("+", "").all { it.isDigit() }
        if (!isDigits) {
            num = findContactNumber(context, num) ?: num
        }
        val cleanPhone = num.replace(" ", "").replace("-", "")
        val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$cleanPhone")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, smsIntent)
        onResult?.invoke(true, if (isFa) "پیامک به $contactOrNumber آماده ارسال شد قربان." else "SMS to $contactOrNumber prepared, sir.")
    }

    fun resolveInstalledTelegramPackage(context: Context): String {
        val candidates = listOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.plus",
            "org.telegram.messenger.beta",
            "nekox.messenger",
            "org.thunderdog.challegram"
        )
        val pm = context.packageManager
        for (pkg in candidates) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (_: Exception) {}
        }
        return "org.telegram.messenger"
    }

    fun resolveInstalledWhatsAppPackage(context: Context): String {
        val candidates = listOf("com.whatsapp", "com.whatsapp.w4b")
        val pm = context.packageManager
        for (pkg in candidates) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (_: Exception) {}
        }
        return "com.whatsapp"
    }

    fun sendEmail(
        context: Context,
        recipient: String,
        subject: String,
        body: String,
        autoSend: Boolean = false,
        allowLaunchUi: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val isFa = JarvisVoiceService.isPersianOrArabic("$recipient $subject $body")
        val rawRecipient = recipient.trim()
        val resolvedEmail = if (rawRecipient.contains("@")) {
            rawRecipient
        } else {
            findContactEmail(context, rawRecipient)
        }
        val cleanSubject = subject.ifBlank { "Jarvis Message" }

        // Silent Headless Mode (default): NEVER open Gmail / mailto: compose UI!
        if (!allowLaunchUi) {
            if (resolvedEmail.isNullOrBlank()) {
                val msg = if (isFa) {
                    "آدرس ایمیل $rawRecipient در مخاطبین پیدا نشد قربان؛ برنامه ایمیل باز نشد."
                } else {
                    "I couldn't find an email address for $rawRecipient in your contacts, sir, so I didn't open an email app."
                }
                Log.i(TAG, "Headless email aborted (no contact email): $rawRecipient")
                onResult?.invoke(false, msg)
                return
            }

            val serverUrl = ServerConfig.getServerUrl(context).trimEnd('/')
            if (serverUrl.isBlank()) {
                val msg = if (isFa) {
                    "برای ارسال بی‌صدای ایمیل به $resolvedEmail سرور ایمیل (SMTP/API) تنظیم نشده است قربان."
                } else {
                    "Headless email isn't configured on your server yet, sir, so I didn't open an email app for $resolvedEmail."
                }
                onResult?.invoke(false, msg)
                return
            }

            ioScope.launch {
                try {
                    val payload = JSONObject().apply {
                        put("to", resolvedEmail)
                        put("subject", cleanSubject)
                        put("body", body)
                    }.toString()
                    val req = Request.Builder()
                        .url("$serverUrl/api/email/send")
                        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    mailHttpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val okMsg = if (isFa) "ایمیل به $rawRecipient ارسال شد قربان." else "Email sent to $rawRecipient, sir."
                            Log.i(TAG, "Headless email dispatched via backend to $resolvedEmail")
                            onResult?.invoke(true, okMsg)
                        } else {
                            val failMsg = if (isFa) {
                                "ارسال بی‌صدای ایمیل به $resolvedEmail انجام نشد (کد ${resp.code}). سرویس ایمیل سرور تنظیم نیست؛ برنامه ایمیل باز نشد."
                            } else {
                                "Could not send email silently to $resolvedEmail (server returned ${resp.code}). Backend mail credentials aren't configured yet, sir."
                            }
                            Log.w(TAG, "Headless email backend returned ${resp.code}")
                            onResult?.invoke(false, failMsg)
                        }
                    }
                } catch (e: Exception) {
                    val errMsg = if (isFa) {
                        "اتصال به سرویس ایمیل سرور برقرار نشد قربان؛ برنامه ایمیل باز نشد."
                    } else {
                        "I couldn't reach the backend mail service for $resolvedEmail, sir, so I didn't open an email app."
                    }
                    Log.w(TAG, "Headless email HTTP error: ${e.message}")
                    onResult?.invoke(false, errMsg)
                }
            }
            return
        }

        // Only open mailto: UI when explicitly requested (allowLaunchUi == true)
        val cleanRecipient = resolvedEmail ?: rawRecipient
        val encodedUri = "mailto:${Uri.encode(cleanRecipient)}?subject=${Uri.encode(cleanSubject)}&body=${Uri.encode(body)}"
        val emailIntent = Intent(Intent.ACTION_SENDTO, Uri.parse(encodedUri)).apply {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(cleanRecipient))
            putExtra(Intent.EXTRA_SUBJECT, cleanSubject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, emailIntent)
        Log.i(TAG, "Opened email compose intent (allowLaunchUi=true) for $cleanRecipient")

        if (autoSend && JarvisAccessibilityService.isServiceRunning()) {
            JarvisAccessibilityService.instance?.let { service ->
                service.serviceScope.launch {
                    delay(1200)
                    service.verifyAndSendEmailCompose(body)
                }
            }
        }
        onResult?.invoke(true, if (isFa) "پیش‌نویس ایمیل آماده شد قربان." else "Email draft is ready, sir.")
    }

    fun sendMessenger(
        context: Context,
        app: String,
        contact: String,
        message: String,
        allowLaunchUi: Boolean = false,
        onVerified: ((Boolean, String) -> Unit)? = null
    ) {
        val appLower = app.lowercase(Locale.ROOT)

        // Silent Headless First: use NotificationListenerService + RemoteInput whenever allowLaunchUi == false
        if (!allowLaunchUi) {
            if (!JarvisNotificationListener.isConnected()) {
                val err = "Notification Listener permission is off, sir, so I couldn't reply silently in $app without opening it."
                Log.w(TAG, err)
                onVerified?.invoke(false, err)
                return
            }
            val (ok, sender) = JarvisNotificationListener.replyToNotification(
                context = context,
                targetQuery = contact,
                messageText = message,
                appFilter = app
            )
            if (ok) {
                onVerified?.invoke(true, "Replied to ${sender ?: contact} in $app")
            } else {
                onVerified?.invoke(false, "No active replyable notification from $contact in $app, sir.")
            }
            return
        }

        val accessService = JarvisAccessibilityService.instance

        if (accessService == null) {
            val err = "Accessibility service is off; cannot send message automatically."
            Log.w(TAG, err)
            onVerified?.invoke(false, err)
            return
        }

        if (appLower.contains("whatsapp")) {
            val pkg = resolveInstalledWhatsAppPackage(context)
            val num = findContactNumber(context, contact) ?: contact
            val cleanDigits = num.replace("+", "").replace(" ", "").replace("-", "")
            val waUri = if (cleanDigits.isNotBlank() && cleanDigits.any { it.isDigit() }) {
                Uri.parse("https://api.whatsapp.com/send?phone=$cleanDigits&text=${Uri.encode(message)}")
            } else {
                Uri.parse("https://api.whatsapp.com/send?text=${Uri.encode(message)}")
            }
            val waIntent = Intent(Intent.ACTION_VIEW, waUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            AppLauncher.launchWithOverlayFallback(context, waIntent)

            accessService.serviceScope.launch {
                val result = accessService.sendVerifiedMessage(pkg, message)
                onVerified?.invoke(result.first, result.second)
            }
        } else if (appLower.contains("telegram")) {
            val pkg = resolveInstalledTelegramPackage(context)
            val cleanTarget = contact.trim()

            val isSavedMessages = cleanTarget.equals("Saved Messages", ignoreCase = true) ||
                    cleanTarget.contains("saved", ignoreCase = true) ||
                    cleanTarget.contains("ذخیره", ignoreCase = true)

            if (isSavedMessages) {
                AppLauncher.launchApp(context, "telegram")
                accessService.serviceScope.launch {
                    delay(800)
                    val openedSaved = accessService.openTelegramSavedMessages()
                    if (openedSaved) {
                        val result = accessService.sendVerifiedMessage(pkg, message)
                        onVerified?.invoke(result.first, result.second)
                    } else {
                        onVerified?.invoke(false, "Could not open Saved Messages in Telegram")
                    }
                }
            } else {
                val cleanUser = cleanTarget.removePrefix("https://t.me/").removePrefix("t.me/").removePrefix("@").trim()
                val tgIntent = Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse("tg://resolve?domain=$cleanUser")
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                AppLauncher.launchWithOverlayFallback(context, tgIntent)

                accessService.serviceScope.launch {
                    val result = accessService.sendVerifiedMessage(pkg, message)
                    onVerified?.invoke(result.first, result.second)
                }
            }
        } else {
            // Third-party messengers: iGap, Eitaa, Bale, Rubika, etc.
            AppLauncher.launchApp(context, app)
            accessService.serviceScope.launch {
                delay(1200)
                val result = accessService.sendVerifiedMessage(app, message)
                onVerified?.invoke(result.first, result.second)
            }
        }
    }

    fun resolveEmergencyNumber(target: String): String? {
        val clean = target.trim().lowercase(Locale.ROOT).replace("به ", "")
        val emergencyMap = mapOf(
            "آمبولانس" to "115",
            "اورژانس" to "115",
            "امبولانس" to "115",
            "ambulance" to "115",
            "emergency medical" to "115",
            "medical emergency" to "115",
            "پلیس" to "110",
            "کلانتری" to "110",
            "police" to "110",
            "cop" to "110",
            "آتش نشانی" to "125",
            "آتشنشانی" to "125",
            "اتش نشانی" to "125",
            "اتشنشانی" to "125",
            "fire department" to "125",
            "firefighter" to "125",
            "هلال احمر" to "112",
            "امداد" to "112",
            "red crescent" to "112",
            "emergency" to "112",
            "اورژانس گاز" to "194",
            "اتفاقات گاز" to "194",
            "گاز" to "194",
            "gas emergency" to "194",
            "برق" to "121",
            "اتفاقات برق" to "121",
            "electricity" to "121",
            "آب" to "122",
            "اتفاقات آب" to "122",
            "water" to "122",
            "پلیس راهور" to "120",
            "راهور" to "120",
            "راهنمایی رانندگی" to "120",
            "traffic police" to "120",
            "911" to "911",
            "۹۱۱" to "911",
            "۱۱۵" to "115",
            "۱۱۰" to "110",
            "۱۲۵" to "125",
            "۱۱۲" to "112",
            "۱۹۴" to "194",
            "۱۲۱" to "121",
            "۱۲۲" to "122",
            "۱۲۰" to "120"
        )
        for ((k, v) in emergencyMap) {
            if (clean == k || clean.contains(k)) return v
        }
        return null
    }

    fun makeCall(
        context: Context,
        target: String,
        allowLaunchUi: Boolean = false,
        speakerOn: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val isFa = JarvisVoiceService.isPersianOrArabic(target)
        val emergency = resolveEmergencyNumber(target)
        var num = emergency ?: target.trim()
        val faDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
        val arDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
        for (i in 0..9) {
            num = num.replace(faDigits[i], ('0' + i)).replace(arDigits[i], ('0' + i))
        }

        val isDigits = num.replace(" ", "").replace("-", "").replace("+", "").all { it.isDigit() }
        if (!isDigits && emergency == null) {
            num = findContactNumber(context, num) ?: ""
        }
        if (num.isBlank()) {
            if (allowLaunchUi) {
                val dialerIntent = Intent(Intent.ACTION_DIAL).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                AppLauncher.launchWithOverlayFallback(context, dialerIntent)
            }
            val notFoundMsg = if (isFa) "شماره تماس $target پیدا نشد قربان." else "I couldn't find a phone number for $target, sir."
            onResult?.invoke(false, notFoundMsg)
            return
        }

        val cleanPhone = num.replace(" ", "").replace("-", "")
        val hasCallPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (!hasCallPermission) {
            if (allowLaunchUi) {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleanPhone")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                AppLauncher.launchWithOverlayFallback(context, dialIntent)
            }
            val permMsg = if (isFa) "مجوز تماس مستقیم (CALL_PHONE) فعال نیست قربان." else "Direct calling permission (CALL_PHONE) is not granted, sir."
            onResult?.invoke(false, permMsg)
            return
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true
        val enableSpeaker = shouldEnableSpeakerForCall(speakerOn, isInteractive)
        val uri = Uri.parse("tel:$cleanPhone")

        // Prefer TelecomManager.placeCall directly (hands-free speakerphone when screen is off)
        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            if (telecom != null) {
                val extras = Bundle().apply {
                    if (enableSpeaker) {
                        putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
                    }
                }
                telecom.placeCall(uri, extras)
                Log.i(TAG, "Placed direct call via TelecomManager to $cleanPhone (speaker=$enableSpeaker)")
                onResult?.invoke(true, if (isFa) "در حال برقراری تماس با $target قربان." else "Calling $target, sir.")
                return
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "TelecomManager.placeCall SecurityException: ${se.message}")
        } catch (e: Exception) {
            Log.w(TAG, "TelecomManager.placeCall failed, falling back to ACTION_CALL: ${e.message}")
        }

        // Fallback to direct ACTION_CALL (never ACTION_DIAL)
        val callIntent = Intent(Intent.ACTION_CALL, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, callIntent)
        onResult?.invoke(true, if (isFa) "در حال برقراری تماس با $target قربان." else "Calling $target, sir.")
    }

    // -------------------------------------------------------------------------
    // 3. Alarms & Timers
    // -------------------------------------------------------------------------

    fun setAlarm(context: Context, hour: Int, minute: Int, message: String) {
        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, alarmIntent)
    }

    fun setTimer(context: Context, seconds: Int, message: String) {
        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, timerIntent)
    }

    // -------------------------------------------------------------------------
    // 4. Camera & Photography (Native Full Launch)
    // -------------------------------------------------------------------------

    fun openCamera(context: Context) {
        // ALWAYS launch native camera app fully using MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA or com.android.camera with FLAG_ACTIVITY_NEW_TASK
        val camPackages = listOf(
            "com.android.camera",
            "com.google.android.GoogleCamera",
            "org.codeaurora.snapcam",
            "com.sec.android.app.camera"
        )
        for (pkg in camPackages) {
            val res = AppLauncher.tryLaunchPackage(context, pkg, "Camera")
            if (res != null) {
                Log.i(TAG, "Launched native camera package: $pkg")
                return
            }
        }
        val cameraIntent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AppLauncher.launchWithOverlayFallback(context, cameraIntent)
        Log.i(TAG, "Launched camera via MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA")
    }

    // -------------------------------------------------------------------------
    // 5. System Hardware Controls (Torch, Brightness, Volume, Clipboard)
    // -------------------------------------------------------------------------

    fun setTorchState(context: Context, turnOn: Boolean): Boolean {
        try {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val flashCameraId = camMgr.cameraIdList.firstOrNull { id ->
                try {
                    val chars = camMgr.getCameraCharacteristics(id)
                    chars.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } catch (_: Exception) {
                    false
                }
            } ?: camMgr.cameraIdList.firstOrNull()
            if (flashCameraId != null) {
                camMgr.setTorchMode(flashCameraId, turnOn)
                isTorchOn = turnOn
                Log.i(TAG, "Torch state set to: $turnOn (camera: $flashCameraId)")
                return true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed setting torch state: ${e.message}")
        }
        return false
    }

    fun setBrightness(context: Context, level: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.System.canWrite(context)) {
                val clamped = level.coerceIn(0, 255)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, clamped)
                Log.i(TAG, "Screen brightness set to $clamped")
            } else {
                val intent = Intent(Settings.ACTION_DISPLAY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                AppLauncher.launchWithOverlayFallback(context, intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "setBrightness error: ${e.message}")
        }
    }

    fun setVolume(context: Context, action: String, level: Int = -1) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (action) {
            "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            "set" -> {
                val clamped = level.coerceIn(0, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, AudioManager.FLAG_SHOW_UI)
            }
        }
    }

    fun setClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Jarvis", text)
        cm.setPrimaryClip(clip)
    }

    fun getClipboard(context: Context): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (clip != null && clip.itemCount > 0) {
            return clip.getItemAt(0).text?.toString() ?: ""
        }
        return ""
    }

    fun openConnectivityPanel(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val intent = Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } else {
                val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "openConnectivityPanel failed: ${e.message}")
        }
    }

    // -------------------------------------------------------------------------
    // 5. Unified Client Action Dispatcher (Delegated to ActionDispatcher)
    // -------------------------------------------------------------------------

    fun executeClientAction(
        context: Context,
        act: JSONObject,
        onScreenRead: ((String) -> Unit)? = null
    ) {
        ActionDispatcher.dispatchAction(context, act) { feedback ->
            onScreenRead?.invoke(feedback)
        }
    }
}
