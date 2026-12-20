package com.sajjad.jarvis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class EdgeTtsDirectV305Test {

    @Test
    fun detectVoice_selectsBritishMaleForEnglish() {
        assertEquals(
            "en-GB-RyanNeural",
            EdgeTtsDirectClient.detectVoice("Hello sir, systems are online.")
        )
        assertEquals(
            "en-GB-RyanNeural",
            EdgeTtsDirectClient.detectVoice("Checking status now.", languageHint = "en")
        )
    }

    @Test
    fun detectVoice_selectsPersianMaleForPersian() {
        assertEquals(
            "fa-IR-FaridNeural",
            EdgeTtsDirectClient.detectVoice("سلام قربان، در خدمت شما هستم.")
        )
        assertEquals(
            "fa-IR-FaridNeural",
            EdgeTtsDirectClient.detectVoice("OK", languageHint = "fa")
        )
    }

    @Test
    fun escapeXml_escapesAllSpecialCharacters() {
        val raw = "A & B <tag attr=\"x\"> it's done"
        val expected = "A &amp; B &lt;tag attr=&quot;x&quot;&gt; it&apos;s done"
        assertEquals(expected, EdgeTtsDirectClient.escapeXml(raw))
    }

    @Test
    fun buildSsml_embedsEscapedTextAndSelectedVoice() {
        val ssml = EdgeTtsDirectClient.buildSsml("Rock & Roll <now> \"yes\" it's live", "en-GB-RyanNeural")
        assertTrue(ssml.contains("name='en-GB-RyanNeural'"))
        assertTrue(ssml.contains("Rock &amp; Roll &lt;now&gt; &quot;yes&quot; it&apos;s live"))
    }

    @Test
    fun serverConfig_directEdgeTtsDefaultsToTrue() {
        assertTrue(ServerConfig.DEFAULT_DIRECT_EDGE_TTS_ENABLED)
        assertEquals("direct_edge_tts_enabled", ServerConfig.PREF_DIRECT_EDGE_TTS_ENABLED)
    }

    @Test
    fun extractAudioPayload_parsesMp3AfterTwoByteHeaderLength() {
        val header = "X-RequestId:abc123\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n".toByteArray(Charsets.US_ASCII)
        val mp3Bytes = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x44, 0x00, 0x11, 0x22, 0x33)

        val frame = ByteArrayOutputStream().apply {
            write((header.size shr 8) and 0xFF)
            write(header.size and 0xFF)
            write(header)
            write(mp3Bytes)
        }.toByteArray()

        val extracted = EdgeTtsDirectClient.extractAudioPayload(frame)
        assertNotNull(extracted)
        assertArrayEquals(mp3Bytes, extracted)
    }

    @Test
    fun extractAudioPayload_rejectsNonAudioOrTruncatedFrames() {
        val nonAudioHeader = "X-RequestId:abc123\r\nPath:audio.metadata\r\n".toByteArray(Charsets.US_ASCII)
        val nonAudioFrame = ByteArrayOutputStream().apply {
            write((nonAudioHeader.size shr 8) and 0xFF)
            write(nonAudioHeader.size and 0xFF)
            write(nonAudioHeader)
            write(byteArrayOf(0x01, 0x02, 0x03))
        }.toByteArray()

        assertNull(EdgeTtsDirectClient.extractAudioPayload(nonAudioFrame))
        assertNull(EdgeTtsDirectClient.extractAudioPayload(byteArrayOf(0x00)))
        assertNull(EdgeTtsDirectClient.extractAudioPayload(byteArrayOf(0x00, 0x50, 0x41)))
    }

    @Test
    fun stripMarkdownAndEmojis_removesFormattingAndUrls() {
        val cleaned = EdgeTtsDirectClient.stripMarkdownAndEmojis(
            "Hello **sir**! Check [Docs](https://example.com) 🚀 https://test.dev"
        )
        assertEquals("Hello sir! Check Docs", cleaned)
        assertFalse(cleaned.contains("https://"))
    }

    @Test
    fun silentTtsEndpoint_buildsExpectedUrlAndKeepsVisionSealed() {
        assertEquals(
            "http://31.57.63.41:8765/api/tts",
            ServerConfig.buildSilentTtsEndpointUrl()
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/vision",
                serverUrl = ServerConfig.SILENT_TTS_BACKEND_URL
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/vision/live",
                serverUrl = ServerConfig.SILENT_TTS_BACKEND_URL
            )
        )
        assertFalse(
            ServerConfig.shouldHitVpsEndpoint(
                standaloneMode = true,
                legacyVpsEnabled = false,
                customEdgeTtsVpsEnabled = false,
                endpointPath = "/api/chat",
                serverUrl = ServerConfig.SILENT_TTS_BACKEND_URL
            )
        )
    }
}
