package com.sajjad.jarvis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Non-secret diagnostic snapshot inspired by freefall's readiness checks.
 *
 * Inspects required Android permissions and special services and returns
 * crisp bilingual (EN/FA) spoken guidance naming exact missing items.
 */
object ReadinessChecker {

    data class ReadinessItem(
        val key: String,
        val ready: Boolean,
        val labelEn: String,
        val labelFa: String,
        val requiredForCore: Boolean = true
    )

    data class ReadinessReport(
        val items: List<ReadinessItem>,
        val missingCore: List<ReadinessItem>,
        val missingOptional: List<ReadinessItem>,
        val allReady: Boolean,
        val spokenSummaryEn: String,
        val spokenSummaryFa: String
    )

    private val CHECK_PATTERNS = listOf(
        Regex("""\b(?:check readiness|readiness check|system readiness|what permissions are missing|missing permissions|permissions status|diagnostic check|health check)\b"""),
        Regex("""(?:وضعیت دسترسی|دسترسی‌ها|بررسی آمادگی|چک آمادگی|چه دسترسی|مجوزها|مجوزهای)""")
    )

    fun isReadinessQuery(rawText: String): Boolean {
        val norm = ScreenControlEngine.normalizeText(rawText)
        return CHECK_PATTERNS.any { it.containsMatchIn(norm) }
    }

    fun check(context: Context): ReadinessReport {
        val hasAccessibility = JarvisAccessibilityService.isServiceRunning()
        val hasNotifListener = JarvisNotificationListener.isConnected()
        val hasSendSms = isPermissionGranted(context, Manifest.permission.SEND_SMS)
        val hasCallPhone = isPermissionGranted(context, Manifest.permission.CALL_PHONE)
        val hasReadContacts = isPermissionGranted(context, Manifest.permission.READ_CONTACTS)
        val hasRecordAudio = isPermissionGranted(context, Manifest.permission.RECORD_AUDIO)
        val hasPostNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            isPermissionGranted(context, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
        val hasOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
        val hasBatteryExempt = PocketAudioHelper.isIgnoringBatteryOptimizations(context)
        val hasBluetoothConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isPermissionGranted(context, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            true
        }

        val items = listOf(
            ReadinessItem("accessibility", hasAccessibility, "Accessibility Service", "سرویس دسترسی‌پذیری", requiredForCore = true),
            ReadinessItem("notificationListener", hasNotifListener, "Notification Listener", "دسترسی اعلان‌ها", requiredForCore = true),
            ReadinessItem("sendSms", hasSendSms, "Send SMS", "ارسال پیامک", requiredForCore = true),
            ReadinessItem("callPhone", hasCallPhone, "Phone Calls", "برقراری تماس", requiredForCore = true),
            ReadinessItem("readContacts", hasReadContacts, "Read Contacts", "خواندن مخاطبین", requiredForCore = true),
            ReadinessItem("recordAudio", hasRecordAudio, "Microphone", "میکروفون", requiredForCore = true),
            ReadinessItem("postNotifications", hasPostNotifications, "Post Notifications", "نمایش اعلان", requiredForCore = false),
            ReadinessItem("overlay", hasOverlay, "Display Over Other Apps", "نمایش روی سایر برنامه‌ها", requiredForCore = false),
            ReadinessItem("batteryOptimizationExempt", hasBatteryExempt, "Battery Optimization Exemption (Pocket/Doze Mode)", "معافیت بهینه‌سازی باتری (حالت جیب و خاموش بودن صفحه)", requiredForCore = false),
            ReadinessItem("bluetoothConnect", hasBluetoothConnect, "Bluetooth Headset Access", "دسترسی هدست بلوتوث", requiredForCore = false)
        )

        return buildReport(items)
    }

    /**
     * Pure report builder exposed for JVM unit testing without Android framework mocks.
     */
    fun buildReport(items: List<ReadinessItem>): ReadinessReport {
        val missingCore = items.filter { !it.ready && it.requiredForCore }
        val missingOptional = items.filter { !it.ready && !it.requiredForCore }
        val allMissing = missingCore + missingOptional
        val allReady = allMissing.isEmpty()

        val enSummary = if (allReady) {
            "All systems ready, sir. All permissions and accessibility services are active."
        } else {
            val names = allMissing.joinToString(", ") { it.labelEn }
            "Missing ${allMissing.size} item(s): $names."
        }

        val faSummary = if (allReady) {
            "همه سیستم‌ها آماده‌اند قربان. تمام دسترسی‌ها و سرویس‌های مورد نیاز فعال هستند."
        } else {
            val names = allMissing.joinToString("، ") { it.labelFa }
            "${allMissing.size} مورد فعال نیست: $names."
        }

        return ReadinessReport(
            items = items,
            missingCore = missingCore,
            missingOptional = missingOptional,
            allReady = allReady,
            spokenSummaryEn = enSummary,
            spokenSummaryFa = faSummary
        )
    }

    fun formatSpoken(report: ReadinessReport, isFa: Boolean): String {
        return if (isFa) report.spokenSummaryFa else report.spokenSummaryEn
    }

    private fun isPermissionGranted(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
