package com.sajjad.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V910MultiStepAutoSendWatchdogTest {

    @Test
    fun normalizeCoord_scalesScreenshotNorm1000Norm1AndRealPixels() {
        val screenW = 1080
        val screenH = 2400
        val (srcW, srcH) = UnifiedAgentBrain.computeVisionSourceSize(screenW, screenH, 480)
        assertEquals(216, srcW)
        assertEquals(480, srcH)

        // 0..1 normalized float
        assertEquals(540, UnifiedAgentBrain.normalizeCoord(0.5, screenW))
        assertEquals(1200, UnifiedAgentBrain.normalizeCoord(0.5, screenH))

        // 0..1000 normalized Vision coords
        assertEquals(540, UnifiedAgentBrain.normalizeCoord(500.0, screenW, coordSpace = "norm1000"))
        assertEquals(1800, UnifiedAgentBrain.normalizeCoord(750.0, screenH, coordSpace = "norm1000"))

        // Resized 216x480 screenshot pixel space -> full 1080x2400 physical pixels
        assertEquals(540, UnifiedAgentBrain.normalizeCoord(108.0, screenW, sourceMaxPx = srcW))
        assertEquals(1200, UnifiedAgentBrain.normalizeCoord(240.0, screenH, sourceMaxPx = srcH))

        // Real screen pixel passthrough & clamping
        assertEquals(820, UnifiedAgentBrain.normalizeCoord(820.0, screenW, coordSpace = "screen_px"))
        assertEquals(screenW, UnifiedAgentBrain.normalizeCoord(9999.0, screenW, coordSpace = "screen_px"))
    }

    @Test
    fun parseTapSequence_scalesAndBoundsMultiTapMelody() {
        val json = JSONObject(
            """
            {
              "action": "tap_sequence",
              "coord_space": "norm1000",
              "tap_sequence": [
                {"x": 200, "y": 800, "delay_ms": 180},
                {"x": 500, "y": 800, "delay_ms": 20},
                {"x": 800, "y": 800, "delay_ms": 5000}
              ]
            }
            """.trimIndent()
        )
        val seq = UnifiedAgentBrain.parseTapSequence(json, 1080, 2400, "norm1000")
        assertEquals(3, seq.size)
        assertEquals(216, seq[0].x)
        assertEquals(1920, seq[0].y)
        assertEquals(180L, seq[0].delayMs)
        // Clamped delay bounds [60L, 1200L]
        assertEquals(60L, seq[1].delayMs)
        assertEquals(1200L, seq[2].delayMs)
    }

    @Test
    fun goalImpliesSend_detectsEnglishAndPersianWithoutFalsePositives() {
        assertTrue(UnifiedAgentBrain.goalImpliesSend("say hello to my friend"))
        assertTrue(UnifiedAgentBrain.goalImpliesSend("reply and say hi"))
        assertTrue(UnifiedAgentBrain.goalImpliesSend("tell Ali I'm on my way"))
        assertTrue(UnifiedAgentBrain.goalImpliesSend("بگو سلام"))
        assertTrue(UnifiedAgentBrain.goalImpliesSend("ریپلای کن سلام"))
        assertTrue(UnifiedAgentBrain.goalImpliesSend("پیام بده خوبم"))
        assertFalse(UnifiedAgentBrain.goalImpliesSend("type hello in notes"))
        assertFalse(UnifiedAgentBrain.goalImpliesSend("open calculator"))
    }

    @Test
    fun isMultiStepGoal_detectsMultiClauseGoals() {
        assertTrue(UnifiedAgentBrain.isMultiStepGoal("open Telegram and go to the first group chat and say hello"))
        assertTrue(UnifiedAgentBrain.isMultiStepGoal("تلگرام رو باز کن و به اولین گروه بگو سلام"))
        assertTrue(UnifiedAgentBrain.isMultiStepGoal("play merry christmas on piano"))
        assertFalse(UnifiedAgentBrain.isMultiStepGoal("open telegram"))
        assertFalse(UnifiedAgentBrain.isMultiStepGoal("back"))
    }

    @Test
    fun evaluateLivenessWatchdog_detectsStaleFramesAndStuckStates() {
        val now = 30_000L
        assertEquals(
            ProVoiceEngine.Companion.WatchdogAction.OK,
            ProVoiceEngine.evaluateLivenessWatchdog(now, now - 100L, now - 2_000L, isIdleState = true, isMuted = false, isRecording = true)
        )
        assertEquals(
            ProVoiceEngine.Companion.WatchdogAction.REBUILD_AUDIO,
            ProVoiceEngine.evaluateLivenessWatchdog(now, now - 7_000L, now - 2_000L, isIdleState = true, isMuted = false, isRecording = true)
        )
        assertEquals(
            ProVoiceEngine.Companion.WatchdogAction.RECOVER_TO_STANDBY,
            ProVoiceEngine.evaluateLivenessWatchdog(now, now - 100L, now - 20_000L, isIdleState = false, isMuted = false, isRecording = true)
        )
        assertEquals(
            ProVoiceEngine.Companion.WatchdogAction.OK,
            ProVoiceEngine.evaluateLivenessWatchdog(now, now - 50_000L, now - 50_000L, isIdleState = false, isMuted = true, isRecording = false)
        )
    }
}
