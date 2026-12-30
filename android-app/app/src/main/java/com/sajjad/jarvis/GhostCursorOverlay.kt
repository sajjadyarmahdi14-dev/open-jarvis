package com.sajjad.jarvis

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Lightweight pure-Canvas Animated Ghost Cursor Overlay (v3.1.0).
 *
 * Inspired by Freedive's PipCursor, stripped to zero-asset Canvas drawing:
 * - Flies along a quadratic Bezier curve (110-150 ms) to the target coordinate.
 * - Shows a crisp cyan contact ripple on tap and auto-fades cleanly.
 * - Strictly non-touchable, non-focusable, and IMPORTANT_FOR_ACCESSIBILITY_NO
 *   so it never intercepts taps or pollutes ScreenSnapshotBuilder.
 */
object GhostCursorOverlay {
    const val MIN_FLIGHT_MS = 110L
    const val MAX_FLIGHT_MS = 150L
    const val RIPPLE_LINGER_MS = 420L

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeView: GhostCursorView? = null
    @Volatile private var activeWm: WindowManager? = null
    @Volatile private var lastX: Float = 0f
    @Volatile private var lastY: Float = 0f
    @Volatile private var hasLastPoint: Boolean = false

    /** Pure-JVM Bezier curve evaluator for unit testing and Canvas rendering. */
    fun computeBezierPoint(
        fromX: Float,
        fromY: Float,
        ctrlX: Float,
        ctrlY: Float,
        toX: Float,
        toY: Float,
        t: Float
    ): Pair<Float, Float> {
        val u = t.coerceIn(0f, 1f)
        val inv = 1f - u
        val x = inv * inv * fromX + 2f * inv * u * ctrlX + u * u * toX
        val y = inv * inv * fromY + 2f * inv * u * ctrlY + u * u * toY
        return x to y
    }

    /** Pure-JVM perpendicular control point giving the cursor a subtle natural arc. */
    fun computeControlPoint(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        maxBendPx: Float = 96f
    ): Pair<Float, Float> {
        val dx = toX - fromX
        val dy = toY - fromY
        val dist = hypot(dx, dy)
        if (dist < 1f) return fromX to fromY
        val bend = (dist * 0.22f).coerceAtMost(maxBendPx)
        val nx = dy / dist
        val ny = -dx / dist
        return ((fromX + toX) * 0.5f + nx * bend) to ((fromY + toY) * 0.5f + ny * bend)
    }

    /** Pure-JVM flight duration clamped to [110, 150] ms. */
    fun clampFlightDurationMs(distanceDp: Float): Long {
        val raw = (110f + distanceDp.coerceAtLeast(0f) * 0.08f).roundToInt().toLong()
        return raw.coerceIn(MIN_FLIGHT_MS, MAX_FLIGHT_MS)
    }

    /** Pure-JVM screen coordinate clamp to keep overlay math inside bounds. */
    fun clampCoordinate(value: Float, maxSize: Int): Float {
        if (maxSize <= 1) return 0f
        return value.coerceIn(0f, (maxSize - 1).toFloat())
    }

    fun showTap(context: Context, targetX: Float, targetY: Float, useAccessibilityOverlay: Boolean = true) {
        mainHandler.post {
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val view = ensureAttached(context, wm, useAccessibilityOverlay) ?: return@post
                val dm = context.resources.displayMetrics
                val tx = clampCoordinate(targetX, dm.widthPixels)
                val ty = clampCoordinate(targetY, dm.heightPixels)
                val sx = if (hasLastPoint) lastX else (dm.widthPixels * 0.5f)
                val sy = if (hasLastPoint) lastY else (dm.heightPixels * 0.85f)
                lastX = tx
                lastY = ty
                hasLastPoint = true
                view.flyAndTap(sx, sy, tx, ty)
            } catch (_: Throwable) {
                // Never crash gesture execution if overlay permission is unavailable.
            }
        }
    }

    data class HighlightBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** Pure-JVM bounds normalizer ensuring valid non-inverted screen rectangles. */
    fun normalizeHighlightBox(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        minSizePx: Float = 24f
    ): HighlightBounds {
        val l = minOf(left, right)
        val r = maxOf(left, right)
        val t = minOf(top, bottom)
        val b = maxOf(top, bottom)
        val adjR = if (r - l < minSizePx) l + minSizePx else r
        val adjB = if (b - t < minSizePx) t + minSizePx else b
        return HighlightBounds(l, t, adjR, adjB)
    }

    /** Pure-JVM formatter for step-by-step live coaching cue labels. */
    fun formatCoachingCueLabel(stepNumber: Int, totalSteps: Int, label: String): String {
        val total = totalSteps.coerceAtLeast(1)
        val step = stepNumber.coerceIn(1, total)
        val clean = label.trim().ifBlank { "Tap here" }.take(28)
        return "Step $step/$total • $clean"
    }

    /** Shows a visual coaching cue box with step progress label over any active app. */
    fun showCoachingCue(
        context: Context,
        stepNumber: Int,
        totalSteps: Int,
        label: String,
        targetBox: HighlightBounds,
        durationMs: Long = 2_400L
    ) {
        val cue = formatCoachingCueLabel(stepNumber, totalSteps, label)
        showHighlightBox(
            context = context,
            left = targetBox.left,
            top = targetBox.top,
            right = targetBox.right,
            bottom = targetBox.bottom,
            durationMs = durationMs,
            label = cue,
            isCircle = false
        )
    }

    fun showHighlightRing(
        context: Context,
        x: Float,
        y: Float,
        radiusPx: Float = 64f,
        durationMs: Long = 1_800L,
        label: String = ""
    ) {
        val r = radiusPx.coerceAtLeast(18f)
        showHighlightBox(context, x - r, y - r, x + r, y + r, durationMs, label, isCircle = true)
    }

    /** Draws a glowing cyan bracket/box around a target button, error line, or item. */
    fun showHighlightBox(
        context: Context,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        durationMs: Long = 1_800L,
        label: String = "",
        isCircle: Boolean = false
    ) {
        val appCtx = context.applicationContext
        val box = normalizeHighlightBox(left, top, right, bottom)
        mainHandler.post {
            try {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val view = ensureAttached(appCtx, wm, useAccessibilityOverlay = true) ?: return@post
                view.showHighlight(box, durationMs.coerceIn(400L, 6_000L), label.take(36), isCircle)
            } catch (_: Throwable) {}
        }
    }

    fun clear() {
        mainHandler.post {
            try {
                activeView?.cancelAnimation()
                val v = activeView
                val wm = activeWm
                if (v != null && wm != null && v.isAttachedToWindow) {
                    wm.removeViewImmediate(v)
                }
            } catch (_: Throwable) {
            } finally {
                activeView = null
                activeWm = null
            }
        }
    }

    private fun ensureAttached(
        context: Context,
        wm: WindowManager,
        useAccessibilityOverlay: Boolean
    ): GhostCursorView? {
        activeView?.let { if (it.isAttachedToWindow) return it }
        val type = when {
            useAccessibilityOverlay && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 ->
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else ->
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        val view = GhostCursorView(context)
        return try {
            wm.addView(view, params)
            activeView = view
            activeWm = wm
            view
        } catch (t: Throwable) {
            JarvisDiagnostics.log("OVERLAY", "GhostCursor addView failed: ${t.javaClass.simpleName}: ${t.message}")
            activeView = null
            activeWm = null
            null
        }
    }

    private class GhostCursorView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val easing = PathInterpolator(0.28f, 0.08f, 0.24f, 1f)
        private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00E5FF.toInt()
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00E5FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x6600E5FF
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3f * density
        }
        private var tip = PointF()
        private val tail = Array(8) { PointF() }
        private var visible = false
        private var rippleProgress = 0f
        private var fadeAlpha = 1f
        private var animator: ValueAnimator? = null
        private val hideRunnable = Runnable {
            visible = false
            invalidate()
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
            }
        }

        fun cancelAnimation() {
            animator?.cancel()
            animator = null
            removeCallbacks(hideRunnable)
            visible = false
        }

        fun flyAndTap(fromX: Float, fromY: Float, toX: Float, toY: Float) {
            cancelAnimation()
            val (ctrlX, ctrlY) = computeControlPoint(fromX, fromY, toX, toY, 90f * density)
            val distDp = hypot(toX - fromX, toY - fromY) / density.coerceAtLeast(1f)
            val flightMs = clampFlightDurationMs(distDp)
            val totalMs = flightMs + RIPPLE_LINGER_MS

            tail.forEach { it.set(fromX, fromY) }
            tip.set(fromX, fromY)
            visible = true
            rippleProgress = 0f
            fadeAlpha = 1f

            animator = ValueAnimator.ofFloat(0f, totalMs.toFloat()).apply {
                duration = totalMs
                addUpdateListener { va ->
                    val elapsed = va.animatedValue as Float
                    if (elapsed <= flightMs) {
                        val t = easing.getInterpolation((elapsed / flightMs).coerceIn(0f, 1f))
                        val (nx, ny) = computeBezierPoint(fromX, fromY, ctrlX, ctrlY, toX, toY, t)
                        for (i in tail.lastIndex downTo 1) {
                            tail[i].set(tail[i - 1])
                        }
                        tail[0].set(tip)
                        tip.set(nx, ny)
                        rippleProgress = 0f
                        fadeAlpha = 1f
                    } else {
                        tip.set(toX, toY)
                        val r = ((elapsed - flightMs) / RIPPLE_LINGER_MS).coerceIn(0f, 1f)
                        rippleProgress = r
                        fadeAlpha = (1f - r).coerceIn(0f, 1f)
                    }
                    invalidate()
                }
                start()
            }
            postDelayed(hideRunnable, totalMs + 30L)
        }

        private var hlBox: HighlightBounds? = null
        private var hlIsCircle: Boolean = false
        private var hlLabel: String = ""
        private val hlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(230, 0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val hlTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(224, 242, 254)
            textSize = 11.5f * density
            isFakeBoldText = true
        }
        private val hlClearRunnable = Runnable {
            hlBox = null
            hlLabel = ""
            invalidate()
        }

        fun showHighlight(box: HighlightBounds, durationMs: Long, label: String, isCircle: Boolean) {
            removeCallbacks(hlClearRunnable)
            hlBox = box
            hlIsCircle = isCircle
            hlLabel = label
            visible = true
            invalidate()
            postDelayed(hlClearRunnable, durationMs)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!visible) return

            hlBox?.let { b ->
                if (hlIsCircle) {
                    val cx = (b.left + b.right) / 2f
                    val cy = (b.top + b.bottom) / 2f
                    val rad = (b.right - b.left) / 2f
                    canvas.drawCircle(cx, cy, rad, hlPaint)
                } else {
                    canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, 12f * density, 12f * density, hlPaint)
                }
                if (hlLabel.isNotBlank()) {
                    canvas.drawText(hlLabel, b.left, (b.top - 8f * density).coerceAtLeast(18f * density), hlTextPaint)
                }
            }

            // Subtle trailing arc during flight
            if (rippleProgress == 0f) {
                for (i in 0 until tail.lastIndex) {
                    val alpha = ((1f - i.toFloat() / tail.size) * 110f).toInt().coerceIn(0, 255)
                    trailPaint.alpha = alpha
                    canvas.drawLine(tail[i].x, tail[i].y, tail[i + 1].x, tail[i + 1].y, trailPaint)
                }
            }

            // Contact ripple ring
            if (rippleProgress > 0f) {
                val radius = (8f + 26f * rippleProgress) * density
                ringPaint.alpha = (fadeAlpha * 210f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tip.x, tip.y, radius, ringPaint)
            }

            // Crisp cyan pointer dot
            cursorPaint.alpha = (fadeAlpha * 240f).toInt().coerceIn(0, 255)
            canvas.drawCircle(tip.x, tip.y, 6f * density, cursorPaint)
        }
    }
}
