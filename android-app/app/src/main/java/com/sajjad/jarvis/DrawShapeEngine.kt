package com.sajjad.jarvis

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-JVM Shape & Stroke Geometry Engine (v4.0.0).
 *
 * Generates smooth multi-point screen paths for Accessibility dispatchGesture so
 * Invisible Hand can draw inside paint/sketch/canvas apps.
 */
object DrawShapeEngine {

    private val EN_DRAW_RE = Regex(
        """\b(?:draw|sketch|paint)\s+(?:a\s+|an\s+|the\s+)?(circle|square|triangle|heart|star|line)\b""",
        RegexOption.IGNORE_CASE
    )
    private val FA_DRAW_MAP = listOf(
        "circle" to Regex("""(?:دایره|دايره)\s*(?:بکش|رسم کن)"""),
        "square" to Regex("""(?:مربع)\s*(?:بکش|رسم کن)"""),
        "triangle" to Regex("""(?:مثلث)\s*(?:بکش|رسم کن)"""),
        "heart" to Regex("""(?:قلب)\s*(?:بکش|رسم کن)"""),
        "star" to Regex("""(?:ستاره)\s*(?:بکش|رسم کن)"""),
        "line" to Regex("""(?:خط)\s*(?:بکش|رسم کن)""")
    )

    /**
     * Parses EN/FA voice requests like "draw a heart" or "یه دایره بکش".
     */
    fun parseDrawShapeCommand(raw: String): String? {
        val norm = raw
            .replace('\u200c', ' ')
            .replace('\u064a', '\u06cc')
            .replace('\u0643', '\u06a9')
            .trim()
        EN_DRAW_RE.find(norm)?.let { return it.groupValues[1].lowercase(Locale.ROOT) }
        for ((shape, re) in FA_DRAW_MAP) {
            if (re.containsMatchIn(norm)) return shape
        }
        return null
    }

    /**
     * Generates screen-space (x, y) stroke points centered at (cx, cy) with given radius.
     */
    fun generateShapePoints(
        shape: String,
        cx: Float,
        cy: Float,
        radius: Float
    ): List<Pair<Float, Float>> {
        val r = radius.coerceAtLeast(24f)
        return when (shape.trim().lowercase(Locale.ROOT)) {
            "circle" -> {
                val steps = 28
                (0..steps).map { i ->
                    val angle = 2.0 * PI * i / steps
                    (cx + r * cos(angle).toFloat()) to (cy + r * sin(angle).toFloat())
                }
            }
            "square" -> listOf(
                (cx - r) to (cy - r),
                (cx + r) to (cy - r),
                (cx + r) to (cy + r),
                (cx - r) to (cy + r),
                (cx - r) to (cy - r)
            )
            "triangle" -> listOf(
                cx to (cy - r),
                (cx + r) to (cy + r * 0.8f),
                (cx - r) to (cy + r * 0.8f),
                cx to (cy - r)
            )
            "heart" -> {
                val steps = 32
                val scale = r / 16f
                (0..steps).map { i ->
                    val t = (2.0 * PI * i / steps)
                    val x = 16.0 * sin(t).pow(3.0)
                    val y = -(13.0 * cos(t) - 5.0 * cos(2.0 * t) - 2.0 * cos(3.0 * t) - cos(4.0 * t))
                    (cx + (x * scale).toFloat()) to (cy + (y * scale).toFloat())
                }
            }
            "star" -> {
                val inner = r * 0.42f
                (0..10).map { i ->
                    val angle = -PI / 2.0 + i * (PI / 5.0)
                    val dist = if (i % 2 == 0) r else inner
                    (cx + dist * cos(angle).toFloat()) to (cy + dist * sin(angle).toFloat())
                }
            }
            "line" -> listOf(
                (cx - r) to cy,
                (cx + r) to cy
            )
            else -> emptyList()
        }
    }
}
