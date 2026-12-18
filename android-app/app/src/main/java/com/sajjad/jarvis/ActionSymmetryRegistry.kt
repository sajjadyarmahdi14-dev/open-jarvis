package com.sajjad.jarvis

import java.util.Locale

/**
 * Complete EN + FA Action <-> Inverse Symmetry Registry.
 *
 * Ensures every reversible device, media, screen, or app action has a canonical
 * inverse action and natural-language aliases for closing, reversing, and undoing.
 */
object ActionSymmetryRegistry {

    data class InverseSpec(
        val forwardAction: String,
        val inverseAction: String,
        val descriptionEn: String,
        val descriptionFa: String,
        val usesSettingsPanelOnRestrictedAndroid: Boolean = false
    )

    private val SYMMETRY_MAP: Map<String, InverseSpec> = mapOf(
        "open_app" to InverseSpec("open_app", "close_app", "Close/minimize app", "بستن یا کمینه کردن برنامه"),
        "android_launch_app" to InverseSpec("android_launch_app", "close_app", "Close/minimize app", "بستن یا کمینه کردن برنامه"),
        "launch_app" to InverseSpec("launch_app", "close_app", "Close/minimize app", "بستن یا کمینه کردن برنامه"),
        "start_app" to InverseSpec("start_app", "close_app", "Close/minimize app", "بستن یا کمینه کردن برنامه"),
        "go_back" to InverseSpec("go_back", "reopen_last_app", "Reopen previous app/screen", "بازگشت به برنامه قبلی"),
        "back" to InverseSpec("back", "reopen_last_app", "Reopen previous app/screen", "بازگشت به برنامه قبلی"),
        "scroll_down" to InverseSpec("scroll_down", "scroll_up", "Scroll up", "اسکرول به بالا"),
        "scroll_up" to InverseSpec("scroll_up", "scroll_down", "Scroll down", "اسکرول به پایین"),
        "swipe_left" to InverseSpec("swipe_left", "swipe_right", "Swipe right", "سوایپ به راست"),
        "swipe_right" to InverseSpec("swipe_right", "swipe_left", "Swipe left", "سوایپ به چپ"),
        "swipe_up" to InverseSpec("swipe_up", "swipe_down", "Swipe down", "سوایپ به پایین"),
        "swipe_down" to InverseSpec("swipe_down", "swipe_up", "Swipe up", "سوایپ به بالا"),
        "next_track" to InverseSpec("next_track", "previous_track", "Previous track", "آهنگ قبلی"),
        "previous_track" to InverseSpec("previous_track", "next_track", "Next track", "آهنگ بعدی"),
        "play_music" to InverseSpec("play_music", "pause_music", "Pause playback", "توقف پخش"),
        "media_play" to InverseSpec("media_play", "pause_music", "Pause playback", "توقف پخش"),
        "play_song" to InverseSpec("play_song", "pause_music", "Pause playback", "توقف پخش"),
        "pause_music" to InverseSpec("pause_music", "play_music", "Resume playback", "ادامه پخش"),
        "mute" to InverseSpec("mute", "unmute", "Unmute audio", "وصل کردن صدا"),
        "unmute" to InverseSpec("unmute", "mute", "Mute audio", "قطع کردن صدا"),
        "volume_up" to InverseSpec("volume_up", "volume_restore", "Restore previous volume", "بازگردانی سطح صدا"),
        "volume_down" to InverseSpec("volume_down", "volume_restore", "Restore previous volume", "بازگردانی سطح صدا"),
        "torch_on" to InverseSpec("torch_on", "torch_off", "Turn flashlight off", "خاموش کردن چراغ قوه"),
        "torch_off" to InverseSpec("torch_off", "torch_on", "Turn flashlight on", "روشن کردن چراغ قوه"),
        "dnd_on" to InverseSpec("dnd_on", "dnd_off", "Disable Do Not Disturb", "غیرفعال کردن حالت مزاحم نشوید"),
        "dnd_off" to InverseSpec("dnd_off", "dnd_on", "Enable Do Not Disturb", "فعال کردن حالت مزاحم نشوید"),
        "wifi_on" to InverseSpec("wifi_on", "wifi_off", "Open Wi-Fi panel to disable", "باز کردن پنل وای‌فای برای خاموش کردن", true),
        "wifi_off" to InverseSpec("wifi_off", "wifi_on", "Open Wi-Fi panel to enable", "باز کردن پنل وای‌فای برای روشن کردن", true),
        "bluetooth_on" to InverseSpec("bluetooth_on", "bluetooth_off", "Open Bluetooth settings to disable", "باز کردن تنظیمات بلوتوث برای خاموش کردن", true),
        "bluetooth_off" to InverseSpec("bluetooth_off", "bluetooth_on", "Open Bluetooth settings to enable", "باز کردن تنظیمات بلوتوث برای روشن کردن", true),
        "rotation_on" to InverseSpec("rotation_on", "rotation_off", "Disable auto-rotate", "خاموش کردن چرخش خودکار"),
        "rotation_off" to InverseSpec("rotation_off", "rotation_on", "Enable auto-rotate", "روشن کردن چرخش خودکار"),
        "battery_saver_on" to InverseSpec("battery_saver_on", "battery_saver_off", "Open battery saver settings", "باز کردن تنظیمات ذخیره باتری", true),
        "battery_saver_off" to InverseSpec("battery_saver_off", "battery_saver_on", "Open battery saver settings", "باز کردن تنظیمات ذخیره باتری", true),
        "alarm_set" to InverseSpec("alarm_set", "alarm_cancel_last", "Cancel last alarm", "لغو آخرین آلارم"),
        "timer_set" to InverseSpec("timer_set", "timer_cancel_last", "Cancel last timer", "لغو آخرین تایمر")
    )

    private val UNDO_EXACT_OR_SUBSTR = setOf(
        "undo", "undo that", "undo last", "revert", "revert that", "take that back",
        "برگردون", "برگردان", "پشیمون شدم", "پشیمان شدم", "لغو کن", "آن‌دو", "اندو", "برگرد به قبل"
    )

    private val CLOSE_CURRENT_PATTERNS = listOf(
        Regex("""^(?:close it|close this|close app|close this app|dismiss it|dismiss app|minimize it|minimize this app|exit app)$"""),
        Regex("""^(?:ببندش|اینو ببند|این را ببند|برنامه رو ببند|برنامه را ببند|خارج شو ازش|ببند)$""")
    )

    private val CLOSE_NAMED_EN = Regex("""^(?:close|exit|dismiss|minimize|quit)\s+(.+)$""")
    private val CLOSE_NAMED_FA_PREFIX = Regex("""^(?:ببند|خارج شو از|مینیمایز کن)\s+(.+)$""")
    private val CLOSE_NAMED_FA_SUFFIX = Regex("""^(.+?)\s+(?:رو|را)?\s*(?:ببند|ببندش|خارج شو|مینیمایز کن|بسته کن)$""")

    fun getInverse(actionType: String): InverseSpec? {
        return SYMMETRY_MAP[actionType.trim().lowercase(Locale.ROOT)]
    }

    fun getInverseActionType(actionType: String): String? {
        return getInverse(actionType)?.inverseAction
    }

    fun isReversible(actionType: String): Boolean {
        return SYMMETRY_MAP.containsKey(actionType.trim().lowercase(Locale.ROOT))
    }

    fun allPairs(): Map<String, InverseSpec> = SYMMETRY_MAP

    fun isUndoCommand(rawText: String): Boolean {
        val norm = ScreenControlEngine.normalizeText(rawText)
        return norm in UNDO_EXACT_OR_SUBSTR
    }

    /**
     * Parses close-app commands in EN/FA.
     * Returns:
     * - `""` (empty non-null string) if closing the currently open app ("close it", "ببندش")
     * - app label if closing a named app ("close telegram", "تلگرام رو ببند")
     * - `null` if not a close command
     */
    fun parseCloseAppTarget(rawText: String): String? {
        val norm = ScreenControlEngine.normalizeText(rawText)
        if (norm.isBlank()) return null

        if (CLOSE_CURRENT_PATTERNS.any { it.containsMatchIn(norm) }) {
            return ""
        }

        val enMatch = CLOSE_NAMED_EN.find(norm)
        if (enMatch != null) {
            val target = enMatch.groupValues[1].trim()
            if (target in setOf("it", "this", "app", "this app", "current app", "that")) return ""
            return target
        }

        val faPrefix = CLOSE_NAMED_FA_PREFIX.find(norm)
        if (faPrefix != null) {
            val target = faPrefix.groupValues[1].trim()
            if (target in setOf("اینو", "این", "برنامه", "برنامه را", "برنامه رو")) return ""
            return target
        }

        val faSuffix = CLOSE_NAMED_FA_SUFFIX.find(norm)
        if (faSuffix != null) {
            val target = faSuffix.groupValues[1].trim()
            if (target in setOf("اینو", "این", "برنامه")) return ""
            if (target.isNotBlank()) return target
        }

        return null
    }
}
