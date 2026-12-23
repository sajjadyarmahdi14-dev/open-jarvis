package com.sajjad.jarvis

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.abs

/**
 * Visible Expressive Floating Sticker Buddy Overlay (v6.4.0).
 *
 * - Zero external image assets (pure Android Canvas vector drawing).
 * - Uses strictly `Paint.Cap.ROUND`.
 * - Always marked `IMPORTANT_FOR_ACCESSIBILITY_NO` so the UI tree is never polluted.
 * - Glides visibly in a smooth curved arc to every target `(x, y)` with a tap ripple & live speech bubble.
 * - Draggable when idle; tapping the sticker triggers `onBuddyTap` (pause/stop or quick listen).
 */
object StickerPilotOverlay {

    enum class BuddyState {
        IDLE,
        LOOKING,
        THINKING,
        TAPPING,
        TYPING,
        SCROLLING,
        DONE,
        ERROR
    }

    @Volatile var isVisibleEnabled: Boolean = true
    @Volatile var onBuddyTap: (() -> Unit)? = null
    @Volatile private var currentState: BuddyState = BuddyState.IDLE
    @Volatile private var currentBubble: String = "Ready"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: StickerView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var glideAnimator: ValueAnimator? = null
    private var currentX: Int = 80
    private var currentY: Int = 360

    /**
     * Pure-JVM formatter producing a compact live speech bubble for the sticker mascot.
     */
    fun formatBubbleText(state: BuddyState, detail: String = ""): String {
        val clean = detail.trim().take(28)
        if (clean.isNotBlank()) return clean
        return when (state) {
            BuddyState.IDLE -> "Ready"
            BuddyState.LOOKING -> "Looking..."
            BuddyState.THINKING -> "Thinking..."
            BuddyState.TAPPING -> "Tapping..."
            BuddyState.TYPING -> "Typing..."
            BuddyState.SCROLLING -> "Scrolling..."
            BuddyState.DONE -> "Done!"
            BuddyState.ERROR -> "Oops!"
        }
    }

    /**
     * Pure-JVM quadratic Bezier arc interpolator for smooth curved gliding between points.
     */
    fun computeArcPoint(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        t: Float,
        arcLiftPx: Float = 84f
    ): Pair<Float, Float> {
        val u = t.coerceIn(0f, 1f)
        val cx = (x0 + x1) * 0.5f
        val cy = minOf(y0, y1) - arcLiftPx
        val inv = 1f - u
        val x = inv * inv * x0 + 2f * inv * u * cx + u * u * x1
        val y = inv * inv * y0 + 2f * inv * u * cy + u * u * y1
        return x to y
    }

    fun getCurrentState(): BuddyState = currentState
    fun getCurrentBubble(): String = currentBubble

    fun setState(context: Context, state: BuddyState, detail: String = "") {
        currentState = state
        currentBubble = formatBubbleText(state, detail)
        if (!isVisibleEnabled) return
        val appCtx = context.applicationContext
        mainHandler.post {
            val view = ensureAttached(appCtx) ?: return@post
            view.updateMood(state, currentBubble)
        }
    }

    /**
     * Pure-JVM helper computing a mascot top-left anchor offset BESIDE `(targetX, targetY)`
     * so the floating sticker NEVER sits directly on top of the exact pixel being tapped.
     */
    fun computeOffsetAnchor(
        targetX: Float,
        targetY: Float,
        screenW: Int,
        screenH: Int,
        density: Float
    ): Pair<Int, Int> {
        val mascotSize = (88f * density).toInt().coerceAtLeast(1)
        val margin = (24f * density).toInt().coerceAtLeast(8)
        val placeLeft = targetX > screenW * 0.55f
        val rawX = if (placeLeft) {
            targetX.toInt() - mascotSize - margin
        } else {
            targetX.toInt() + margin
        }
        val maxX = (screenW - mascotSize).coerceAtLeast(0)
        val maxY = (screenH - mascotSize).coerceAtLeast(48)
        val destX = rawX.coerceIn(0, maxX)
        val destY = (targetY.toInt() - mascotSize / 2).coerceIn(48, maxY)
        return destX to destY
    }

    /**
     * Temporarily toggles FLAG_NOT_TOUCHABLE so automated Accessibility dispatchGesture taps
     * pass cleanly through the mascot without blocking touches (normal drag still works when idle).
     */
    fun setTemporarilyPassThrough(passThrough: Boolean, autoRestoreMs: Long = 450L) {
        mainHandler.post {
            val v = rootView ?: return@post
            val lp = layoutParams ?: return@post
            val wm = runCatching { v.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull() ?: return@post
            val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            lp.flags = if (passThrough) (lp.flags or flag) else (lp.flags and flag.inv())
            runCatching { wm.updateViewLayout(v, lp) }
            if (passThrough && autoRestoreMs > 0L) {
                mainHandler.postDelayed({
                    val rv = rootView ?: return@postDelayed
                    val rlp = layoutParams ?: return@postDelayed
                    rlp.flags = rlp.flags and flag.inv()
                    runCatching { wm.updateViewLayout(rv, rlp) }
                }, autoRestoreMs)
            }
        }
    }

    /**
     * Glides the sticker visibly in a curved arc right beside `(targetX, targetY)` and triggers a crisp ripple.
     */
    fun glideTo(
        context: Context,
        targetX: Float,
        targetY: Float,
        state: BuddyState = BuddyState.TAPPING,
        detail: String = ""
    ) {
        currentState = state
        currentBubble = formatBubbleText(state, detail)
        if (!isVisibleEnabled) return
        val appCtx = context.applicationContext
        if (state == BuddyState.TAPPING) {
            setTemporarilyPassThrough(true, autoRestoreMs = 520L)
        }
        mainHandler.post {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val view = ensureAttached(appCtx) ?: return@post
            val lp = layoutParams ?: return@post

            val dm = appCtx.resources.displayMetrics
            val (destX, destY) = computeOffsetAnchor(
                targetX = targetX,
                targetY = targetY,
                screenW = dm.widthPixels.coerceAtLeast(1),
                screenH = dm.heightPixels.coerceAtLeast(1),
                density = dm.density.coerceAtLeast(1f)
            )
            val startX = lp.x.toFloat()
            val startY = lp.y.toFloat()

            view.updateMood(state, currentBubble)
            glideAnimator?.cancel()
            glideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    val (nx, ny) = computeArcPoint(startX, startY, destX.toFloat(), destY.toFloat(), f)
                    lp.x = nx.toInt()
                    lp.y = ny.toInt()
                    currentX = lp.x
                    currentY = lp.y
                    runCatching { wm.updateViewLayout(view, lp) }
                    if (f >= 0.98f) view.triggerRipple()
                }
                start()
            }
        }
    }

    fun show(context: Context, state: BuddyState = BuddyState.IDLE, detail: String = "") {
        currentState = state
        currentBubble = formatBubbleText(state, detail)
        if (!isVisibleEnabled) return
        val appCtx = context.applicationContext
        mainHandler.post {
            ensureAttached(appCtx)?.updateMood(state, currentBubble)
        }
    }

    fun hide() {
        mainHandler.post {
            glideAnimator?.cancel()
            glideAnimator = null
            val v = rootView ?: return@post
            val wm = runCatching { v.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
            runCatching { wm?.removeView(v) }
            rootView = null
            layoutParams = null
        }
    }

    private fun ensureAttached(appCtx: Context): StickerView? {
        rootView?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(appCtx)) {
            return null
        }
        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = currentX
            y = currentY
        }
        val view = StickerView(appCtx, wm, lp).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            updateMood(currentState, currentBubble)
        }
        return runCatching {
            wm.addView(view, lp)
            rootView = view
            layoutParams = lp
            view
        }.getOrNull()
    }

    @SuppressLint("ViewConstructor")
    private class StickerView(
        context: Context,
        private val wm: WindowManager,
        private val lp: WindowManager.LayoutParams
    ) : View(context) {

        private var state: BuddyState = BuddyState.IDLE
        private var bubbleText: String = "Ready"
        private var rippleRadius = 0f
        private var rippleAlpha = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var downLpX = 0
        private var downLpY = 0
        private var dragged = false

        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0D1B2A")
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }
        private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.FILL
        }
        private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            strokeCap = Paint.Cap.ROUND
        }
        private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E60B1624")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            isFakeBoldText = true
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }

        private val bubbleRect = RectF()
        private val density = context.resources.displayMetrics.density

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun updateMood(newState: BuddyState, newBubble: String) {
            state = newState
            bubbleText = newBubble.take(28)
            val accent = when (newState) {
                BuddyState.DONE -> Color.parseColor("#2EE59D")
                BuddyState.ERROR -> Color.parseColor("#FF5C77")
                BuddyState.THINKING -> Color.parseColor("#A78BFA")
                BuddyState.TAPPING, BuddyState.TYPING -> Color.parseColor("#00E5FF")
                else -> Color.parseColor("#38BDF8")
            }
            ringPaint.color = accent
            eyePaint.color = accent
            mouthPaint.color = accent
            ripplePaint.color = accent
            requestLayout()
            invalidate()
        }

        fun triggerRipple() {
            ValueAnimator.ofFloat(18f * density, 46f * density).apply {
                duration = 280L
                addUpdateListener { a ->
                    rippleRadius = a.animatedValue as Float
                    rippleAlpha = ((1f - a.animatedFraction) * 220f).toInt().coerceIn(0, 220)
                    invalidate()
                }
                start()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mascotSize = (64f * density).toInt()
            val textW = if (bubbleText.isBlank()) 0 else textPaint.measureText(bubbleText).toInt() + (26f * density).toInt()
            val totalW = mascotSize + textW + (10f * density).toInt()
            val totalH = (72f * density).toInt()
            setMeasuredDimension(totalW, totalH)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = 32f * density
            val cy = 38f * density
            val r = 21f * density

            // Impact ripple
            if (rippleAlpha > 0) {
                ripplePaint.alpha = rippleAlpha
                canvas.drawCircle(cx, cy, rippleRadius, ripplePaint)
            }

            // Antenna
            canvas.drawLine(cx, cy - r, cx, cy - r - 10f * density, mouthPaint)
            canvas.drawCircle(cx, cy - r - 12f * density, 3.5f * density, eyePaint)

            // Bot head
            canvas.drawCircle(cx, cy, r, bodyPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)

            // Expressive eyes
            val eyeY = cy - 4f * density
            val eyeDx = 7.5f * density
            if (state == BuddyState.ERROR) {
                val e = 4f * density
                canvas.drawLine(cx - eyeDx - e, eyeY - e, cx - eyeDx + e, eyeY + e, mouthPaint)
                canvas.drawLine(cx - eyeDx + e, eyeY - e, cx - eyeDx - e, eyeY + e, mouthPaint)
                canvas.drawLine(cx + eyeDx - e, eyeY - e, cx + eyeDx + e, eyeY + e, mouthPaint)
                canvas.drawLine(cx + eyeDx + e, eyeY - e, cx + eyeDx - e, eyeY + e, mouthPaint)
            } else {
                val eyeR = if (state == BuddyState.LOOKING || state == BuddyState.TAPPING) 4.2f * density else 3.3f * density
                canvas.drawCircle(cx - eyeDx, eyeY, eyeR, eyePaint)
                canvas.drawCircle(cx + eyeDx, eyeY, eyeR, eyePaint)
            }

            // Expressive mouth
            val my = cy + 8f * density
            when (state) {
                BuddyState.DONE -> canvas.drawArc(cx - 7f * density, my - 5f * density, cx + 7f * density, my + 5f * density, 10f, 160f, false, mouthPaint)
                BuddyState.THINKING -> canvas.drawCircle(cx, my, 3.5f * density, mouthPaint)
                BuddyState.ERROR -> canvas.drawArc(cx - 7f * density, my, cx + 7f * density, my + 8f * density, 190f, 160f, false, mouthPaint)
                else -> canvas.drawLine(cx - 6f * density, my, cx + 6f * density, my, mouthPaint)
            }

            // Compact live speech bubble
            if (bubbleText.isNotBlank()) {
                val bx = 60f * density
                val bh = 30f * density
                val by = cy - bh / 2f
                val bw = textPaint.measureText(bubbleText) + 20f * density
                bubbleRect.set(bx, by, bx + bw, by + bh)
                canvas.drawRoundRect(bubbleRect, 14f * density, 14f * density, bubbleBgPaint)
                canvas.drawRoundRect(bubbleRect, 14f * density, 14f * density, ringPaint)
                val ty = by + bh / 2f + 9f
                canvas.drawText(bubbleText, bx + 10f * density, ty, textPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downLpX = lp.x
                    downLpY = lp.y
                    dragged = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 8f || abs(dy) > 8f) dragged = true
                    lp.x = downLpX + dx.toInt()
                    lp.y = downLpY + dy.toInt()
                    currentX = lp.x
                    currentY = lp.y
                    runCatching { wm.updateViewLayout(this, lp) }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) onBuddyTap?.invoke()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
