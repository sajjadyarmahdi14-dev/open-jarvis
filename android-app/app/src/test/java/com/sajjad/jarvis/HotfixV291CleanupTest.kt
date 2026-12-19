package com.sajjad.jarvis

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotfixV291CleanupTest {

    @Test
    fun testV291ForcedStandaloneMigrationAndHeaderLabel() {
        val migrated = ServerConfig.computeV291StandaloneMigration(
            alreadyMigrated = false,
            currentStandalone = false,
            currentLegacyVps = true,
            currentCustomEdgeTts = true
        )
        assertTrue(migrated.standaloneMode)
        assertFalse(migrated.legacyVpsEnabled)
        assertFalse(migrated.customEdgeTtsVpsEnabled)
        assertTrue(migrated.markMigrated)

        // Header shows STANDALONE • LOCAL instead of 31.57.63.41:8765
        assertEquals(
            "STANDALONE • TAP MIC",
            ServerConfig.formatHeaderHostLabel(
                standaloneMode = migrated.standaloneMode,
                legacyVpsEnabled = migrated.legacyVpsEnabled,
                serverUrl = "http://31.57.63.41:8765"
            )
        )

        // Zero calls to legacy VPS endpoints after migration
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = migrated.standaloneMode,
                legacyVpsEnabled = migrated.legacyVpsEnabled,
                customEdgeTtsVpsEnabled = migrated.customEdgeTtsVpsEnabled,
                endpointPath = "/api/stt",
                serverUrl = "http://31.57.63.41:8765"
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = migrated.standaloneMode,
                legacyVpsEnabled = migrated.legacyVpsEnabled,
                customEdgeTtsVpsEnabled = migrated.customEdgeTtsVpsEnabled,
                endpointPath = "/api/tts",
                serverUrl = "http://31.57.63.41:8765"
            )
        )

        // Once migrated, user's explicit toggle choice is respected
        val secondRun = ServerConfig.computeV291StandaloneMigration(
            alreadyMigrated = true,
            currentStandalone = true,
            currentLegacyVps = true,
            currentCustomEdgeTts = false
        )
        assertTrue(secondRun.legacyVpsEnabled)
        assertEquals(
            "31.57.63.41:8765",
            ServerConfig.formatHeaderHostLabel(
                standaloneMode = true,
                legacyVpsEnabled = true,
                serverUrl = "http://31.57.63.41:8765"
            )
        )
    }

    @Test
    fun testSilentStreamMuteGuardRespectsPriorStateAndNeverMutesMusic() {
        val preMuted = setOf(AudioManager.STREAM_SYSTEM)
        val events = mutableListOf<Pair<Int, Boolean>>()

        val guard = NativeSpeechRecognizerManager.SilentStreamMuteGuard(
            isStreamMutedProvider = { stream -> stream in preMuted },
            setStreamMutedAction = { stream, mute -> events.add(stream to mute) }
        )

        // Must never target STREAM_MUSIC
        assertFalse(AudioManager.STREAM_MUSIC in guard.targetStreams)
        assertTrue(AudioManager.STREAM_NOTIFICATION in guard.targetStreams)
        assertTrue(AudioManager.STREAM_SYSTEM in guard.targetStreams)

        guard.muteForRecognizer()
        // Only STREAM_NOTIFICATION was unmuted before, so only it gets muted
        assertEquals(listOf(AudioManager.STREAM_NOTIFICATION to true), events)
        assertEquals(setOf(AudioManager.STREAM_NOTIFICATION), guard.activeMutedStreams())

        guard.restoreStreams()
        assertEquals(
            listOf(
                AudioManager.STREAM_NOTIFICATION to true,
                AudioManager.STREAM_NOTIFICATION to false
            ),
            events
        )
        assertTrue(guard.activeMutedStreams().isEmpty())

        // Second restore is a safe no-op
        guard.restoreStreams()
        assertEquals(2, events.size)
    }
}
