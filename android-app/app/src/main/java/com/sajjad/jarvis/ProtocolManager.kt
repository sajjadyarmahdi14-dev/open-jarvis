package com.sajjad.jarvis

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Iron Man Protocol Modes Manager (v5.1.0).
 *
 * One-command EN/FA routines:
 * - Focus Protocol ("focus protocol" / "پروتکل تمرکز")
 * - Stealth Protocol ("stealth protocol" / "پروتکل مخفی" / "پروتکل خواب")
 * - Morning / System Briefing ("morning briefing" / "گزارش صبح" / "system report")
 */
object ProtocolManager {

    enum class ProtocolKind {
        FOCUS,
        STEALTH,
        MORNING_BRIEFING
    }

    private val FOCUS_RE = Regex(
        """(?i)\b(?:focus\s+protocol|deep\s+work\s+mode|coding\s+protocol)\b|(?:پروتکل\s+تمرکز|حالت\s+تمرکز)"""
    )
    private val STEALTH_RE = Regex(
        """(?i)\b(?:stealth\s+protocol|sleep\s+protocol|night\s+protocol|silent\s+protocol)\b|(?:پروتکل\s+مخفی|پروتکل\s+خواب|حالت\s+مخفی)"""
    )
    private val BRIEFING_RE = Regex(
        """(?i)\b(?:morning\s+briefing|system\s+report|status\s+report|daily\s+briefing|jarvis\s+status)\b|(?:گزارش\s+صبح|گزارش\s+سیستم|وضعیت\s+سیستم|بریفینگ\s+صبح)"""
    )

    /** Pure-JVM EN/FA protocol command detector. */
    fun parseProtocolCommand(raw: String): ProtocolKind? {
        val norm = raw
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
        if (norm.isBlank()) return null
        return when {
            FOCUS_RE.containsMatchIn(norm) -> ProtocolKind.FOCUS
            STEALTH_RE.containsMatchIn(norm) -> ProtocolKind.STEALTH
            BRIEFING_RE.containsMatchIn(norm) -> ProtocolKind.MORNING_BRIEFING
            else -> null
        }
    }

    /** Pure-JVM briefing formatter for crisp spoken reports and unit testing. */
    fun formatSystemBriefing(
        timeText: String,
        batteryPct: Int,
        ramUsedPct: Int,
        emailSummary: String,
        isFa: Boolean
    ): String {
        val safeBattery = batteryPct.coerceIn(0, 100)
        val safeRam = ramUsedPct.coerceIn(0, 100)
        val cleanEmail = SafetyGate.redactSensitiveData(emailSummary.trim()).take(160)
        return if (isFa) {
            "گزارش سیستم قربان: ساعت $timeText، باتری $safeBattery درصد، مصرف رم $safeRam درصد. $cleanEmail"
        } else {
            "System briefing, sir: It is $timeText. Battery at $safeBattery percent, memory usage at $safeRam percent. $cleanEmail"
        }
    }

    fun execute(context: Context, kind: ProtocolKind, isFa: Boolean): String {
        return when (kind) {
            ProtocolKind.FOCUS -> runFocusProtocol(context, isFa)
            ProtocolKind.STEALTH -> runStealthProtocol(context, isFa)
            ProtocolKind.MORNING_BRIEFING -> runMorningBriefing(context, isFa)
        }
    }

    private fun runFocusProtocol(context: Context, isFa: Boolean): String {
        val dndNote = trySetDnd(context, enable = true, isFa = isFa)
        trySetBrightness(context, level = 70)
        // Optionally open Termux if installed for quick coding focus
        val termux = context.packageManager.getLaunchIntentForPackage("com.termux")
        if (termux != null) {
            try {
                termux.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(termux)
            } catch (_: Throwable) {}
        }
        JarvisSfxEngine.playActionDoneChime()
        DynamicIslandOverlay.show(
            context,
            DynamicIslandOverlay.IslandState.DONE,
            if (isFa) "پروتکل تمرکز فعال شد" else "Focus Protocol active",
            isFa
        )
        return if (isFa) {
            "پروتکل تمرکز فعال شد قربان. روشنایی صفحه کاهش یافت.$dndNote"
        } else {
            "Focus Protocol engaged, sir. Screen dimmed for concentration.$dndNote"
        }
    }

    private fun runStealthProtocol(context: Context, isFa: Boolean): String {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            am?.setStreamVolume(AudioManager.STREAM_RING, 0, 0)
        } catch (_: Throwable) {}
        trySetBrightness(context, level = 20)
        tryTurnTorchOff(context)
        JarvisSfxEngine.isMuted = true
        DynamicIslandOverlay.show(
            context,
            DynamicIslandOverlay.IslandState.DONE,
            if (isFa) "پروتکل مخفی فعال شد" else "Stealth Protocol active",
            isFa
        )
        return if (isFa) {
            "پروتکل مخفی فعال شد قربان. صدا قطع، نور صفحه کم و چراغ‌قوه خاموش شد."
        } else {
            "Stealth Protocol engaged, sir. Audio muted, display dimmed, and torch extinguished."
        }
    }

    private fun runMorningBriefing(context: Context, isFa: Boolean): String {
        val timeFmt = SimpleDateFormat("HH:mm", Locale.ENGLISH)
        val nowStr = timeFmt.format(Date())
        val battery = readBatteryPercent(context)
        val ramPct = readRamUsedPercent(context)
        val emailSummary = JarvisNotificationListener.getRecentEmailsSummary(isFa, maxItems = 3)
        JarvisSfxEngine.playActionDoneChime()
        return formatSystemBriefing(nowStr, battery, ramPct, emailSummary, isFa)
    }

    private fun trySetDnd(context: Context, enable: Boolean, isFa: Boolean): String {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(
                    if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_ALL
                )
                if (isFa) " حالت مزاحم نشوید روشن شد." else " Do Not Disturb enabled."
            } else {
                if (isFa) " برای فعال کردن Do Not Disturb مجوز آن را در تنظیمات بدهید."
                else " Grant Do Not Disturb access if you'd like notifications silenced automatically."
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun trySetBrightness(context: Context, level: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(context)) {
                return
            }
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                level.coerceIn(10, 255)
            )
        } catch (_: Throwable) {}
    }

    private fun tryTurnTorchOff(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
                val id = cm.cameraIdList.firstOrNull() ?: return
                cm.setTorchMode(id, false)
            }
        } catch (_: Throwable) {}
    }

    fun readBatteryPercent(context: Context): Int {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (pct in 0..100) return pct
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 100
        } catch (_: Throwable) {
            100
        }
    }

    fun readRamUsedPercent(context: Context): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                ?: return 0
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            if (info.totalMem <= 0L) 0
            else (((info.totalMem - info.availMem) * 100.0) / info.totalMem).toInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            0
        }
    }
}
