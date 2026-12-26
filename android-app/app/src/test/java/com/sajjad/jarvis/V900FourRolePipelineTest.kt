package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V900FourRolePipelineTest {

    private val primary = RoleSlotConfig(
        provider = DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO,
        apiKey = "AIzaPrimaryKey1234",
        model = "models/gemini-2.5-flash",
        baseUrl = ""
    )

    @Test
    fun resolveRoleConfig_blankSlot_inheritsPrimaryAndStripsGeminiPrefix() {
        val resolved = AgentRoleConfig.resolveRoleConfig(
            role = AgentRole.PLANNER,
            slots = emptyMap(),
            primaryConfig = primary
        )
        assertEquals(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, resolved.provider)
        assertEquals("AIzaPrimaryKey1234", resolved.apiKey)
        assertEquals("gemini-2.5-flash", resolved.model)
        assertFalse(AgentRoleConfig.hasDedicatedSlot(AgentRole.PLANNER, emptyMap()))
    }

    @Test
    fun resolveRoleConfig_customKey_usesDedicatedSlotAndTrims() {
        val slots = mapOf(
            AgentRole.SCREEN_VISION to RoleSlotConfig(
                provider = "  openrouter  ",
                apiKey = "  sk-or-custom-9876  ",
                model = "  qwen/qwen2.5-vl-72b-instruct  "
            )
        )
        val resolved = AgentRoleConfig.resolveRoleConfig(AgentRole.SCREEN_VISION, slots, primary)
        assertEquals("openrouter", resolved.provider)
        assertEquals("sk-or-custom-9876", resolved.apiKey)
        assertEquals("qwen/qwen2.5-vl-72b-instruct", resolved.model)
        assertTrue(AgentRoleConfig.hasDedicatedSlot(AgentRole.SCREEN_VISION, slots))
    }

    @Test
    fun resolveRoleConfig_modelOnlyOverride_inheritsPrimaryKeyAndStripsPrefix() {
        val slots = mapOf(
            AgentRole.PLANNER to RoleSlotConfig(
                provider = "",
                apiKey = "   ",
                model = "  models/gemini-2.5-flash-lite  "
            )
        )
        val resolved = AgentRoleConfig.resolveRoleConfig(AgentRole.PLANNER, slots, primary)
        assertEquals("AIzaPrimaryKey1234", resolved.apiKey)
        assertEquals("gemini-2.5-flash-lite", resolved.model)
        assertFalse(AgentRoleConfig.hasDedicatedSlot(AgentRole.PLANNER, slots))
    }

    @Test
    fun maskApiKey_andActiveSlotSummary_neverExposeRawSecrets() {
        assertEquals("...1234", AgentRoleConfig.maskApiKey("AIzaPrimaryKey1234"))
        assertEquals("****", AgentRoleConfig.maskApiKey("abc"))
        assertEquals("", AgentRoleConfig.maskApiKey("   "))

        val slots = mapOf(
            AgentRole.SCREEN_VISION to RoleSlotConfig(
                provider = "google_ai_studio",
                apiKey = "AIzaSecretVisionKey9999",
                model = "models/gemini-2.5-flash"
            )
        )
        val summary = AgentRoleConfig.activeSlotSummary(AgentRole.SCREEN_VISION, slots, primary)
        assertTrue(summary.contains("Custom"))
        assertTrue(summary.contains("...9999"))
        assertFalse(summary.contains("AIzaSecretVisionKey9999"))
    }

    @Test
    fun findBestLocalMediaMatch_matchesEnglishAndPersianAndReturnsNullWhenAbsent() {
        val items = listOf(
            DeviceAwarenessIndex.LocalMediaItem(1L, "Dreams", "Fleetwood Mac", "dreams.mp3", DeviceAwarenessIndex.MediaType.AUDIO, "content://media/external/audio/media/1"),
            DeviceAwarenessIndex.LocalMediaItem(2L, "شب بارانی", "همایون شجریان", "shabe_barani.mp3", DeviceAwarenessIndex.MediaType.AUDIO, "content://media/external/audio/media/2"),
            DeviceAwarenessIndex.LocalMediaItem(3L, "Interstellar", "", "Interstellar.2014.mkv", DeviceAwarenessIndex.MediaType.VIDEO, "content://media/external/video/media/3")
        )

        val enHit = DeviceAwarenessIndex.findBestLocalMediaMatch("play the song dreams", items, DeviceAwarenessIndex.MediaType.AUDIO)
        assertNotNull(enHit)
        assertEquals(1L, enHit?.id)

        val faHit = DeviceAwarenessIndex.findBestLocalMediaMatch("آهنگ شب بارانی رو پخش کن", items, DeviceAwarenessIndex.MediaType.AUDIO)
        assertNotNull(faHit)
        assertEquals(2L, faHit?.id)

        val vidHit = DeviceAwarenessIndex.findBestLocalMediaMatch("movie interstellar", items, DeviceAwarenessIndex.MediaType.VIDEO)
        assertNotNull(vidHit)
        assertEquals(3L, vidHit?.id)

        assertNull(DeviceAwarenessIndex.findBestLocalMediaMatch("nonexistent symphony xyz", items, DeviceAwarenessIndex.MediaType.AUDIO))
    }

    @Test
    fun shouldPreferVisionForGoal_triggersOnVisualSpatialAndSparseScreens() {
        assertTrue(UnifiedAgentBrain.shouldPreferVisionForGoal("switch keyboard language", elementCount = 20))
        assertTrue(UnifiedAgentBrain.shouldPreferVisionForGoal("tap the blue icon on the top right", elementCount = 15))
        assertTrue(UnifiedAgentBrain.shouldPreferVisionForGoal("زبان کیبورد رو عوض کن", elementCount = 18))
        assertTrue(UnifiedAgentBrain.shouldPreferVisionForGoal("open telegram", elementCount = 2))
        assertFalse(UnifiedAgentBrain.shouldPreferVisionForGoal("open telegram", elementCount = 18))
    }
}
