package com.sajjad.jarvis

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Floating Spotlight Answer Card Overlay (v5.0.0 Phase 1).
 *
 * Inspired by compact in-app answer cards over Chrome/Shopping/PDFs:
 * - Dark translucent glassmorphic card with 1-line question echo + scrollable answer.
 * - RTL-aware for Persian responses.
 * - Quick chips: Copy, Follow-Up (Mic), and Close ×.
 * - IMPORTANT_FOR_ACCESSIBILITY_NO so Invisible Hand never reads its own card.
 */
object SpotlightAnswerOverlay {

    const val MAX_QUESTION_CHARS = 72
    const val MAX_ANSWER_CHARS = 1_400

    data class CardPayload(
        val questionEcho: String,
        val answerText: String,
        val isRtl: Boolean
    )

    private val PERSIAN_ARABIC_RE = Regex("""[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF]""")

    /** Pure-JVM RTL & truncation formatter used by both the overlay and unit tests. */
    fun formatCardPayload(rawQuestion: String, rawAnswer: String): CardPayload {
        val cleanQ = rawQuestion.replace('\n', ' ').trim()
        val truncatedQ = if (cleanQ.length > MAX_QUESTION_CHARS) {
            cleanQ.take(MAX_QUESTION_CHARS - 1).trimEnd() + "…"
        } else {
            cleanQ
        }
        val cleanA = rawAnswer.trim()
        val truncatedA = if (cleanA.length > MAX_ANSWER_CHARS) {
            cleanA.take(MAX_ANSWER_CHARS - 1).trimEnd() + "…"
        } else {
            cleanA
        }
        val isRtl = containsRtlText(cleanA) || containsRtlText(cleanQ)
        return CardPayload(
            questionEcho = truncatedQ,
            answerText = truncatedA,
            isRtl = isRtl
        )
    }

    fun containsRtlText(text: String): Boolean = PERSIAN_ARABIC_RE.containsMatchIn(text)

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeView: View? = null
    @Volatile private var activeWm: WindowManager? = null

    fun show(
        context: Context,
        question: String,
        answer: String,
        onFollowUpMic: (() -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            return
        }
        val appCtx = context.applicationContext
        val payload = formatCardPayload(question, answer)

        mainHandler.post {
            try {
                dismissNow()
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = appCtx.resources.displayMetrics.density
                fun px(dp: Float): Int = (dp * density).roundToInt()

                val root = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    setPadding(px(16f), px(14f), px(16f), px(12f))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 18f * density
                        setColor(Color.argb(232, 13, 18, 28))
                        setStroke(px(1f), Color.argb(120, 56, 189, 248))
                    }
                    elevation = 12f * density
                    layoutDirection = if (payload.isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }

                // Question echo (1 line)
                if (payload.questionEcho.isNotBlank()) {
                    val qView = TextView(appCtx).apply {
                        text = payload.questionEcho
                        setTextColor(Color.rgb(125, 211, 252))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        maxLines = 1
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = if (payload.isRtl) Gravity.END else Gravity.START
                        setPadding(0, 0, 0, px(6f))
                    }
                    root.addView(qView)
                }

                // Scrollable direct answer body
                val scroll = ScrollView(appCtx).apply {
                    isVerticalScrollBarEnabled = true
                }
                val answerView = TextView(appCtx).apply {
                    text = payload.answerText
                    setTextColor(Color.rgb(241, 245, 249))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(2f * density, 1.15f)
                    gravity = if (payload.isRtl) Gravity.END else Gravity.START
                }
                scroll.addView(answerView)
                val maxScrollH = px(200f)
                root.addView(
                    scroll,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (payload.answerText.length > 260) {
                            height = maxScrollH
                        }
                    }
                )

                // Action chip row: Copy | Follow-Up (Mic) | Close ×
                val chipsRow = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, px(10f), 0, 0)
                }

                fun makeChip(label: String, bgColor: Int, txtColor: Int, onClick: () -> Unit): TextView {
                    return TextView(appCtx).apply {
                        text = label
                        setTextColor(txtColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(px(12f), px(6f), px(12f), px(6f))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = 12f * density
                            setColor(bgColor)
                        }
                        setOnClickListener { onClick() }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = px(8f)
                        }
                    }
                }

                chipsRow.addView(
                    makeChip(
                        label = if (payload.isRtl) "کپی" else "Copy",
                        bgColor = Color.argb(170, 30, 41, 59),
                        txtColor = Color.rgb(226, 232, 240)
                    ) {
                        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("OpenJarvis Answer", payload.answerText))
                        Toast.makeText(appCtx, if (payload.isRtl) "کپی شد" else "Copied", Toast.LENGTH_SHORT).show()
                    }
                )

                chipsRow.addView(
                    makeChip(
                        label = if (payload.isRtl) "ادامه (میکروفون)" else "Follow-Up",
                        bgColor = Color.argb(210, 14, 116, 144),
                        txtColor = Color.WHITE
                    ) {
                        dismiss()
                        onFollowUpMic?.invoke()
                    }
                )

                chipsRow.addView(
                    makeChip(
                        label = "×",
                        bgColor = Color.argb(180, 51, 65, 85),
                        txtColor = Color.rgb(248, 113, 113)
                    ) {
                        dismiss()
                    }
                )

                root.addView(chipsRow)

                val lp = WindowManager.LayoutParams(
                    (appCtx.resources.displayMetrics.widthPixels * 0.92f).roundToInt(),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = px(54f)
                }

                wm.addView(root, lp)
                activeView = root
                activeWm = wm
            } catch (_: Throwable) {
            }
        }
    }

    fun dismiss() {
        mainHandler.post { dismissNow() }
    }

    private fun dismissNow() {
        try {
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
            activeWm = null
        }
    }
}
