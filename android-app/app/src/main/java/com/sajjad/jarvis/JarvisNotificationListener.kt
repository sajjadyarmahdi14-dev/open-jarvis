package com.sajjad.jarvis

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Part A: Notification Intelligence & Zero-App-Open Direct RemoteInput Reply
 *
 * Caches active notifications, extracts RemoteInput reply actions, provides notification summaries,
 * and executes instant background replies without opening the messenger UI.
 */
class JarvisNotificationListener : NotificationListenerService() {

    data class CachedNotification(
        val key: String,
        val packageName: String,
        val appLabel: String,
        val senderTitle: String,
        val messageText: String,
        val timestamp: Long,
        val action: Notification.Action?,
        val remoteInput: RemoteInput?,
        val replyPendingIntent: PendingIntent?,
        val contentIntent: PendingIntent? = null
    )

    companion object {
        private const val TAG = "JarvisNotification"

        @Volatile
        var instance: JarvisNotificationListener? = null
            private set

        private val cache = ConcurrentHashMap<String, CachedNotification>()

        fun isConnected(): Boolean = instance != null

        fun getCachedNotifications(): List<CachedNotification> {
            return cache.values.sortedByDescending { it.timestamp }
        }

        fun dismissLatestNotification(): Boolean {
            val top = getCachedNotifications().firstOrNull() ?: return false
            return try {
                instance?.cancelNotification(top.key)
                cache.remove(top.key)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel notification: ${e.message}")
                false
            }
        }

        fun dismissAllNotifications(): Boolean {
            return try {
                instance?.cancelAllNotifications()
                cache.clear()
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel all notifications: ${e.message}")
                false
            }
        }

        fun openLatestNotification(context: Context): Boolean {
            val top = getCachedNotifications().firstOrNull() ?: return false
            return try {
                top.contentIntent?.send()
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open notification contentIntent: ${e.message}")
                false
            }
        }

        fun getUnreadNotificationsJson(): JSONArray {
            val array = JSONArray()
            for (item in getCachedNotifications()) {
                val obj = JSONObject().apply {
                    put("key", item.key)
                    put("package", item.packageName)
                    put("app", item.appLabel)
                    put("sender", item.senderTitle)
                    put("text", SafetyGate.redactSensitiveData(item.messageText))
                    put("time", item.timestamp)
                    put("has_reply", item.remoteInput != null)
                }
                array.put(obj)
            }
            return array
        }

        /**
         * Pure helper: resolves app aliases (WhatsApp, Telegram, Instagram, SMS, etc.)
         * for clean headless RemoteInput matching against package names and app labels.
         */
        fun matchesAppFilter(packageName: String, appLabel: String, appFilter: String): Boolean {
            val cleanFilter = appFilter.trim().lowercase(Locale.ROOT)
            if (cleanFilter.isBlank()) return true
            val pkg = packageName.lowercase(Locale.ROOT)
            val label = appLabel.lowercase(Locale.ROOT)
            if (pkg.contains(cleanFilter) || label.contains(cleanFilter)) return true
            return when (cleanFilter) {
                "whatsapp", "واتساپ" -> pkg.contains("whatsapp")
                "telegram", "تلگرام" -> pkg.contains("telegram") || pkg.contains("nekox") || pkg.contains("challegram")
                "instagram", "اینستاگرام", "اینستا" -> pkg.contains("instagram")
                "sms", "messages", "پیامک", "پیام" -> pkg.contains("messaging") || pkg.contains("mms") || pkg.contains("sms")
                "gmail", "email", "mail", "ایمیل", "جیمیل" -> pkg.contains("gm") || pkg.contains("mail")
                "discord", "دیسکورد" -> pkg.contains("discord")
                "signal", "سیگنال" -> pkg.contains("securesms") || pkg.contains("signal")
                "bale", "بله" -> pkg.contains("bale")
                "eitaa", "ایتا" -> pkg.contains("eitaa")
                "rubika", "روبیکا" -> pkg.contains("rubika")
                else -> false
            }
        }

        /**
         * Pure helper: selects the best matching replyable notification.
         * Never falls back to a random unrelated sender when a specific target or appFilter was requested.
         */
        fun findReplyCandidate(
            notifications: List<CachedNotification>,
            targetQuery: String,
            appFilter: String = ""
        ): CachedNotification? {
            val query = targetQuery.trim().lowercase(Locale.ROOT)
            val cleanApp = appFilter.trim().lowercase(Locale.ROOT)
            val replyable = notifications.filter { it.remoteInput != null && it.replyPendingIntent != null }
            if (replyable.isEmpty()) return null

            val appFiltered = if (cleanApp.isNotBlank()) {
                replyable.filter { matchesAppFilter(it.packageName, it.appLabel, cleanApp) }
            } else {
                replyable
            }
            if (appFiltered.isEmpty()) return null

            if (query.isBlank()) {
                return appFiltered.firstOrNull()
            }

            // 1. Exact sender match
            appFiltered.firstOrNull { it.senderTitle.lowercase(Locale.ROOT) == query }?.let { return it }
            // 2. Partial sender or app match
            return appFiltered.firstOrNull { n ->
                n.senderTitle.lowercase(Locale.ROOT).contains(query) ||
                    n.appLabel.lowercase(Locale.ROOT).contains(query) ||
                    matchesAppFilter(n.packageName, n.appLabel, query)
            }
        }

        /**
         * Part A3: Zero-App-Open Direct Reply using RemoteInput
         */
        fun replyToNotification(
            context: Context,
            targetQuery: String,
            messageText: String,
            appFilter: String = ""
        ): Pair<Boolean, String?> {
            val cleanMsg = UtteranceStitcher.sanitizeLiteralText(messageText)
            if (cleanMsg.isBlank()) return Pair(false, null)

            val match = findReplyCandidate(getCachedNotifications(), targetQuery, appFilter)
            if (match == null || match.remoteInput == null || match.replyPendingIntent == null) {
                Log.w(TAG, "No matching RemoteInput action found for target='$targetQuery' app='$appFilter'")
                return Pair(false, null)
            }

            return try {
                val intent = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(match.remoteInput.resultKey, cleanMsg)
                RemoteInput.addResultsToIntent(arrayOf(match.remoteInput), intent, bundle)
                match.replyPendingIntent.send(context, 0, intent)
                Log.i(TAG, "Direct RemoteInput reply successfully fired for sender: ${match.senderTitle} (${match.appLabel})")
                Pair(true, match.senderTitle)
            } catch (e: Exception) {
                Log.e(TAG, "Failed sending RemoteInput reply: ${e.message}", e)
                Pair(false, match.senderTitle)
            }
        }

        /**
         * Pure-JVM helper formatting recent email notifications with mandatory PII redaction.
         */
        fun formatEmailsSummary(
            notifications: List<CachedNotification>,
            isFa: Boolean,
            maxItems: Int = 5
        ): String {
            val emails = notifications
                .filter { matchesAppFilter(it.packageName, it.appLabel, "gmail") }
                .take(maxItems)
            if (emails.isEmpty()) {
                return if (isFa) {
                    "الان ایمیل جدیدی در اعلان‌ها ندارید قربان."
                } else {
                    "No recent email notifications found, sir."
                }
            }
            val lines = emails.map { item ->
                val sender = SafetyGate.redactSensitiveData(item.senderTitle).take(32)
                val body = SafetyGate.redactSensitiveData(item.messageText).replace("\n", " ").take(80)
                if (body.isNotBlank()) "$sender: $body" else sender
            }
            val header = if (isFa) "${emails.size} ایمیل اخیر در اعلان‌ها:" else "${emails.size} recent email notification(s):"
            return "$header ${lines.joinToString(" | ")}"
        }

        fun getRecentEmailsSummary(isFa: Boolean, maxItems: Int = 5): String {
            return formatEmailsSummary(getCachedNotifications(), isFa, maxItems)
        }

        fun getRecentNotificationsSummary(isFa: Boolean, maxItems: Int = 5): String {
            val items = getCachedNotifications().take(maxItems)
            if (items.isEmpty()) {
                return if (isFa) "اعلان جدیدی وجود ندارد قربان." else "No recent notifications, sir."
            }
            val lines = items.map { item ->
                val sender = SafetyGate.redactSensitiveData(item.senderTitle).take(28)
                val body = SafetyGate.redactSensitiveData(item.messageText).replace("\n", " ").take(64)
                "${item.appLabel} - $sender: $body"
            }
            val header = if (isFa) "آخرین اعلان‌ها:" else "Recent notifications:"
            return "$header ${lines.joinToString(" | ")}"
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "JarvisNotificationListener connected.")
        refreshInitialNotifications()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
        Log.w(TAG, "JarvisNotificationListener disconnected.")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        processNotification(sbn, isNewPost = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        cache.remove(sbn.key)
    }

    private fun refreshInitialNotifications() {
        try {
            val active = activeNotifications ?: return
            for (sbn in active) {
                processNotification(sbn, isNewPost = false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error refreshing initial notifications: ${e.message}")
        }
    }

    private fun processNotification(sbn: StatusBarNotification, isNewPost: Boolean) {
        val pkg = sbn.packageName ?: return

        // Ignore Jarvis's own notifications and ongoing system status items
        if (pkg == packageName || sbn.isOngoing) {
            return
        }

        val n = sbn.notification ?: return
        val extras = n.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""

        if (title.isBlank() && text.isBlank()) {
            return
        }

        val appLabel = getAppLabel(pkg)

        // Find RemoteInput action for direct reply
        var remoteInputAction: Notification.Action? = null
        var targetRemoteInput: RemoteInput? = null
        var replyPendingIntent: PendingIntent? = null

        val actions = n.actions
        if (actions != null) {
            for (act in actions) {
                val ris = act.remoteInputs
                if (ris != null && ris.isNotEmpty()) {
                    remoteInputAction = act
                    targetRemoteInput = ris[0]
                    replyPendingIntent = act.actionIntent
                    break
                }
            }
        }

        val cachedItem = CachedNotification(
            key = sbn.key,
            packageName = pkg,
            appLabel = appLabel,
            senderTitle = if (title.isNotBlank()) title else appLabel,
            messageText = text,
            timestamp = sbn.postTime,
            action = remoteInputAction,
            remoteInput = targetRemoteInput,
            replyPendingIntent = replyPendingIntent,
            contentIntent = n.contentIntent
        )

        cache[sbn.key] = cachedItem

        // Part B: If this is a newly arrived messaging notification, evaluate proactive headphone announcement
        if (isNewPost && text.isNotBlank()) {
            ProactiveMonitor.handleIncomingNotification(applicationContext, cachedItem)
        }
    }

    private fun getAppLabel(packageName: String): String {
        return try {
            val pm = packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            packageName.substringAfterLast('.')
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
