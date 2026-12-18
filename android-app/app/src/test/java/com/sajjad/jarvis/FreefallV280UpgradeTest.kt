package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreefallV280UpgradeTest {

    // -------------------------------------------------------------------------
    // 1. ScreenControlEngine: EN/FA Fuzzy Matching, Password Masking & Hash Diff
    // -------------------------------------------------------------------------
    @Test
    fun testPersianAndArabicNormalization() {
        val arabicMixed = "شخصي\u200cها و كلاس\u200cها"
        val normalized = ScreenControlEngine.normalizeText(arabicMixed)
        assertEquals("شخصیها و کلاسها", normalized)
        assertEquals("شخصی", ScreenControlEngine.stemPersianPlural("شخصیها"))
    }

    @Test
    fun testBilingualFuzzyMatchingSynonyms() {
        val nodes = listOf(
            ScreenControlEngine.ScreenNodeSnapshot(
                id = "n0", packageName = "org.telegram.messenger", className = "TextView",
                text = "شخصی‌ها", contentDesc = "",
                bounds = ScreenControlEngine.NodeBounds(10, 10, 200, 80),
                clickable = true, scrollable = false, editable = false,
                isPassword = false, focused = false, selected = false, checked = false
            ),
            ScreenControlEngine.ScreenNodeSnapshot(
                id = "n1", packageName = "org.telegram.messenger", className = "EditText",
                text = "super-secret-password", contentDesc = "Password",
                bounds = ScreenControlEngine.NodeBounds(10, 100, 300, 160),
                clickable = true, scrollable = false, editable = true,
                isPassword = true, focused = false, selected = false, checked = false
            )
        )

        val matchedFa = ScreenControlEngine.findBestSnapshotMatch(nodes, "شخصی")
        assertNotNull(matchedFa)
        assertEquals("n0", matchedFa?.id)

        val matchedEn = ScreenControlEngine.findBestSnapshotMatch(nodes, "personal")
        assertNotNull(matchedEn)
        assertEquals("n0", matchedEn?.id)

        // Password nodes must never be returned via text matching
        assertNull(ScreenControlEngine.findBestSnapshotMatch(nodes, "super-secret-password"))
    }

    @Test
    fun testPasswordMaskingAndScreenHashDiff() {
        assertEquals(ScreenControlEngine.PASSWORD_MASK, ScreenControlEngine.maskIfPassword("myPass123", true))
        assertEquals("Hello", ScreenControlEngine.maskIfPassword("Hello", false))

        val n1 = ScreenControlEngine.ScreenNodeSnapshot(
            id = "n0", packageName = "com.example", className = "TextView",
            text = "Tab A", contentDesc = "",
            bounds = ScreenControlEngine.NodeBounds(0, 0, 100, 50),
            clickable = true, scrollable = false, editable = false,
            isPassword = false, focused = false, selected = true, checked = false
        )
        val n2 = n1.copy(text = "Tab B", selected = false)

        val hash1 = ScreenControlEngine.computeScreenHash(listOf(n1))
        val hash2 = ScreenControlEngine.computeScreenHash(listOf(n1))
        val hash3 = ScreenControlEngine.computeScreenHash(listOf(n2))
        assertEquals(hash1, hash2)
        assertNotEquals(hash1, hash3)
    }

    // -------------------------------------------------------------------------
    // 2. ActionSymmetryRegistry & ActionUndoStack
    // -------------------------------------------------------------------------
    @Test
    fun testSymmetryRegistryMappingsAndParsers() {
        assertEquals("close_app", ActionSymmetryRegistry.getInverseActionType("open_app"))
        assertEquals("torch_off", ActionSymmetryRegistry.getInverseActionType("torch_on"))
        assertEquals("torch_on", ActionSymmetryRegistry.getInverseActionType("torch_off"))
        assertEquals("unmute", ActionSymmetryRegistry.getInverseActionType("mute"))
        assertEquals("volume_restore", ActionSymmetryRegistry.getInverseActionType("volume_up"))

        assertEquals("telegram", ActionSymmetryRegistry.parseCloseAppTarget("close telegram"))
        assertEquals("", ActionSymmetryRegistry.parseCloseAppTarget("close it"))
        assertEquals("", ActionSymmetryRegistry.parseCloseAppTarget("ببندش"))
        assertEquals("تلگرام", ActionSymmetryRegistry.parseCloseAppTarget("تلگرام رو ببند"))
        assertNull(ActionSymmetryRegistry.parseCloseAppTarget("open telegram"))

        assertTrue(ActionSymmetryRegistry.isUndoCommand("undo"))
        assertTrue(ActionSymmetryRegistry.isUndoCommand("برگردون"))
        assertFalse(ActionSymmetryRegistry.isUndoCommand("play music"))
    }

    @Test
    fun testActionUndoStackLifoAndRingBuffer() {
        val stack = ActionUndoStack(maxCapacity = 3)
        assertTrue(stack.isEmpty())
        assertNull(stack.popLast())

        stack.record("torch_on", label = "Torch ON")
        stack.record("mute", label = "Mute")
        stack.record("volume_up", previousState = mapOf("volume" to "4"), label = "Volume Up")
        assertEquals(3, stack.size())

        // Adding 4th evicts oldest ("torch_on")
        stack.record("scroll_down", label = "Scroll Down")
        assertEquals(3, stack.size())

        val first = stack.popLast()
        assertEquals("scroll_up", first?.inverseActionType)

        val second = stack.popLast()
        assertEquals("volume_restore", second?.inverseActionType)
        assertEquals("4", second?.previousState?.get("volume"))

        val third = stack.popLast()
        assertEquals("unmute", third?.inverseActionType)
        assertTrue(stack.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 3. StreamGuard: Idempotency, Divergence & TTL Expiry
    // -------------------------------------------------------------------------
    @Test
    fun testStreamGuardDuplicateDivergenceAndTtl() {
        var fakeNow = 1000L
        val guard = StreamGuard(dedupTtlMs = 5000L, clockMs = { fakeNow })

        val d1 = guard.checkAndRecord("s1", 0, "screen_tap|send")
        assertEquals(StreamGuard.DecisionStatus.ALLOW, d1.status)
        assertTrue(d1.allowed)

        // Duplicate delta within TTL -> suppressed
        fakeNow = 2000L
        val d2 = guard.checkAndRecord("s1", 0, "screen_tap|send")
        assertEquals(StreamGuard.DecisionStatus.DUPLICATE_SUPPRESSED, d2.status)
        assertFalse(d2.allowed)

        // Diverged retry at already-seen offset 0 -> rejected
        val d3 = guard.checkAndRecord("s1", 0, "screen_tap|delete")
        assertEquals(StreamGuard.DecisionStatus.DIVERGED_RETRY, d3.status)
        assertFalse(d3.allowed)

        // After TTL expires at a new offset -> allowed again
        fakeNow = 7000L
        val d4 = guard.checkAndRecord("s1", 1, "screen_tap|send")
        assertEquals(StreamGuard.DecisionStatus.ALLOW, d4.status)
        assertTrue(d4.allowed)
    }

    // -------------------------------------------------------------------------
    // 4. SafetyGate: Un-overridable Risk Floor
    // -------------------------------------------------------------------------
    @Test
    fun testSafetyGateRiskFloorCannotBeOverridden() {
        val deleteDecision = SafetyGate.evaluate("tap", "delete all messages", llmRiskScore = 0.0f)
        assertEquals(SafetyGate.RiskLevel.CRITICAL, deleteDecision.level)
        assertTrue(deleteDecision.requiresConfirmation)
        assertFalse(deleteDecision.allowedWithoutPrompt)

        val payDecision = SafetyGate.evaluate("click", "pay now", llmRiskScore = 0.0f)
        assertEquals(SafetyGate.RiskLevel.CRITICAL, payDecision.level)
        assertTrue(payDecision.requiresConfirmation)

        val uninstallDecision = SafetyGate.evaluate("uninstall_app", "telegram", llmRiskScore = 0.0f)
        assertEquals(SafetyGate.RiskLevel.CRITICAL, uninstallDecision.level)
        assertTrue(uninstallDecision.requiresConfirmation)

        val faDelete = SafetyGate.evaluate("tap", "حذف پیام", llmRiskScore = 0.0f)
        assertEquals(SafetyGate.RiskLevel.CRITICAL, faDelete.level)
        assertTrue(faDelete.requiresConfirmation)

        // Explicit user confirmation unlocks critical action
        val confirmed = SafetyGate.evaluate("delete", "temp file", llmRiskScore = 0.0f, userConfirmed = true)
        assertFalse(confirmed.requiresConfirmation)
        assertTrue(confirmed.allowedWithoutPrompt)

        // Safe screen actions pass straight through
        val swipeDecision = SafetyGate.evaluate("swipe", "left", llmRiskScore = 0.0f)
        assertEquals(SafetyGate.RiskLevel.SAFE, swipeDecision.level)
        assertTrue(swipeDecision.allowedWithoutPrompt)
    }

    // -------------------------------------------------------------------------
    // 5. ReadinessChecker Report Builder
    // -------------------------------------------------------------------------
    @Test
    fun testReadinessReportFormatting() {
        val allGood = ReadinessChecker.buildReport(
            listOf(
                ReadinessChecker.ReadinessItem("accessibility", true, "Accessibility Service", "سرویس دسترسی‌پذیری"),
                ReadinessChecker.ReadinessItem("sendSms", true, "Send SMS", "ارسال پیامک")
            )
        )
        assertTrue(allGood.allReady)
        assertTrue(allGood.spokenSummaryEn.contains("All systems ready"))

        val missing = ReadinessChecker.buildReport(
            listOf(
                ReadinessChecker.ReadinessItem("accessibility", false, "Accessibility Service", "سرویس دسترسی‌پذیری"),
                ReadinessChecker.ReadinessItem("overlay", false, "Display Over Other Apps", "نمایش روی سایر برنامه‌ها", requiredForCore = false)
            )
        )
        assertFalse(missing.allReady)
        assertEquals(1, missing.missingCore.size)
        assertEquals(1, missing.missingOptional.size)
        assertTrue(missing.spokenSummaryEn.contains("Accessibility Service"))
        assertTrue(missing.spokenSummaryFa.contains("سرویس دسترسی‌پذیری"))
    }

    // -------------------------------------------------------------------------
    // 6. ActionDispatcher v2.8.0 Routing & Headless Compatibility
    // -------------------------------------------------------------------------
    @Test
    fun testActionDispatcherV280RoutingAndHeadlessCompatibility() {
        assertEquals("symmetry_close_app", ActionDispatcher.resolveV280CommandRoute("close telegram"))
        assertEquals("symmetry_close_app", ActionDispatcher.resolveV280CommandRoute("ببندش"))
        assertEquals("undo_stack", ActionDispatcher.resolveV280CommandRoute("undo"))
        assertEquals("screen_swipe", ActionDispatcher.resolveV280CommandRoute("swipe left"))
        assertEquals("readiness_checker", ActionDispatcher.resolveV280CommandRoute("check readiness"))
        assertEquals("launch_app_ui", ActionDispatcher.resolveV280CommandRoute("open telegram"))

        assertTrue(ActionDispatcher.resolveAllowLaunchUi("open_app"))
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("open telegram"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("send sms to mom and say hi"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("send_sms", explicitFlag = false))
    }

    // -------------------------------------------------------------------------
    // 7. Instant Barge-In / Stop-and-Listen & Pocket / Headphone Awareness
    // -------------------------------------------------------------------------
    @Test
    fun testInstantBargeInPhraseDetectionEnAndFa() {
        assertTrue(BargeInController.isInstantInterruptPhrase("jarvis"))
        assertTrue(BargeInController.isInstantInterruptPhrase("hey jarvis"))
        assertTrue(BargeInController.isInstantInterruptPhrase("جارویس"))
        assertTrue(BargeInController.isInstantInterruptPhrase("stop"))
        assertTrue(BargeInController.isInstantInterruptPhrase("cut it out"))
        assertTrue(BargeInController.isInstantInterruptPhrase("بسه"))
        assertTrue(BargeInController.isInstantInterruptPhrase("کافیه"))
        assertTrue(BargeInController.isInstantInterruptPhrase("استاپ"))
        assertTrue(BargeInController.isInstantInterruptPhrase("قطع کن"))
        assertFalse(BargeInController.isInstantInterruptPhrase("tell me about the weather today"))
    }

    @Test
    fun testBargeInControllerStateTransitionAndCleanup() {
        val guard = StreamGuard()
        guard.checkAndRecord("turn_42", 0, "screen_tap|send")
        assertTrue(guard.isRecentlyExecuted("turn_42", "screen_tap|send"))

        val controller = BargeInController(guard)
        controller.setState(BargeInController.InterruptState.SPEAKING)

        var ttsStopped = false
        var streamCancelled = false
        var prefetchCleared = false

        val outcome = controller.maybeInterruptForTranscript(
            transcript = "بسه جارویس",
            sessionId = "turn_42",
            stopTts = { ttsStopped = true },
            cancelStreamJob = { streamCancelled = true },
            clearPrefetchQueue = { prefetchCleared = true }
        )

        assertNotNull(outcome)
        assertTrue(ttsStopped)
        assertTrue(streamCancelled)
        assertTrue(prefetchCleared)
        assertEquals(BargeInController.InterruptState.LISTENING, controller.currentState)
        assertEquals(BargeInController.InterruptState.LISTENING, outcome?.nextState)
        assertFalse(guard.isRecentlyExecuted("turn_42", "screen_tap|send"))
    }

    @Test
    fun testHeadphoneAwareBargeInThresholdsAndBatteryReadiness() {
        val hp = BargeInController.thresholdForOutput(headphonesConnected = true)
        val spk = BargeInController.thresholdForOutput(headphonesConnected = false)
        assertTrue(hp.rmsThreshold < spk.rmsThreshold)
        assertTrue(hp.sustainedMsRequired < spk.sustainedMsRequired)
        assertTrue(hp.echoRejectionFactor < spk.echoRejectionFactor)

        val report = ReadinessChecker.buildReport(
            listOf(
                ReadinessChecker.ReadinessItem(
                    "batteryOptimizationExempt",
                    false,
                    "Battery Optimization Exemption (Pocket/Doze Mode)",
                    "معافیت بهینه‌سازی باتری (حالت جیب و خاموش بودن صفحه)",
                    requiredForCore = false
                )
            )
        )
        assertFalse(report.allReady)
        assertEquals(1, report.missingOptional.size)
        assertTrue(report.spokenSummaryEn.contains("Battery Optimization"))
        assertTrue(report.spokenSummaryFa.contains("بهینه‌سازی باتری"))
    }
}
