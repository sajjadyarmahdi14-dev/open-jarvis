package com.sajjad.jarvis

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM regression & feature test suite for OpenJarvis v4.0.0 (Always-On Ultimate).
 */
class UltimateV400Test {

    @Before
    fun setUp() {
        AlwaysOnScreenContext.isAlwaysOnEyeEnabled = true
        AlwaysOnScreenContext.clear()
    }

    @After
    fun tearDown() {
        AlwaysOnScreenContext.clear()
    }

    @Test
    fun alwaysOnScreenContext_detectsEnAndFaScreenQueries() {
        assertTrue(AlwaysOnScreenContext.shouldAttachScreenContext("What's on my screen?"))
        assertTrue(AlwaysOnScreenContext.shouldAttachScreenContext("Explain this page please"))
        assertTrue(AlwaysOnScreenContext.shouldAttachScreenContext("این چیه؟"))
        assertTrue(AlwaysOnScreenContext.shouldAttachScreenContext("برام توضیحش بده"))
        assertFalse(AlwaysOnScreenContext.shouldAttachScreenContext("What time is it in London?"))
        assertFalse(AlwaysOnScreenContext.shouldAttachScreenContext("   "))
    }

    @Test
    fun alwaysOnScreenContext_debouncesAndRedactsSensitiveData() {
        val firstAccepted = AlwaysOnScreenContext.recordSnapshot(
            packageName = "com.android.chrome",
            windowTitle = "API Keys",
            rawTreeText = "Key: sk-or-v1-1234567890abcdef1234567890abcdef OTP: 482910",
            nowMs = 1_000L
        )
        assertTrue(firstAccepted)

        // Within 450 ms debounce window -> rejected
        val debounced = AlwaysOnScreenContext.recordSnapshot(
            packageName = "com.android.chrome",
            windowTitle = "Rapid Change",
            rawTreeText = "ignored",
            nowMs = 1_200L
        )
        assertFalse(debounced)

        val latest = AlwaysOnScreenContext.getLatest()
        assertNotNull(latest)
        assertEquals("com.android.chrome", latest!!.packageName)
        assertFalse(latest.redactedSummary.contains("sk-or-v1-1234567890abcdef"))
        assertTrue(latest.redactedSummary.contains("[hidden]"))

        // After 450 ms -> accepted
        val secondAccepted = AlwaysOnScreenContext.recordSnapshot(
            packageName = "com.termux",
            windowTitle = "Termux",
            rawTreeText = "git status",
            nowMs = 1_500L
        )
        assertTrue(secondAccepted)

        val block = AlwaysOnScreenContext.buildContextPromptBlock()
        assertTrue(block.contains("[LIVE_SCREEN_CONTEXT"))
        assertTrue(block.contains("com.termux"))
        assertTrue(block.contains("Recent apps: com.android.chrome"))
    }

    @Test
    fun drawShapeEngine_parsesEnAndFaCommands() {
        assertEquals("circle", DrawShapeEngine.parseDrawShapeCommand("draw a circle"))
        assertEquals("heart", DrawShapeEngine.parseDrawShapeCommand("Sketch a Heart"))
        assertEquals("star", DrawShapeEngine.parseDrawShapeCommand("paint the star"))
        assertEquals("circle", DrawShapeEngine.parseDrawShapeCommand("یه دایره بکش"))
        assertEquals("heart", DrawShapeEngine.parseDrawShapeCommand("یک قلب رسم کن"))
        assertEquals("triangle", DrawShapeEngine.parseDrawShapeCommand("مثلث بکش"))
        assertEquals("square", DrawShapeEngine.parseDrawShapeCommand("مربع بکش"))
        assertEquals("line", DrawShapeEngine.parseDrawShapeCommand("خط بکش"))
        assertNull(DrawShapeEngine.parseDrawShapeCommand("open settings"))
    }

    @Test
    fun drawShapeEngine_generatesValidStrokePoints() {
        val shapes = listOf("circle", "square", "triangle", "heart", "star", "line")
        for (shape in shapes) {
            val pts = DrawShapeEngine.generateShapePoints(shape, cx = 540f, cy = 960f, radius = 180f)
            assertTrue("Expected >= 2 points for $shape", pts.size >= 2)
            assertTrue("All points must be finite for $shape", pts.all { it.first.isFinite() && it.second.isFinite() })
        }
        assertTrue(DrawShapeEngine.generateShapePoints("unknown_shape", 0f, 0f, 100f).isEmpty())
    }

    @Test
    fun nativeSpeechRecognizer_resolvesPatientSilenceThresholds() {
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("en-US"))
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("en-GB"))
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("fa-IR"))
        assertEquals(3500L, NativeSpeechRecognizerManager.resolveSilenceLengthMs("FA"))
        assertEquals(2000L, NativeSpeechRecognizerManager.MIN_SPEECH_LENGTH_MS)
    }

    @Test
    fun notificationListener_formatsAndRedactsEmailSummary() {
        val emptyEn = JarvisNotificationListener.formatEmailsSummary(emptyList(), isFa = false)
        assertTrue(emptyEn.contains("No recent email"))
        val emptyFa = JarvisNotificationListener.formatEmailsSummary(emptyList(), isFa = true)
        assertTrue(emptyFa.contains("ایمیل"))

        val email = JarvisNotificationListener.CachedNotification(
            key = "k1",
            packageName = "com.google.android.gm",
            appLabel = "Gmail",
            senderTitle = "Alice",
            messageText = "Your verification code is 739104",
            timestamp = 1_000L,
            action = null,
            remoteInput = null,
            replyPendingIntent = null,
            contentIntent = null
        )
        val nonEmail = JarvisNotificationListener.CachedNotification(
            key = "k2",
            packageName = "org.telegram.messenger",
            appLabel = "Telegram",
            senderTitle = "Bob",
            messageText = "Hello",
            timestamp = 2_000L,
            action = null,
            remoteInput = null,
            replyPendingIntent = null,
            contentIntent = null
        )

        val summary = JarvisNotificationListener.formatEmailsSummary(listOf(email, nonEmail), isFa = false)
        assertTrue(summary.contains("1 recent email"))
        assertTrue(summary.contains("Alice"))
        assertFalse(summary.contains("Bob"))
        assertFalse(summary.contains("739104"))
        assertTrue(summary.contains("[hidden]"))
    }

    @Test
    fun invisibleHandAgent_detectsTermuxAndNewV4Actions() {
        assertTrue(InvisibleHandAgent.isTermuxForeground("com.termux"))
        assertTrue(InvisibleHandAgent.isTermuxForeground(" com.TERMUX "))
        assertFalse(InvisibleHandAgent.isTermuxForeground("com.android.chrome"))

        val draw = InvisibleHandAgent.parsePlannedAction("""{"action":"draw_shape","shape":"heart"}""")
        assertTrue(draw is InvisibleHandAgent.PlannedAction.DrawShape)
        assertEquals("heart", (draw as InvisibleHandAgent.PlannedAction.DrawShape).shape)

        val enter = InvisibleHandAgent.parsePlannedAction("""{"action":"press_enter"}""")
        assertTrue(enter is InvisibleHandAgent.PlannedAction.PressEnter)

        val url = InvisibleHandAgent.parsePlannedAction("""{"action":"open_url","url":"https://example.com"}""")
        assertTrue(url is InvisibleHandAgent.PlannedAction.OpenUrl)
        assertEquals("https://example.com", (url as InvisibleHandAgent.PlannedAction.OpenUrl).url)

        val cam = InvisibleHandAgent.parsePlannedAction("""{"action":"open_camera"}""")
        assertTrue(cam is InvisibleHandAgent.PlannedAction.OpenCamera)
    }
}
