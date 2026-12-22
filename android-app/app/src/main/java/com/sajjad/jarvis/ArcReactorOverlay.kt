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
import kotlin.math.roundToInt

/**
 * Holographic Arc-Reactor Overlay (v5.1.0).
 *
 * Pure-Canvas radial energy ring + optional compact diagnostic strip
 * (battery %, RAM %, live status/latency). Animates with live mic RMS amplitude.
 * Strictly FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | IMPORTANT_FOR_ACCESSIBILITY_NO
 * so it never intercepts touches or pollutes ScreenSnapshotBuilder.
 */
object ArcReactorOverlay {

    /** Pure-JVM RMS dB normalizer to [0f, 1f] pulse scale. */
    fun normalizeRmsAmplitude(rmsDb: Float): Float {
        if (!rmsDb.isFinite()) return 0f
        return ((rmsDb + 2f) / 14f).coerceIn(0f, 1f)
    }

    /** Pure-JVM diagnostic strip formatter. */
    fun formatDiagnostics(batteryPct: Int, ramUsedPct: Int, status: String = "ONLINE"): String {
        val bat = batteryPct.coerceIn(0, 100)
        val ram = ramUsedPct.coerceIn(0, 100)
        val safeStatus = status.trim().ifBlank { "ONLINE" }.take(14).uppercase()
        return "BAT $bat% • RAM $ram% • $safeStatus"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeView: ReactorView? = null
    @Volatile private var activeWm: WindowManager? = null
    @Volatile private var currentAmplitude: Float = 0f
    @Volatile private var diagnosticText: String = ""

    fun show(context: Context, showDiagnostics: Boolean = true, status: String = "ONLINE") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            return
        }
        val appCtx = context.applicationContext
        if (showDiagnostics) {
            diagnosticText = formatDiagnostics(
                ProtocolManager.readBatteryPercent(appCtx),
                ProtocolManager.readRamUsedPercent(appCtx),
                status
            )
        } else {
            diagnosticText = ""
        }
        mainHandler.post {
            try {
                if (activeView != null) {
                    activeView?.updateDiagnostics(diagnosticText)
                    return@post
                }
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = appCtx.resources.displayMetrics.density
                val view = ReactorView(appCtx).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    updateDiagnostics(diagnosticText)
                }
                val lp = WindowManager.LayoutParams(
                    (220f * density).roundToInt(),
                    (116f * density).roundToInt(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = (36f * density).roundToInt()
                }
                wm.addView(view, lp)
                activeView = view
                activeWm = wm
            } catch (_: Throwable) {}
        }
    }

    fun updateAmplitude(rmsDb: Float) {
        currentAmplitude = normalizeRmsAmplitude(rmsDb)
        activeView?.setAmplitude(currentAmplitude)
    }

    fun hide() {
        mainHandler.post {
            try {
                activeView?.stop()
                val view = activeView
                val wm = activeWm
                if (view != null && wm != null) {
                    try { wm.removeViewImmediate(view) } catch (_: Throwable) {
                        try { wm.removeView(view) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {
            } finally {
                activeView = null
                activeWm = null
            }
        }
    }

    private class ReactorView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val innerCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 56, 189, 248)
            style = Paint.Style.FILL
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(70, 0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 186, 230, 253)
            textSize = 10.5f * density
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val rect = RectF()
        private var phase = 0f
        private var amp = 0f
        private var diag = ""
        private var spinAnimator: ValueAnimator? = null

        init {
            spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 2_400L
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun setAmplitude(value: Float) {
            amp = value.coerceIn(0f, 1f)
            postInvalidateOnAnimation()
        }

        fun updateDiagnostics(text: String) {
            diag = text
            postInvalidate()
        }

        fun stop() {
            spinAnimator?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = 44f * density
            val baseR = (22f + amp * 9f) * density

            rect.set(cx - baseR, cy - baseR, cx + baseR, cy + baseR)
            canvas.drawCircle(cx, cy, baseR + 4f * density, glowPaint)
            canvas.drawArc(rect, phase, 110f, false, outerRingPaint)
            canvas.drawArc(rect, phase + 180f, 110f, false, outerRingPaint)
            canvas.drawCircle(cx, cy, (9f + amp * 5f) * density, innerCorePaint)

            if (diag.isNotBlank()) {
                canvas.drawText(diag, cx, 98f * density, textPaint)
            }
        }
    }
}
