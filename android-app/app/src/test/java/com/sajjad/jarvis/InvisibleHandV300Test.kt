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

        val tapAlias = InvisibleHandAgent.parsePlannedAction("""{"action":"tap","elementId":9}""")
        assertTrue(tapAlias is InvisibleHandAgent.PlannedAction.TapId)
        assertEquals(9, (tapAlias as InvisibleHandAgent.PlannedAction.TapId).id)

        val tapText = InvisibleHandAgent.parsePlannedAction("""{"action":"tap","text":"Search"}""")
        assertTrue(tapText is InvisibleHandAgent.PlannedAction.TapText)
        assertEquals("Search", (tapText as InvisibleHandAgent.PlannedAction.TapText).text)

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

        val askAct = InvisibleHandAgent.parsePlannedAction("""{"action":"ask","question":"Which contact should I call?"}""")
        assertTrue(askAct is InvisibleHandAgent.PlannedAction.Ask)
        assertEquals("Which contact should I call?", (askAct as InvisibleHandAgent.PlannedAction.Ask).question)

        val confirmAct = InvisibleHandAgent.parsePlannedAction("""{"action":"confirm","message":"Confirm payment?"}""")
        assertTrue(confirmAct is InvisibleHandAgent.PlannedAction.Confirm)

        val doneSummary = InvisibleHandAgent.parsePlannedAction("""<think>all set</think>{"action":"done","summary":"Opened the photo."}""")
        assertTrue(doneSummary is InvisibleHandAgent.PlannedAction.Done)
        assertEquals("Opened the photo.", (doneSummary as InvisibleHandAgent.PlannedAction.Done).reply)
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

    @Test
    fun testUiTreeFallbackWhenVisionFailsOrScreenshotMissing() {
        val calls = mutableListOf<String?>()
        // 1. Vision API rejects image with HTTP 400 -> must silently retry in text-only UI-tree mode
        val tapDecision = InvisibleHandAgent.planActionWithUiTreeFallback(
            prompt = "Goal: tap Search",
            screenshotBase64Jpeg = "FAKE_JPEG_BASE64"
        ) { _, img ->
            calls.add(img)
            if (img != null) {
                DirectLlmClient.LlmResult(
                    ok = false,
                    httpCode = 400,
                    errorMessage = "Model does not support vision / image input"
                )
            } else {
                DirectLlmClient.LlmResult(
                    ok = true,
                    text = """{"action":"tap","id":3}""",
                    httpCode = 200
                )
            }
        }
        assertEquals(2, calls.size)
        assertEquals("FAKE_JPEG_BASE64", calls[0])
        assertEquals(null, calls[1])
        assertTrue(tapDecision.result.ok)
        assertTrue(tapDecision.usedTextOnlyFallback)
        assertTrue(tapDecision.action is InvisibleHandAgent.PlannedAction.TapId)
        assertEquals(3, (tapDecision.action as InvisibleHandAgent.PlannedAction.TapId).id)
        assertFalse(tapDecision.result.errorMessage.orEmpty().contains("مدل‌های بینایی مقدور نبود"))

        // 2. Screenshot capture returned null -> goes straight to text-only UI-tree mode and executes type
        val typeDecision = InvisibleHandAgent.planActionWithUiTreeFallback(
            prompt = "Goal: type hello",
            screenshotBase64Jpeg = null
        ) { _, img ->
            assertEquals(null, img)
            DirectLlmClient.LlmResult(
                ok = true,
                text = """{"action":"type","id":7,"text":"hello","submit":true}""",
                httpCode = 200
            )
        }
        assertTrue(typeDecision.result.ok)
        assertTrue(typeDecision.usedTextOnlyFallback)
        assertTrue(typeDecision.action is InvisibleHandAgent.PlannedAction.TypeText)
        assertEquals("hello", (typeDecision.action as InvisibleHandAgent.PlannedAction.TypeText).text)
    }

    @Test
    fun testMultimodalVisionPayloadBuildersAndErrorClassifier() {
        val sampleB64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/"

        // Google AI Studio: inline_data with mime_type=image/jpeg and raw base64 data
        val gPayload = DirectLlmClient.buildGoogleVisionPayload("Describe UI", sampleB64)
        val gParts = gPayload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(2, gParts.length())
        assertEquals("Describe UI", gParts.getJSONObject(0).getString("text"))
        val inlineData = gParts.getJSONObject(1).getJSONObject("inline_data")
        assertEquals("image/jpeg", inlineData.getString("mime_type"))
        assertEquals(sampleB64, inlineData.getString("data"))

        // Google AI Studio text-only fallback: no inline_data part
        val gTextOnly = DirectLlmClient.buildGoogleVisionPayload("Describe UI", null)
        assertEquals(1, gTextOnly.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").length())

        // OpenRouter / OpenAI-compatible: image_url data URI inside content array
        val oPayload = DirectLlmClient.buildOpenAiVisionPayload("google/gemini-2.0-flash-exp:free", "Describe UI", sampleB64)
        assertEquals("google/gemini-2.0-flash-exp:free", oPayload.getString("model"))
        val oContent = oPayload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(2, oContent.length())
        assertEquals("text", oContent.getJSONObject(0).getString("type"))
        assertEquals("image_url", oContent.getJSONObject(1).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,$sampleB64",
            oContent.getJSONObject(1).getJSONObject("image_url").getString("url")
        )

        // Vision rejection classifier
        assertTrue(DirectLlmClient.isVisionRejectedError(400, "Bad request"))
        assertTrue(DirectLlmClient.isVisionRejectedError(404, "Not found"))
        assertTrue(DirectLlmClient.isVisionRejectedError(500, "Model does not support vision"))
        assertTrue(DirectLlmClient.isVisionRejectedError(200, "Planner returned empty output."))
        assertFalse(DirectLlmClient.isVisionRejectedError(200, null))
    }

    @Test
    fun testDirectTypeCommandParsingEnglishAndPersian() {
        assertEquals("hello", InvisibleHandAgent.parseDirectTypeCommand("Jarvis type hello"))
        assertEquals("hello", InvisibleHandAgent.parseDirectTypeCommand("Hey Jarvis, type hello"))
        assertEquals("best phone model", InvisibleHandAgent.parseDirectTypeCommand("type best phone model"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("جارویس تایپ کن سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("تایپ کن سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("سلام رو تایپ کن"))
        assertEquals(null, InvisibleHandAgent.parseDirectTypeCommand("what is the weather today"))
        assertEquals(null, InvisibleHandAgent.parseDirectTypeCommand("Jarvis open Chrome"))
    }

    @Test
    fun testChromeFakeSearchBoxMatcher() {
        assertTrue(JarvisAccessibilityService.isSearchBoxHint("Search Google or type URL", "", ""))
        assertTrue(JarvisAccessibilityService.isSearchBoxHint("", "Search", ""))
        assertTrue(JarvisAccessibilityService.isSearchBoxHint("", "", "com.android.chrome:id/search_box_text"))
        assertTrue(JarvisAccessibilityService.isSearchBoxHint("", "", "com.android.chrome:id/url_bar"))
        assertTrue(JarvisAccessibilityService.isSearchBoxHint("جستجو در گوگل", "", ""))
        assertFalse(JarvisAccessibilityService.isSearchBoxHint("Incognito", "Open incognito tab", ""))
    }

    @Test
    fun testPersianArabicZwnjNormalizationAndVpsBlockInStandalone() {
        // ZWNJ, Arabic yeh/kaf, and search synonyms
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("تایپ\u200cکن سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("تايپ كن سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("بنویس سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("سرچ کن سلام"))
        assertEquals("سلام", InvisibleHandAgent.parseDirectTypeCommand("جستجو کن سلام"))
        assertEquals("hello", InvisibleHandAgent.parseDirectTypeCommand("write hello"))

        // Legacy VPS vision/chat endpoints MUST be strictly blocked in Standalone Mode
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/vision/live",
                serverUrl = "http://31.57.63.41:8765"
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/vision",
                serverUrl = "http://31.57.63.41:8765"
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/chat/stream",
                serverUrl = "http://31.57.63.41:8765"
            )
        )
    }

    @Test
    fun testUnifiedApiKeySanitizationAndHttpErrorDetails() {
        assertEquals("sk-or-v1-abc123", ServerConfig.sanitizeApiKey("\uFEFF  sk-or-v1-abc123\r\n "))
        assertEquals("sk-or-v1-legacy", ServerConfig.resolveUnifiedApiKey("", "  sk-or-v1-legacy\n"))
        assertEquals("sk-or-v1-primary", ServerConfig.resolveUnifiedApiKey("sk-or-v1-primary", "sk-or-v1-legacy"))
        assertEquals("sk-or-v1-fallback", ServerConfig.resolveUnifiedApiKey("  ", "", "sk-or-v1-fallback"))

        val err401 = DirectLlmClient.formatHttpError(401, "Unauthorized", DirectLlmClient.PROVIDER_OPENROUTER)
        assertTrue(err401.contains("401"))
        assertFalse(err401.contains("API key missing"))
        val err429 = DirectLlmClient.formatHttpError(429, "Rate limit", DirectLlmClient.PROVIDER_OPENROUTER)
        assertTrue(err429.contains("429"))
        assertFalse(err429.contains("API key missing"))
    }

    @Test
    fun testPerProviderApiKeyIsolationAndPrefixMigration() {
        assertEquals("api_key_google_ai", ServerConfig.apiKeyPrefForProvider(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO))
        assertEquals("api_key_openrouter", ServerConfig.apiKeyPrefForProvider(DirectLlmClient.PROVIDER_OPENROUTER))
        assertEquals("api_key_custom", ServerConfig.apiKeyPrefForProvider(DirectLlmClient.PROVIDER_CUSTOM_OPENAI))
        assertEquals("model_google_ai", ServerConfig.modelPrefForProvider(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO))
        assertEquals("model_openrouter", ServerConfig.modelPrefForProvider(DirectLlmClient.PROVIDER_OPENROUTER))
        assertEquals("model_custom", ServerConfig.modelPrefForProvider(DirectLlmClient.PROVIDER_CUSTOM_OPENAI))

        // Prefix-based migration keeps Google AI and OpenRouter keys strictly isolated
        assertEquals("AIzaSyGoogle123", ServerConfig.resolveProviderApiKey(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "", "AIzaSyGoogle123", ""))
        assertEquals("", ServerConfig.resolveProviderApiKey(DirectLlmClient.PROVIDER_OPENROUTER, "", "AIzaSyGoogle123", ""))
        assertEquals("sk-or-v1-router456", ServerConfig.resolveProviderApiKey(DirectLlmClient.PROVIDER_OPENROUTER, "", "", "  sk-or-v1-router456\n"))
        assertEquals("", ServerConfig.resolveProviderApiKey(DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "", "", "sk-or-v1-router456"))
        assertEquals("my-custom-key", ServerConfig.resolveProviderApiKey(DirectLlmClient.PROVIDER_CUSTOM_OPENAI, "my-custom-key", "sk-or-v1-router456", "AIzaSyGoogle123"))
    }

    @Test
    fun testPerProviderModelsDiscoveryEndpointAndAuthHeader() {
        val gSpec = DirectLlmClient.buildModelsDiscoveryRequestSpec(
            DirectLlmClient.PROVIDER_GOOGLE_AI_STUDIO, "  AIzaSyTest123\n"
        )
        assertTrue(gSpec.ok)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?key=AIzaSyTest123", gSpec.url)
        assertEquals(null, gSpec.authHeader)

        val oSpec = DirectLlmClient.buildModelsDiscoveryRequestSpec(
            DirectLlmClient.PROVIDER_OPENROUTER, "  sk-or-v1-xyz\r\n"
        )
        assertTrue(oSpec.ok)
        assertEquals("https://openrouter.ai/api/v1/models", oSpec.url)
        assertEquals("Bearer sk-or-v1-xyz", oSpec.authHeader)

        val cSpec = DirectLlmClient.buildModelsDiscoveryRequestSpec(
            DirectLlmClient.PROVIDER_CUSTOM_OPENAI, "custom-secret", "https://api.example.com/v1/"
        )
        assertTrue(cSpec.ok)
        assertEquals("https://api.example.com/v1/models", cSpec.url)
        assertEquals("Bearer custom-secret", cSpec.authHeader)
    }
}
