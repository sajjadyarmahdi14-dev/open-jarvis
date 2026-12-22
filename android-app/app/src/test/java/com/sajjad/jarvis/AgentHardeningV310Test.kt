package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentHardeningV310Test {

    // 1. Secret & PII Redaction (EN + FA + Luhn + OTP + API keys)
    @Test
    fun redactSensitiveData_masksApiKeysTokensAndJwt() {
        val sample = "key=sk-or-v1-1234567890abcdefghijklmnop AIzaSyDummyKey1234567890abcdefghijk " +
            "nvapi-1234567890abcdefghijklmnop ghp_1234567890abcdefghijklmno"
        val out = SafetyGate.redactSensitiveData(sample)
        assertFalse(out.contains("sk-or-v1"))
        assertFalse(out.contains("AIzaSyDummyKey"))
        assertFalse(out.contains("nvapi-12345"))
        assertFalse(out.contains("ghp_12345"))
        assertTrue(out.contains("[hidden]"))
    }

    @Test
    fun redactSensitiveData_masksEnglishAndPersianLabeledSecretsAndOtp() {
        val en = SafetyGate.redactSensitiveData("password: mySuperSecretValue OTP is 482913")
        assertFalse(en.contains("mySuperSecretValue"))
        assertFalse(en.contains("482913"))

        val fa = SafetyGate.redactSensitiveData("رمز عبور: secret123 کد تایید شما 918273 است")
        assertFalse(fa.contains("secret123"))
        assertFalse(fa.contains("918273"))
    }

    @Test
    fun passesLuhn_andRedactsValidCardNumbersOnly() {
        assertTrue(SafetyGate.passesLuhn("4532 0151 1283 0366"))
        assertFalse(SafetyGate.passesLuhn("4532 0151 1283 0367"))

        val redacted = SafetyGate.redactSensitiveData("Card: 4532 0151 1283 0366 / Order: 4532015112830367")
        assertFalse(redacted.contains("4532 0151 1283 0366"))
        assertTrue(redacted.contains("4532015112830367"))
    }

    // 2. Screen-Fingerprint Loop Prevention & Honest Action Journal
    @Test
    fun actionJournal_tracksDuplicatesWarnAndStopThresholds() {
        val journal = InvisibleHandAgent.ActionJournal()
        val s1 = journal.recordOutcome(screenHashBefore = 100, actionKey = "tap_id:4", screenHashAfter = 100)
        assertFalse(s1.isDuplicate)
        assertFalse(s1.shouldWarn)
        assertFalse(s1.shouldStop)
        assertTrue(s1.summaryLine.contains("accepted, screen unchanged"))

        val s2 = journal.recordOutcome(screenHashBefore = 100, actionKey = "tap_id:4", screenHashAfter = 100)
        assertTrue(s2.isDuplicate)
        assertTrue(s2.shouldWarn)
        assertFalse(s2.shouldStop)

        val s3 = journal.recordOutcome(screenHashBefore = 100, actionKey = "scroll:down", screenHashAfter = 100)
        assertFalse(s3.shouldStop)

        val s4 = journal.recordOutcome(screenHashBefore = 100, actionKey = "tap_id:7", screenHashAfter = 100)
        assertTrue(s4.shouldStop)
    }

    @Test
    fun actionJournal_resetsNoProgressOnVerifiedTransition() {
        val journal = InvisibleHandAgent.ActionJournal()
        journal.recordOutcome(100, "tap_id:1", 100)
        val verified = journal.recordOutcome(100, "tap_id:2", 205, verifiedDetail = "opened com.android.chrome")
        assertEquals(0, journal.noProgressCount)
        assertFalse(verified.shouldWarn)
        assertTrue(verified.summaryLine.contains("verified: opened com.android.chrome"))
    }

    // 3. Bilingual STT Hallucination Filter
    @Test
    fun sttHallucinationFilter_dropsSilenceArtifactsAndKeepsCommands() {
        assertTrue(SttHallucinationFilter.shouldDropTranscript("thank you"))
        assertTrue(SttHallucinationFilter.shouldDropTranscript("Thanks for watching!"))
        assertTrue(SttHallucinationFilter.shouldDropTranscript("subscribe to my channel"))
        assertTrue(SttHallucinationFilter.shouldDropTranscript("ممنون از تماشا"))
        assertTrue(SttHallucinationFilter.shouldDropTranscript("خداحافظ."))

        assertFalse(SttHallucinationFilter.shouldDropTranscript("Jarvis open Chrome"))
        assertFalse(SttHallucinationFilter.shouldDropTranscript("تایپ کن سلام"))
        assertFalse(SttHallucinationFilter.shouldDropTranscript("thank you jarvis, set a timer"))
    }

    // 4. Consecutive-Frame Barge-In Gate + Stop Bypass
    @Test
    fun bargeInGate_requiresThreeConsecutiveFramesUnlessStopPhrase() {
        val controller = BargeInController()
        controller.resetEnergyGate()
        assertFalse(controller.evaluateEnergyFrame(true))
        assertFalse(controller.evaluateEnergyFrame(true))
        assertTrue(controller.evaluateEnergyFrame(true))

        // Silence resets counter
        assertFalse(controller.evaluateEnergyFrame(false))
        assertFalse(controller.evaluateEnergyFrame(true))

        // Explicit EN/FA stop phrases bypass the 3-frame wait immediately
        controller.resetEnergyGate()
        assertTrue(controller.shouldTriggerBargeIn("stop", isSpeechFrame = false))
        assertTrue(controller.shouldTriggerBargeIn("بایست", isSpeechFrame = false))
        assertTrue(controller.shouldTriggerBargeIn("توقف", isSpeechFrame = false))
    }

    // 5. Free-Model Auto-Failover Chain
    @Test
    fun failoverChain_deduplicatesAndIdentifiesRetryableErrors() {
        val primary = DirectLlmClient.LlmConfig(provider = DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, model = "gemini-2.0-flash")
        val dup = DirectLlmClient.LlmConfig(provider = DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, model = "gemini-2.0-flash")
        val backup = DirectLlmClient.LlmConfig(provider = DirectLlmClient.PROVIDER_OPENROUTER, model = "meta-llama/llama-3.3-70b-instruct:free")

        val chain = DirectLlmClient.buildFailoverChain(primary, listOf(dup, backup))
        assertEquals(2, chain.size)
        assertEquals(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, chain[0].provider)
        assertEquals(DirectLlmClient.PROVIDER_OPENROUTER, chain[1].provider)

        assertTrue(DirectLlmClient.isRetryableFailoverError(429, "Rate limit"))
        assertTrue(DirectLlmClient.isRetryableFailoverError(503, "Service unavailable"))
        assertTrue(DirectLlmClient.isRetryableFailoverError(0, "Socket timeout"))
        assertFalse(DirectLlmClient.isRetryableFailoverError(401, "Invalid API key"))
        assertFalse(DirectLlmClient.isRetryableFailoverError(0, "Cancelled."))
    }

    // 6. Ghost Cursor Math & Clamping
    @Test
    fun ghostCursor_bezierDurationAndCoordinateClamping() {
        val (cx, cy) = GhostCursorOverlay.computeControlPoint(0f, 0f, 100f, 0f)
        val (startX, startY) = GhostCursorOverlay.computeBezierPoint(0f, 0f, cx, cy, 100f, 0f, 0f)
        val (endX, endY) = GhostCursorOverlay.computeBezierPoint(0f, 0f, cx, cy, 100f, 0f, 1f)
        assertEquals(0f, startX, 0.01f)
        assertEquals(0f, startY, 0.01f)
        assertEquals(100f, endX, 0.01f)
        assertEquals(0f, endY, 0.01f)

        assertEquals(110L, GhostCursorOverlay.clampFlightDurationMs(0f))
        assertEquals(150L, GhostCursorOverlay.clampFlightDurationMs(5000f))
        assertEquals(0f, GhostCursorOverlay.clampCoordinate(-50f, 1080), 0.01f)
        assertEquals(1079f, GhostCursorOverlay.clampCoordinate(5000f, 1080), 0.01f)
    }
}
