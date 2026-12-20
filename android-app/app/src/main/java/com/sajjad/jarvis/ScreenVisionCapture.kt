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
 * Hybrid Vision Capture (v3.0.1 "Invisible Hand" Fix).
 *
 * Uses Android 11+ (API 30+) AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY, ...)
 * with zero MediaProjection popup, downscales cleanly to max 1024px wide, and JPEG-compresses
 * (~70% quality) to compact base64. Gracefully returns null on API < 30 or FLAG_SECURE screens
 * while logging the exact failure reason so the agent seamlessly falls back to UI-Tree mode.
 */
object ScreenVisionCapture {

    private const val TAG = "ScreenVisionCapture"
    const val DEFAULT_MAX_DIMENSION = 1024
    const val DEFAULT_JPEG_QUALITY = 70

    private fun logWarn(message: String) {
        try {
            android.util.Log.w(TAG, message)
        } catch (_: Throwable) {
            // Safe no-op in pure JVM unit tests where android.util.Log is stubbed.
        }
    }

    /**
     * Captures a compact JPEG base64 screenshot if supported; returns null otherwise.
     * Never throws — callers should fall back to Text-Only UI-Tree mode on null.
     */
    suspend fun captureBase64Jpeg(
        service: AccessibilityService,
        maxDimension: Int = DEFAULT_MAX_DIMENSION,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            logWarn("takeScreenshot skipped: API ${Build.VERSION.SDK_INT} < 30 (using UI-tree mode)")
            return null
        }

        val rawBitmap = takeScreenshotBitmapApi30(service) ?: return null
        return withContext(Dispatchers.Default) {
            var scaled: Bitmap? = null
            try {
                scaled = downscaleIfNeeded(rawBitmap, maxDimension)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 90), out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (e: Exception) {
                logWarn("JPEG encoding failed: ${e.message ?: e.javaClass.simpleName}")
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
                            } catch (e: Exception) {
                                logWarn("HardwareBuffer copy failed: ${e.message ?: e.javaClass.simpleName}")
                                null
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (cont.isActive) cont.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            logWarn("AccessibilityService.takeScreenshot failed with errorCode=$errorCode (falling back to UI-tree)")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                logWarn("takeScreenshot threw exception: ${e.message ?: e.javaClass.simpleName}")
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
