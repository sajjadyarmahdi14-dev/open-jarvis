package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InvisibleHandV300Test {

    private fun buildMockChromeImagesGrid(): List<ScreenSnapshotBuilder.SpatialNode> {
        val raw = listOf(
            // Tabs row (y = 180)
            ScreenSnapshotBuilder.SpatialNode(0, "tab", "All", "", "", "", 120, 180, 120, 60, true, false, false, false, false, false),
            ScreenSnapshotBuilder.SpatialNode(0, "tab", "Images", "", "", "", 320, 180, 140, 60, true, false, false, true, false, false),
            // Photos row (y = 500) — 5 photos left-to-right
            ScreenSnapshotBuilder.SpatialNode(0, "image", "Photo 1", "", "", "", 100, 500, 180, 180, true, false, false, false, false, false),
            ScreenSnapshotBuilder.SpatialNode(0, "image", "Photo 2", "", "", "", 300, 500, 180, 180, true, false, false, false, false, false),
            ScreenSnapshotBuilder.SpatialNode(0, "image", "Photo 3", "", "", "", 500, 500, 180, 180, true, false, false, false, false, false),
            ScreenSnapshotBuilder.SpatialNode(0, "image", "Photo 4", "", "", "", 700, 500, 180, 180, true, false, false, false, false, false),
            ScreenSnapshotBuilder.SpatialNode(0, "image", "Photo 5", "", "", "", 900, 500, 180, 180, true, false, false, false, false, false)
        )
        return ScreenSnapshotBuilder.assignSpatialIndices(raw)
    }

    @Test
    fun testSpatialOrdinalSelectionEnglishAndPersian() {
        val grid = buildMockChromeImagesGrid()

        val fourthLeft = ScreenSnapshotBuilder.selectOrdinalItem(grid, "4th photo from the left")
        assertNotNull(fourthLeft)
        assertEquals("Photo 4", fourthLeft?.text)
        assertEquals(4, fourthLeft?.colFromLeft)

        val fourthLeftFa = ScreenSnapshotBuilder.selectOrdinalItem(grid, "چهارمین عکس از سمت چپ")
        assertNotNull(fourthLeftFa)
        assertEquals("Photo 4", fourthLeftFa?.text)

        val secondRight = ScreenSnapshotBuilder.selectOrdinalItem(grid, "2nd photo from the right")
        assertNotNull(secondRight)
        assertEquals("Photo 4", secondRight?.text)

        val firstTab = ScreenSnapshotBuilder.selectOrdinalItem(grid, "first tab")
        assertNotNull(firstTab)
        assertEquals("All", firstTab?.text)

        val lastPhoto = ScreenSnapshotBuilder.selectOrdinalItem(grid, "last photo")
        assertNotNull(lastPhoto)
        assertEquals("Photo 5", lastPhoto?.text)
    }

    @Test
    fun testParsePlannedActionAndFencedJsonCleanup() {
        val openApp = InvisibleHandAgent.parsePlannedAction("""{"action":"open_app","app":"chrome"}""")
        assertTrue(openApp is InvisibleHandAgent.PlannedAction.OpenApp)
        assertEquals("chrome", (openApp as InvisibleHandAgent.PlannedAction.OpenApp).app)

        val fencedTap = """
            <thought>Need to click the fourth image.</thought>
            ```json
            {"action":"tap_id","id":14}
            ```
        """.trimIndent()
        val tapId = InvisibleHandAgent.parsePlannedAction(fencedTap)
        assertTrue(tapId is InvisibleHandAgent.PlannedAction.TapId)
        assertEquals(14, (tapId as InvisibleHandAgent.PlannedAction.TapId).id)

        val tapXy = InvisibleHandAgent.parsePlannedAction("""{"action":"tap_xy","x_norm":0.5,"y_norm":0.25}""")
        assertTrue(tapXy is InvisibleHandAgent.PlannedAction.TapXy)
        val (px, py) = InvisibleHandAgent.mapNormToPixels(0.5f, 0.25f, 1080, 2400)
        assertEquals(540f, px, 0.1f)
        assertEquals(600f, py, 0.1f)

        val typeAct = InvisibleHandAgent.parsePlannedAction("""{"action":"type","id":7,"text":"best phone model","submit":true}""")
        assertTrue(typeAct is InvisibleHandAgent.PlannedAction.TypeText)
        assertEquals("best phone model", (typeAct as InvisibleHandAgent.PlannedAction.TypeText).text)
        assertTrue(typeAct.submit)

        val scrollAct = InvisibleHandAgent.parsePlannedAction("""{"action":"scroll","direction":"down"}""")
        assertTrue(scrollAct is InvisibleHandAgent.PlannedAction.Scroll)
        assertEquals("down", (scrollAct as InvisibleHandAgent.PlannedAction.Scroll).direction)

        val confirmAct = InvisibleHandAgent.parsePlannedAction("""{"action":"confirm","message":"Confirm payment?"}""")
        assertTrue(confirmAct is InvisibleHandAgent.PlannedAction.Confirm)

        val doneAct = InvisibleHandAgent.parsePlannedAction("""<think>all set</think>{"action":"done","reply":"Opened the photo."}""")
        assertTrue(doneAct is InvisibleHandAgent.PlannedAction.Done)
        assertEquals("Opened the photo.", (doneAct as InvisibleHandAgent.PlannedAction.Done).reply)
    }

    @Test
    fun testLoopGuardAndSafetyConfirmation() {
        val guard = InvisibleHandAgent.LoopGuard(maxHistory = 3)
        assertFalse(guard.recordAndCheckStuck("tap_id:5", 1001))
        assertTrue(guard.recordAndCheckStuck("tap_id:5", 1001))
        assertFalse(guard.recordAndCheckStuck("scroll:down", 1001))
        guard.reset()
        assertFalse(guard.recordAndCheckStuck("tap_id:5", 1001))

        assertTrue(InvisibleHandAgent.requiresSafetyConfirmation(InvisibleHandAgent.PlannedAction.TapId(9), "delete account"))
        assertTrue(InvisibleHandAgent.requiresSafetyConfirmation(InvisibleHandAgent.PlannedAction.TapId(10), "pay now"))
        assertTrue(InvisibleHandAgent.requiresSafetyConfirmation(InvisibleHandAgent.PlannedAction.Confirm("sure?")))
        assertFalse(InvisibleHandAgent.requiresSafetyConfirmation(InvisibleHandAgent.PlannedAction.Scroll("down")))
    }
}
