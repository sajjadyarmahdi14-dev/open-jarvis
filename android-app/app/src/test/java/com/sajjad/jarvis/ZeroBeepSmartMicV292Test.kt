package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroBeepSmartMicV292Test {

    @Test
    fun testSpeechRecognizerNeverAutoRestartsInStandbyOrOnError() {
        // STANDBY must NEVER restart -> zero beeps, zero music pausing
        assertFalse(
            NativeSpeechRecognizerManager.shouldRestartAfterEvent(
                inActiveConversation = false,
                followUpsUsed = 0,
                isErrorEvent = false
            )
        )

        // ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT / any error must NEVER restart
        assertFalse(
            NativeSpeechRecognizerManager.shouldRestartAfterEvent(
                inActiveConversation = true,
                followUpsUsed = 0,
                isErrorEvent = true
            )
        )

        // Inside 8s ACTIVE_CONVERSATION window: allow at most 1 follow-up listen
        assertTrue(
            NativeSpeechRecognizerManager.shouldRestartAfterEvent(
                inActiveConversation = true,
                followUpsUsed = 0,
                isErrorEvent = false
            )
        )
        assertFalse(
            NativeSpeechRecognizerManager.shouldRestartAfterEvent(
                inActiveConversation = true,
                followUpsUsed = 1,
                isErrorEvent = false
            )
        )
    }

    @Test
    fun testHeaderStatusShowsStandaloneTapMic() {
        assertEquals(
            "STANDALONE • TAP MIC",
            ServerConfig.formatHeaderHostLabel(
                standaloneMode = true,
                legacyVpsEnabled = false,
                serverUrl = "http://31.57.63.41:8765"
            )
        )
        assertEquals(
            "31.57.63.41:8765",
            ServerConfig.formatHeaderHostLabel(
                standaloneMode = true,
                legacyVpsEnabled = true,
                serverUrl = "http://31.57.63.41:8765"
            )
        )
    }
}
