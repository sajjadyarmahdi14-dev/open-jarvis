package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.7.0:
 * 1. "play <song>" / "jarvis play the song dreams" routes to music playback, NEVER AppLauncher.
 * 2. "like the video" / "لایک" matches real Like buttons and rejects nav tabs (Explore/Search/Home/Profile).
 * 3. Rich screen signature includes package, windowId, and element count so Reels -> Explore is never flagged unchanged.
 */
class V870PlayIntentAndLikeTest {

    @Test
    fun parsePlaySongQuery_extractsSongTitleAndNeverTriggersOnAppOpen() {
        assertEquals("dreams", UnifiedAgentBrain.parsePlaySongQuery("jarvis play dreams"))
        assertEquals("dreams", UnifiedAgentBrain.parsePlaySongQuery("jarvis play the song dreams"))
        assertEquals("dreams", UnifiedAgentBrain.parsePlaySongQuery("Hey Jarvis, play song dreams"))
        assertEquals("Bohemian Rhapsody", UnifiedAgentBrain.parsePlaySongQuery("play track Bohemian Rhapsody"))
        assertEquals("dreams", UnifiedAgentBrain.parsePlaySongQuery("آهنگ dreams پخش کن"))
        assertNull(UnifiedAgentBrain.parsePlaySongQuery("open threads"))
        assertNull(UnifiedAgentBrain.parsePlaySongQuery("play"))
        assertNull(UnifiedAgentBrain.parsePlaySongQuery("send it"))
    }

    @Test
    fun safeLikeCandidate_acceptsLikeButtonsAndRejectsNavigationTabs() {
        assertTrue(UnifiedAgentBrain.goalWantsLike("like the video"))
        assertTrue(UnifiedAgentBrain.goalWantsLike("like"))
        assertTrue(UnifiedAgentBrain.goalWantsLike("لایکش کن"))
        assertFalse(UnifiedAgentBrain.goalWantsLike("open explore"))

        assertTrue(UnifiedAgentBrain.isSafeLikeCandidate("Like", "com.instagram.android:id/row_feed_button_like"))
        assertTrue(UnifiedAgentBrain.isSafeLikeCandidate("Heart"))
        assertTrue(UnifiedAgentBrain.isSafeLikeCandidate("پسندیدن"))
        assertFalse(UnifiedAgentBrain.isSafeLikeCandidate("Explore", "com.instagram.android:id/search_tab"))
        assertFalse(UnifiedAgentBrain.isSafeLikeCandidate("Search"))
        assertFalse(UnifiedAgentBrain.isSafeLikeCandidate("Home"))
        assertFalse(UnifiedAgentBrain.isSafeLikeCandidate("Profile"))
        assertFalse(UnifiedAgentBrain.isSafeLikeCandidate("Reels"))

        val (cx, cy) = UnifiedAgentBrain.computeMediaDoubleTapPoint(1080, 2400)
        assertEquals(540f, cx, 0.5f)
        assertEquals(1080f, cy, 0.5f)
    }

    @Test
    fun buildRichScreenSignature_detectsWindowAndElementTransitions() {
        val reelsSig = UnifiedAgentBrain.buildRichScreenSignature("com.instagram.android", 10, 18, "treeA")
        val exploreSig = UnifiedAgentBrain.buildRichScreenSignature("com.instagram.android", 12, 24, "treeA")
        val sameSig = UnifiedAgentBrain.buildRichScreenSignature("com.instagram.android", 10, 18, "treeA")
        assertNotEquals(reelsSig, exploreSig)
        assertEquals(reelsSig, sameSig)
    }
}
