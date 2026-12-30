package com.sajjad.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.sajjad.jarvis.security.SecurityProtocolEngine
import com.sajjad.jarvis.security.SilentCameraCapturer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class JarvisAccessibilityService : AccessibilityService() {

    val serviceScope = CoroutineScope(Dispatchers.Main)
    private var isReceiverRegistered = false

    private val uiActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            try {
                val actionPayload = intent.getStringExtra("action_payload")
                    ?: intent.getStringExtra("action_json")
                if (!actionPayload.isNullOrBlank()) {
                    executeUiAction(JSONObject(actionPayload))
                } else {
                    val act = intent.getStringExtra("action") ?: return
                    val json = JSONObject().apply {
                        put("action", act)
                        intent.getStringExtra("target")?.let { put("target", it) }
                        intent.getStringExtra("text")?.let { put("text", it) }
                        intent.getStringExtra("direction")?.let { put("direction", it) }
                        intent.getStringExtra("scale")?.let { put("scale", it) }
                    }
                    executeUiAction(json)
                }
            } catch (e: Exception) {
                Log.e(TAG, "uiActionReceiver error: ${e.message}", e)
            }
        }
    }

    companion object {
        private const val TAG = "JarvisAccessibility"
        const val TAP_GESTURE_DURATION_MS = 90L
        const val TAP_GESTURE_START_DELAY_MS = 10L
        const val TAP_RESULT_WAIT_MS = 350L

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        /**
         * Pure-JVM helper identifying editable/search inputs including Chrome's fake-search-box
         * TextView ("Search Google or type URL") that is not marked isEditable before tapping.
         */
        fun isSearchBoxHint(text: String, contentDesc: String, viewId: String = ""): Boolean {
            val combined = "$text $contentDesc $viewId".lowercase()
            return combined.contains("search google or type url") ||
                combined.contains("search or type") ||
                combined.contains("type url") ||
                combined.contains("type web address") ||
                combined.contains("search_box_text") ||
                combined.contains("url_bar") ||
                combined.contains("search_src_text") ||
                combined.contains("search") ||
                combined.contains("جستجو") ||
                combined.contains("آدرس")
        }

        const val CONTENT_EVENT_DEBOUNCE_MS = 250L

        /**
         * Pure-JVM event throttle (v9.3.0): always allow window state changes immediately;
         * debounce rapid TYPE_WINDOW_CONTENT_CHANGED bursts to prevent main-thread ANRs.
         */
        fun shouldProcessAccessibilityEvent(
            isWindowStateChanged: Boolean,
            nowMs: Long,
            lastContentEventMs: Long,
            minIntervalMs: Long = CONTENT_EVENT_DEBOUNCE_MS
        ): Boolean {
            if (isWindowStateChanged) return true
            return lastContentEventMs <= 0L || (nowMs - lastContentEventMs) >= minIntervalMs
        }

        fun isServiceRunning(): Boolean = instance != null
    }

    @Volatile private var lastContentEventProcessedMs: Long = 0L

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
            instance = this
            Log.i(TAG, "JarvisAccessibilityService connected and ready for deep automation.")
            JarvisDiagnostics.log("A11Y", "onServiceConnected OK")
        } catch (t: Throwable) {
            Log.e(TAG, "onServiceConnected error: ${t.message}", t)
            JarvisDiagnostics.log("A11Y", "onServiceConnected error: ${t.javaClass.simpleName}")
        }
        try {
            val filter = IntentFilter("com.sajjad.jarvis.EXECUTE_UI_ACTION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(uiActionReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(uiActionReceiver, filter)
            }
            isReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering uiActionReceiver: ${e.message}")
        }
    }

    private var lastLockdownActionTime = 0L
    private val volumeStateMachine = VolumeTriggerStateMachine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingLongPressRunnable: Runnable? = null

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return super.onKeyEvent(event)

        // Never intercept hardware keys during active Iron Man security lockdown
        if (SecurityProtocolEngine.isLockdownActive) {
            return super.onKeyEvent(event)
        }

        val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        volumeStateMachine.doubleTapEnabled = prefs.getBoolean(
            VolumeTriggerStateMachine.PREF_STEALTH_DOUBLE_TAP,
            true
        )
        volumeStateMachine.longPressAction = VolumeTriggerStateMachine.LongPressAction.fromPref(
            prefs.getString(VolumeTriggerStateMachine.PREF_STEALTH_LONG_PRESS, "off")
        )

        val mappedAction = when (event.action) {
            KeyEvent.ACTION_DOWN -> VolumeTriggerStateMachine.ACTION_DOWN
            KeyEvent.ACTION_UP -> VolumeTriggerStateMachine.ACTION_UP
            else -> return super.onKeyEvent(event)
        }
        val mappedKey = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeTriggerStateMachine.KEYCODE_VOLUME_DOWN
            KeyEvent.KEYCODE_VOLUME_UP -> VolumeTriggerStateMachine.KEYCODE_VOLUME_UP
            else -> event.keyCode
        }

        if (mappedAction == VolumeTriggerStateMachine.ACTION_UP) {
            pendingLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingLongPressRunnable = null
        }

        val actionResult = volumeStateMachine.onKeyEvent(
            keyCode = mappedKey,
            action = mappedAction,
            repeatCount = event.repeatCount,
            eventTimeMs = SystemClock.elapsedRealtime()
        )

        // Schedule 750ms hold timer on fresh Volume Down press for screen-off reliability
        if (mappedKey == VolumeTriggerStateMachine.KEYCODE_VOLUME_DOWN &&
            mappedAction == VolumeTriggerStateMachine.ACTION_DOWN &&
            event.repeatCount == 0 &&
            actionResult == VolumeTriggerStateMachine.VolumeAction.PASS_THROUGH &&
            volumeStateMachine.longPressAction != VolumeTriggerStateMachine.LongPressAction.OFF
        ) {
            val capturedDownTs = volumeStateMachine.lastDownMs
            pendingLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                val holdAction = volumeStateMachine.onLongPressTimeout(capturedDownTs)
                if (holdAction != VolumeTriggerStateMachine.VolumeAction.PASS_THROUGH) {
                    executeStealthVolumeAction(holdAction)
                }
            }
            pendingLongPressRunnable = runnable
            mainHandler.postDelayed(runnable, VolumeTriggerStateMachine.LONG_PRESS_HOLD_MS)
        }

        return when (actionResult) {
            VolumeTriggerStateMachine.VolumeAction.PASS_THROUGH -> super.onKeyEvent(event)
            VolumeTriggerStateMachine.VolumeAction.CONSUME_ONLY -> {
                pendingLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingLongPressRunnable = null
                true
            }
            else -> {
                pendingLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingLongPressRunnable = null
                executeStealthVolumeAction(actionResult)
                true
            }
        }
    }

    private fun executeStealthVolumeAction(action: VolumeTriggerStateMachine.VolumeAction) {
        when (action) {
            VolumeTriggerStateMachine.VolumeAction.TRIGGER_STEALTH_LISTEN -> {
                Log.i(TAG, "Stealth Hardware Trigger: Double-Tap Volume Down -> Active Listening (no wake-word)")
                fireHapticPulse(35L)
                val svc = JarvisVoiceService.instance
                if (svc != null) {
                    svc.triggerStealthListen()
                } else {
                    try {
                        val intent = Intent(applicationContext, JarvisVoiceService::class.java).apply {
                            this.action = JarvisVoiceService.ACTION_STEALTH_LISTEN
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed launching stealth voice listener: ${e.message}")
                    }
                }
            }
            VolumeTriggerStateMachine.VolumeAction.TRIGGER_LONG_PRESS_SHUTTER -> {
                Log.i(TAG, "Stealth Hardware Trigger: Long-Press Volume Down -> Silent Background Camera2 Shutter")
                fireHapticPulse(45L)
                serviceScope.launch(Dispatchers.IO) {
                    val photoBytes = SilentCameraCapturer.capturePhoto(
                        applicationContext,
                        CameraCharacteristics.LENS_FACING_BACK
                    )
                    if (photoBytes != null) {
                        saveStealthPhotoToGallery(photoBytes)
                        fireHapticPulse(25L)
                    }
                }
            }
            VolumeTriggerStateMachine.VolumeAction.TRIGGER_LONG_PRESS_MEMO -> {
                Log.i(TAG, "Stealth Hardware Trigger: Long-Press Volume Down -> Quick Voice Memo Toggle")
                fireHapticPulse(45L)
                val isFa = Locale.getDefault().language == "fa"
                if (VoiceRecorderEngine.isRecording) {
                    VoiceRecorderEngine.stopRecording(applicationContext, isFa = isFa)
                } else {
                    VoiceRecorderEngine.startRecording(applicationContext, isFa = isFa)
                }
            }
            else -> {}
        }
    }

    private fun fireHapticPulse(durationMs: Long) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(durationMs)
            }
        } catch (_: Exception) {}
    }

    private fun saveStealthPhotoToGallery(jpegBytes: ByteArray) {
        try {
            val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
            val fileName = "JARVIS_STEALTH_$ts.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Jarvis")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out -> out.write(jpegBytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            Log.i(TAG, "Silent background photo saved to DCIM/Jarvis/$fileName")
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving stealth photo to gallery: ${e.message}")
        }
    }

    /**
     * Background Clipboard Privacy Fallback: extracts currently focused/selected text from active window.
     */
    fun extractClipboardFallbackText(): String? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditableNode(root)
        if (focused != null) {
            val txt = focused.text?.toString()?.trim()
            if (!txt.isNullOrBlank()) {
                val start = focused.textSelectionStart
                val end = focused.textSelectionEnd
                if (start in 0 until txt.length && end in (start + 1)..txt.length) {
                    return txt.substring(start, end).trim()
                }
                return txt
            }
        }
        return null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            val evtType = event.eventType
            val isStateChange = evtType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            val now = SystemClock.elapsedRealtime()
            if (AlwaysOnScreenContext.isAlwaysOnEyeEnabled &&
                (isStateChange || evtType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            ) {
                if (!shouldProcessAccessibilityEvent(isStateChange, now, lastContentEventProcessedMs)) {
                    return
                }
                if (!isStateChange) lastContentEventProcessedMs = now
                val pkg = event.packageName?.toString().orEmpty()
                val cls = event.className?.toString().orEmpty()
                if (pkg.isNotBlank() && pkg != packageName) {
                    if (isStateChange) {
                        lastWindowPackage = pkg
                        lastWindowId = event.windowId
                        lastWindowChangedAtMs = System.currentTimeMillis()
                    }
                    val sampleText = event.text?.joinToString(" ") { it?.toString().orEmpty() }.orEmpty()
                    AlwaysOnScreenContext.recordSnapshot(
                        packageName = pkg,
                        windowTitle = cls.substringAfterLast('.'),
                        rawTreeText = sampleText
                    )
                }
            }

            // Anti-Power-Off & Anti-QuickSettings Tamper Shield during Iron Man Lockdown
            if (SecurityProtocolEngine.isLockdownActive) {
                handleLockdownTamperShield(event)
            }
        } catch (t: Throwable) {
            JarvisDiagnostics.log("A11Y", "onAccessibilityEvent error: ${t.javaClass.simpleName}")
        }
    }

    private fun handleLockdownTamperShield(event: AccessibilityEvent) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLockdownActionTime < 350L) return

        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return
        }

        val pkg = event.packageName?.toString() ?: ""
        val cls = event.className?.toString() ?: ""

        val texts = mutableListOf<String>()
        event.text?.forEach { texts.add(it.toString()) }
        event.contentDescription?.let { texts.add(it.toString()) }
        val textBlob = texts.joinToString(" ").lowercase(Locale.ROOT)

        val isSystemUi = pkg.contains("systemui", ignoreCase = true) || pkg.contains("android", ignoreCase = true)

        val isPowerMenu = cls.contains("GlobalActions", ignoreCase = true) ||
                cls.contains("PowerDialog", ignoreCase = true) ||
                cls.contains("Shutdown", ignoreCase = true) ||
                textBlob.contains("power off") ||
                textBlob.contains("restart") ||
                textBlob.contains("reboot") ||
                textBlob.contains("خاموش") ||
                textBlob.contains("راه‌اندازی مجدد") ||
                textBlob.contains("ریستارت")

        val isQuickSettings = cls.contains("NotificationPanelView", ignoreCase = true) ||
                cls.contains("NotificationShade", ignoreCase = true) ||
                cls.contains("QSPanel", ignoreCase = true) ||
                cls.contains("QuickStatusBar", ignoreCase = true) ||
                cls.contains("QSContainer", ignoreCase = true) ||
                textBlob.contains("airplane mode") ||
                textBlob.contains("flight mode") ||
                textBlob.contains("حالت پرواز") ||
                textBlob.contains("حالت هواپیما") ||
                textBlob.contains("quick settings") ||
                textBlob.contains("تنظیمات سریع")

        if (isPowerMenu || (isSystemUi && isQuickSettings)) {
            Log.w(TAG, "Tamper Shield: Slamming shut power menu / quick settings during lockdown!")
            lastLockdownActionTime = now
            performGlobalAction(GLOBAL_ACTION_BACK)
            serviceScope.launch {
                delay(100L)
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            }
        }
    }

    /**
     * Unlocks device screen by swiping up and entering PIN via accessibility node injection or digit keypad taps.
     */
    fun unlockWithPin(pin: String): Boolean {
        val dm = resources.displayMetrics
        val startY = dm.heightPixels * 0.82f
        val endY = dm.heightPixels * 0.20f
        val centerX = dm.widthPixels * 0.50f

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 250)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
        Log.i(TAG, "unlockWithPin: dispatched swipe-up gesture")

        if (pin.isBlank()) return true

        serviceScope.launch {
            delay(500L)
            val root = rootInActiveWindow

            // 1. Try finding editable text field (Password / PIN input)
            val inputNode = findEditableNode(root)
            if (inputNode != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pin)
                }
                inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(200L)
                findNodeByPredicate(rootInActiveWindow) { n ->
                    val t = (n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")
                    t.equals("enter", ignoreCase = true) || t.equals("ok", ignoreCase = true) ||
                            t.equals("done", ignoreCase = true) || t.contains("ورود") || t.contains("تایید")
                }?.let { clickNodeOrParent(it) }
                return@launch
            }

            // 2. Fallback: Digit keypad buttons
            for (ch in pin) {
                val digitStr = ch.toString()
                val digitNode = findNodeByPredicate(rootInActiveWindow) { n ->
                    val t = n.text?.toString()?.trim() ?: ""
                    val d = n.contentDescription?.toString()?.trim() ?: ""
                    t == digitStr || d == digitStr || d.startsWith(digitStr)
                }
                if (digitNode != null) {
                    clickNodeOrParent(digitNode)
                }
                delay(120L)
            }
            delay(200L)
            findNodeByPredicate(rootInActiveWindow) { n ->
                val t = (n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")
                t.equals("enter", ignoreCase = true) || t.equals("ok", ignoreCase = true) ||
                        t.equals("done", ignoreCase = true) || t.contains("ورود") || t.contains("تایید")
            }?.let { clickNodeOrParent(it) }
        }
        return true
    }

    /**
     * Toggles Wi-Fi or Mobile Data via Connectivity Panel automation.
     */
    fun toggleQuickSettingOrConnectivity(target: String): Boolean {
        try {
            DeviceController.openConnectivityPanel(this)
            serviceScope.launch {
                delay(600L)
                val root = rootInActiveWindow
                val toggle = findNodeByPredicate(root) { node ->
                    val text = (node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "")
                    if (target == "wifi") {
                        text.contains("Wi‑Fi", ignoreCase = true) ||
                                text.contains("Wi-Fi", ignoreCase = true) ||
                                text.contains("وای فای", ignoreCase = true) ||
                                text.contains("وای‌فای", ignoreCase = true)
                    } else {
                        text.contains("Mobile data", ignoreCase = true) ||
                                text.contains("داده همراه", ignoreCase = true) ||
                                text.contains("اینترنت همراه", ignoreCase = true) ||
                                text.contains("دیتا", ignoreCase = true)
                    }
                }
                if (toggle != null) {
                    clickNodeOrParent(toggle)
                    Log.i(TAG, "toggleQuickSettingOrConnectivity: clicked toggle for $target")
                }
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "toggleQuickSettingOrConnectivity failed: ${e.message}")
            return false
        }
    }

    override fun onInterrupt() {
        try {
            Log.w(TAG, "JarvisAccessibilityService interrupted")
            JarvisDiagnostics.log("A11Y", "onInterrupt")
        } catch (_: Throwable) {}
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance == this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(uiActionReceiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
        if (instance == this) {
            instance = null
        }
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // 1. Text Input & Auto-Send
    // -------------------------------------------------------------------------

    fun typeText(text: String, autoSend: Boolean = false): Boolean {
        val cleanText = UtteranceStitcher.sanitizeLiteralText(text)
        val root = rootInActiveWindow ?: return false
        val targetNode = findEditableNode(root) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        if (targetNode == null) {
            Log.w(TAG, "No editable or focused input node found in active window.")
            return false
        }

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
        }
        val success = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        Log.i(TAG, "typeText performed: success=$success, text='$cleanText'")

        if (autoSend) {
            serviceScope.launch {
                delay(350)
                clickSendButton()
            }
        }
        return success
    }

    fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val cls = node.className?.toString() ?: ""
        if (node.isEditable || cls.contains("EditText", ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) return found
        }
        return null
    }

    fun clickSendButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        val sendKeywords = listOf("send", "ارسال", "send_button", "send_btn", "send button", "ic_send")

        val match = findNodeByPredicate(root) { n ->
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val viewId = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            sendKeywords.any { k -> desc.contains(k) || viewId.contains(k) || text == k }
        }

        if (match != null) {
            return clickNodeOrParent(match)
        }
        return false
    }

    fun openTelegramSavedMessages(): Boolean {
        val root = rootInActiveWindow ?: return false
        // 1. Look for direct "Saved Messages" / "پیام‌های ذخیره شده"
        val matchDirect = findNodeByPredicate(root) { n ->
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            text.contains("saved messages") || text.contains("پیام‌های ذخیره") ||
                    desc.contains("saved messages") || desc.contains("پیام‌های ذخیره")
        }
        if (matchDirect != null) {
            return clickNodeOrParent(matchDirect)
        }

        // 2. Open drawer / menu if available
        val menuBtn = findNodeByPredicate(root) { n ->
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            desc.contains("open navigation") || desc.contains("menu") || text.contains("منو")
        }
        if (menuBtn != null) {
            clickNodeOrParent(menuBtn)
            Thread.sleep(300)
            val rootDrawer = rootInActiveWindow
            if (rootDrawer != null) {
                val matchInDrawer = findNodeByPredicate(rootDrawer) { n ->
                    val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
                    text.contains("saved messages") || text.contains("پیام‌های ذخیره")
                }
                if (matchInDrawer != null) {
                    return clickNodeOrParent(matchInDrawer)
                }
            }
        }
        return false
    }

    suspend fun sendVerifiedMessage(targetApp: String, literalMessage: String): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val cleanText = UtteranceStitcher.sanitizeLiteralText(literalMessage)
        var targetEditNode: AccessibilityNodeInfo? = null

        // Poll for up to 3.0 seconds (15 * 200ms) for an active EditText
        for (i in 0 until 15) {
            delay(200)
            val root = rootInActiveWindow ?: continue
            targetEditNode = findEditableNode(root) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (targetEditNode != null) break
        }

        if (targetEditNode == null) {
            Log.w(TAG, "sendVerifiedMessage: No editable chat input found in $targetApp")
            return@withContext Pair(false, "Chat input box not found")
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
        }
        val textSet = targetEditNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!textSet) {
            Log.w(TAG, "sendVerifiedMessage: ACTION_SET_TEXT failed in $targetApp")
            return@withContext Pair(false, "Could not set message text in input")
        }
        delay(350)

        // Locate and click the send button
        val sendClicked = clickSendButton()
        if (!sendClicked) {
            Log.w(TAG, "sendVerifiedMessage: Send button could not be clicked in $targetApp")
            return@withContext Pair(false, "Send button not found or click failed")
        }

        // Wait 400ms and verify the EditText is cleared
        delay(400)
        val rootAfter = rootInActiveWindow
        val editAfter = if (rootAfter != null) findEditableNode(rootAfter) else null
        val currentText = editAfter?.text?.toString() ?: ""

        if (currentText.isBlank() || !currentText.contains(cleanText)) {
            Log.i(TAG, "sendVerifiedMessage: Send verified! Input box cleared.")
            return@withContext Pair(true, "Message verified sent")
        } else {
            Log.w(TAG, "sendVerifiedMessage: Input box still holds text after send click!")
            return@withContext Pair(false, "Send click did not clear the input box")
        }
    }

    suspend fun verifyAndSendEmailCompose(expectedBody: String): Boolean = withContext(Dispatchers.Main) {
        delay(600)
        val root = rootInActiveWindow ?: return@withContext false

        // Check if body is empty in compose screen, fill if needed
        val editNodes = mutableListOf<AccessibilityNodeInfo>()
        fun collectEdit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isEditable || node.className?.toString()?.contains("EditText", ignoreCase = true) == true) {
                editNodes.add(node)
            }
            for (i in 0 until node.childCount) {
                collectEdit(node.getChild(i))
            }
        }
        collectEdit(root)

        // Usually last editable node in Email compose is the message body
        if (editNodes.isNotEmpty()) {
            val bodyNode = editNodes.last()
            val currentText = bodyNode.text?.toString() ?: ""
            if (currentText.isBlank() && expectedBody.isNotBlank()) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expectedBody)
                }
                bodyNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(300)
            }
        }

        // Click Send button (top action bar in Gmail/Email)
        val sendBtn = findNodeByPredicate(root) { n ->
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val viewId = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            desc.contains("send") || desc.contains("ارسال") || viewId.contains("send_action") || viewId.contains("send") || text == "send" || text == "ارسال"
        }
        if (sendBtn != null) {
            val clicked = clickNodeOrParent(sendBtn)
            Log.i(TAG, "verifyAndSendEmailCompose: Clicked send button ($clicked)")
            return@withContext clicked
        }
        return@withContext false
    }

    // -------------------------------------------------------------------------
    // 2. Click Elements by Target Text
    // -------------------------------------------------------------------------

    fun clickElement(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val cleanTarget = targetText.trim().lowercase(Locale.ROOT)
        if (cleanTarget.isBlank()) return false

        val match = findNodeByPredicate(root) { n ->
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            text.contains(cleanTarget) || desc.contains(cleanTarget)
        }

        if (match != null) {
            val clicked = clickNodeOrParent(match)
            Log.i(TAG, "clickElement '$targetText' clicked=$clicked")
            return clicked
        }
        Log.w(TAG, "clickElement could not find element matching '$targetText'")
        return false
    }

    fun clickPlayableMediaOrPlayButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        val playKeywords = listOf(
            "play", "shuffle", "پخش", "شروع", "play_btn", "play_button", "play button",
            "btn_play", "action_play", "start", "watch", "تماشا", "پلی"
        )

        // 1. Explicit play or shuffle button
        val matchPlayBtn = findNodeByPredicate(root) { n ->
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val viewId = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            playKeywords.any { k -> text == k || desc == k || viewId.contains(k) }
        }
        if (matchPlayBtn != null) {
            val clicked = clickNodeOrParent(matchPlayBtn)
            if (clicked) {
                Log.i(TAG, "clickPlayableMediaOrPlayButton clicked explicit play/shuffle button")
                return true
            }
        }

        // 2. Playable media row / video beneath search bar
        val matchResultItem = findNodeByPredicate(root) { n ->
            if (!n.isClickable && n.parent?.isClickable != true) return@findNodeByPredicate false
            val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
            val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
            val viewId = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            val cls = n.className?.toString() ?: ""
            if (cls.contains("EditText", ignoreCase = true) || cls.contains("SearchView", ignoreCase = true)) return@findNodeByPredicate false
            if (viewId.contains("search") || viewId.contains("filter") || viewId.contains("chip") || viewId.contains("tab")) return@findNodeByPredicate false
            if (text in listOf("all", "videos", "shorts", "playlists", "music", "همه", "ویدیوها", "آهنگ‌ها")) return@findNodeByPredicate false

            viewId.contains("item") || viewId.contains("row") || viewId.contains("video") || viewId.contains("track") ||
                    viewId.contains("song") || desc.contains("video") || desc.contains("play") || (text.isNotBlank() && n.isClickable)
        }

        if (matchResultItem != null) {
            val clicked = clickNodeOrParent(matchResultItem)
            if (clicked) {
                Log.i(TAG, "clickPlayableMediaOrPlayButton clicked first playable media result item")
                return true
            }
        }
        return false
    }

    @Volatile
    var lastTapDiagnostic: String = ""

    @Volatile
    var lastWindowPackage: String = ""

    @Volatile
    var lastWindowId: Int = -1

    @Volatile
    var lastWindowChangedAtMs: Long = 0L

    fun hasGestureCapability(): Boolean {
        return try {
            val info = serviceInfo ?: return true
            (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Prefers the largest visible foreground TYPE_APPLICATION window over bare
     * rootInActiveWindow (which can point to the system bar, keyboard, or an overlay).
     */
    fun getForegroundAppRoot(): AccessibilityNodeInfo? {
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                var bestRoot: AccessibilityNodeInfo? = null
                var bestArea = -1L
                for (w in winList) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val r = w.root ?: continue
                    val pkg = r.packageName?.toString().orEmpty()
                    if (pkg == packageName) continue
                    val rect = Rect()
                    w.getBoundsInScreen(rect)
                    val area = rect.width().toLong() * rect.height().toLong()
                    if (w.isActive || area > bestArea) {
                        bestRoot = r
                        bestArea = area
                        if (w.isActive && area > 100_000L) break
                    }
                }
                if (bestRoot != null) return bestRoot
            }
        } catch (_: Throwable) {
        }
        return rootInActiveWindow
    }

    fun tapAtCoordinates(x: Float, y: Float): Boolean {
        lastTapDiagnostic = ""
        if (!hasGestureCapability()) {
            lastTapDiagnostic = "Tap blocked: gestures off"
            Log.w(TAG, lastTapDiagnostic)
            return false
        }
        val (sw, sh) = getScreenDimensions()
        val cx = x.coerceIn(1f, (sw - 2).coerceAtLeast(1).toFloat())
        val cy = y.coerceIn(1f, (sh - 2).coerceAtLeast(1).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, TAP_GESTURE_START_DELAY_MS, TAP_GESTURE_DURATION_MS, false)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (onMain) {
            val dispatched = dispatchGesture(gesture, null, null)
            if (!dispatched) {
                lastTapDiagnostic = "Tap rejected at ${cx.toInt()},${cy.toInt()}"
            }
            Log.i(TAG, "tapAtCoordinates(main) ($cx, $cy) dispatched=$dispatched")
            return dispatched
        }

        val latch = CountDownLatch(1)
        var completed = false
        var cancelled = false
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed = true
                latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                cancelled = true
                latch.countDown()
            }
        }
        val dispatched = dispatchGesture(gesture, callback, null)
        if (!dispatched) {
            lastTapDiagnostic = "Tap rejected at ${cx.toInt()},${cy.toInt()}"
            Log.w(TAG, lastTapDiagnostic)
            return false
        }
        try {
            latch.await(TAP_RESULT_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        if (cancelled) {
            lastTapDiagnostic = "Tap cancelled at ${cx.toInt()},${cy.toInt()}"
            Log.w(TAG, lastTapDiagnostic)
            return false
        }
        Log.i(TAG, "tapAtCoordinates ($cx, $cy) dispatched=$dispatched completed=$completed")
        return true
    }

    fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        while (current != null) {
            if (current.isClickable) {
                val ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return true
                // Fallback: If performAction returned false on a clickable node, dispatch gesture tap at center
                val rect = Rect()
                current.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    val tapped = tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
                    if (tapped) return true
                }
            }
            current = current.parent
        }
        // If not clickable flag, try direct click then center tap as fallback
        val directOk = node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        if (directOk) return true
        if (node != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                return tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }
        return false
    }

    fun findNodeByPredicate(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByPredicate(child, predicate)
            if (found != null) return found
        }
        return null
    }

    // -------------------------------------------------------------------------
    // 3. Automated Photo Capture (Shutter Click)
    // -------------------------------------------------------------------------

    fun takePhoto(context: Context): Boolean {
        // ALWAYS launch native camera app fully via DeviceController (OEM app with auto-save to gallery)
        DeviceController.openCamera(context)

        serviceScope.launch {
            // Wait 1500ms for camera app to launch and autofocus
            delay(1500)
            val root = rootInActiveWindow ?: return@launch
            val shutterKeywords = listOf("shutter", "take picture", "capture", "عکس", "شاتر", "camera_shutter")

            var shutterNode = findNodeByPredicate(root) { n ->
                val desc = (n.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
                val text = (n.text?.toString() ?: "").lowercase(Locale.ROOT)
                val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
                shutterKeywords.any { k -> desc.contains(k) || text.contains(k) || id.contains(k) }
            }

            // Fallback: If no explicit shutter label found, search for circular/prominent clickable button at screen bottom
            if (shutterNode == null) {
                val displayMetrics = resources.displayMetrics
                val bottomThreshold = (displayMetrics.heightPixels * 0.70).toInt()
                shutterNode = findNodeByPredicate(root) { n ->
                    if (!n.isClickable) return@findNodeByPredicate false
                    val rect = Rect()
                    n.getBoundsInScreen(rect)
                    rect.top >= bottomThreshold && rect.width() >= 120 && rect.height() >= 120
                }
            }

            if (shutterNode != null) {
                val clicked = clickNodeOrParent(shutterNode)
                Log.i(TAG, "Shutter button clicked: $clicked")
            } else {
                Log.w(TAG, "Could not find camera shutter button.")
            }
        }
        return true
    }

    // -------------------------------------------------------------------------
    // 4. Screen Reading (Extract On-Screen Text)
    // -------------------------------------------------------------------------

    fun readScreen(): String {
        val root = rootInActiveWindow ?: return "Screen content is currently empty or protected."
        val textList = mutableListOf<String>()
        collectScreenText(root, textList)
        val fullContent = textList.distinct().joinToString("\n")
        return if (fullContent.isBlank()) "No visible text detected on screen." else fullContent
    }

    private fun collectScreenText(node: AccessibilityNodeInfo?, outList: MutableList<String>) {
        if (node == null || !node.isVisibleToUser) return

        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()

        if (!text.isNullOrEmpty() && text.length > 1) {
            outList.add(text)
        }
        if (!desc.isNullOrEmpty() && desc != text && desc.length > 1) {
            outList.add(desc)
        }

        for (i in 0 until node.childCount) {
            collectScreenText(node.getChild(i), outList)
        }
    }

    // -------------------------------------------------------------------------
    // 5. Global Actions & Gestures
    // -------------------------------------------------------------------------

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun takeScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    /**
     * Part B: Zero-Popup Screen Vision (Android 11+ / API 30+)
     *
     * Captures screenshot silently using AccessibilityService.takeScreenshot with ZERO popups,
     * hides the floating HUD for 100ms beforehand, converts HardwareBuffer to software Bitmap,
     * downscales to 1024px, compresses to JPEG 75%, and encodes to Base64.
     */
    fun captureScreenBase64(onResult: (String?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "captureScreenBase64 requires Android 11+ (API 30+)")
            onResult(null)
            return
        }

        serviceScope.launch(Dispatchers.Main) {
            // Temporarily hide Floating HUD for 100ms before taking screenshot
            JarvisOverlayManager.instance?.setTemporarilyHidden(true)
            delay(100)

            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        JarvisOverlayManager.instance?.setTemporarilyHidden(false)
                        val hardwareBuffer = screenshotResult.hardwareBuffer
                        val colorSpace = screenshotResult.colorSpace

                        serviceScope.launch(Dispatchers.Default) {
                            val base64 = try {
                                val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                    ?.copy(Bitmap.Config.ARGB_8888, false)
                                if (bitmap != null) {
                                    VisionEngine.processAndEncodeBitmap(bitmap).also {
                                        bitmap.recycle()
                                    }
                                } else {
                                    null
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "HardwareBuffer conversion error: ${e.message}")
                                null
                            } finally {
                                try { hardwareBuffer.close() } catch (_: Exception) {}
                            }

                            withContext(Dispatchers.Main) {
                                onResult(base64)
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        JarvisOverlayManager.instance?.setTemporarilyHidden(false)
                        val errStr = when (errorCode) {
                            1 -> "INTERNAL_ERROR"
                            2 -> "NO_END_OF_FRAME"
                            3 -> "INTERVAL_TIME_SHORT"
                            4 -> "INVALID_DISPLAY"
                            5 -> "INVALID_WINDOW"
                            else -> "UNKNOWN"
                        }
                        Log.w(TAG, "takeScreenshot failed with error code: $errorCode ($errStr)")
                        onResult(null)
                    }
                })
            } catch (e: Exception) {
                JarvisOverlayManager.instance?.setTemporarilyHidden(false)
                Log.e(TAG, "captureScreenBase64 exception: ${e.message}", e)
                onResult(null)
            }
        }
    }

    suspend fun captureScreenBase64Suspend(): String? = suspendCancellableCoroutine { cont ->
        captureScreenBase64 { b64 ->
            if (cont.isActive) cont.resume(b64)
        }
    }

    fun scrollDown(): Boolean = performScrollGesture(scrollDown = true)

    fun scrollUp(): Boolean = performScrollGesture(scrollDown = false)

    private fun performScrollGesture(scrollDown: Boolean): Boolean {
        val displayMetrics = resources.displayMetrics
        val centerX = (displayMetrics.widthPixels / 2).toFloat()
        val startY = if (scrollDown) (displayMetrics.heightPixels * 0.75f) else (displayMetrics.heightPixels * 0.25f)
        val endY = if (scrollDown) (displayMetrics.heightPixels * 0.25f) else (displayMetrics.heightPixels * 0.75f)

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }

        val stroke = GestureDescription.StrokeDescription(path, 0, 300)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    // -------------------------------------------------------------------------
    // 6. Live Semantic Screen Serializer & Closed-Loop Autonomous UI Execution
    // -------------------------------------------------------------------------

    fun serializeCurrentWindow(): Pair<List<String>, Map<Int, AccessibilityNodeInfo>> {
        val root = rootInActiveWindow ?: return Pair(emptyList(), emptyMap())
        val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
        val serialized = mutableListOf<String>()
        var counter = 0

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return

            val text = node.text?.toString()?.replace("\n", " ")?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.replace("\n", " ")?.trim() ?: ""
            val isClickable = node.isClickable
            val isEditable = node.isEditable
            val isCheckable = node.isCheckable
            val isChecked = node.isChecked
            val className = node.className?.toString()?.substringAfterLast(".") ?: "View"

            val isInformative = text.isNotEmpty() || desc.isNotEmpty() || isClickable || isEditable || isCheckable
            if (isInformative) {
                val id = counter++
                nodeMap[id] = node
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val line = "[$id] $className | text=\"$text\" | desc=\"$desc\" | clickable=$isClickable | editable=$isEditable | checked=$isChecked | bounds=(${rect.left},${rect.top})"
                serialized.add(line)
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        return Pair(serialized, nodeMap)
    }

    fun executeAtomicAction(
        actionType: String,
        params: JSONObject,
        nodeMap: Map<Int, AccessibilityNodeInfo>
    ): Boolean {
        Log.i(TAG, "executeAtomicAction: type=$actionType, params=$params")
        return when (actionType.lowercase(Locale.ROOT)) {
            "tap", "click" -> {
                val nodeId = params.optInt("node_id", -1)
                val node = if (nodeId >= 0) nodeMap[nodeId] else null
                if (node != null) {
                    clickNodeOrParent(node)
                } else {
                    val targetText = params.optString("target_text", params.optString("target", ""))
                    if (targetText.isNotBlank()) clickElement(targetText) else false
                }
            }
            "input_text", "type" -> {
                val rawText = params.optString("text", "")
                val cleanText = UtteranceStitcher.sanitizeLiteralText(rawText)
                val submit = params.optBoolean("submit", true)
                val nodeId = params.optInt("node_id", -1)
                val node = if (nodeId >= 0) nodeMap[nodeId] else findEditableNode(rootInActiveWindow)
                if (node != null) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
                    }
                    val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (submit) {
                        serviceScope.launch {
                            delay(350)
                            clickSendButton()
                        }
                    }
                    ok
                } else {
                    typeText(cleanText, submit)
                }
            }
            "scroll" -> {
                val dir = params.optString("direction", "down").lowercase(Locale.ROOT)
                if (dir == "up") scrollUp() else scrollDown()
            }
            "wait_and_tap" -> {
                val delayMs = params.optLong("delay_ms", 1500L)
                val nodeId = params.optInt("node_id", -1)
                serviceScope.launch {
                    delay(delayMs)
                    val target = if (nodeId >= 0) nodeMap[nodeId] else null
                    if (target != null) {
                        clickNodeOrParent(target)
                    } else {
                        clickSendButton()
                    }
                }
                true
            }
            "media_key" -> {
                val key = params.optString("key", "PLAY").uppercase(Locale.ROOT)
                when (key) {
                    "PLAY" -> DeviceController.playMusic(this)
                    "PAUSE" -> DeviceController.pauseMusic(this)
                    "NEXT" -> DeviceController.nextTrack(this)
                    "PREVIOUS" -> DeviceController.previousTrack(this)
                }
                true
            }
            "local_audio_uri" -> {
                val query = params.optString("query", "")
                if (query.isNotBlank()) {
                    DeviceController.playSong(this, query)
                }
                true
            }
            "tap_coords", "tap_coordinates", "click_coords" -> {
                val displayMetrics = resources.displayMetrics
                val xNorm = params.optDouble("x_norm", params.optDouble("x", -1.0)).toFloat()
                val yNorm = params.optDouble("y_norm", params.optDouble("y", -1.0)).toFloat()
                if (xNorm >= 0f && yNorm >= 0f) {
                    val px = if (xNorm <= 1.0f) xNorm * displayMetrics.widthPixels else xNorm
                    val py = if (yNorm <= 1.0f) yNorm * displayMetrics.heightPixels else yNorm
                    tapAtCoordinates(px, py)
                } else {
                    false
                }
            }
            "back" -> goBack()
            "home" -> goHome()
            "done" -> true
            else -> false
        }
    }

    private fun postAgentStep(serverUrl: String, payload: JSONObject): JSONObject? {
        return try {
            val cleanUrl = serverUrl.trim().removeSuffix("/")
            val url = URL("$cleanUrl/api/agent/step")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("Accept", "application/json")
            conn.connectTimeout = 6000
            conn.readTimeout = 12000
            conn.doOutput = true

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            val code = conn.responseCode
            if (code in 200..299) {
                val respStr = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(respStr)
            } else {
                Log.w(TAG, "postAgentStep HTTP $code")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "postAgentStep error: ${e.message}")
            null
        }
    }

    @Volatile
    var lastDumpedNodeMap: Map<String, AccessibilityNodeInfo> = emptyMap()
        private set

    // -------------------------------------------------------------------------
    // 6. The "Eyes": Universal UI Dumper (JSON Tree)
    // -------------------------------------------------------------------------

    fun dumpUiTree(): String {
        val root = rootInActiveWindow ?: return "[]"
        val nodeMap = mutableMapOf<String, AccessibilityNodeInfo>()
        val array = JSONArray()
        var counter = 0

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return

            val rawText = node.text?.toString()?.replace("\n", " ")?.trim() ?: ""
            val rawDesc = node.contentDescription?.toString()?.replace("\n", " ")?.trim() ?: ""
            val text = if (rawText.isNotBlank()) rawText else rawDesc
            val isClickable = node.isClickable
            val isEditable = node.isEditable || (node.className?.toString()?.contains("EditText", ignoreCase = true) == true)
            val isScrollable = node.isScrollable
            val className = node.className?.toString() ?: "android.view.View"

            val viewId = node.viewIdResourceName?.trim()
            val nodeId = if (!viewId.isNullOrBlank()) viewId else "node_$counter"

            nodeMap[nodeId] = node
            nodeMap["node_$counter"] = node
            nodeMap["$counter"] = node
            if (!viewId.isNullOrBlank()) {
                val simpleId = viewId.substringAfterLast("/")
                nodeMap[simpleId] = node
            }
            if (rawText.isNotBlank()) {
                nodeMap[rawText.lowercase(Locale.ROOT)] = node
            }
            if (rawDesc.isNotBlank() && rawDesc != rawText) {
                nodeMap[rawDesc.lowercase(Locale.ROOT)] = node
            }

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val boundsObj = JSONObject().apply {
                put("left", rect.left)
                put("top", rect.top)
                put("right", rect.right)
                put("bottom", rect.bottom)
                put("x", rect.left)
                put("y", rect.top)
                put("width", rect.width())
                put("height", rect.height())
            }

            val obj = JSONObject().apply {
                put("node_id", nodeId)
                put("text", text)
                put("contentDescription", rawDesc)
                put("className", className)
                put("isClickable", isClickable)
                put("isEditable", isEditable)
                put("isScrollable", isScrollable)
                put("boundsInScreen", boundsObj)
                // Backwards-compatible fields
                put("class", className.substringAfterLast("."))
                put("clickable", isClickable)
                put("editable", isEditable)
                put("checked", node.isChecked)
                put("x", rect.left)
                put("y", rect.top)
            }
            array.put(obj)
            counter++

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        lastDumpedNodeMap = nodeMap
        return array.toString()
    }

    fun dumpUiTreeArray(): Pair<JSONArray, Map<String, AccessibilityNodeInfo>> {
        val jsonStr = dumpUiTree()
        return Pair(JSONArray(jsonStr), lastDumpedNodeMap)
    }

    // -------------------------------------------------------------------------
    // 7. The "Hands": Generic Gesture & Action Executor
    // -------------------------------------------------------------------------

    fun swipe(direction: String): Boolean {
        val displayMetrics = resources.displayMetrics
        val width = displayMetrics.widthPixels.toFloat()
        val height = displayMetrics.heightPixels.toFloat()

        val startX: Float
        val startY: Float
        val endX: Float
        val endY: Float

        when (direction.lowercase(Locale.ROOT)) {
            "left" -> {
                // Swipe right-to-left across viewfinder / tabs
                startX = width * 0.85f
                startY = height * 0.50f
                endX = width * 0.15f
                endY = height * 0.50f
            }
            "right" -> {
                // Swipe left-to-right
                startX = width * 0.15f
                startY = height * 0.50f
                endX = width * 0.85f
                endY = height * 0.50f
            }
            "up" -> {
                // Swipe bottom-to-top (scroll down)
                startX = width * 0.50f
                startY = height * 0.75f
                endX = width * 0.50f
                endY = height * 0.25f
            }
            "down" -> {
                // Swipe top-to-bottom (scroll up)
                startX = width * 0.50f
                startY = height * 0.25f
                endX = width * 0.50f
                endY = height * 0.75f
            }
            else -> {
                startX = width * 0.50f
                startY = height * 0.75f
                endX = width * 0.50f
                endY = height * 0.25f
            }
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 350)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, null, null)
        Log.i(TAG, "Dispatched swipe '$direction': $dispatched")
        return dispatched
    }

    fun pinch(scale: String): Boolean {
        val displayMetrics = resources.displayMetrics
        val width = displayMetrics.widthPixels.toFloat()
        val height = displayMetrics.heightPixels.toFloat()
        val centerX = width * 0.5f
        val centerY = height * 0.5f

        val path1 = Path()
        val path2 = Path()

        val isZoomIn = scale.lowercase(Locale.ROOT) in listOf("out", "zoom_in", "in_to_out", "expand")
        if (isZoomIn) {
            // Pinch outward (zoom in)
            path1.moveTo(centerX - 80f, centerY - 80f)
            path1.lineTo(centerX - 350f, centerY - 350f)

            path2.moveTo(centerX + 80f, centerY + 80f)
            path2.lineTo(centerX + 350f, centerY + 350f)
        } else {
            // Pinch inward (zoom out)
            path1.moveTo(centerX - 350f, centerY - 350f)
            path1.lineTo(centerX - 80f, centerY - 80f)

            path2.moveTo(centerX + 350f, centerY + 350f)
            path2.lineTo(centerX + 80f, centerY + 80f)
        }

        val stroke1 = GestureDescription.StrokeDescription(path1, 0, 400)
        val stroke2 = GestureDescription.StrokeDescription(path2, 0, 400)
        val gesture = GestureDescription.Builder().addStroke(stroke1).addStroke(stroke2).build()
        val dispatched = dispatchGesture(gesture, null, null)
        Log.i(TAG, "Dispatched pinch '$scale': $dispatched")
        return dispatched
    }

    fun clickTarget(target: String): Boolean {
        val cleanTarget = target.trim()
        if (cleanTarget.isBlank()) return false

        // 1. Try finding in last dumped node map
        var node = lastDumpedNodeMap[cleanTarget]
            ?: lastDumpedNodeMap["node_$cleanTarget"]
            ?: lastDumpedNodeMap[cleanTarget.lowercase(Locale.ROOT)]

        // 2. If not found in map, find by viewIdResourceName or text in current window
        if (node == null) {
            val root = rootInActiveWindow
            if (root != null) {
                node = findNodeByPredicate(root) { n ->
                    val id = n.viewIdResourceName ?: ""
                    val t = n.text?.toString() ?: ""
                    val d = n.contentDescription?.toString() ?: ""
                    id.equals(cleanTarget, ignoreCase = true) ||
                    id.endsWith("/$cleanTarget", ignoreCase = true) ||
                    t.equals(cleanTarget, ignoreCase = true) ||
                    d.equals(cleanTarget, ignoreCase = true) ||
                    t.contains(cleanTarget, ignoreCase = true) ||
                    d.contains(cleanTarget, ignoreCase = true)
                }
            }
        }

        if (node != null) {
            return clickNodeOrParent(node)
        }

        // 3. Fallback to generic clickElement
        return clickElement(cleanTarget)
    }

    fun typeTarget(target: String, text: String, autoSend: Boolean = false): Boolean {
        val cleanText = UtteranceStitcher.sanitizeLiteralText(text)
        val cleanTarget = target.trim()
        var node: AccessibilityNodeInfo? = null

        if (cleanTarget.isNotBlank()) {
            node = lastDumpedNodeMap[cleanTarget]
                ?: lastDumpedNodeMap["node_$cleanTarget"]
                ?: lastDumpedNodeMap[cleanTarget.lowercase(Locale.ROOT)]

            if (node == null) {
                val root = rootInActiveWindow
                if (root != null) {
                    node = findNodeByPredicate(root) { n ->
                        val id = n.viewIdResourceName ?: ""
                        val t = n.text?.toString() ?: ""
                        val d = n.contentDescription?.toString() ?: ""
                        id.equals(cleanTarget, ignoreCase = true) ||
                        id.endsWith("/$cleanTarget", ignoreCase = true) ||
                        t.contains(cleanTarget, ignoreCase = true) ||
                        d.contains(cleanTarget, ignoreCase = true)
                    }
                }
            }
        }

        if (node == null) {
            node = findEditableNode(rootInActiveWindow)
        }

        if (node != null) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
            }
            val success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            Log.i(TAG, "typeTarget into node $node: success=$success, text='$cleanText'")
            if (autoSend) {
                serviceScope.launch {
                    delay(350)
                    clickSendButton()
                }
            }
            return success
        }

        return typeText(cleanText, autoSend)
    }

    fun executeUiAction(
        actionPayload: JSONObject,
        nodeMap: Map<String, AccessibilityNodeInfo> = emptyMap()
    ): Boolean {
        val action = actionPayload.optString("action", actionPayload.optString("type", "")).lowercase(Locale.ROOT)
        Log.i(TAG, "executeUiAction: action='$action', payload=$actionPayload")
        return when (action) {
            "click", "tap" -> {
                val target = actionPayload.optString(
                    "target",
                    actionPayload.optString("target_text", actionPayload.optString("keyword", actionPayload.optString("node_id", "")))
                )
                clickTarget(target)
            }
            "type", "input_text" -> {
                val target = actionPayload.optString("target", actionPayload.optString("node_id", ""))
                val rawText = actionPayload.optString("text", actionPayload.optString("message", ""))
                val submit = actionPayload.optBoolean("submit", actionPayload.optBoolean("auto_send", false))
                typeTarget(target, rawText, submit)
            }
            "swipe" -> {
                val dir = actionPayload.optString("direction", "left")
                swipe(dir)
            }
            "pinch" -> {
                val scale = actionPayload.optString("scale", "out")
                pinch(scale)
            }
            "scroll" -> {
                val dir = actionPayload.optString("direction", "down").lowercase(Locale.ROOT)
                if (dir == "up") scrollUp() else scrollDown()
            }
            "global" -> {
                val sub = actionPayload.optString("target", actionPayload.optString("type", "")).lowercase(Locale.ROOT)
                when (sub) {
                    "back" -> goBack()
                    "home" -> goHome()
                    "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                    "notifications" -> openNotifications()
                    else -> goBack()
                }
            }
            "back" -> goBack()
            "home" -> goHome()
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> openNotifications()
            "wait_and_tap" -> {
                val delayMs = actionPayload.optLong("delay_ms", 1500L)
                val target = actionPayload.optString("target", actionPayload.optString("node_id", ""))
                serviceScope.launch {
                    delay(delayMs)
                    if (target.isNotBlank()) {
                        clickTarget(target)
                    } else {
                        clickSendButton()
                    }
                }
                true
            }
            "done" -> true
            "tap_coords", "tap_coordinates", "click_coords" -> {
                val displayMetrics = resources.displayMetrics
                val xNorm = actionPayload.optDouble("x_norm", actionPayload.optDouble("x", -1.0)).toFloat()
                val yNorm = actionPayload.optDouble("y_norm", actionPayload.optDouble("y", -1.0)).toFloat()
                if (xNorm >= 0f && yNorm >= 0f) {
                    val px = if (xNorm <= 1.0f) xNorm * displayMetrics.widthPixels else xNorm
                    val py = if (yNorm <= 1.0f) yNorm * displayMetrics.heightPixels else yNorm
                    tapAtCoordinates(px, py)
                } else {
                    false
                }
            }
            else -> {
                val map = if (nodeMap.isNotEmpty()) nodeMap else lastDumpedNodeMap
                val intMap = mutableMapOf<Int, AccessibilityNodeInfo>()
                map.forEach { (k, v) ->
                    val cleanK = k.removePrefix("node_").toIntOrNull()
                    if (cleanK != null) intMap[cleanK] = v
                }
                executeAtomicAction(action, actionPayload, intMap)
            }
        }
    }

    fun runAgentLoop(
        goal: String,
        serverUrl: String,
        onComplete: ((String) -> Unit)? = null
    ) {
        serviceScope.launch(Dispatchers.IO) {
            val maxSteps = 8
            var currentStep = 0
            var lastReply = ""

            // If goal implies camera, ensure native OEM camera app is opened fully
            val goalLower = goal.lowercase(Locale.ROOT)
            val isCameraGoal = listOf("camera", "photo", "picture", "video", "فیلم", "عکس", "شاتر", "zoom", "portrait").any { goalLower.contains(it) }
            if (isCameraGoal) {
                withContext(Dispatchers.Main) {
                    val currentPkg = rootInActiveWindow?.packageName?.toString() ?: ""
                    if (!currentPkg.contains("camera", ignoreCase = true)) {
                        DeviceController.openCamera(this@JarvisAccessibilityService)
                    }
                }
                delay(1500)
            }

            while (currentStep < maxSteps) {
                if (currentStep == 0 && !isCameraGoal) delay(1000)

                val (serializedNodes, _) = withContext(Dispatchers.Main) {
                    serializeCurrentWindow()
                }

                val uiTreeJsonStr = withContext(Dispatchers.Main) {
                    dumpUiTree()
                }

                val currentPkg = withContext(Dispatchers.Main) {
                    rootInActiveWindow?.packageName?.toString() ?: ""
                }

                val jsonArray = JSONArray()
                serializedNodes.forEach { jsonArray.put(it) }

                val uiNodesArray = try { JSONArray(uiTreeJsonStr) } catch (_: Exception) { JSONArray() }
                var clickableCount = 0
                for (i in 0 until uiNodesArray.length()) {
                    val n = uiNodesArray.optJSONObject(i)
                    if (n?.optBoolean("clickable") == true) clickableCount++
                }

                var screenshotBase64: String? = null
                if (clickableCount < 5 || isCameraGoal) {
                    Log.i(TAG, "UI tree has $clickableCount < 5 clickable nodes. Capturing silent screenshot fallback...")
                    screenshotBase64 = captureScreenBase64Suspend()
                }

                val payload = JSONObject().apply {
                    put("goal", goal)
                    put("package", currentPkg)
                    put("step", currentStep)
                    put("ui_tree", jsonArray)
                    put("ui_nodes", uiNodesArray)
                    put("ui_tree_json", uiTreeJsonStr)
                    if (!screenshotBase64.isNullOrBlank()) {
                        put("screenshot_base64", screenshotBase64)
                    }
                }

                val stepResponse = postAgentStep(serverUrl, payload)
                if (stepResponse == null) {
                    Log.w(TAG, "Agent step $currentStep returned null response from server")
                    break
                }

                val actionType = stepResponse.optString("action", "done")
                lastReply = stepResponse.optString("reply", "")

                if (actionType.equals("done", ignoreCase = true)) {
                    Log.i(TAG, "Agent goal completed at step $currentStep: reply='$lastReply'")
                    break
                }

                withContext(Dispatchers.Main) {
                    executeUiAction(stepResponse, lastDumpedNodeMap)
                }

                currentStep++
                delay(1500)
            }

            withContext(Dispatchers.Main) {
                val finalMsg = if (lastReply.isNotBlank()) lastReply else "Task completed, sir."
                onComplete?.invoke(finalMsg)
                JarvisVoiceService.instance?.speakBritish(finalMsg)
            }
        }
    }

    // -------------------------------------------------------------------------
    // v2.8.0 Universal Invisible On-Screen Control Engine Bridge
    // -------------------------------------------------------------------------
    fun captureCompactSnapshotJson(maxNodes: Int = 180): JSONArray {
        return ScreenControlEngine.captureSnapshotJson(this, maxNodes)
    }

    fun tapNodeFuzzy(query: String): Boolean {
        return ScreenControlEngine.tapNode(this, query)
    }

    fun longPressNodeFuzzy(query: String): Boolean {
        return ScreenControlEngine.longPressNode(this, query)
    }

    fun dismissCurrentAppFromRecentsAsync(
        targetLabelOrPackage: String? = null,
        onDone: ((Boolean, String) -> Unit)? = null
    ) {
        serviceScope.launch(Dispatchers.Main) {
            val (ok, mode) = ScreenControlEngine.dismissCurrentAppFromRecents(this@JarvisAccessibilityService, targetLabelOrPackage)
            onDone?.invoke(ok, mode)
        }
    }

    fun executeUniversalScreenStepsAsync(
        sessionId: String,
        steps: List<ScreenControlEngine.ScreenStep>,
        isFa: Boolean = false,
        onComplete: ((ScreenControlEngine.MultiStepResult) -> Unit)? = null
    ) {
        serviceScope.launch(Dispatchers.Main) {
            val result = ScreenControlEngine.executeScreenSteps(
                service = this@JarvisAccessibilityService,
                sessionId = sessionId,
                steps = steps,
                isFa = isFa,
                visionFallback = ScreenControlEngine.VisionFallbackProvider {
                    captureScreenBase64Suspend()
                }
            )
            onComplete?.invoke(result)
        }
    }

    // -------------------------------------------------------------------------
    // v3.0.0 "Invisible Hand" Human Gesture & Fallback Primitives
    // -------------------------------------------------------------------------
    fun getScreenDimensions(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun performHumanTap(x: Float, y: Float, durationMs: Long = 65L): Boolean {
        val jitterX = ((-2..2).random()).toFloat()
        val jitterY = ((-2..2).random()).toFloat()
        val (sw, sh) = getScreenDimensions()
        val tx = (x + jitterX).coerceIn(1f, (sw - 1).coerceAtLeast(1).toFloat())
        val ty = (y + jitterY).coerceIn(1f, (sh - 1).coerceAtLeast(1).toFloat())
        try {
            GhostCursorOverlay.showTap(this, tx, ty, useAccessibilityOverlay = true)
        } catch (_: Throwable) {}
        val path = Path().apply { moveTo(tx, ty) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performHumanLongPress(x: Float, y: Float, durationMs: Long = 620L): Boolean {
        return performHumanTap(x, y, durationMs)
    }

    /**
     * v4.0.0: Draws a multi-point stroke path via Accessibility dispatchGesture and previews
     * the contact point with GhostCursorOverlay.
     */
    fun performDrawPoints(points: List<Pair<Float, Float>>, durationMs: Long = 680L): Boolean {
        if (points.size < 2) return false
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) {
                lineTo(points[i].first, points[i].second)
            }
        }
        try {
            GhostCursorOverlay.showTap(this, points.last().first, points.last().second, useAccessibilityOverlay = true)
        } catch (_: Throwable) {}
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(180L, 1800L))
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performDrawShape(shape: String, durationMs: Long = 720L): Boolean {
        val (sw, sh) = getScreenDimensions()
        val cx = sw * 0.5f
        val cy = sh * 0.5f
        val radius = (minOf(sw, sh) * 0.24f).coerceAtLeast(80f)
        val pts = DrawShapeEngine.generateShapePoints(shape, cx, cy, radius)
        return performDrawPoints(pts, durationMs)
    }

    fun performPressEnter(): Boolean {
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return false
    }

    /**
     * Strategy B (v8.0.0): Finds and clicks any visible Send/Submit/Search/Go/Post/Reply node
     * matching text, contentDescription, or viewIdResourceName (walking up to 4 clickable parents).
     */
    /**
     * Finds the active input box: prefers focused editable node, otherwise falls back
     * to any visible non-empty EditText (works even when the keyboard was dismissed!).
     */
    fun findActiveInputNode(): AccessibilityNodeInfo? {
        val root = getForegroundAppRoot() ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && focused.isVisibleToUser) return focused
        var nonEmptyFallback: AccessibilityNodeInfo? = null
        var anyEditable: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isEditable && n.isVisibleToUser) {
                if (anyEditable == null) anyEditable = n
                if (!n.text.isNullOrBlank()) nonEmptyFallback = n
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return nonEmptyFallback ?: anyEditable
    }

    fun getActiveInputBounds(): Rect? {
        val n = findActiveInputNode() ?: return null
        val r = Rect()
        n.getBoundsInScreen(r)
        return if (r.width() > 0 && r.height() > 0) r else null
    }

    /**
     * Strategy B (v8.2.0): Finds and clicks any visible Send/Submit/Search/Go/Post/Reply node
     * matching text, contentDescription, viewIdResourceName, OR a small clickable icon sitting
     * in the same horizontal row directly beside the active input box (even with no label!).
     */
    fun getAllAppRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        getForegroundAppRoot()?.let { roots.add(it) }
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                for (w in winList) {
                    val r = w.root ?: continue
                    val pkg = r.packageName?.toString().orEmpty()
                    if (pkg == packageName) continue
                    if (roots.none { it == r }) roots.add(r)
                }
            }
        } catch (_: Throwable) {}
        rootInActiveWindow?.let { r -> if (roots.none { it == r }) roots.add(r) }
        return roots
    }

    fun findSubmitNodeBounds(
        labelKeywords: List<String> = UnifiedAgentBrain.SUBMIT_LABEL_KEYWORDS,
        viewIdKeywords: List<String> = UnifiedAgentBrain.SUBMIT_VIEW_ID_KEYWORDS
    ): Pair<AccessibilityNodeInfo, Rect>? {
        for (root in getAllAppRoots()) {
            val target = findSubmitNodeRecursive(root, labelKeywords, viewIdKeywords)
            if (target != null) {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                return target to rect
            }
        }
        return null
    }

    fun findSameRowSendIconBounds(inputRectHint: Rect? = null): Pair<AccessibilityNodeInfo, Rect>? {
        val inputRect = inputRectHint ?: getActiveInputBounds() ?: return null
        for (root in getAllAppRoots()) {
            val target = findSameRowSendIcon(root, inputRect)
            if (target != null) {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                return target to rect
            }
        }
        return null
    }

    fun findAndClickSubmitNode(
        labelKeywords: List<String> = UnifiedAgentBrain.SUBMIT_LABEL_KEYWORDS,
        viewIdKeywords: List<String> = UnifiedAgentBrain.SUBMIT_VIEW_ID_KEYWORDS,
        inputRectHint: Rect? = null
    ): Boolean {
        val root = getForegroundAppRoot() ?: rootInActiveWindow ?: return false
        val inputRect = inputRectHint ?: getActiveInputBounds()
        val target: AccessibilityNodeInfo = (
            findSubmitNodeRecursive(root, labelKeywords, viewIdKeywords)
                ?: (if (inputRect != null) findSameRowSendIcon(root, inputRect) else null)
        ) ?: return false
        val rect = Rect()
        target.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            if (tapAtCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())) return true
        }
        return clickNodeOrParent(target)
    }

    private fun findSameRowSendIcon(root: AccessibilityNodeInfo, inputRect: Rect): AccessibilityNodeInfo? {
        val (sw, _) = getScreenDimensions()
        val rowTol = (inputRect.height().coerceAtLeast(48)) * 1.1f
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isVisibleToUser && !n.isEditable && (n.isClickable || n.isFocusable)) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val w = r.width()
                val h = r.height()
                if (w in 28..(sw / 3) && h in 28..(inputRect.height() * 2 + 40)) {
                    val dy = kotlin.math.abs(r.centerY() - inputRect.centerY())
                    if (dy <= rowTol && r.centerX() >= inputRect.right - 20) {
                        candidates.add(n to r.centerX())
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return candidates.maxByOrNull { it.second }?.first
    }

    private fun findSubmitNodeRecursive(
        node: AccessibilityNodeInfo?,
        labelKeywords: List<String>,
        viewIdKeywords: List<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && !node.isEditable) {
            val txt = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val vid = node.viewIdResourceName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val labelHit = labelKeywords.any { k -> txt == k || desc == k || (k.length >= 4 && (txt.contains(k) || desc.contains(k))) }
            val idHit = vid.isNotEmpty() && viewIdKeywords.any { k -> vid.contains(k) }
            if (labelHit || idHit) return node
        }
        for (i in 0 until node.childCount) {
            val found = findSubmitNodeRecursive(node.getChild(i), labelKeywords, viewIdKeywords)
            if (found != null) return found
        }
        return null
    }

    /**
     * Strategy C (v8.2.0): Row-aligned Send button tap at inputRect.centerY() (works when
     * keyboard is BOTH open and closed, with RTL left-edge support).
     */
    fun tapBottomRightActionArea(
        yFraction: Float = 0.92f,
        inputRect: Rect? = null,
        isRtl: Boolean = false
    ): Boolean {
        val (sw, sh) = getScreenDimensions()
        val rect = inputRect ?: getActiveInputBounds()
        val (x, y) = if (rect != null) {
            UnifiedAgentBrain.computeSendButtonPoint(
                inputLeft = rect.left,
                inputTop = rect.top,
                inputRight = rect.right,
                inputBottom = rect.bottom,
                screenWidth = sw,
                screenHeight = sh,
                isRtl = isRtl
            )
        } else {
            val fx = if (isRtl) sw * 0.08f else sw * 0.92f
            val fy = sh * yFraction.coerceIn(0.45f, 0.96f)
            fx to fy
        }
        return tapAtCoordinates(x, y)
    }

    /**
     * Full-screen element dump with exact pixel center @x,y (v8.2.0):
     * Captures clickable/focusable nodes with text, contentDescription, hintText,
     * viewIdResourceName, or non-trivial icon/story containers across ALL apps.
     */

    /**
     * Zero-token cold-start / splash wait: polls the foreground TYPE_APPLICATION window
     * locally every [pollIntervalMs] up to [maxWaitMs] until real interactive content appears.
     */
    suspend fun waitForAppContentReady(
        maxWaitMs: Long = UnifiedAgentBrain.APP_LOAD_WAIT_MAX_MS,
        pollIntervalMs: Long = UnifiedAgentBrain.APP_LOAD_POLL_INTERVAL_MS,
        expectedPackage: String = "",
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs.coerceAtLeast(0L)
        while (true) {
            if (shouldAbort()) return false
            val root = getForegroundAppRoot()
            val pkg = root?.packageName?.toString().orEmpty()
            val items = captureScreenItems(UnifiedAgentBrain.MAX_INDEXED_NODES)
            if (UnifiedAgentBrain.isScreenContentReady(items, pkg, expectedPackage)) {
                return true
            }
            if (System.currentTimeMillis() >= deadline) return false
            kotlinx.coroutines.delay(pollIntervalMs.coerceAtLeast(50L))
        }
    }

    fun doubleTapAtCoordinates(x: Float, y: Float): Boolean {
        val first = tapAtCoordinates(x, y)
        try { Thread.sleep(90L) } catch (_: InterruptedException) {}
        val second = tapAtCoordinates(x, y)
        return first || second
    }

    /**
     * Finds an explicit Like/Heart/پسندیدن node while strictly rejecting navigation tabs
     * (Explore, Search, Home, Profile, Reels, etc.).
     */
    fun findSafeLikeNode(): AccessibilityNodeInfo? {
        for (root in getAllAppRoots()) {
            fun walk(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (n == null) return null
                if (n.isVisibleToUser && (n.isClickable || n.isFocusable)) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() > 16 && r.height() > 16) {
                        val txt = n.text?.toString()?.trim().orEmpty()
                        val desc = n.contentDescription?.toString()?.trim().orEmpty()
                        val vid = n.viewIdResourceName?.trim().orEmpty()
                        val combined = "$txt $desc".trim()
                        if (UnifiedAgentBrain.isSafeLikeCandidate(combined, vid)) {
                            return n
                        }
                    }
                }
                for (i in 0 until n.childCount) {
                    val hit = walk(n.getChild(i))
                    if (hit != null) return hit
                }
                return null
            }
            val found = walk(root)
            if (found != null) return found
        }
        return null
    }

    fun performGlobalBack(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_BACK)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Finds a visible modal/upsell dismiss button (Close, Not now, Skip, No thanks, بستن, رد کردن, etc.).
     */
    fun findDismissPopupNode(): AccessibilityNodeInfo? {
        val root = getForegroundAppRoot() ?: return null
        fun walk(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isVisibleToUser && (n.isClickable || n.isFocusable)) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16) {
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    val vid = n.viewIdResourceName?.trim().orEmpty()
                    if (UnifiedAgentBrain.isPopupDismissNode(txt, desc, vid)) {
                        return n
                    }
                }
            }
            for (i in 0 until n.childCount) {
                val hit = walk(n.getChild(i))
                if (hit != null) return hit
            }
            return null
        }
        return walk(root)
    }

    /**
     * Finds a visible Camera shutter button by contentDescription, text, or viewIdResourceName.
     */
    fun findCameraShutterNode(): AccessibilityNodeInfo? {
        val root = getForegroundAppRoot() ?: return null
        fun walk(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 24 && r.height() > 24) {
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    val vid = n.viewIdResourceName?.trim().orEmpty()
                    val combined = "$txt $desc".trim()
                    if (UnifiedAgentBrain.isCameraShutterLabel(combined, vid)) {
                        return n
                    }
                }
            }
            for (i in 0 until n.childCount) {
                val hit = walk(n.getChild(i))
                if (hit != null) return hit
            }
            return null
        }
        return walk(root)
    }

    /**
     * Returns structured visible interactive screen items with exact @x,y pixel centers
     * so resolveOrdinalElement(...) and fuzzyMatchVisibleItem(...) run on live UI trees.
     */
    fun captureScreenItems(maxItems: Int = UnifiedAgentBrain.MAX_INDEXED_NODES): List<UnifiedAgentBrain.ScreenItem> {
        val root = getForegroundAppRoot() ?: return emptyList()
        val items = mutableListOf<UnifiedAgentBrain.ScreenItem>()
        val seen = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || items.size >= maxItems) return
            if (n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16) {
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.hintText?.toString()?.trim().orEmpty() else ""
                    val rawLabel = txt.ifBlank { desc }.ifBlank { hint }.take(32).replace("\n", " ")
                    val interactive = n.isClickable || n.isFocusable || n.isEditable
                    if (interactive && rawLabel.isNotBlank()) {
                        val key = "${rawLabel.lowercase(Locale.ROOT)}@${r.centerX() / 20},${r.centerY() / 20}"
                        if (seen.add(key)) {
                            items.add(UnifiedAgentBrain.ScreenItem(rawLabel, r.centerX(), r.centerY(), n.isClickable))
                        }
                    } else if (interactive) {
                        val vid = n.viewIdResourceName
                        val shortId = vid?.substringAfterLast("/")?.take(18).orEmpty()
                        if (shortId.isNotBlank()) {
                            val key = "$shortId@${r.centerX() / 20},${r.centerY() / 20}"
                            if (seen.add(key)) {
                                items.add(UnifiedAgentBrain.ScreenItem(shortId, r.centerX(), r.centerY(), n.isClickable))
                            }
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return items
    }

    fun captureCompactScreenElements(maxItems: Int = UnifiedAgentBrain.MAX_INDEXED_NODES): String {
        val root = getForegroundAppRoot() ?: return ""
        val items = mutableListOf<String>()
        val seen = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || items.size >= maxItems) return
            if (n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16) {
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.hintText?.toString()?.trim().orEmpty() else ""
                    val rawLabel = txt.ifBlank { desc }.ifBlank { hint }.take(26).replace("\n", " ")
                    val interactive = n.isClickable || n.isFocusable || n.isEditable
                    if (interactive && rawLabel.isNotBlank()) {
                        val key = "${rawLabel.lowercase(Locale.ROOT)}@${r.centerX() / 20},${r.centerY() / 20}"
                        if (seen.add(key)) {
                            items.add("${items.size + 1}:$rawLabel@${r.centerX()},${r.centerY()}")
                        }
                    } else if (interactive) {
                        val vid = n.viewIdResourceName
                        val shortId = vid?.substringAfterLast("/")?.take(18).orEmpty()
                        if (shortId.isNotBlank()) {
                            val key = "$shortId@${r.centerX() / 20},${r.centerY() / 20}"
                            if (seen.add(key)) {
                                items.add("${items.size + 1}:[$shortId]@${r.centerX()},${r.centerY()}")
                            }
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return items.joinToString(" ")
    }

    fun performOpenUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return false
        val url = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun performHumanSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            val midX = (x1 + x2) / 2f
            val midY = (y1 + y2) / 2f
            quadTo(midX, midY, x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(120L, 1200L))
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun tapNodeWithHumanFallback(
        node: AccessibilityNodeInfo?,
        fallbackX: Float,
        fallbackY: Float
    ): Boolean {
        var cur = node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
            hops++
        }
        return performHumanTap(fallbackX, fallbackY)
    }

    fun typeTextWithClipboardFallback(
        node: AccessibilityNodeInfo?,
        text: String,
        submit: Boolean = false
    ): Boolean {
        if (node == null) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            ok = try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("jarvis_hand", text))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
                false
            }
        }
        if (ok && submit) {
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            if (!submitted) {
                submitted = tapVisibleSubmitButton()
            }
        }
        return ok
    }

    /**
     * Fallback submit helper: taps a visible Send / Search / Call / Go button if IME Enter fails.
     */
    private fun tapVisibleSubmitButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        val keywords = listOf("send", "search", "call", "go", "submit", "ارسال", "جستجو", "تماس", "تایید")
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val n = queue.removeFirst()
            visited++
            val label = buildString {
                n.text?.let { append(it).append(' ') }
                n.contentDescription?.let { append(it) }
            }.trim().lowercase()
            if (label.isNotEmpty() && keywords.any { kw -> label == kw || label.startsWith("$kw ") }) {
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val parent = n.parent
                if (parent != null && parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return false
    }

    /**
     * Hardened scroll helper (v3.0.1): tries ACTION_SCROLL_FORWARD / BACKWARD on a visible
     * scrollable node first, then falls back to dispatchGesture swipe.
     */
    fun performScrollWithFallback(direction: String): Boolean {
        val dir = direction.trim().lowercase()
        val actionId = when (dir) {
            "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        val root = rootInActiveWindow
        if (root != null) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 100) {
                val n = queue.removeFirst()
                visited++
                if (n.isScrollable && n.performAction(actionId)) return true
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.addLast(it) }
                }
            }
        }
        val (sw, sh) = getScreenDimensions()
        val cx = sw / 2f
        val cy = sh / 2f
        return when (dir) {
            "up" -> performHumanSwipe(cx, sh * 0.30f, cx, sh * 0.78f, 320L)
            "left" -> performHumanSwipe(sw * 0.22f, cy, sw * 0.80f, cy, 320L)
            "right" -> performHumanSwipe(sw * 0.80f, cy, sw * 0.22f, cy, 320L)
            else -> performHumanSwipe(cx, sh * 0.78f, cx, sh * 0.28f, 320L)
        }
    }

    /**
     * Direct zero-vision text typing (v3.0.2).
     * 1. Checks currently focused input (FOCUS_INPUT / isEditable).
     * 2. Otherwise finds the first visible editable node OR Chrome-style search box
     *    ("Search Google or type URL"), taps/focuses it, waits 200ms, re-fetches focus,
     *    and executes ACTION_SET_TEXT with automatic clipboard ACTION_PASTE fallback.
     */
    suspend fun directTypeTextSuspend(text: String, submit: Boolean = false): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "No active window (Accessibility root is null)"

        // Step 1: already focused editable node?
        var target: AccessibilityNodeInfo? = try {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }?.takeIf { it.isEditable }

        // Step 2: first visible editable node or search-box placeholder (e.g. Chrome omnibox)
        if (target == null) {
            val candidate = findEditableOrSearchBox(root)
                ?: return false to "No editable or search box found on screen"

            if (candidate.isEditable) {
                target = candidate
            } else {
                val rect = android.graphics.Rect()
                candidate.getBoundsInScreen(rect)
                val tapped = tapNodeWithHumanFallback(candidate, rect.exactCenterX(), rect.exactCenterY())
                if (!tapped) {
                    return false to "Found search box but could not tap it"
                }
                kotlinx.coroutines.delay(200L)
                val refreshedRoot = rootInActiveWindow
                target = try {
                    refreshedRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                } catch (_: Exception) {
                    null
                }?.takeIf { it.isEditable }
                    ?: refreshedRoot?.let { findEditableOrSearchBox(it) }
                    ?: candidate
            }
        }

        // Step 3: set text with clipboard paste fallback
        val ok = typeTextWithClipboardFallback(target, text, submit)
        return if (ok) {
            true to "Typed '$text'"
        } else {
            false to "Both ACTION_SET_TEXT and clipboard paste failed on target node"
        }
    }

    private fun findEditableOrSearchBox(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var firstEditable: AccessibilityNodeInfo? = null
        var firstSearchBox: AccessibilityNodeInfo? = null
        var visited = 0
        while (queue.isNotEmpty() && visited < 200) {
            val n = queue.removeFirst()
            visited++
            if (n.isVisibleToUser) {
                if (firstEditable == null && n.isEditable) {
                    firstEditable = n
                    break
                }
                if (firstSearchBox == null) {
                    val t = n.text?.toString().orEmpty()
                    val d = n.contentDescription?.toString().orEmpty()
                    val vid = n.viewIdResourceName.orEmpty()
                    if (isSearchBoxHint(t, d, vid)) {
                        firstSearchBox = n
                    }
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return firstEditable ?: firstSearchBox
    }

    /**
     * Suspend wrapper around API 30+ AccessibilityService.takeScreenshot() (zero MediaProjection prompt).
     */
    suspend fun captureScreenBase64Suspend(timeoutMs: Long = 3_500L): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
                captureScreenBase64 { b64 ->
                    if (cont.isActive) cont.resumeWith(Result.success(b64))
                }
            }
        }
    }

    fun doubleTapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val p1 = Path().apply { moveTo(x, y) }
            val p2 = Path().apply { moveTo(x, y) }
            val s1 = GestureDescription.StrokeDescription(p1, 0L, 45L)
            val s2 = GestureDescription.StrokeDescription(p2, 110L, 45L)
            val gd = GestureDescription.Builder().addStroke(s1).addStroke(s2).build()
            dispatchGesture(gd, null, null)
        }.getOrDefault(false)
    }

    fun longPressAt(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(450L, 2_000L))
            val gd = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gd, null, null)
        }.getOrDefault(false)
    }

    fun drag(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 450L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(150L, 1_500L))
            val gd = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gd, null, null)
        }.getOrDefault(false)
    }

    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
}
