package com.sajjad.jarvis

import android.media.MediaDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Smart Speech Clause Coalescing (v2.6.5-android):
 *
 * Strips standalone conversational numbering scaffolding ("1.", "One.", "Step 1:") and
 * merges short fragments (< 35 chars) into natural 60–180 character spoken chunks so TTS
 * never wastes 4-5s fetching isolated fragments like "One.".
 */
object SpeechCoalescer {
    private val STANDALONE_NUMBER_RE = Regex(
        "^(?:\\d+[\\.)\\-:]?|one|two|three|four|five|first|second|third|step\\s*\\d+|مرحله\\s*[\\d۰-۹]+|اول|دوم|سوم)[\\s\\.:\\)\\-،؛]*$",
        RegexOption.IGNORE_CASE
    )
    private val LEADING_LIST_SCAFFOLD_RE = Regex(
        "^(?:\\(?\\d+[\\.)\\-:]\\s+|step\\s+\\d+[:\\-\\.]\\s+|(?:one|two|three|four|five)\\.\\s+|[-•*]\\s+)",
        RegexOption.IGNORE_CASE
    )

    fun stripListScaffolding(raw: String): String {
        val t = raw.trim()
        if (t.isBlank()) return ""
        if (STANDALONE_NUMBER_RE.matches(t)) return ""
        return LEADING_LIST_SCAFFOLD_RE.replace(t, "").trim()
    }

    fun coalesceSentences(
        rawChunks: List<String>,
        minFragmentChars: Int = 35,
        targetMinChars: Int = 60,
        maxChunkChars: Int = 180
    ): List<String> {
        val cleaned = rawChunks.map { stripListScaffolding(it) }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) return emptyList()

        val joinedTotal = cleaned.joinToString(" ")
        if (joinedTotal.length <= 240 && cleaned.size <= 3 && cleaned.any { it.length < minFragmentChars }) {
            return listOf(joinedTotal)
        }

        val result = mutableListOf<String>()
        var buffer = StringBuilder()

        for (piece in cleaned) {
            if (buffer.isEmpty()) {
                buffer.append(piece)
                continue
            }
            val candidateLen = buffer.length + 1 + piece.length
            val bufferTooShort = buffer.length < minFragmentChars || buffer.length < targetMinChars
            val pieceTooShort = piece.length < minFragmentChars

            if ((bufferTooShort || pieceTooShort) && candidateLen <= maxChunkChars) {
                buffer.append(' ').append(piece)
            } else {
                result.add(buffer.toString().trim())
                buffer = StringBuilder(piece)
            }
        }
        if (buffer.isNotEmpty()) {
            val tail = buffer.toString().trim()
            if (tail.length < minFragmentChars && result.isNotEmpty() && result.last().length + 1 + tail.length <= 240) {
                val merged = "${result.removeAt(result.lastIndex)} $tail"
                result.add(merged)
            } else {
                result.add(tail)
            }
        }
        return result
    }
}

/**
 * In-memory MediaDataSource so prefetched Edge-TTS MP3 RAM buffers play in < 20ms
 * without blocking on extra temporary disk I/O.
 */
class InMemoryMediaDataSource(private val data: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= data.size) return -1
        val posInt = position.toInt()
        val remaining = data.size - posInt
        val count = minOf(size, remaining)
        System.arraycopy(data, posInt, buffer, offset, count)
        return count
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() {}
}

/**
 * Parallel Producer-Consumer TTS Prefetch Pipeline (v2.6.5-android):
 *
 * Producer pulls queued sentences, fetches up to 2 MP3 payloads concurrently via [Semaphore],
 * and pushes ordered [Deferred] slots through a bounded [Channel] (capacity = 4) into the
 * sequential Consumer playback coroutine (< 50ms inter-sentence gap).
 */
class SpeechPrefetchPipeline(
    private val scope: CoroutineScope,
    private val generationProvider: () -> Long,
    private val fetcher: suspend (text: String, generationId: Long, languageHint: String?) -> ByteArray?,
    private val onBeforePlayChunk: (suspend (text: String, generationId: Long) -> Unit)? = null,
    private val player: suspend (text: String, audioBytes: ByteArray, generationId: Long, languageHint: String?) -> Boolean,
    private val onAllDrained: (suspend (aborted: Boolean) -> Unit)? = null,
    maxConcurrentPrefetch: Int = 2,
    bufferCapacity: Int = 4,
    private val finalCooldownMs: Long = 160L,
    private val fetchTimeoutMs: Long = 8_500L,
    private val onChunkSkipped: (suspend (text: String, generationId: Long) -> Unit)? = null,
    private val fallbackPlayer: (suspend (text: String, generationId: Long, languageHint: String?) -> Boolean)? = null
) {
    private data class QueuedRequest(
        val text: String,
        val generationId: Long,
        val onFinished: (() -> Unit)?,
        val languageHint: String?
    )

    private data class PrefetchedItem(
        val text: String,
        val generationId: Long,
        val audioDeferred: Deferred<ByteArray?>,
        val onFinished: (() -> Unit)?,
        val languageHint: String?
    )

    private val prefetchSemaphore = Semaphore(maxConcurrentPrefetch.coerceAtLeast(1))
    private val intakeChannel = Channel<QueuedRequest>(Channel.UNLIMITED)
    private val prefetchChannel = Channel<PrefetchedItem>(bufferCapacity.coerceAtLeast(1))
    private val activePending = AtomicInteger(0)

    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    @Volatile private var currentConsumerItem: PrefetchedItem? = null

    fun start() {
        producerJob?.cancel()
        consumerJob?.cancel()

        producerJob = scope.launch(Dispatchers.IO) {
            for (req in intakeChannel) {
                if (!isActive) break
                if (req.generationId != generationProvider()) {
                    completeSkipped()
                    continue
                }
                val deferred = async(Dispatchers.IO) {
                    prefetchSemaphore.withPermit {
                        if (req.generationId != generationProvider()) return@withPermit null
                        fetcher(req.text, req.generationId, req.languageHint)
                    }
                }
                prefetchChannel.send(
                    PrefetchedItem(
                        text = req.text,
                        generationId = req.generationId,
                        audioDeferred = deferred,
                        onFinished = req.onFinished,
                        languageHint = req.languageHint
                    )
                )
            }
        }

        consumerJob = scope.launch(Dispatchers.IO) {
            for (item in prefetchChannel) {
                if (!isActive) break
                var abortedByGeneration = false
                try {
                    if (item.generationId != generationProvider()) {
                        item.audioDeferred.cancel()
                        abortedByGeneration = true
                        continue
                    }

                    currentConsumerItem = item
                    val bytes = try {
                        withTimeoutOrNull(fetchTimeoutMs) {
                            item.audioDeferred.await()
                        }
                    } catch (_: Throwable) {
                        null
                    } finally {
                        if (currentConsumerItem === item) {
                            currentConsumerItem = null
                        }
                    }

                    if (item.generationId != generationProvider()) {
                        item.audioDeferred.cancel()
                        abortedByGeneration = true
                        continue
                    }

                    if (bytes == null || bytes.isEmpty()) {
                        if (fallbackPlayer != null) {
                            onBeforePlayChunk?.invoke(item.text, item.generationId)
                            if (item.generationId != generationProvider()) {
                                abortedByGeneration = true
                                continue
                            }
                            val fallbackOk = try {
                                fallbackPlayer.invoke(item.text, item.generationId, item.languageHint)
                            } catch (_: Throwable) {
                                false
                            }
                            if (!fallbackOk) {
                                try {
                                    onChunkSkipped?.invoke(item.text, item.generationId)
                                } catch (_: Throwable) {}
                            }
                        } else {
                            // Never enter SPEAKING... with 0 audio when TTS failed or timed out
                            try {
                                onChunkSkipped?.invoke(item.text, item.generationId)
                            } catch (_: Throwable) {}
                        }
                    } else {
                        onBeforePlayChunk?.invoke(item.text, item.generationId)
                        if (item.generationId != generationProvider()) {
                            abortedByGeneration = true
                            continue
                        }
                        try {
                            player(item.text, bytes, item.generationId, item.languageHint)
                        } catch (_: Throwable) {}
                    }

                    if (item.generationId != generationProvider()) {
                        abortedByGeneration = true
                        continue
                    }

                    try {
                        item.onFinished?.invoke()
                    } catch (_: Throwable) {}
                } finally {
                    val rem = activePending.decrementAndGet()
                    if (rem <= 0) {
                        activePending.set(0)
                    }
                    if (rem <= 0 && intakeChannel.isEmpty && prefetchChannel.isEmpty) {
                        if (!abortedByGeneration && finalCooldownMs > 0L && item.generationId == generationProvider()) {
                            try {
                                delay(finalCooldownMs)
                            } catch (_: Throwable) {}
                        }
                        if (activePending.get() <= 0) {
                            try {
                                onAllDrained?.invoke(abortedByGeneration || item.generationId != generationProvider())
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }
    }

    private suspend fun completeSkipped() {
        val rem = activePending.decrementAndGet()
        if (rem == 0) {
            if (intakeChannel.isEmpty && prefetchChannel.isEmpty) {
                onAllDrained?.invoke(true)
            }
        } else if (rem < 0) {
            activePending.set(0)
        }
    }

    fun enqueue(
        sentences: List<String>,
        generationId: Long,
        onFinished: (() -> Unit)? = null,
        languageHint: String? = null
    ) {
        val coalesced = SpeechCoalescer.coalesceSentences(sentences)
        if (coalesced.isEmpty()) {
            onFinished?.invoke()
            return
        }
        for (i in coalesced.indices) {
            val isLast = (i == coalesced.lastIndex)
            activePending.incrementAndGet()
            intakeChannel.trySend(
                QueuedRequest(
                    text = coalesced[i],
                    generationId = generationId,
                    onFinished = if (isLast) onFinished else null,
                    languageHint = languageHint
                )
            )
        }
    }

    fun cancelAll() {
        currentConsumerItem?.audioDeferred?.cancel()
        currentConsumerItem = null
        while (intakeChannel.tryReceive().isSuccess) {}
        while (true) {
            val item = prefetchChannel.tryReceive().getOrNull() ?: break
            item.audioDeferred.cancel()
        }
        activePending.set(0)
    }

    fun pendingCount(): Int = activePending.get().coerceAtLeast(0)

    fun stop() {
        cancelAll()
        producerJob?.cancel()
        consumerJob?.cancel()
        producerJob = null
        consumerJob = null
    }
}

/**
 * Testable CPU + Wi-Fi lock coordinator for 24/7 background voice capture.
 */
class VoiceLockCoordinator(
    private val onAcquireCpu: () -> Boolean,
    private val onAcquireWifi: () -> Boolean,
    private val onReleaseCpu: () -> Unit,
    private val onReleaseWifi: () -> Unit
) {
    @Volatile var cpuLockActive: Boolean = false
        private set
    @Volatile var wifiLockActive: Boolean = false
        private set

    fun acquireAll() {
        cpuLockActive = onAcquireCpu()
        wifiLockActive = onAcquireWifi()
    }

    fun releaseAll() {
        try {
            if (cpuLockActive) onReleaseCpu()
        } finally {
            cpuLockActive = false
        }
        try {
            if (wifiLockActive) onReleaseWifi()
        } finally {
            wifiLockActive = false
        }
    }
}

/**
 * Testable transient AudioFocus coordinator verifying acquisition before TTS and guaranteed
 * release in finally even if playback throws or is interrupted.
 */
class VoiceAudioFocusCoordinator(
    private val onRequestFocus: () -> Boolean,
    private val onAbandonFocus: () -> Unit
) {
    @Volatile var hasAudioFocus: Boolean = false
        private set

    fun withAudioFocus(block: () -> Boolean): Boolean {
        hasAudioFocus = onRequestFocus()
        return try {
            block()
        } finally {
            if (hasAudioFocus) {
                runCatching { onAbandonFocus() }
                hasAudioFocus = false
            }
        }
    }
}

/**
 * Resilient TTS fetch helper performing 1 automatic fast retry (with configurable backoff)
 * before allowing caller to fall back to local Android TTS.
 */
object TtsRetryHelper {
    suspend fun <T> fetchWithRetry(
        maxAttempts: Int = 2,
        retryDelayMs: Long = 400L,
        isCancelled: () -> Boolean = { false },
        attemptBlock: suspend (attempt: Int) -> T?
    ): T? {
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            if (isCancelled()) return null
            val res = attemptBlock(attempt)
            if (res != null) return res
            if (attempt < attempts && !isCancelled() && retryDelayMs > 0L) {
                kotlinx.coroutines.delay(retryDelayMs)
            }
        }
        return null
    }
}

/**
 * Pure-Kotlin live wake barge-in coordinator proving atomic bump of speechGenerationId,
 * MediaPlayer stop, local TextToSpeech stop, active stream cancellation, queue clear,
 * 35ms haptic confirmation, 120ms tail flush, and smart continuation (listening vs inline command).
 */
class LiveWakeBargeInController(
    private val bumpGenerationId: () -> Long,
    private val stopMediaPlayer: () -> Unit,
    private val stopLocalTts: () -> Unit,
    private val cancelActiveStream: () -> Unit,
    private val clearQueuedChunks: () -> Unit,
    private val enterActiveListening: () -> Unit,
    private val triggerHapticTick: () -> Unit = {},
    private val flushEchoTail: () -> Unit = {},
    private val dispatchCommand: (String) -> Unit = {}
) {
    fun executeAtomicBargeIn(commandText: String = ""): Long {
        val nextGen = bumpGenerationId()
        runCatching { stopMediaPlayer() }
        runCatching { stopLocalTts() }
        runCatching { cancelActiveStream() }
        runCatching { clearQueuedChunks() }
        runCatching { triggerHapticTick() }
        runCatching { flushEchoTail() }
        val stripped = commandText.trim()
        if (stripped.isBlank()) {
            runCatching { enterActiveListening() }
        } else {
            runCatching { dispatchCommand(stripped) }
        }
        return nextGen
    }

    fun executeWakeInterrupt(): Long = executeAtomicBargeIn("")
}
