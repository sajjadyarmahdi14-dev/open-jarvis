package com.sajjad.jarvis

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.Display
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Hybrid Vision Capture (v3.0.0 "Invisible Hand").
 *
 * Uses Android 11+ (API 30+) AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY, ...)
 * with zero MediaProjection popup, downscales cleanly to max 720px long side, and JPEG-compresses
 * (~60% quality) to compact base64. Gracefully returns null on API < 30 or FLAG_SECURE screens.
 */
object ScreenVisionCapture {

    const val DEFAULT_MAX_DIMENSION = 720
    const val DEFAULT_JPEG_QUALITY = 60

    /**
     * Captures a compact JPEG base64 screenshot if supported; returns null otherwise.
     */
    suspend fun captureBase64Jpeg(
        service: AccessibilityService,
        maxDimension: Int = DEFAULT_MAX_DIMENSION,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null

        val rawBitmap = takeScreenshotBitmapApi30(service) ?: return null
        return withContext(Dispatchers.Default) {
            var scaled: Bitmap? = null
            try {
                scaled = downscaleIfNeeded(rawBitmap, maxDimension)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 90), out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Exception) {
                null
            } finally {
                if (scaled != null && scaled !== rawBitmap) {
                    runCatching { scaled.recycle() }
                }
                runCatching { rawBitmap.recycle() }
            }
        }
    }

    private suspend fun takeScreenshotBitmapApi30(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val buffer = result.hardwareBuffer
                            val bitmap = try {
                                val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hw?.recycle()
                                soft
                            } catch (_: Exception) {
                                null
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (cont.isActive) cont.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxDimension || w <= 0 || h <= 0) return bitmap
        val scale = maxDimension.toFloat() / longest.toFloat()
        val targetW = (w * scale).roundToInt().coerceAtLeast(1)
        val targetH = (h * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }
}
