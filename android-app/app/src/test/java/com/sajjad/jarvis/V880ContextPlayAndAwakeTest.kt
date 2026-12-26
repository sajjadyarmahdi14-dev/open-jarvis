package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.8.0:
 * 1. Compose-box overwrite guard protects existing text ("سلام") unless explicit type/write verb.
 * 2. Expanded EN & FA standalone send commands ("پیام رو بفرست", "پیامو بفرست", "send the message").
 * 3. Context-aware play keeps "این فیلم رو پلی کن" inside MX Player/VLC and never triggers parsePlaySongQuery.
 * 4. Smart song-not-found question instead of blind search fallback.
 * 5. Extended active-conversation awake window (>= 120_000L).
 */
class V880ContextPlayAndAwakeTest {

    @Test
    fun composeOverwriteGuard_protectsExistingDraftUnlessExplicitTypingVerb() {
        assertTrue(UnifiedAgentBrain.shouldProtectExistingComposeText("سلام", "pyramids"))
        assertTrue(UnifiedAgentBrain.shouldProtectExistingComposeText("سلام", "پیام رو بفرست"))
        assertFalse(UnifiedAgentBrain.shouldProtectExistingComposeText("سلام", "type hello"))
        assertFalse(UnifiedAgentBrain.shouldProtectExistingComposeText("سلام", "replace with hi"))
        assertFalse(UnifiedAgentBrain.shouldProtectExistingComposeText("سلام", "بنویس خداحافظ"))
        assertFalse(UnifiedAgentBrain.shouldProtectExistingComposeText("", "pyramids"))
    }

    @Test
    fun isStandaloneSendCommand_matchesExpandedNaturalEnAndFaPhrases() {
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("پیام رو بفرست"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("پیامو بفرست"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("این پیام رو بفرست"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("پیام را ارسال کن"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("ارسال پیام"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send the message"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send this message"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("send my message"))
        assertTrue(UnifiedAgentBrain.isStandaloneSendCommand("جارویس پیام رو بفرست"))
    }

    @Test
    fun contextAwarePlay_staysInLocalMediaPlayerAndRejectsDemonstratives() {
        assertTrue(UnifiedAgentBrain.isDemonstrativeOrCurrentAppPlay("این فیلم رو پلی کن", "com.mxtech.videoplayer.ad"))
        assertTrue(UnifiedAgentBrain.isDemonstrativeOrCurrentAppPlay("play this movie", "com.mxtech.videoplayer.ad"))
        assertTrue(UnifiedAgentBrain.isDemonstrativeOrCurrentAppPlay("play", "org.videolan.vlc"))
        assertFalse(UnifiedAgentBrain.isDemonstrativeOrCurrentAppPlay("play dreams", "com.miui.home"))

        assertNull(UnifiedAgentBrain.parsePlaySongQuery("play this movie"))
        assertNull(UnifiedAgentBrain.parsePlaySongQuery("play this video"))
        assertNull(UnifiedAgentBrain.parsePlaySongQuery("play this"))
        assertEquals("dreams", UnifiedAgentBrain.parsePlaySongQuery("jarvis play dreams"))
    }

    @Test
    fun songNotFoundQuestion_asksPolitelyInEnAndFa() {
        val en = UnifiedAgentBrain.buildSongNotFoundQuestion("dreams", isFa = false)
        assertTrue(en.contains("dreams"))
        assertTrue(en.contains("?"))
        val fa = UnifiedAgentBrain.buildSongNotFoundQuestion("dreams", isFa = true)
        assertTrue(fa.contains("dreams"))
        assertTrue(fa.contains("؟"))
    }

    @Test
    fun activeConversationTimeout_isAtLeastTwoMinutes() {
        assertTrue(ProVoiceEngine.ACTIVE_CONV_WINDOW_MS >= 120_000L)
        assertTrue(ProVoiceEngine.ACTIVE_CONV_NO_SPEECH_TIMEOUT_MS >= 120_000L)
    }
}
