package com.sajjad.jarvis

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Pure-Kotlin state machine governing Floating HUD visibility, auto-hide, pinning,
 * master enable switch, and mic-level updates. Unit-tested directly on JVM.
 */
class OverlayVisibilityStateMachine(
    overlayEnabled: Boolean = true,
    overlayPinned: Boolean = false
) {
    enum class OverlayAction {
        SHOW,
        SCHEDULE_AUTO_HIDE,
        HIDE_IMMEDIATE,
        KEEP_AS_IS
    }

    companion object {
        const val STANDBY_AUTO_HIDE_MS = 2500L

        private val STANDBY_STATES = setOf(
            "standby",
            "paused",
            "sleep",
            "sleeping",
            "idle",
            "active",
            "muted",
            "listening_wake"
        )

        fun isStandbyState(state: String): Boolean {
            return state.trim().lowercase(Locale.ROOT) in STANDBY_STATES
        }
    }

    var overlayEnabled: Boolean = overlayEnabled
        private set
    var overlayPinned: Boolean = overlayPinned
        private set
    var isMainActivityForeground: Boolean = false
        private set
    var isVisible: Boolean = false
        private set
    var currentState: String = "standby"
        private set
    var autoHideScheduled: Boolean = false
        private set
    var manuallyDismissedInStandby: Boolean = false
        private set

    fun onStateUpdate(rawState: String): OverlayAction {
        val norm = rawState.trim().lowercase(Locale.ROOT).ifBlank { "standby" }
        currentState = norm

        if (!overlayEnabled || isMainActivityForeground) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }

        if (isStandbyState(norm)) {
            if (overlayPinned && !manuallyDismissedInStandby) {
                isVisible = true
                autoHideScheduled = false
                return OverlayAction.SHOW
            }
            if (isVisible) {
                if (!autoHideScheduled) {
                    autoHideScheduled = true
                    return OverlayAction.SCHEDULE_AUTO_HIDE
                }
                // Never reset or cancel an active standby auto-hide timer on repeated updates
                return OverlayAction.KEEP_AS_IS
            }
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }

        // Active conversation / thinking / speaking / vision / recording state
        manuallyDismissedInStandby = false
        autoHideScheduled = false
        isVisible = true
        return OverlayAction.SHOW
    }

    fun onMicLevel(): Boolean {
        // Never show overlay or alter auto-hide timers on mic amplitude ticks
        return isVisible && overlayEnabled && !isMainActivityForeground
    }

    fun onOverlayEnabledChanged(enabled: Boolean): OverlayAction {
        overlayEnabled = enabled
        if (!enabled) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        manuallyDismissedInStandby = false
        if (isMainActivityForeground) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        if (isStandbyState(currentState)) {
            return if (overlayPinned) {
                isVisible = true
                autoHideScheduled = false
                OverlayAction.SHOW
            } else {
                isVisible = false
                autoHideScheduled = false
                OverlayAction.HIDE_IMMEDIATE
            }
        }
        isVisible = true
        autoHideScheduled = false
        return OverlayAction.SHOW
    }

    fun onPinnedChanged(pinned: Boolean): OverlayAction {
        overlayPinned = pinned
        if (!overlayEnabled || isMainActivityForeground) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        if (pinned) {
            manuallyDismissedInStandby = false
            autoHideScheduled = false
            isVisible = true
            return OverlayAction.SHOW
        }
        if (isStandbyState(currentState)) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        return OverlayAction.KEEP_AS_IS
    }

    fun onMainActivityForegroundChanged(foreground: Boolean): OverlayAction {
        isMainActivityForeground = foreground
        if (foreground || !overlayEnabled) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        if (isStandbyState(currentState)) {
            return if (overlayPinned && !manuallyDismissedInStandby) {
                isVisible = true
                autoHideScheduled = false
                OverlayAction.SHOW
            } else {
                isVisible = false
                autoHideScheduled = false
                OverlayAction.HIDE_IMMEDIATE
            }
        }
        isVisible = true
        autoHideScheduled = false
        return OverlayAction.SHOW
    }

    fun onManualDismiss(): OverlayAction {
        manuallyDismissedInStandby = true
        isVisible = false
        autoHideScheduled = false
        return OverlayAction.HIDE_IMMEDIATE
    }

    fun onAutoHideFired(): OverlayAction {
        if (overlayEnabled && !isMainActivityForeground && overlayPinned && !manuallyDismissedInStandby) {
            autoHideScheduled = false
            return OverlayAction.KEEP_AS_IS
        }
        isVisible = false
        autoHideScheduled = false
        return OverlayAction.HIDE_IMMEDIATE
    }

    fun onTextUpdate(): OverlayAction {
        if (!overlayEnabled || isMainActivityForeground) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        if (isStandbyState(currentState) && (!overlayPinned || manuallyDismissedInStandby)) {
            return OverlayAction.KEEP_AS_IS
        }
        autoHideScheduled = false
        isVisible = true
        return OverlayAction.SHOW
    }

    fun onExplicitShowRequest(): OverlayAction {
        if (!overlayEnabled || isMainActivityForeground) {
            isVisible = false
            autoHideScheduled = false
            return OverlayAction.HIDE_IMMEDIATE
        }
        if (isStandbyState(currentState) && !overlayPinned) {
            return OverlayAction.KEEP_AS_IS
        }
        manuallyDismissedInStandby = false
        autoHideScheduled = false
        isVisible = true
        return OverlayAction.SHOW
    }
}

/**
 * Pillar 3: Rock-Solid Floating Live HUD Overlay
 *
 * Main-thread serialized, persistent WindowManager overlay with strict state machine:
 * - Honors `overlay_enabled` (default true) and `overlay_pinned` (default false)
 * - NEVER shows on STANDBY when unpinned; schedules a single un-resettable 2500ms auto-hide when transitioning to STANDBY
 * - `updateMicLevel` only animates when visible and never calls show() or cancels auto-hide
 * - Supports instant hide on Settings toggle and swipe-up / X dismiss at any time
 */
class JarvisOverlayManager(private val context: Context) {

    companion object {
        private const val TAG = "JarvisOverlayManager"
        const val PREFS_NAME = "jarvis_settings"
        const val PREF_OVERLAY_ENABLED = "overlay_enabled"
        const val PREF_OVERLAY_PINNED = "overlay_pinned"
        const val PREF_PIN_HUD = "pin_floating_hud"
        const val ACTION_OVERLAY_CONFIG_CHANGED = "com.sajjad.jarvis.OVERLAY_CONFIG_CHANGED"

        @Volatile
        var instance: JarvisOverlayManager? = null
            private set

        @Volatile
        var isMainActivityForeground: Boolean = false

        @Volatile
        var isEnabled: Boolean = true

        fun init(context: Context): JarvisOverlayManager {
            val existing = instance
            if (existing != null) return existing
            val created = JarvisOverlayManager(context.applicationContext)
            instance = created
            return created
        }

        fun readOverlayEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean(PREF_OVERLAY_ENABLED, true)
            isEnabled = enabled
            return enabled
        }

        fun readOverlayPinned(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(PREF_OVERLAY_PINNED, prefs.getBoolean(PREF_PIN_HUD, false))
        }
    }

    @Volatile
    private var masterOverlayEnabled: Boolean = readOverlayEnabled(context)

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateMachine = OverlayVisibilityStateMachine(
        overlayEnabled = masterOverlayEnabled,
        overlayPinned = readOverlayPinned(context)
    )

    private var overlayView: LinearLayout? = null
    private var orbView: MiniVoiceOrbView? = null
    private var subtitleText: TextView? = null
    private var latestSubtitleText: String = "J.A.R.V.I.S. Online"
    private var latestOrbColor: Int = Color.parseColor("#00E5FF")

    private var isAttached = false
    private var currentLayoutFlags: Int = 0
    private var configReceiverRegistered = false

    private val hideRunnable = Runnable {
        performAutoHide()
    }

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val freshEnabled = readOverlayEnabled(context)
            masterOverlayEnabled = freshEnabled
            isEnabled = freshEnabled
            if (!freshEnabled) {
                detachImmediate()
            } else {
                syncPreferencesFromStorage()
            }
        }
    }

    init {
        instance = this
        isEnabled = masterOverlayEnabled
        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_OVERLAY_CONFIG_CHANGED)
                addAction(JarvisVoiceService.ACTION_OVERLAY_SETTINGS_CHANGED)
            }
            ContextCompat.registerReceiver(context, configReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            configReceiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun runOnMain(immediateIfMain: Boolean = true, block: () -> Unit) {
        if (immediateIfMain && Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    // -------------------------------------------------------------------------
    // Mini Voice Orb View
    // -------------------------------------------------------------------------

    class MiniVoiceOrbView(context: Context) : View(context) {
        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#00E5FF")
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#4000E5FF")
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#00E5FF")
        }

        private var amplitude: Float = 0f
        private var targetColor: Int = Color.parseColor("#00E5FF")

        fun setAmplitude(amp: Float) {
            amplitude = amp.coerceIn(0f, 1f)
            invalidate()
        }

        fun setStateColor(color: Int) {
            targetColor = color
            centerPaint.color = targetColor
            barPaint.color = targetColor
            val alpha = (Color.alpha(targetColor) * 0.25f).toInt().coerceIn(20, 80)
            haloPaint.color = Color.argb(
                alpha,
                Color.red(targetColor),
                Color.green(targetColor),
                Color.blue(targetColor)
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val h = height.toFloat()
            val cy = h / 2f

            val orbRadius = 6.5f * d
            val orbCx = orbRadius + 2f * d
            val dynamicHalo = orbRadius + (orbRadius * 0.85f * amplitude)
            canvas.drawCircle(orbCx, cy, dynamicHalo, haloPaint)
            val coreRadius = orbRadius * 0.7f + (orbRadius * 0.3f * amplitude)
            canvas.drawCircle(orbCx, cy, coreRadius, centerPaint)

            val barW = 2.5f * d
            val barSpacing = 2.5f * d
            val startX = orbCx + orbRadius + 5f * d

            val barMultipliers = floatArrayOf(0.6f, 1.0f, 0.75f)
            val baseH = 3.5f * d
            val maxH = 15f * d

            for (i in 0 until 3) {
                val bx = startX + i * (barW + barSpacing)
                val curH = (baseH + (maxH - baseH) * amplitude * barMultipliers[i]).coerceIn(baseH, maxH)
                val top = cy - curH / 2f
                val bottom = cy + curH / 2f
                canvas.drawRoundRect(bx, top, bx + barW, bottom, barW / 2f, barW / 2f, barPaint)
            }
        }
    }

    private fun canDraw(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun isOverlayEnabled(): Boolean {
        val enabled = readOverlayEnabled(context)
        masterOverlayEnabled = enabled
        isEnabled = enabled
        if (enabled != stateMachine.overlayEnabled) {
            stateMachine.onOverlayEnabledChanged(enabled)
        }
        return enabled
    }

    fun isPinned(): Boolean {
        val pinned = readOverlayPinned(context)
        if (pinned != stateMachine.overlayPinned) {
            stateMachine.onPinnedChanged(pinned)
        }
        return pinned
    }

    private fun getStatusBarHeight(): Int {
        val resourceId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) context.resources.getDimensionPixelSize(resourceId) else (28 * context.resources.displayMetrics.density).toInt()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayView(): LinearLayout {
        val density = context.resources.displayMetrics.density

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (14 * density).toInt(),
                (7 * density).toInt(),
                (14 * density).toInt(),
                (7 * density).toInt()
            )

            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f * density
                setColor(Color.parseColor("#EB08131F"))
                setStroke((1.5f * density).toInt(), Color.parseColor("#9900E5FF"))
            }

            setOnClickListener {
                val service = JarvisVoiceService.instance
                if (service?.isTtsSpeaking == true || service?.acousticState == JarvisVoiceService.AcousticState.SPEAKING) {
                    Log.i(TAG, "HUD pill tapped during speaking: Triggering Hard Stop!")
                    service.triggerHardStop(speakAck = true, isFa = false)
                } else if (com.sajjad.jarvis.VoiceRecorderEngine.isRecording) {
                    Log.i(TAG, "HUD pill tapped during voice memo: Stopping voice recorder!")
                    com.sajjad.jarvis.VoiceRecorderEngine.stopRecording(context)
                } else if (com.sajjad.jarvis.live.LiveAudioSessionManager.isActive) {
                    Log.i(TAG, "HUD pill tapped during live audio listening: Stopping and asking!")
                    com.sajjad.jarvis.live.LiveAudioSessionManager.stopAndAsk(context)
                } else if (com.sajjad.jarvis.live.LiveScreenWatcher.isActive) {
                    Log.i(TAG, "HUD pill tapped during live screen watching: Stopping screen watch!")
                    com.sajjad.jarvis.live.LiveScreenWatcher.stopWatching(context)
                } else {
                    dismissManually()
                }
            }

            // Swipe-up gesture anywhere on pill to dismiss off-screen immediately
            var downY = 0f
            var downX = 0f
            var swipedAway = false
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.rawY
                        downX = event.rawX
                        swipedAway = false
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.rawY - downY
                        if (dy < 0f) {
                            v.translationY = dy.coerceAtLeast(-64f * density)
                        }
                        if (dy < -24f * density) {
                            swipedAway = true
                            dismissManually()
                            true
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (swipedAway) {
                            true
                        } else {
                            v.animate().translationY(0f).setDuration(100).start()
                            val dx = Math.abs(event.rawX - downX)
                            val dy = Math.abs(event.rawY - downY)
                            if (event.actionMasked == MotionEvent.ACTION_UP && dx < 12f * density && dy < 12f * density) {
                                v.performClick()
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }

        val orb = MiniVoiceOrbView(context).apply {
            setStateColor(latestOrbColor)
        }
        val orbWidth = (36 * density).toInt()
        val orbHeight = (22 * density).toInt()
        val orbParams = LinearLayout.LayoutParams(orbWidth, orbHeight).apply {
            marginEnd = (10 * density).toInt()
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(orb, orbParams)
        orbView = orb

        val tv = TextView(context).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#E0F7FA"))
            textSize = 12f
            typeface = Typeface.SANS_SERIF
            text = latestSubtitleText
        }
        val textParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(tv, textParams)
        subtitleText = tv

        return container
    }

    private fun getLayoutParams(isTouchable: Boolean): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        if (!isTouchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        currentLayoutFlags = flags

        val topMargin = getStatusBarHeight() + (12 * density).toInt()

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topMargin
        }
    }

    private fun applyAction(action: OverlayVisibilityStateMachine.OverlayAction) {
        if (!readOverlayEnabled(context) || !isEnabled) {
            stateMachine.onOverlayEnabledChanged(false)
            detachWindowImmediateInternal()
            return
        }
        when (action) {
            OverlayVisibilityStateMachine.OverlayAction.SHOW -> showOverlayInternal()
            OverlayVisibilityStateMachine.OverlayAction.SCHEDULE_AUTO_HIDE -> scheduleAutoHideInternal(OverlayVisibilityStateMachine.STANDBY_AUTO_HIDE_MS)
            OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE -> hideImmediateInternal()
            OverlayVisibilityStateMachine.OverlayAction.KEEP_AS_IS -> Unit
        }
    }

    private fun detachWindowImmediateInternal() {
        mainHandler.removeCallbacks(hideRunnable)
        val view = overlayView
        if (view != null) {
            runCatching { view.animate().cancel() }
            view.alpha = 0f
            view.translationY = 0f
            view.visibility = View.GONE
            if (isAttached) {
                val removedImmediate = runCatching {
                    windowManager?.removeViewImmediate(view)
                }.isSuccess
                if (!removedImmediate) {
                    runCatching { windowManager?.removeView(view) }
                }
            }
        }
        isAttached = false
        overlayView = null
        orbView = null
        subtitleText = null
    }

    fun detachImmediate() {
        masterOverlayEnabled = false
        isEnabled = false
        stateMachine.onOverlayEnabledChanged(false)
        mainHandler.removeCallbacks(hideRunnable)
        runOnMain {
            detachWindowImmediateInternal()
        }
    }

    private fun showOverlayInternal() {
        if (!readOverlayEnabled(context) || !masterOverlayEnabled || !stateMachine.overlayEnabled || isMainActivityForeground || !canDraw() || windowManager == null) {
            if (!readOverlayEnabled(context) || !masterOverlayEnabled) {
                detachWindowImmediateInternal()
            } else {
                hideImmediateInternal()
            }
            return
        }
        mainHandler.removeCallbacks(hideRunnable)

        val view = overlayView ?: createOverlayView().also { overlayView = it }

        if (!isAttached) {
            try {
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.scaleX = 0.85f
                view.scaleY = 0.85f
                view.translationY = 0f
                windowManager.addView(view, getLayoutParams(isTouchable = true))
                isAttached = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding overlay to WindowManager: ${e.message}")
                return
            }
        } else if (view.visibility != View.VISIBLE || (currentLayoutFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
            view.visibility = View.VISIBLE
            view.translationY = 0f
            try {
                windowManager.updateViewLayout(view, getLayoutParams(isTouchable = true))
            } catch (_: Exception) {}
        }

        view.animate().cancel()
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(180)
            .setListener(null)
            .start()
    }

    private fun hideImmediateInternal() {
        mainHandler.removeCallbacks(hideRunnable)
        if (!readOverlayEnabled(context) || !masterOverlayEnabled) {
            detachWindowImmediateInternal()
            return
        }
        val view = overlayView ?: return
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = 0f
        view.visibility = View.GONE
        if (isAttached) {
            try {
                windowManager?.updateViewLayout(view, getLayoutParams(isTouchable = false))
            } catch (_: Exception) {}
        }
    }

    private fun fadeOutAndHideInternal() {
        mainHandler.removeCallbacks(hideRunnable)
        val view = overlayView ?: return
        if (!isAttached || view.visibility != View.VISIBLE) {
            hideImmediateInternal()
            return
        }

        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .scaleX(0.85f)
            .scaleY(0.85f)
            .setDuration(220)
            .setListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (canceled && stateMachine.isVisible && stateMachine.overlayEnabled && masterOverlayEnabled && !isMainActivityForeground) {
                        return
                    }
                    if (!masterOverlayEnabled || !readOverlayEnabled(context)) {
                        detachWindowImmediateInternal()
                        return
                    }
                    view.visibility = View.GONE
                    view.translationY = 0f
                    try {
                        if (isAttached) {
                            windowManager?.updateViewLayout(view, getLayoutParams(isTouchable = false))
                        }
                    } catch (_: Exception) {}
                }
            })
            .start()
    }

    private fun scheduleAutoHideInternal(delayMs: Long) {
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, delayMs)
    }

    // -------------------------------------------------------------------------
    // Public State Management API (All Main-Thread Serialized)
    // -------------------------------------------------------------------------

    fun setMainActivityForeground(foreground: Boolean) {
        isMainActivityForeground = foreground
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        isEnabled = enabledNow
        if (!enabledNow) {
            detachImmediate()
            return
        }
        runOnMain {
            val enabled = readOverlayEnabled(context)
            masterOverlayEnabled = enabled
            isEnabled = enabled
            stateMachine.onOverlayEnabledChanged(enabled)
            isPinned()
            if (!enabled) {
                detachWindowImmediateInternal()
                return@runOnMain
            }
            applyAction(stateMachine.onMainActivityForegroundChanged(foreground))
        }
    }

    fun onBackgrounded() {
        if (!readOverlayEnabled(context)) {
            detachImmediate()
            return
        }
        setMainActivityForeground(false)
    }

    fun setOverlayEnabled(enabled: Boolean) {
        masterOverlayEnabled = enabled
        isEnabled = enabled
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_OVERLAY_ENABLED, enabled).commit()
        runOnMain {
            isPinned()
            val action = stateMachine.onOverlayEnabledChanged(enabled)
            if (!enabled) {
                detachWindowImmediateInternal()
            } else {
                applyAction(action)
            }
        }
    }

    fun setPinned(pinned: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(PREF_OVERLAY_PINNED, pinned)
            .putBoolean(PREF_PIN_HUD, pinned)
            .commit()
        if (!readOverlayEnabled(context)) {
            detachImmediate()
            return
        }
        runOnMain {
            val enabled = readOverlayEnabled(context)
            masterOverlayEnabled = enabled
            isEnabled = enabled
            stateMachine.onOverlayEnabledChanged(enabled)
            if (!enabled) {
                detachWindowImmediateInternal()
                return@runOnMain
            }
            applyAction(stateMachine.onPinnedChanged(pinned))
        }
    }

    fun syncPreferencesFromStorage() {
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        isEnabled = enabledNow
        if (!enabledNow) {
            detachImmediate()
            return
        }
        runOnMain {
            val enabled = readOverlayEnabled(context)
            masterOverlayEnabled = enabled
            isEnabled = enabled
            val pinned = readOverlayPinned(context)
            val action = stateMachine.onOverlayEnabledChanged(enabled)
            if (!enabled) {
                detachWindowImmediateInternal()
            } else {
                applyAction(action)
                applyAction(stateMachine.onPinnedChanged(pinned))
            }
        }
    }

    fun attach() {
        if (!readOverlayEnabled(context)) {
            detachImmediate()
            return
        }
        showOverlay()
    }

    fun show() {
        if (!readOverlayEnabled(context)) {
            detachImmediate()
            return
        }
        showOverlay()
    }

    fun showOverlay() {
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        isEnabled = enabledNow
        if (!enabledNow) {
            detachImmediate()
            return
        }
        runOnMain {
            if (!readOverlayEnabled(context) || !masterOverlayEnabled) {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
                return@runOnMain
            }
            isPinned()
            applyAction(stateMachine.onExplicitShowRequest())
        }
    }

    fun showTransientNotice(text: String, durationMs: Long = 4500L) {
        if (text.isBlank()) return
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        if (!enabledNow) {
            runOnMain {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
            }
            return
        }
        runOnMain {
            if (!readOverlayEnabled(context) || !masterOverlayEnabled || isMainActivityForeground) {
                stateMachine.onOverlayEnabledChanged(readOverlayEnabled(context))
                if (!readOverlayEnabled(context) || !masterOverlayEnabled) {
                    detachWindowImmediateInternal()
                } else {
                    hideImmediateInternal()
                }
                return@runOnMain
            }
            latestSubtitleText = text.trim()
            latestOrbColor = Color.parseColor("#FFB300")
            subtitleText?.text = latestSubtitleText
            orbView?.setStateColor(latestOrbColor)
            showOverlayInternal()
            if (!isPinned()) {
                scheduleAutoHideInternal(durationMs)
            }
        }
    }

    fun dismissManually() {
        runOnMain {
            applyAction(stateMachine.onManualDismiss())
        }
    }

    fun hideOverlay() {
        runOnMain {
            if (isPinned() && isOverlayEnabled() && !isMainActivityForeground &&
                !OverlayVisibilityStateMachine.isStandbyState(stateMachine.currentState)
            ) {
                return@runOnMain
            }
            if (stateMachine.onAutoHideFired() == OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE) {
                fadeOutAndHideInternal()
            }
        }
    }

    private fun performAutoHide() {
        if (stateMachine.onAutoHideFired() == OverlayVisibilityStateMachine.OverlayAction.HIDE_IMMEDIATE) {
            fadeOutAndHideInternal()
        }
    }

    fun scheduleAutoHide(delayMs: Long = OverlayVisibilityStateMachine.STANDBY_AUTO_HIDE_MS) {
        runOnMain {
            isOverlayEnabled()
            isPinned()
            if (isPinned() || !isOverlayEnabled() || isMainActivityForeground) {
                if (!isOverlayEnabled() || isMainActivityForeground) {
                    hideImmediateInternal()
                }
                return@runOnMain
            }
            if (!stateMachine.autoHideScheduled && overlayView?.visibility == View.VISIBLE) {
                scheduleAutoHideInternal(delayMs)
            }
        }
    }

    /**
     * Temporarily hide HUD during zero-popup screen capture so the HUD pill itself is not captured.
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        runOnMain {
            val view = overlayView ?: return@runOnMain
            if (hidden) {
                view.alpha = 0f
            } else if (view.visibility == View.VISIBLE && isOverlayEnabled() && !isMainActivityForeground) {
                view.alpha = 1f
            }
        }
    }

    fun updateVoiceRecorderPill(text: String) {
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        if (!enabledNow) {
            runOnMain {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
            }
            return
        }
        runOnMain {
            if (!readOverlayEnabled(context) || !masterOverlayEnabled || isMainActivityForeground) {
                hideImmediateInternal()
                return@runOnMain
            }
            latestSubtitleText = text.trim()
            latestOrbColor = Color.parseColor("#FF1744")
            subtitleText?.text = latestSubtitleText
            orbView?.setStateColor(latestOrbColor)
            applyAction(stateMachine.onStateUpdate("voice_recording"))
        }
    }

    fun updateState(state: String, text: String? = null) {
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        isEnabled = enabledNow
        if (!enabledNow) {
            detachImmediate()
            return
        }
        runOnMain {
            val freshEnabled = readOverlayEnabled(context)
            masterOverlayEnabled = freshEnabled
            isEnabled = freshEnabled
            if (!freshEnabled) {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
                return@runOnMain
            }
            stateMachine.onOverlayEnabledChanged(true)
            isPinned()
            val norm = state.trim().lowercase(Locale.ROOT)
            if (text != null && text.isNotBlank()) {
                latestSubtitleText = text.trim()
                subtitleText?.text = latestSubtitleText
            } else if (OverlayVisibilityStateMachine.isStandbyState(norm) &&
                (latestSubtitleText == "Listening..." || latestSubtitleText == "گوش می‌دهم...")
            ) {
                latestSubtitleText = "Standby"
                subtitleText?.text = latestSubtitleText
            }
            val stateColor = when (norm) {
                "listening", "listening_cmd", "active_conversation", "live_audio_listening" -> {
                    Color.parseColor("#00E5FF")
                }
                "thinking", "processing", "vision", "vision_camera", "vision_screen", "live_screen_watching" -> {
                    Color.parseColor("#FFB300")
                }
                "speaking" -> {
                    Color.parseColor("#00E676")
                }
                "voice_recording" -> {
                    Color.parseColor("#FF1744")
                }
                "agent_working" -> {
                    Color.parseColor("#00B0FF")
                }
                else -> {
                    Color.parseColor("#78909C")
                }
            }
            latestOrbColor = stateColor
            orbView?.setStateColor(stateColor)
            applyAction(stateMachine.onStateUpdate(norm))
        }
    }

    fun updateText(text: String) {
        if (text.isBlank()) return
        val enabledNow = readOverlayEnabled(context)
        masterOverlayEnabled = enabledNow
        if (!enabledNow) {
            runOnMain {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
            }
            return
        }
        runOnMain {
            val freshEnabled = readOverlayEnabled(context)
            masterOverlayEnabled = freshEnabled
            if (!freshEnabled) {
                stateMachine.onOverlayEnabledChanged(false)
                detachWindowImmediateInternal()
                return@runOnMain
            }
            stateMachine.onOverlayEnabledChanged(true)
            isPinned()
            latestSubtitleText = text.trim()
            subtitleText?.text = latestSubtitleText
            applyAction(stateMachine.onTextUpdate())
        }
    }

    fun updateMicLevel(level: Float) {
        if (!readOverlayEnabled(context) || !masterOverlayEnabled || !stateMachine.overlayEnabled) {
            if (!readOverlayEnabled(context)) {
                detachImmediate()
            }
            return
        }
        val view = overlayView ?: return
        if (view.visibility != View.VISIBLE || !stateMachine.onMicLevel()) return
        runOnMain {
            if (masterOverlayEnabled && readOverlayEnabled(context) && overlayView?.visibility == View.VISIBLE && stateMachine.onMicLevel()) {
                orbView?.setAmplitude(level)
            }
        }
    }

    fun updateAmplitude(normAmp: Float) {
        updateMicLevel(normAmp)
    }

    fun destroy() {
        if (configReceiverRegistered) {
            runCatching { context.unregisterReceiver(configReceiver) }
            configReceiverRegistered = false
        }
        runOnMain {
            detachWindowImmediateInternal()
        }
    }
}
