package com.sajjad.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Direct Serverless Microsoft Edge Neural TTS Client (v3.0.5).
 *
 * Synthesizes authentic neural speech directly from Android over OkHttp WebSocket
 * with ZERO VPS dependency:
 * - English: en-GB-RyanNeural (British male J.A.R.V.I.S. voice)
 * - Persian: fa-IR-FaridNeural (Natural Persian male voice)
 */
object EdgeTtsDirectClient {
    private const val TAG = "EdgeTtsDirectClient"

    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val WSS_BASE_URL = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    const val SEC_MS_GEC_VERSION = "1-143.0.3650.75"
    const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"

    const val VOICE_EN_GB_MALE = "en-GB-RyanNeural"
    const val VOICE_FA_IR_MALE = "fa-IR-FaridNeural"
    const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"

    const val CONNECT_TIMEOUT_MS = 6_000L
    const val SYNTHESIS_TIMEOUT_MS = 10_000L
    private const val WIN_EPOCH_SECONDS = 11_644_473_600L
    private const val FIVE_MINUTES_SECONDS = 300L
    private const val TICKS_PER_SECOND = 10_000_000L
    private const val MIN_VALID_MP3_BYTES = 200

    private val activeWebSocket = AtomicReference<WebSocket?>(null)
    private val activePlaybackLock = Any()
    @Volatile private var activeMediaPlayer: MediaPlayer? = null
    @Volatile private var activePlaybackDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var activeSynthesisDeferred: CompletableDeferred<ByteArray?>? = null
    @Volatile private var lastErrorReason: String = ""

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(SYNTHESIS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    fun getLastErrorReason(): String = lastErrorReason

    /**
     * Auto-selects the male neural voice by language hint or script detection.
     * English -> en-GB-RyanNeural
     * Persian -> fa-IR-FaridNeural
     */
    fun detectVoice(text: String, languageHint: String? = null): String {
        val norm = languageHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (norm in setOf("fa", "fa-ir", "persian", "farsi", "فارسی")) {
            return VOICE_FA_IR_MALE
        }
        if (norm in setOf("en", "en-gb", "en-us", "english", "انگلیسی")) {
            return VOICE_EN_GB_MALE
        }
        val hasPersianOrArabic = text.any { ch ->
            ch in '\u0600'..'\u06FF' ||
                ch in '\u0750'..'\u077F' ||
                ch in '\uFB50'..'\uFDFF' ||
                ch in '\uFE70'..'\uFEFF'
        }
        return if (hasPersianOrArabic) VOICE_FA_IR_MALE else VOICE_EN_GB_MALE
    }

    /**
     * Strips markdown markup, links, URLs, and emoji/pictograph code points before synthesis.
     */
    fun stripMarkdownAndEmojis(text: String): String {
        var clean = text
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("`[^`]+`"), " ")
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("www\\.\\S+"), " ")
            .replace(Regex("[*_#~|]"), "")
            .replace(Regex(">"), " ")

        val sb = StringBuilder(clean.length)
        var i = 0
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (!isEmojiOrSymbol(cp)) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun isEmojiOrSymbol(codePoint: Int): Boolean {
        return codePoint in 0x1F300..0x1FAFF ||
            codePoint in 0x2600..0x27BF ||
            codePoint in 0xFE00..0xFE0F ||
            codePoint == 0x200D
    }

    /**
     * Escapes XML special characters for safe embedding inside SSML payloads.
     */
    fun escapeXml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Computes the Sec-MS-GEC token (SHA-256 uppercase hex of 5-min rounded Windows ticks + token).
     */
    fun generateSecMsGec(unixTimeSeconds: Long = System.currentTimeMillis() / 1000L): String {
        val adjusted = unixTimeSeconds + WIN_EPOCH_SECONDS
        val rounded = adjusted - (adjusted % FIVE_MINUTES_SECONDS)
        val ticks = rounded * TICKS_PER_SECOND
        val input = "$ticks$TRUSTED_CLIENT_TOKEN"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format(Locale.ROOT, "%02X", b))
        }
        return hex.toString()
    }

    fun buildWebSocketUrl(
        connectionId: String = UUID.randomUUID().toString().replace("-", ""),
        secMsGec: String = generateSecMsGec()
    ): String {
        return "$WSS_BASE_URL?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION"
    }

    fun buildTimestamp(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    fun buildSpeechConfigMessage(timestamp: String = buildTimestamp()): String {
        return "X-Timestamp:$timestamp\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"$OUTPUT_FORMAT\"}}}}"
    }

    fun buildSsml(
        text: String,
        voice: String,
        rate: String = if (voice == VOICE_FA_IR_MALE) "+0%" else "+5%",
        pitch: String = "-2Hz"
    ): String {
        val escaped = escapeXml(text)
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voice'>" +
            "<prosody pitch='$pitch' rate='$rate' volume='+0%'>$escaped</prosody>" +
            "</voice></speak>"
    }

    fun buildSsmlMessage(
        requestId: String = UUID.randomUUID().toString().replace("-", ""),
        timestamp: String = buildTimestamp(),
        ssml: String
    ): String {
        return "X-RequestId:$requestId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${timestamp}Z\r\n" +
            "Path:ssml\r\n\r\n$ssml"
    }

    /**
     * Extracts raw MP3 audio bytes from a binary Edge-TTS WebSocket frame.
     * Frame layout: [2-byte big-endian header length][header text][audio payload bytes].
     * Returns null when the frame is too short, malformed, or not a Path:audio frame.
     */
    fun extractAudioPayload(frame: ByteArray): ByteArray? {
        if (frame.size < 2) return null
        val headerLength = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
        val payloadStart = 2 + headerLength
        if (headerLength <= 0 || payloadStart >= frame.size) return null
        val headerText = String(frame, 2, headerLength, Charsets.US_ASCII)
        val isAudioFrame = headerText.lineSequence().any { it.trim().equals("Path:audio", ignoreCase = true) }
        if (!isAudioFrame) return null
        return frame.copyOfRange(payloadStart, frame.size)
    }

    /**
     * Synthesizes speech directly to MP3 bytes over Microsoft Edge ReadAloud WebSocket.
     * Returns null on any network, handshake, timeout, or cancellation error.
     */
    suspend fun synthesizeToBytes(
        text: String,
        languageHint: String? = null,
        timeoutMs: Long = SYNTHESIS_TIMEOUT_MS
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cleaned = stripMarkdownAndEmojis(text)
        if (cleaned.isBlank()) return@withContext null

        val voice = detectVoice(cleaned, languageHint)
        val rate = if (voice == VOICE_FA_IR_MALE) "+0%" else "+5%"
        val ssml = buildSsml(cleaned, voice, rate = rate, pitch = "-2Hz")
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val url = buildWebSocketUrl(connectionId)

        lastErrorReason = ""
        val resultDeferred = CompletableDeferred<ByteArray?>()
        activeSynthesisDeferred = resultDeferred
        val audioBuffer = ByteArrayOutputStream()
        val finished = AtomicBoolean(false)

        val request = Request.Builder()
            .url(url)
            .addHeader("Pragma", "no-cache")
            .addHeader("Cache-Control", "no-cache")
            .addHeader("Origin", ORIGIN)
            .addHeader("User-Agent", USER_AGENT)
            .build()

        var socket: WebSocket? = null
        try {
            socket = wsClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val ts = buildTimestamp()
                    val configSent = webSocket.send(buildSpeechConfigMessage(ts))
                    val ssmlSent = webSocket.send(buildSsmlMessage(requestId, ts, ssml))
                    if (!configSent || !ssmlSent) {
                        lastErrorReason = "Failed to send Edge-TTS handshake"
                        if (finished.compareAndSet(false, true)) {
                            resultDeferred.complete(null)
                        }
                        webSocket.cancel()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val payload = extractAudioPayload(bytes.toByteArray())
                    if (payload != null && payload.isNotEmpty()) {
                        synchronized(audioBuffer) {
                            audioBuffer.write(payload)
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end", ignoreCase = true)) {
                        if (finished.compareAndSet(false, true)) {
                            val mp3 = synchronized(audioBuffer) { audioBuffer.toByteArray() }
                            if (mp3.size > MIN_VALID_MP3_BYTES) {
                                resultDeferred.complete(mp3)
                            } else {
                                lastErrorReason = "Empty Edge-TTS audio stream"
                                resultDeferred.complete(null)
                            }
                        }
                        runCatching { webSocket.close(1000, "done") }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    lastErrorReason = if (code != null) {
                        "Edge-TTS HTTP $code"
                    } else {
                        t.message?.take(48) ?: t.javaClass.simpleName
                    }
                    Log.w(TAG, "Direct Edge-TTS failure: $lastErrorReason")
                    if (finished.compareAndSet(false, true)) {
                        resultDeferred.complete(null)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (finished.compareAndSet(false, true)) {
                        val mp3 = synchronized(audioBuffer) { audioBuffer.toByteArray() }
                        resultDeferred.complete(if (mp3.size > MIN_VALID_MP3_BYTES) mp3 else null)
                    }
                }
            })

            activeWebSocket.set(socket)
            val result = withTimeoutOrNull(timeoutMs) {
                resultDeferred.await()
            }
            if (result == null && lastErrorReason.isBlank()) {
                lastErrorReason = "Edge-TTS timeout (${timeoutMs}ms)"
            }
            result
        } catch (e: Exception) {
            lastErrorReason = e.message?.take(48) ?: e.javaClass.simpleName
            Log.w(TAG, "synthesizeToBytes exception: $lastErrorReason")
            null
        } finally {
            if (activeWebSocket.get() === socket) {
                activeWebSocket.set(null)
            }
            if (activeSynthesisDeferred === resultDeferred) {
                activeSynthesisDeferred = null
            }
            if (!finished.get()) {
                runCatching { socket?.cancel() }
            }
        }
    }

    /**
     * Synthesizes speech and plays it immediately through MediaPlayer on STREAM_MUSIC.
     * Returns true if playback completed normally, false on any error or barge-in cancel.
     */
    suspend fun synthesizeAndPlay(
        context: Context,
        text: String,
        languageHint: String? = null,
        onFinished: (() -> Unit)? = null
    ): Boolean {
        val mp3 = synthesizeToBytes(text, languageHint) ?: return false
        val tmpFile = File(context.cacheDir, "edge_tts_direct_tmp.mp3")
        val completed = CompletableDeferred<Boolean>()
        activePlaybackDeferred = completed

        val played = withContext(Dispatchers.Main) {
            var created: MediaPlayer? = null
            try {
                withContext(Dispatchers.IO) {
                    tmpFile.writeBytes(mp3)
                }
                stopMediaPlayerOnly()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setLegacyStreamType(AudioManager.STREAM_MUSIC)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                    setDataSource(tmpFile.absolutePath)
                    setOnCompletionListener {
                        completed.complete(true)
                    }
                    setOnErrorListener { _, what, extra ->
                        lastErrorReason = "MediaPlayer err ($what/$extra)"
                        completed.complete(false)
                        true
                    }
                    prepare()
                }
                created = mp
                synchronized(activePlaybackLock) {
                    activeMediaPlayer = mp
                    mp.start()
                }
                val durMs = if (mp.duration > 0) mp.duration.toLong() else 9_000L
                val waitMs = (durMs + 1_000L).coerceIn(3_000L, 25_000L)
                withTimeoutOrNull(waitMs) { completed.await() } ?: false
            } catch (e: Exception) {
                lastErrorReason = e.message?.take(48) ?: "MediaPlayer exception"
                Log.w(TAG, "synthesizeAndPlay error: $lastErrorReason")
                false
            } finally {
                if (activePlaybackDeferred === completed) {
                    activePlaybackDeferred = null
                }
                synchronized(activePlaybackLock) {
                    if (activeMediaPlayer === created) {
                        activeMediaPlayer = null
                    }
                }
                runCatching { created?.release() }
                runCatching { tmpFile.delete() }
            }
        }
        if (played) {
            onFinished?.invoke()
        }
        return played
    }

    private fun stopMediaPlayerOnly() {
        synchronized(activePlaybackLock) {
            activeMediaPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
            activeMediaPlayer = null
        }
    }

    /**
     * Instant hard stop for Barge-In: cancels active WebSocket and stops MediaPlayer immediately.
     */
    fun stop() {
        activeWebSocket.getAndSet(null)?.let { ws ->
            runCatching { ws.cancel() }
        }
        activeSynthesisDeferred?.let { def ->
            runCatching { def.complete(null) }
        }
        activeSynthesisDeferred = null

        stopMediaPlayerOnly()
        activePlaybackDeferred?.let { def ->
            runCatching { def.complete(false) }
        }
        activePlaybackDeferred = null
    }
}
