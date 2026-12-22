package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for OpenJarvis v5.0.0 Phase 2 (ChainedMacroEngine).
 */
class V500Phase2Test {

    @Test
    fun splitChainedCommands_splitsEnAndFaWithoutBreakingNouns() {
        val en = ChainedMacroEngine.splitChainedCommands("open YouTube then search Tom and Jerry and play first video")
        assertEquals(3, en.size)
        assertEquals("open YouTube", en[0])
        assertEquals("search Tom and Jerry", en[1])
        assertEquals("play first video", en[2])

        val fa = ChainedMacroEngine.splitChainedCommands("یوتیوب رو باز کن بعدش عکس بگیر و پخش کن")
        assertEquals(3, fa.size)
        assertEquals("یوتیوب رو باز کن", fa[0])
        assertEquals("عکس بگیر", fa[1])
        assertEquals("پخش کن", fa[2])

        assertTrue(ChainedMacroEngine.splitChainedCommands("   ").isEmpty())
    }

    @Test
    fun alreadyDoneChecks_skipRedundantActions() {
        assertTrue(ChainedMacroEngine.shouldSkipAppLaunch("com.google.android.youtube", "com.google.android.youtube"))
        assertTrue(ChainedMacroEngine.shouldSkipAppLaunch("com.termux", " COM.TERMUX "))
        assertFalse(ChainedMacroEngine.shouldSkipAppLaunch("com.termux", "com.android.chrome"))
        assertFalse(ChainedMacroEngine.shouldSkipAppLaunch(null, "com.android.chrome"))

        assertTrue(ChainedMacroEngine.shouldSkipClearCalculator(""))
        assertTrue(ChainedMacroEngine.shouldSkipClearCalculator("0"))
        assertTrue(ChainedMacroEngine.shouldSkipClearCalculator("۰"))
        assertFalse(ChainedMacroEngine.shouldSkipClearCalculator("2090"))
    }

    @Test
    fun matchBuiltInMacro_detectsAllFiveMacrosAndRedactsSecrets() {
        val ytEn = ChainedMacroEngine.matchBuiltInMacro("open YouTube and play first video about study music")
        assertNotNull(ytEn)
        assertEquals(ChainedMacroEngine.MacroKind.YOUTUBE_PLAY_FIRST, ytEn!!.kind)
        assertEquals("study music", ytEn.payload)

        val camEn = ChainedMacroEngine.matchBuiltInMacro("take a photo")
        assertNotNull(camEn)
        assertEquals(ChainedMacroEngine.MacroKind.CAMERA_SHUTTER, camEn!!.kind)

        val camFa = ChainedMacroEngine.matchBuiltInMacro("یه عکس بگیر")
        assertNotNull(camFa)
        assertEquals(ChainedMacroEngine.MacroKind.CAMERA_SHUTTER, camFa!!.kind)

        val calcEn = ChainedMacroEngine.matchBuiltInMacro("clear the calculator")
        assertNotNull(calcEn)
        assertEquals(ChainedMacroEngine.MacroKind.CALCULATOR_CLEAR, calcEn!!.kind)

        val calcFa = ChainedMacroEngine.matchBuiltInMacro("ماشین حساب رو پاک کن")
        assertNotNull(calcFa)
        assertEquals(ChainedMacroEngine.MacroKind.CALCULATOR_CLEAR, calcFa!!.kind)

        val note = ChainedMacroEngine.matchBuiltInMacro("take a note: API key sk-or-v1-1234567890abcdef1234567890abcdef")
        assertNotNull(note)
        assertEquals(ChainedMacroEngine.MacroKind.QUICK_NOTE, note!!.kind)
        assertFalse(note.payload.contains("sk-or-v1-1234567890abcdef"))
        assertTrue(note.payload.contains("[hidden]"))

        val caption = ChainedMacroEngine.matchBuiltInMacro("write a caption: Testing OpenJarvis")
        assertNotNull(caption)
        assertEquals(ChainedMacroEngine.MacroKind.SOCIAL_CAPTION, caption!!.kind)
        assertFalse(caption.requiresConfirmation)
    }

    @Test
    fun safetyConfirmation_flagsDestructiveAndPublicActions() {
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("pay the invoice"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("delete all voicemails"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("post this to Instagram"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("send message to Ali"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("پرداخت قبض"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("انتشار پست"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("حذف فایل"))
        assertTrue(ChainedMacroEngine.requiresSafetyConfirmation("ارسال پیام"))
        assertFalse(ChainedMacroEngine.requiresSafetyConfirmation("open calculator"))
    }
}
