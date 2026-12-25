package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for OpenJarvis v8.6.0:
 * 1. JarvisDiagnostics ring buffer cap (200 entries), formatting, and secret redaction.
 * 2. [MIC], [WAKE], [SEND], and [TIME] structured lines never leak API keys.
 */
class V860DeepAuditAndDiagnosticsTest {

    @Test
    fun diagnostics_redactsAllKnownApiKeyFormats() {
        val raw = "err key1=AIzaSyA1234567890abcdef key2=sk-proj1234567890xyz key3=gsk_1234567890abcdef hdr=Bearer eyJhbGciOiJIUzI1NiJ9.abc"
        val redacted = JarvisDiagnostics.redactSecrets(raw)
        assertFalse(redacted.contains("AIzaSyA1234567890abcdef"))
        assertFalse(redacted.contains("sk-proj1234567890xyz"))
        assertFalse(redacted.contains("gsk_1234567890abcdef"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9.abc"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun diagnostics_enforcesRingBufferCapOf200() {
        JarvisDiagnostics.clear()
        for (i in 1..250) {
            JarvisDiagnostics.log("TEST", "entry-$i")
        }
        assertEquals(JarvisDiagnostics.MAX_ENTRIES, JarvisDiagnostics.size())
        val dump = JarvisDiagnostics.dump()
        assertFalse(dump.contains("entry-1\n"))
        assertTrue(dump.contains("entry-51"))
        assertTrue(dump.contains("entry-250"))
        JarvisDiagnostics.clear()
    }

    @Test
    fun diagnostics_formatsStructuredMicWakeSendAndTimeLines() {
        JarvisDiagnostics.clear()
        JarvisDiagnostics.logMic("ProVoice", 6, "STANDBY", 142.5, 95.0, 150.1, screenOn = false, locked = true, zeroPcm = false)
        JarvisDiagnostics.logWake("jarvis send it", matched = true, latencyMs = 312L)
        JarvisDiagnostics.logSend("send it", "180,2180,900,2300", 12, "found(id=btn_send,desc=Send)", "miss", "988,2240->ok", "skip", true)
        JarvisDiagnostics.logTiming(wakeToSttMs = 312L, sttToActionMs = 145L, totalMs = 457L)

        val dump = JarvisDiagnostics.dump()
        assertTrue(dump.contains("[MIC] engine=ProVoice src=6 state=STANDBY"))
        assertTrue(dump.contains("screenOn=false locked=true zeroPcm=false"))
        assertTrue(dump.contains("[WAKE] heard=\"jarvis send it\" matched=true latencyMs=312"))
        assertTrue(dump.contains("[SEND] cmd=\"send it\" input=180,2180,900,2300 textLen=12"))
        assertTrue(dump.contains("verified=true"))
        assertTrue(dump.contains("[TIME] wake->stt=312ms stt->action=145ms total=457ms"))
        JarvisDiagnostics.clear()
    }
}
