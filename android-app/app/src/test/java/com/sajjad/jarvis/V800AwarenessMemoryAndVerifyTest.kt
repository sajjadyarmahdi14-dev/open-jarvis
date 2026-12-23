package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v8.0.0:
 * 1. DeviceAwarenessIndex category inference & smart resolution (no hardcoded YouTube Music).
 * 2. JarvisUserMemory teaching command parsing & relationship alias resolution.
 * 3. verifySubmitSucceeded rejects unsent text sitting in compose box and accepts cleared/changed state.
 * 4. Honest prompt rule + goalWantsVerifiedSubmit keywords.
 */
class V800AwarenessMemoryAndVerifyTest {

    @Test
    fun deviceAwarenessIndex_infersCategoriesAndRespectsSavedPreference() {
        assertEquals("music", DeviceAwarenessIndex.inferCategory("Spotify", "com.spotify.music"))
        assertEquals("browser", DeviceAwarenessIndex.inferCategory("Chrome", "com.android.chrome"))
        assertEquals("messaging", DeviceAwarenessIndex.inferCategory("Telegram", "org.telegram.messenger"))
        assertEquals("notes", DeviceAwarenessIndex.inferCategory("Keep Notes", "com.google.android.keep"))

        val apps = listOf(
            DeviceAwarenessIndex.AppEntry("YouTube Music", "com.google.android.apps.youtube.music", "music"),
            DeviceAwarenessIndex.AppEntry("Spotify", "com.spotify.music", "music"),
            DeviceAwarenessIndex.AppEntry("Chrome", "com.android.chrome", "browser")
        )

        // Without saved preference, multiple music apps return Ambiguous (never hardcoded to YouTube Music)
        val amb = DeviceAwarenessIndex.resolveBestAppForQuery("music", apps, emptyMap())
        assertTrue(amb is DeviceAwarenessIndex.ResolutionResult.Ambiguous)

        // With saved preference, returns Spotify directly
        val resolved = DeviceAwarenessIndex.resolveBestAppForQuery("music", apps, mapOf("music" to "Spotify"))
        assertTrue(resolved is DeviceAwarenessIndex.ResolutionResult.Exact)
        assertEquals("com.spotify.music", (resolved as DeviceAwarenessIndex.ResolutionResult.Exact).app.packageName)
    }

    @Test
    fun jarvisUserMemory_parsesTeachingCommandsAndResolvesAliases() {
        val t1 = JarvisUserMemory.parseTeachingCommand("Jarvis, my boss is Ali")
        assertTrue(t1 is JarvisUserMemory.TeachingIntent.SetRelationship)
        assertEquals("boss", (t1 as JarvisUserMemory.TeachingIntent.SetRelationship).alias)
        assertEquals("Ali", t1.personName)

        val t2 = JarvisUserMemory.parseTeachingCommand("always use Spotify for music")
        assertTrue(t2 is JarvisUserMemory.TeachingIntent.SetPreferredApp)
        assertEquals("music", (t2 as JarvisUserMemory.TeachingIntent.SetPreferredApp).category)
        assertEquals("Spotify", t2.appName)

        val t3 = JarvisUserMemory.parseTeachingCommand("رئیسم علی هست")
        assertTrue(t3 is JarvisUserMemory.TeachingIntent.SetRelationship)
        assertEquals("boss", (t3 as JarvisUserMemory.TeachingIntent.SetRelationship).alias)
        assertEquals("علی", t3.personName)

        val resolvedGoal = JarvisUserMemory.resolveAliasesInGoal("message my boss hello", mapOf("boss" to "Ali"))
        assertEquals("message Ali hello", resolvedGoal)
    }

    @Test
    fun verifySubmitSucceeded_blocksFakeSentWhenTextStillInBox() {
        // Still unsent in compose box -> MUST return false
        assertFalse(UnifiedAgentBrain.verifySubmitSucceeded("hello", "hello", "sig1", "sig1"))
        assertFalse(UnifiedAgentBrain.verifySubmitSucceeded("hello", "hello ", "sig1", "sig2"))
        // Cleared input box -> TRUE
        assertTrue(UnifiedAgentBrain.verifySubmitSucceeded("hello", "", "sig1", "sig1"))
        // Screen changed and text is gone -> TRUE
        assertTrue(UnifiedAgentBrain.verifySubmitSucceeded("hello", "Message...", "sig1", "sig2"))
    }

    @Test
    fun goalWantsVerifiedSubmit_andHonestPromptRuleArePresent() {
        assertTrue(UnifiedAgentBrain.goalWantsVerifiedSubmit("send hello to Ali"))
        assertTrue(UnifiedAgentBrain.goalWantsVerifiedSubmit("reply hello"))
        assertTrue(UnifiedAgentBrain.goalWantsVerifiedSubmit("search best song 2026"))
        assertTrue(UnifiedAgentBrain.goalWantsVerifiedSubmit("سلام بفرست"))
        assertFalse(UnifiedAgentBrain.goalWantsVerifiedSubmit("open camera"))

        val prompt = UnifiedAgentBrain.buildAutonomousStepPrompt(
            goal = "reply hello",
            stepIndex = 0,
            maxSteps = UnifiedAgentBrain.MAX_STEPS,
            stepHistory = emptyList(),
            screenJson = "",
            currentPackage = "org.telegram.messenger"
        )
        assertTrue(prompt.contains("NEVER return done:true after typing"))
        assertTrue("Expected compact prompt under 220 est tokens", UnifiedAgentBrain.estimateTokens(prompt) < 220)
    }
}
