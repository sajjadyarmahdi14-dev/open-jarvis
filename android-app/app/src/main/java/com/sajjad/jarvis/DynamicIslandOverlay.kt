package com.sajjad.jarvis

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Sleek Dynamic Island / Notch Pill Overlay (v5.0.0 Phase 1).
 *
 * Inspired by Skydive & Nixi:
 * - Pure-Canvas floating pill anchored cleanly at top-center.
 * - Smooth 200 ms animated width & state transitions.
 * - IMPORTANT_FOR_ACCESSIBILITY_NO so it never pollutes ScreenSnapshotBuilder.
 * - Tap to pause/stop immediately; safe teardown on service destroy.
 */
object DynamicIslandOverlay {

    const val TRANSITION_MS = 200L
    const val DONE_AUTO_COLLAPSE_MS = 1_500L
    const val ERROR_AUTO_COLLAPSE_MS = 2_400L

    enum class IslandState {
        IDLE,
        LISTENING,
        WORKING,
        SPEAKING,
        DONE,
        ERROR
    }

    data class IslandSnapshot(
        val state: IslandState,
        val caption: String,
        val targetWidthDp: Float,
        val autoCollapseMs: Long?
    )

    /** Pure-JVM state transition model used by both the Canvas View and unit tests. */
    fun resolveSnapshot(
        state: IslandState,
        rawCaption: String = "",
        isFa: Boolean = false
    ): IslandSnapshot {
        val defaultCaption = when (state) {
            IslandState.IDLE -> ""
            IslandState.LISTENING -> if (isFa) "در حال گوش دادن..." else "Listening..."
            IslandState.WORKING -> if (isFa) "در حال بررسی صفحه..." else "Checking screen..."
            IslandState.SPEAKING -> if (isFa) "در حال پاسخ..." else "Speaking..."
            IslandState.DONE -> if (isFa) "انجام شد" else "Done"
            IslandState.ERROR -> if (isFa) "خطا رخ داد" else "Something went wrong"
        }
        val sanitizedCaption = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(rawCaption)
        val cleanCaption = sanitizedCaption.trim()
            .takeUnless { UnifiedAgentBrain.isNullLikePlaceholder(it) }
            .orEmpty()
            .ifBlank { defaultCaption }
            .take(34)
        val widthDp = when (state) {
            IslandState.IDLE -> 44f
            IslandState.LISTENING -> 212f
            IslandState.WORKING -> 236f
            IslandState.SPEAKING -> 196f
            IslandState.DONE -> 152f
            IslandState.ERROR -> 230f
        }
        val collapseMs = when (state) {
            IslandState.DONE -> DONE_AUTO_COLLAPSE_MS
            IslandState.ERROR -> ERROR_AUTO_COLLAPSE_MS
            else -> null
        }
        return IslandSnapshot(
            state = state,
            caption = cleanCaption,
            targetWidthDp = widthDp,
            autoCollapseMs = collapseMs
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeView: IslandPillView? = null
    @Volatile private var activeWm: WindowManager? = null
    @Volatile private var activeLp: WindowManager.LayoutParams? = null
    @Volatile private var currentState: IslandState = IslandState.IDLE
    @Volatile var onStopRequested: (() -> Unit)? = null

    private val autoCollapseRunnable = Runnable {
        activeView?.applySnapshot(resolveSnapshot(IslandState.IDLE))
        currentState = IslandState.IDLE
    }

    fun getCurrentState(): IslandState = currentState

    fun show(
        context: Context,
        state: IslandState,
        caption: String = "",
        isFa: Boolean = false
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            return
        }
        val appCtx = context.applicationContext
        val snapshot = resolveSnapshot(state, caption, isFa)
        currentState = state

        mainHandler.post {
            try {
                mainHandler.removeCallbacks(autoCollapseRunnable)
                val wm = activeWm ?: (appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).also {
                    activeWm = it
                }
                val view = activeView ?: IslandPillView(appCtx) {
                    onStopRequested?.invoke()
                    hide()
                }.also { created ->
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        dp(appCtx, 38f).roundToInt(),
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        } else {
                            @Suppress("DEPRECATION")
                            WindowManager.LayoutParams.TYPE_PHONE
                        },
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = dp(appCtx, 4f).roundToInt()
                    }
                    created.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    wm.addView(created, lp)
                    activeView = created
                    activeLp = lp
                }

                view.applySnapshot(snapshot)
                snapshot.autoCollapseMs?.let { delayMs ->
                    mainHandler.postDelayed(autoCollapseRunnable, delayMs)
                }
            } catch (_: Throwable) {
                // Keep service resilient if overlay window token disappears.
            }
        }
    }

    fun hide() {
        currentState = IslandState.IDLE
        mainHandler.post {
            try {
                mainHandler.removeCallbacks(autoCollapseRunnable)
                activeView?.stopAnimations()
                val view = activeView
                val wm = activeWm
                if (view != null && wm != null) {
                    try {
                        wm.removeViewImmediate(view)
                    } catch (_: Throwable) {
                        try { wm.removeView(view) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {
            } finally {
                activeView = null
                activeLp = null
                activeWm = null
            }
        }
    }

    private fun dp(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    private class IslandPillView(
        context: Context,
        private val onTap: () -> Unit
    ) : View(context) {

        private val density = context.resources.displayMetrics.density
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(236, 11, 14, 20)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 56, 189, 248)
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(34, 211, 238)
            style = Paint.Style.FILL
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(34, 211, 238)
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(241, 245, 249)
            textSize = 12.5f * density
            isFakeBoldText = true
        }
        private val pillRect = RectF()
        private val arcRect = RectF()

        private var snapshot = resolveSnapshot(IslandState.IDLE)
        private var currentWidthPx = 84f * density
        private var phase = 0f
        private var widthAnimator: ValueAnimator? = null
        private var pulseAnimator: ValueAnimator? = null

        init {
            isClickable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { onTap() }
            startPulseLoop()
        }

        fun applySnapshot(next: IslandSnapshot) {
            snapshot = next
            val targetPx = next.targetWidthDp * density
            borderPaint.color = when (next.state) {
                IslandState.DONE -> Color.argb(140, 34, 197, 94)
                IslandState.SPEAKING -> Color.argb(140, 16, 185, 129)
                IslandState.ERROR -> Color.argb(150, 245, 158, 11)
                else -> Color.argb(100, 56, 189, 248)
            }
            widthAnimator?.cancel()
            widthAnimator = ValueAnimator.ofFloat(currentWidthPx, targetPx).apply {
                duration = TRANSITION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    currentWidthPx = anim.animatedValue as Float
                    requestLayout()
                    invalidate()
                }
                start()
            }
            invalidate()
        }

        private fun startPulseLoop() {
            pulseAnimator?.cancel()
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_100L
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopAnimations() {
            widthAnimator?.cancel()
            pulseAnimator?.cancel()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = currentWidthPx.roundToInt().coerceAtLeast((72f * density).roundToInt())
            val h = (34f * density).roundToInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 1.5f * density
            val r = (h - pad * 2f) / 2f

            pillRect.set(pad, pad, w - pad, h - pad)
            if (snapshot.state == IslandState.IDLE) {
                pillPaint.color = Color.argb(120, 11, 14, 20)
                borderPaint.color = Color.argb(45, 56, 189, 248)
            } else {
                pillPaint.color = Color.argb(236, 11, 14, 20)
                borderPaint.color = Color.argb(95, 56, 189, 248)
            }
            canvas.drawRoundRect(pillRect, r, r, pillPaint)
            canvas.drawRoundRect(pillRect, r, r, borderPaint)

            val cy = h / 2f
            when (snapshot.state) {
                IslandState.IDLE -> {
                    val pulse = 0.65f + 0.35f * abs(sin(phase * Math.PI)).toFloat()
                    accentPaint.color = Color.argb((pulse * 170).roundToInt(), 34, 211, 238)
                    canvas.drawCircle(w / 2f, cy, (3.0f + pulse * 0.9f) * density, accentPaint)
                }
                IslandState.LISTENING -> {
                    accentPaint.color = Color.rgb(34, 211, 238)
                    val startX = 16f * density
                    for (i in 0 until 4) {
                        val barPhase = (phase + i * 0.19f) * Math.PI * 2.0
                        val barH = (5f + 8f * abs(sin(barPhase)).toFloat()) * density
                        val x = startX + i * 5.2f * density
                        canvas.drawRoundRect(
                            x,
                            cy - barH / 2f,
                            x + 3.0f * density,
                            cy + barH / 2f,
                            1.5f * density,
                            1.5f * density,
                            accentPaint
                        )
                    }
                    drawCaption(canvas, 44f * density, cy)
                }
                IslandState.WORKING -> {
                    val cx = 19f * density
                    val rad = 7f * density
                    arcRect.set(cx - rad, cy - rad, cx + rad, cy + rad)
                    arcPaint.color = Color.rgb(56, 189, 248)
                    canvas.drawArc(arcRect, phase * 360f, 220f, false, arcPaint)
                    drawCaption(canvas, 34f * density, cy)
                }
                IslandState.SPEAKING -> {
                    val pulse = 0.6f + 0.4f * abs(sin(phase * Math.PI * 2.0)).toFloat()
                    accentPaint.color = Color.rgb(16, 185, 129)
                    canvas.drawCircle(19f * density, cy, (5f + 3f * pulse) * density, accentPaint)
                    drawCaption(canvas, 34f * density, cy)
                }
                IslandState.DONE -> {
                    arcPaint.color = Color.rgb(34, 197, 94)
                    val sx = 14f * density
                    canvas.drawLine(sx, cy, sx + 4f * density, cy + 4f * density, arcPaint)
                    canvas.drawLine(sx + 4f * density, cy + 4f * density, sx + 11f * density, cy - 4.5f * density, arcPaint)
                    drawCaption(canvas, 34f * density, cy)
                }
                IslandState.ERROR -> {
                    accentPaint.color = Color.rgb(245, 158, 11)
                    canvas.drawCircle(19f * density, cy, 5.2f * density, accentPaint)
                    drawCaption(canvas, 32f * density, cy)
                }
            }
        }

        private fun drawCaption(canvas: Canvas, x: Float, cy: Float) {
            if (snapshot.caption.isBlank()) return
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(snapshot.caption, x, baseline, textPaint)
        }
    }
}
