package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v6.7.0:
 * 1. Foreground app context-awareness & Camera -> Gallery wrong-switch guard.
 * 2. Extreme token-saver: compact prompt, indexed screen tree compression, 150-token output cap, last-3 history.
 * 3. Vision-on-demand gating and compact 480px / 48% JPEG encoding constants.
 * 4. EN/FA mode/action synonym expansion.
 */
class V670ContextAndTokenSaverTest {

    @Test
    fun cameraGuard_blocksWrongGalleryLaunchUnlessExplicitlyRequested() {
        assertTrue(UnifiedAgentBrain.isCameraPackage("com.android.camera"))
        assertTrue(UnifiedAgentBrain.isCameraPackage("com.xiaomi.camera"))
        assertTrue(UnifiedAgentBrain.isCameraPackage("com.sec.android.app.camera"))
        assertFalse(UnifiedAgentBrain.isCameraPackage("com.google.android.youtube"))

        assertTrue(
            UnifiedAgentBrain.shouldBlockGalleryLaunchFromCamera(
                currentPkg = "com.android.camera",
                targetApp = "Gallery",
                goal = "swipe to video"
            )
        )
        assertTrue(
            UnifiedAgentBrain.shouldBlockGalleryLaunchFromCamera(
                currentPkg = "com.android.camera",
                targetApp = "Videos",
                goal = "go to videos"
            )
        )
        assertFalse(
            UnifiedAgentBrain.shouldBlockGalleryLaunchFromCamera(
                currentPkg = "com.android.camera",
                targetApp = "Gallery",
                goal = "open gallery and show my saved photos"
            )
        )
        assertFalse(
            UnifiedAgentBrain.shouldBlockGalleryLaunchFromCamera(
                currentPkg = "com.google.android.apps.nexuslauncher",
                targetApp = "Gallery",
                goal = "open gallery"
            )
        )
    }

    @Test
    fun compactPromptAndScreenTree_achieveLargeTokenReduction() {
        val verbose = """
            {"app":"com.android.camera","elements":[
              {"text":"Video","clickable":true,"id":"com.android.camera:id/mode_video"},
              {"text":"Photo","clickable":true,"id":"com.android.camera:id/mode_photo"},
              {"text":"Video","clickable":true,"id":"com.android.camera:id/mode_video_dup"},
              {"text":"Shutter","clickable":true,"id":"com.android.camera:id/shutter_btn"}
            ]}
        """.trimIndent()
        val compressed = UnifiedAgentBrain.compressScreenTree(verbose)
        assertTrue(compressed.contains("1:Video"))
        assertTrue(compressed.contains("2:Photo"))
        assertTrue(compressed.contains("3:Shutter"))
        assertFalse(compressed.contains("com.android.camera:id/"))
        assertTrue("Expected compact output to be much smaller than verbose JSON", compressed.length < verbose.length / 4)

        val prompt = UnifiedAgentBrain.buildAutonomousStepPrompt(
            goal = "swipe to video",
            stepIndex = 0,
            maxSteps = UnifiedAgentBrain.MAX_STEPS,
            stepHistory = listOf("1:open_camera ok", "2:tap x ok", "3:tap y ok", "4:swipe left ok"),
            screenJson = verbose,
            currentPackage = "com.android.camera"
        )
        assertTrue(prompt.contains("APP: Camera (com.android.camera)"))
        assertTrue(prompt.contains("STAY in CURRENT app"))
        assertFalse(prompt.contains("Video mode"))
        assertFalse("Oldest history entry beyond last 3 should be trimmed", prompt.contains("1:open_camera ok"))
        assertTrue(prompt.contains("4:swipe left ok"))
        assertTrue("Expected compact prompt under 220 est tokens", UnifiedAgentBrain.estimateTokens(prompt) < 220)
    }

    @Test
    fun visionOnDemandAndTokenSaverConstants_areTightlyCapped() {
        assertEquals(480, VisionEngine.MAX_VISION_DIMENSION)
        assertEquals(48, VisionEngine.JPEG_QUALITY)
        assertEquals(384, UnifiedAgentBrain.AGENT_MAX_OUTPUT_TOKENS)
        assertEquals(42, UnifiedAgentBrain.MAX_INDEXED_NODES)
        assertEquals(3, UnifiedAgentBrain.MAX_HISTORY_LINES)

        assertFalse(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 20, packageName = "com.android.settings", goal = "turn on wifi"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 3, packageName = "com.example.app", goal = "tap"))
        assertTrue(UnifiedAgentBrain.shouldAttachPixelVision(nodeCount = 20, packageName = "com.android.settings", goal = "turn on wifi", prevStepFailed = true))
    }

    @Test
    fun expandSynonyms_coversEnglishAndPersianModeLabels() {
        val vid = UnifiedAgentBrain.expandSynonyms("video")
        assertTrue(vid.contains("ویدیو"))
        assertTrue(vid.contains("فیلم"))
        assertTrue(UnifiedAgentBrain.expandSynonyms("search").contains("جستجو"))
        assertTrue(UnifiedAgentBrain.expandSynonyms("download").contains("دانلود"))
    }
}
