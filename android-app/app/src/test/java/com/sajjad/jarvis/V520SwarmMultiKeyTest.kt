package com.sajjad.jarvis

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit test suite for OpenJarvis v5.2.0 Swarm & Multi-Key Racing Edition.
 */
class V520SwarmMultiKeyTest {

    @Before
    fun setUp() {
        ApiKeyPool.clearForTests()
    }

    @After
    fun tearDown() {
        ApiKeyPool.clearForTests()
    }

    @Test
    fun swarmOrchestrator_selectsOnlyNeededAgentsAndRunsParallel() = runBlocking {
        assertEquals(
            setOf(JarvisSwarmOrchestrator.AgentRole.FAST_CHAT),
            JarvisSwarmOrchestrator.selectAgents("Tell me a joke")
        )
        assertEquals(
            setOf(JarvisSwarmOrchestrator.AgentRole.SCREEN_ACTION),
            JarvisSwarmOrchestrator.selectAgents("open YouTube and scroll down")
        )
        val combined = JarvisSwarmOrchestrator.selectAgents("check my email and debug this python error in Termux")
        assertTrue(combined.contains(JarvisSwarmOrchestrator.AgentRole.CODE_TERMUX))
        assertTrue(combined.contains(JarvisSwarmOrchestrator.AgentRole.RESEARCH_MEMORY))
        assertFalse(combined.contains(JarvisSwarmOrchestrator.AgentRole.FAST_CHAT))

        assertEquals("2 agents working...", JarvisSwarmOrchestrator.formatStatusLabel(2, isFa = false))
        assertEquals("2 ایجنت فعال...", JarvisSwarmOrchestrator.formatStatusLabel(2, isFa = true))

        val results = JarvisSwarmOrchestrator.executeParallel(combined, timeoutMs = 1_000L) { role ->
            "Done:${role.name}"
        }
        assertEquals(2, results.size)
        val synth = JarvisSwarmOrchestrator.synthesizeResults(results)
        assertTrue(synth.contains("CODE_TERMUX"))
        assertTrue(synth.contains("RESEARCH_MEMORY"))
    }

    @Test
    fun apiKeyPool_tracksLatencyCooldownsAndHedgedRacing() = runBlocking {
        val k1 = ApiKeyPool.addKey("google_ai", "Slow Primary", "AIzaSlow", id = "k1")
        val k2 = ApiKeyPool.addKey("openrouter", "Fast Backup", "sk-or-Fast", id = "k2")

        ApiKeyPool.recordSuccess(k1.id, latencyMs = 950L)
        ApiKeyPool.recordSuccess(k2.id, latencyMs = 210L)

        val ranked = ApiKeyPool.getRankedHealthyKeys(nowMs = 1_000L)
        assertEquals("k2", ranked.first().id)

        // Trigger HTTP 429 cooldown on k2 -> k1 becomes top healthy key
        ApiKeyPool.recordFailure(k2.id, httpCode = 429, nowMs = 1_000L, cooldownMs = 30_000L)
        val after429 = ApiKeyPool.getRankedHealthyKeys(nowMs = 2_000L)
        assertEquals(1, after429.size)
        assertEquals("k1", after429[0].id)
        assertTrue(ApiKeyPool.listKeys().first { it.id == "k2" }.statusBadge(2_000L).startsWith("COOLDOWN"))

        // After cooldown expires -> both healthy
        assertEquals(2, ApiKeyPool.getRankedHealthyKeys(nowMs = 35_000L).size)

        // Hedged race: primary stalls > 40 ms, backup wins fast
        val (winner, value) = ApiKeyPool.raceWithHedge(k1, k2, hedgeDelayMs = 40L) { entry ->
            if (entry.id == "k1") {
                delay(400L)
                "slow"
            } else {
                "fast"
            }
        }
        assertEquals("k2", winner.id)
        assertEquals("fast", value)
    }

    @Test
    fun wakeOnLanHelper_validatesMacAndBuildsExact102ByteMagicPacket() {
        assertTrue(WakeOnLanHelper.isValidMac("AA:BB:CC:DD:EE:FF"))
        assertTrue(WakeOnLanHelper.isValidMac("aa-bb-cc-dd-ee-ff"))
        assertFalse(WakeOnLanHelper.isValidMac("not-a-mac"))
        assertTrue(WakeOnLanHelper.isWakePcCommand("wake my PC"))
        assertTrue(WakeOnLanHelper.isWakePcCommand("کامپیوتر رو روشن کن"))

        val packet = WakeOnLanHelper.buildMagicPacket("AA:BB:CC:DD:EE:FF")
        assertEquals(102, packet.size)
        for (i in 0 until 6) {
            assertEquals(0xFF.toByte(), packet[i])
        }
        assertEquals(0xAA.toByte(), packet[6])
        assertEquals(0xBB.toByte(), packet[7])
        assertEquals(0xFF.toByte(), packet[101])
    }

    @Test
    fun chainedMacroEngine_checksParallelIndependence() {
        assertTrue(ChainedMacroEngine.areStepsIndependent("open YouTube", "take a note hello"))
        assertFalse(ChainedMacroEngine.areStepsIndependent("open YouTube", "play first video"))
    }

    @Test
    fun ghostCursorOverlay_formatsCoachingCueLabel() {
        assertEquals("Step 2/4 • Click Export", GhostCursorOverlay.formatCoachingCueLabel(2, 4, "Click Export"))
        assertEquals("Step 1/1 • Tap here", GhostCursorOverlay.formatCoachingCueLabel(0, 0, "  "))
    }
}
