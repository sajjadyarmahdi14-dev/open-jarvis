package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V700EchoShieldAndStopTest {

    @Test
    fun isLikelySelfEcho_blocksJarvisEchoesAndAllowsRealCommandsAndStop() {
        assertTrue(BargeInController.isLikelySelfEcho("Opening Chrome, sir", "Opening Chrome, sir.", 400L))
        assertTrue(BargeInController.isLikelySelfEcho("Chrome is open, sir", "Opened Chrome.", 800L))
        assertTrue(BargeInController.isLikelySelfEcho("Checking screen...", "Working", 1000L))
        assertTrue(BargeInController.isLikelySelfEcho("Opened Telegram", "Opened Telegram.", 1200L))

        // Real new commands pass cleanly
        assertFalse(BargeInController.isLikelySelfEcho("Open Telegram", "Opened Chrome.", 1000L))
        assertFalse(BargeInController.isLikelySelfEcho("scroll down", "Opened Instagram.", 1000L))

        // Expired window allows repeat command legitimately
        assertFalse(BargeInController.isLikelySelfEcho("Opened Chrome", "Opened Chrome.", 5000L))

        // Hard stop ALWAYS bypasses echo shield
        assertFalse(BargeInController.isLikelySelfEcho("stop", "stop", 100L))
        assertFalse(BargeInController.isLikelySelfEcho("it's over", "it's over", 100L))
    }

    @Test
    fun isHardStopCommand_recognizesExpandedEnglishAndPersianPhrases() {
        assertTrue(BargeInController.isHardStopCommand("Jarvis stop"))
        assertTrue(BargeInController.isHardStopCommand("stop it"))
        assertTrue(BargeInController.isHardStopCommand("it's over"))
        assertTrue(BargeInController.isHardStopCommand("it's done"))
        assertTrue(BargeInController.isHardStopCommand("cancel"))
        assertTrue(BargeInController.isHardStopCommand("abort"))
        assertTrue(BargeInController.isHardStopCommand("enough"))
        assertTrue(BargeInController.isHardStopCommand("استاپ"))
        assertTrue(BargeInController.isHardStopCommand("بسه"))
        assertTrue(BargeInController.isHardStopCommand("تمومه"))
        assertTrue(BargeInController.isHardStopCommand("توقف"))

        // Bare wake word or normal command must NOT trigger hard abort
        assertFalse(BargeInController.isHardStopCommand("jarvis"))
        assertFalse(BargeInController.isHardStopCommand("open chrome"))
    }

    @Test
    fun parseFastInAppAction_recognizesOpenComments() {
        assertEquals(UnifiedAgentBrain.FastAction.OpenComments, UnifiedAgentBrain.parseFastInAppAction("open comments"))
        assertEquals(UnifiedAgentBrain.FastAction.OpenComments, UnifiedAgentBrain.parseFastInAppAction("comments"))
        assertEquals(UnifiedAgentBrain.FastAction.OpenComments, UnifiedAgentBrain.parseFastInAppAction("کامنت"))
        assertEquals(UnifiedAgentBrain.FastAction.OpenComments, UnifiedAgentBrain.parseFastInAppAction("نظرات"))
    }

    @Test
    fun defaults_hideStickerPilotAndSetSnappySilenceThresholds() {
        assertFalse(StickerPilotOverlay.isVisibleEnabled)
        assertEquals(650L, BargeInController.POST_TTS_ECHO_COOLDOWN_MS)
        assertEquals(1400L, NativeSpeechRecognizerManager.DEFAULT_COMPLETE_SILENCE_MS)
        assertEquals(1400L, NativeSpeechRecognizerManager.PERSIAN_COMPLETE_SILENCE_MS)
        assertEquals(1200L, NativeSpeechRecognizerManager.POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(900L, NativeSpeechRecognizerManager.MIN_SPEECH_LENGTH_MS)
    }
}
