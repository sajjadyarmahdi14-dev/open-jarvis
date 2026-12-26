package com.sajjad.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.audiofx.NoiseSuppressor
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

object JarvisHttpClient {
    private val pool = ConnectionPool(6, 5, TimeUnit.MINUTES)
    private val sttPool = ConnectionPool(4, 5, TimeUnit.MINUTES)
    private val ttsPool = ConnectionPool(6, 5, TimeUnit.MINUTES)

    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(pool)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // Dedicated warm HTTP/2 client/dispatcher for /api/stt (never queues behind slow chat/health calls)
    val sttClient: OkHttpClient by lazy {
        val sttDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        }
        OkHttpClient.Builder()
            .dispatcher(sttDispatcher)
            .connectionPool(sttPool)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // Ultra-fast 2.0s timeout client dedicated strictly to live SPEAKING wake-word barge-in probes
    val bargeInSttClient: OkHttpClient by lazy {
        val bargeDispatcher = Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 4
        }
        OkHttpClient.Builder()
            .dispatcher(bargeDispatcher)
            .connectionPool(sttPool)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .writeTimeout(2000, TimeUnit.MILLISECONDS)
            .callTimeout(2000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    val chatClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .readTimeout(26, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(28, TimeUnit.SECONDS)
            .build()
    }

    val streamClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // Dedicated warm HTTP/2 client/dispatcher for concurrent /api/tts prefetching
    val ttsClient: OkHttpClient by lazy {
        val ttsDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        }
        OkHttpClient.Builder()
            .dispatcher(ttsDispatcher)
            .connectionPool(ttsPool)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6500, TimeUnit.MILLISECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(7500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun evictStaleConnections() {
        try { pool.evictAll() } catch (_: Exception) {}
        try { sttPool.evictAll() } catch (_: Exception) {}
        try { ttsPool.evictAll() } catch (_: Exception) {}
    }
}

class JarvisVoiceService : Service() {

    interface VoiceEventListener {
        fun onWakeStateChanged(state: String) // "listening_wake", "listening_cmd", "processing", "paused"
        fun onSpeechStarted()
        fun onSpeechEnded()
        fun onPartialSpeech(text: String)
        fun onFinalSpeech(userText: String, turnId: String = "")
        fun onAssistantResponse(response: String, turnId: String = "", isAppend: Boolean = false)
        fun onTtsStarted()
        fun onTtsFinished()
        fun onAmplitudeChanged(amplitude: Float)
        fun onCommandTrace(trace: String) {}
    }

    enum class VadMode {
        STANDBY_WAKE_WORD, // Fast 800ms silence cutoff for wake word ("Jarvis")
        ACTIVE_COMMAND,    // Deterministic 1.2s silence cutoff with hard 6.0s max
        SLEEP_WAKEWORD_ONLY // Standby mode ignoring room noise until "Jarvis" is called
    }

    companion object {
        const val TAG = "JarvisVoiceService"
        const val CHANNEL_ID = "jarvis_voice_service_channel"
        const val NOTIFICATION_ID = 1001

        @Volatile var lastSpokenText: String = ""

        const val ACTION_START = "com.sajjad.jarvis.VOICE_START"
        const val ACTION_STOP = "com.sajjad.jarvis.VOICE_STOP"
        const val ACTION_TOGGLE_MUTE = "com.sajjad.jarvis.VOICE_TOGGLE_MUTE"
        const val ACTION_FORCE_LISTEN = "com.sajjad.jarvis.VOICE_FORCE_LISTEN"
        const val ACTION_TRIGGER_LISTEN = "com.openjarvis.ACTION_TRIGGER_LISTEN"
        const val ACTION_STEALTH_LISTEN = "com.sajjad.jarvis.ACTION_STEALTH_LISTEN"
        const val ACTION_SPEAK_TEXT = "com.sajjad.jarvis.VOICE_SPEAK_TEXT"
        const val EXTRA_SPEAK_TEXT = "extra_speak_text"
        const val ACTION_OVERLAY_SETTINGS_CHANGED = "com.sajjad.jarvis.OVERLAY_SETTINGS_CHANGED"
        const val EXTRA_OVERLAY_ENABLED = "extra_overlay_enabled"
        const val EXTRA_OVERLAY_PINNED = "extra_overlay_pinned"
        const val ACTION_BARGE_IN_SETTING_CHANGED = "com.sajjad.jarvis.BARGE_IN_SETTING_CHANGED"
        const val EXTRA_ALLOW_BARGE_IN = "extra_allow_barge_in"
        const val ACTION_SERVER_URL_CHANGED = "com.sajjad.jarvis.SERVER_URL_CHANGED"
        const val EXTRA_SERVER_URL = "extra_server_url"

        fun notifyServerUrlChanged(context: Context, newUrl: String) {
            val clean = ServerConfig.setServerUrl(context, newUrl)
            JarvisHttpClient.evictStaleConnections()
            instance?.proVoiceEngine?.setServerUrl(clean)
            if (!isServiceRunning) return
            try {
                val intent = Intent(context, JarvisVoiceService::class.java).apply {
                    action = ACTION_SERVER_URL_CHANGED
                    putExtra(EXTRA_SERVER_URL, clean)
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "notifyServerUrlChanged error: ${e.message}")
            }
        }

        fun notifyBargeInSettingChanged(context: Context, allowBargeIn: Boolean) {
            if (!isServiceRunning) return
            try {
                val intent = Intent(context, JarvisVoiceService::class.java).apply {
                    action = ACTION_BARGE_IN_SETTING_CHANGED
                    putExtra(EXTRA_ALLOW_BARGE_IN, allowBargeIn)
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "notifyBargeInSettingChanged error: ${e.message}")
            }
        }

        fun notifyOverlaySettingsChanged(context: Context, overlayEnabled: Boolean, overlayPinned: Boolean) {
            try {
                val broadcast = Intent(JarvisOverlayManager.ACTION_OVERLAY_CONFIG_CHANGED).apply {
                    putExtra(EXTRA_OVERLAY_ENABLED, overlayEnabled)
                    putExtra(EXTRA_OVERLAY_PINNED, overlayPinned)
                    setPackage(context.packageName)
                }
                context.sendBroadcast(broadcast)
            } catch (_: Throwable) {}
            if (!isServiceRunning) return
            try {
                val intent = Intent(context, JarvisVoiceService::class.java).apply {
                    action = ACTION_OVERLAY_SETTINGS_CHANGED
                    putExtra(EXTRA_OVERLAY_ENABLED, overlayEnabled)
                    putExtra(EXTRA_OVERLAY_PINNED, overlayPinned)
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "notifyOverlaySettingsChanged error: ${e.message}")
            }
        }

        private const val SAMPLE_RATE = 16000
        private const val STANDBY_SILENCE_WINDOW_MS = 3500L // Full 3.5s silence tracker to avoid cutting off natural speech
        private const val COMMAND_SILENCE_WINDOW_MS = 3500L // 3.5s patient silence cutoff allowing natural pauses
        private const val MAX_COMMAND_DURATION_MS = 60000L  // Hard 60.0s max recording duration for long-form speech
        private const val PRE_ROLL_DURATION_MS = 400
        private const val CHUNK_SAMPLES = 1600 // 100ms at 16kHz
        private const val MIN_SPEECH_RMS = 300.0

        fun isPersianOrArabic(text: String): Boolean {
            val regex = Regex("[\\u0600-\\u06FF]")
            return regex.containsMatchIn(text)
        }

        fun createSpeechRecognizerIntent(language: String? = null): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                val targetLang = if (!language.isNullOrBlank()) language else Locale.getDefault().toLanguageTag()
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, targetLang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, targetLang)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 60000L)
            }
        }

        var serviceListener: VoiceEventListener? = null
        var isServiceRunning = false
        var isServiceMuted = false
        var instance: JarvisVoiceService? = null

        private var wakeLock: PowerManager.WakeLock? = null
        private var wifiLock: WifiManager.WifiLock? = null

        private val lockCoordinator = VoiceLockCoordinator(
            onAcquireCpu = { wakeLock?.isHeld == true },
            onAcquireWifi = { wifiLock?.isHeld == true },
            onReleaseCpu = {
                try {
                    if (wakeLock?.isHeld == true) wakeLock?.release()
                } catch (_: Exception) {}
            },
            onReleaseWifi = {
                try {
                    if (wifiLock?.isHeld == true) wifiLock?.release()
                } catch (_: Exception) {}
            }
        )

        fun areLocksHeld(): Boolean = lockCoordinator.cpuLockActive && lockCoordinator.wifiLockActive

        fun acquireLocks(context: Context) {
            try {
                if (wakeLock == null) {
                    val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "OpenJarvis::VoiceEngineWakeLock"
                    ).apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld != true) {
                    wakeLock?.acquire(10L * 60L * 1000L) // Bounded 10-minute wake lock for battery safety
                    Log.i(TAG, "PARTIAL_WAKE_LOCK OpenJarvis::VoiceEngineWakeLock acquired (10m timeout)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "WakeLock acquire error: ${e.message}")
            }

            try {
                if (wifiLock == null) {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "OpenJarvis::VoiceEngineWifiLock").apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld != true) {
                    wifiLock?.acquire()
                    Log.i(TAG, "WifiLock OpenJarvis::VoiceEngineWifiLock acquired")
                }
            } catch (e: Exception) {
                Log.w(TAG, "WifiLock acquire error: ${e.message}")
            }
            lockCoordinator.acquireAll()
        }

        fun releaseLocks() {
            lockCoordinator.releaseAll()
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Exception) {}
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {}
            Log.i(TAG, "CPU & Wi-Fi voice locks released cleanly")
        }

        fun acquireWakeLock(context: Context) {
            acquireLocks(context)
        }

        fun releaseWakeLock() {
            releaseLocks()
        }

        fun forceStartListening(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_FORCE_LISTEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startRecordingIfPermitted(context: Context) {
            instance?.let { svc ->
                svc.startAsForeground()
                svc.startProVoiceEngine()
            }
        }

        fun speakBritishDirect(context: Context, text: String, onFinished: (() -> Unit)? = null) {
            instance?.speakBritish(text, onFinished)
        }

        fun streamChatDirect(context: Context, text: String) {
            instance?.streamChatAndPlay(text)
        }

        fun handleVisionActionDirect(mode: String, prompt: String) {
            instance?.handleVisionAction(mode, prompt)
        }
    }

    class ShortRingBuffer(private val capacity: Int) {
        private val buffer = ShortArray(capacity)
        private var writePos = 0
        private var count = 0

        @Synchronized
        fun write(data: ShortArray, length: Int) {
            for (i in 0 until length) {
                buffer[writePos] = data[i]
                writePos = (writePos + 1) % capacity
                if (count < capacity) count++
            }
        }

        @Synchronized
        fun toByteArray(): ByteArray {
            val out = ByteArray(count * 2)
            var readPos = if (count < capacity) 0 else writePos
            for (i in 0 until count) {
                val sample = buffer[readPos]
                out[i * 2] = (sample.toInt() and 0xFF).toByte()
                out[i * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
                readPos = (readPos + 1) % capacity
            }
            return out
        }

        @Synchronized
        fun clear() {
            writePos = 0
            count = 0
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private val isCommandInFlight = AtomicBoolean(false)
    val isProcessingUserTurn = AtomicBoolean(false)
    @Volatile private var activeTurnJob: Job? = null
    @Volatile private var utteranceAlreadyCommitted = false
    @Volatile private var lastCommittedText = ""
    @Volatile private var lastCommitTimeMs = 0L

    enum class AcousticState {
        IDLE,
        LISTENING,
        PROCESSING,
        SPEAKING
    }

    @Volatile var acousticState = AcousticState.IDLE
    @Volatile private var isProcessing = false
    @Volatile var isTtsSpeaking = false
    @Volatile private var activeMediaPlayer: MediaPlayer? = null
    @Volatile private var activePlaybackCompletion: CompletableDeferred<Boolean>? = null
    @Volatile private var localFallbackTts: TextToSpeech? = null
    @Volatile private var isLocalFallbackTtsReady: Boolean = false
    @Volatile private var isLocalFallbackTtsSpeaking: Boolean = false
    @Volatile private var activeFallbackTtsCompletion: CompletableDeferred<Boolean>? = null
    private var fallbackTtsInitDeferred: CompletableDeferred<Boolean>? = null
    private val fallbackTtsLock = Any()
    private val mediaPlayerLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var ttsWatchdogJob: Job? = null
    @Volatile private var lastTtsErrorDiagnostic: String = ""
    private val audioPlayMutex = Mutex()

    private var proVoiceEngine: ProVoiceEngine? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordingJob: Job? = null
    @Volatile private var isRecordingLoopActive = false
    @Volatile private var isUtteranceActive = false

    @Volatile private var currentVadMode = VadMode.STANDBY_WAKE_WORD
    @Volatile private var awakeUntilTimestamp = 0L
    @Volatile private var accumulatedTranscript = ""
    @Volatile var currentlySpokenText: String = ""
    val speechGenerationId = java.util.concurrent.atomic.AtomicLong(1L)
    private var speechPipeline: SpeechPrefetchPipeline? = null
    private var nativeSpeechRecognizer: NativeSpeechRecognizerManager? = null
    private val activeTtsPrefetchCalls = java.util.concurrent.CopyOnWriteArraySet<Call>()
    private var transientDuckFocusRequest: AudioFocusRequest? = null

    fun duckExternalAndLocalAudio(duck: Boolean) {
        JarvisLocalAudioPlayer.setDucked(duck)
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (duck) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = transientDuckFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .build()
                        )
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener { /* transient ducking listener */ }
                        .build()
                        .also { transientDuckFocusRequest = it }
                    am.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    transientDuckFocusRequest?.let {
                        am.abandonAudioFocusRequest(it)
                        transientDuckFocusRequest = null
                    }
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(null)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "duckExternalAndLocalAudio error: ${e.message}")
        }
    }
    private val pendingSpeechCount = java.util.concurrent.atomic.AtomicInteger(0)
    private fun activePendingSpeechCount(): Int = speechPipeline?.pendingCount() ?: pendingSpeechCount.get()

    private val screenStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    acquireLocks(applicationContext)
                    proVoiceEngine?.onScreenStateChanged(true)
                }
                Intent.ACTION_SCREEN_ON -> {
                    proVoiceEngine?.onScreenStateChanged(false)
                }
            }
        }
    }

    private var activeStreamCall: Call? = null
    private var fillerJob: Job? = null

    private var isTorchOn = false

    private val packageReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action
            if (action == Intent.ACTION_PACKAGE_ADDED ||
                action == Intent.ACTION_PACKAGE_REPLACED ||
                action == Intent.ACTION_PACKAGE_REMOVED) {
                Log.i(TAG, "Package change detected: $action. Refreshing installed apps index...")
                AppLauncher.refreshInstalledApps(applicationContext)
                AppLauncher.syncAppsToServer(applicationContext, getServerUrl())
            }
        }
    }

    private val copilotClipListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return@OnPrimaryClipChangedListener
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(applicationContext)?.toString().orEmpty()
            val offer = ProactiveCopilotEngine.classifyClipboardOffer(text) ?: return@OnPrimaryClipChangedListener
            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.WORKING, offer.suggestionLabel)
        } catch (_: Throwable) {}
    }

    private val batteryWatchdogReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                ProactiveWatchdog.evaluateBatteryIntent(applicationContext, pct, isCharging, tempTenths)
                if (pct in 0..100) {
                    val lowAlert = ProactiveCopilotEngine.evaluateBatteryAlert(pct, isCharging)
                    if (lowAlert != null) {
                        DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.ERROR, "Battery $pct%")
                    }
                }
            }
        }
    }

    private val headphoneDeviceCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val hasHeadphone = addedDevices?.any { dev ->
                    val t = dev.type
                    t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        t == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t == AudioDeviceInfo.TYPE_BLE_HEADSET)
                } == true
                if (hasHeadphone) {
                    DailyBriefingEngine.maybeTriggerOnHeadphoneConnect(applicationContext)
                }
            }
        }
    } else null

    override fun onCreate() {
        super.onCreate()
        instance = this
        isServiceRunning = true
        Log.i(TAG, "JarvisVoiceService onCreate")

        acquireLocks(this)
        createNotificationChannel()
        initSpeechQueue()
        DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.addPrimaryClipChangedListener(copilotClipListener)
        } catch (_: Throwable) {}
        // v2.9.0: Pre-initialize native Android TextToSpeech for zero cold-start delay
        scope.launch { ensureFallbackTtsReady() }
        if (ServerConfig.isStandaloneMode(applicationContext)) {
            // v2.9.2 Zero-Loop Zero-Beep: DO NOT auto-open SpeechRecognizer in STANDBY!
            // Native SpeechRecognizer opens strictly on-demand via Mic button / Tap-to-Talk.
            Log.i(TAG, "Standalone Mode active (Zero-Beep On-Demand Mic — SpeechRecognizer idle in STANDBY)")
        } else {
            preCacheCommonAudio()
        }
        JarvisOverlayManager.init(applicationContext).syncPreferencesFromStorage()

        // Ensure PARTIAL_WAKE_LOCK & WifiLock are active for screen-off listening
        acquireLocks(this)

        // Show verification toast on main thread
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                Toast.makeText(applicationContext, "Jarvis 24/7 Background Service Active", Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {}
        }

        // Dynamic Real-Time App Discovery Engine: initial index and sync
        AppLauncher.refreshInstalledApps(applicationContext)
        AppLauncher.syncAppsToServer(applicationContext, getServerUrl())

        // Register dynamic receiver for real-time app installs/updates
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, packageReceiver, packageFilter, ContextCompat.RECEIVER_EXPORTED)

        try {
            ContextCompat.registerReceiver(
                this,
                batteryWatchdogReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "batteryWatchdogReceiver registration error: ${e.message}")
        }
        try {
            headphoneDeviceCallback?.let { cb ->
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
            }
        } catch (e: Exception) {
            Log.w(TAG, "headphoneDeviceCallback registration error: ${e.message}")
        }
        try {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                screenFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "screenStateReceiver registration error: ${e.message}")
        }
        ProactiveWatchdog.startVpsWatchdogLoop(applicationContext)

        // Sanitize active model preference
        try {
            val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            val storedM = prefs.getString("active_model", null)
            if (storedM == "openrouter/free" || storedM.isNullOrBlank()) {
                prefs.edit().putString("active_model", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free").apply()
            }
        } catch (_: Exception) {}

        startAsForeground()
        startProVoiceEngine()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SPEAK_TEXT -> {
                startAsForeground()
                val text = intent.getStringExtra(EXTRA_SPEAK_TEXT) ?: ""
                if (text.isNotBlank()) {
                    speakBritish(text)
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                Log.i(TAG, "Service stop requested — stopping engine and releasing CPU/Wi-Fi locks")
                proVoiceEngine?.stop()
                stopCurrentPlayback()
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                isServiceMuted = !isServiceMuted
                proVoiceEngine?.setMutedState(isServiceMuted)
                updateNotification()
                val st = if (isServiceMuted) "paused" else "listening_wake"
                serviceListener?.onWakeStateChanged(st)
                return START_STICKY
            }
            ACTION_FORCE_LISTEN, ACTION_TRIGGER_LISTEN -> {
                triggerForceListen()
                return START_STICKY
            }
            ACTION_STEALTH_LISTEN -> {
                triggerStealthListen()
                return START_STICKY
            }
            ACTION_OVERLAY_SETTINGS_CHANGED,
            JarvisOverlayManager.ACTION_OVERLAY_CONFIG_CHANGED -> {
                val overlayMgr = JarvisOverlayManager.init(applicationContext)
                if (intent.hasExtra(EXTRA_OVERLAY_ENABLED)) {
                    overlayMgr.setOverlayEnabled(intent.getBooleanExtra(EXTRA_OVERLAY_ENABLED, true))
                }
                if (intent.hasExtra(EXTRA_OVERLAY_PINNED)) {
                    overlayMgr.setPinned(intent.getBooleanExtra(EXTRA_OVERLAY_PINNED, false))
                }
                if (!intent.hasExtra(EXTRA_OVERLAY_ENABLED) && !intent.hasExtra(EXTRA_OVERLAY_PINNED)) {
                    overlayMgr.syncPreferencesFromStorage()
                }
                return START_STICKY
            }
            ACTION_BARGE_IN_SETTING_CHANGED -> {
                val allow = intent.getBooleanExtra(EXTRA_ALLOW_BARGE_IN, true)
                proVoiceEngine?.setAllowVoiceBargeIn(allow)
                return START_STICKY
            }
            ACTION_SERVER_URL_CHANGED -> {
                val newUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: ""
                val clean = if (newUrl.isNotBlank()) ServerConfig.setServerUrl(applicationContext, newUrl) else getServerUrl()
                JarvisHttpClient.evictStaleConnections()
                proVoiceEngine?.setServerUrl(clean)
                Log.i(TAG, "Live server URL synced across service & ProVoiceEngine: $clean")
                AppLauncher.syncAppsToServer(applicationContext, clean)
                preCacheCommonAudio()
                return START_STICKY
            }
            JarvisLocalAudioPlayer.ACTION_LOCAL_MEDIA_CONTROL -> {
                val cmd = intent.getStringExtra(JarvisLocalAudioPlayer.EXTRA_MEDIA_CMD) ?: ""
                when (cmd) {
                    "play" -> JarvisLocalAudioPlayer.resume(this)
                    "pause" -> JarvisLocalAudioPlayer.pause()
                    "next" -> JarvisLocalAudioPlayer.next(this)
                    "prev" -> JarvisLocalAudioPlayer.previous(this)
                    "stop" -> JarvisLocalAudioPlayer.stop()
                }
                return START_STICKY
            }
            else -> {
                acquireLocks(this)
                try {
                    val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
                    val storedM = prefs.getString("active_model", null)
                    if (storedM == "openrouter/free" || storedM.isNullOrBlank()) {
                        prefs.edit().putString("active_model", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free").apply()
                    }
                } catch (_: Exception) {}

                JarvisOverlayManager.init(applicationContext).syncPreferencesFromStorage()
                startAsForeground()
                startProVoiceEngine()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "onTaskRemoved: App swiped away. Scheduling instant restart via ServiceRestartReceiver!")
        try {
            val broadcastIntent = Intent(applicationContext, ServiceRestartReceiver::class.java).apply {
                action = ServiceRestartReceiver.ACTION_RESTART_VOICE_SERVICE
            }
            val pi = PendingIntent.getBroadcast(
                applicationContext,
                9998,
                broadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am?.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 500L, pi)
            } else {
                am?.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 500L, pi)
            }
            val restartIntent = Intent(applicationContext, JarvisVoiceService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restartIntent)
            } else {
                startService(restartIntent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onTaskRemoved restart notice: ${t.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun setVadMode(mode: VadMode) {
        currentVadMode = mode
        val st = when (mode) {
            VadMode.ACTIVE_COMMAND -> "listening_cmd"
            VadMode.SLEEP_WAKEWORD_ONLY -> "paused"
            VadMode.STANDBY_WAKE_WORD -> "active"
        }
        serviceListener?.onWakeStateChanged(st)
        broadcastUiUpdate(wakeStatus = st)
        Log.i(TAG, "VAD mode switched to $mode ($st)")
    }

    fun setTorchState(turnOn: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val flashCameraId = cm.cameraIdList.firstOrNull { id ->
                try {
                    val chars = cm.getCameraCharacteristics(id)
                    chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } catch (_: Exception) {
                    false
                }
            } ?: cm.cameraIdList.firstOrNull()
            if (flashCameraId != null) {
                isTorchOn = turnOn
                cm.setTorchMode(flashCameraId, isTorchOn)
                Log.i(TAG, "Native torch set to $isTorchOn (camera: $flashCameraId)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "setTorchState error: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Configurable Server URL (Local Termux vs Remote VPS)
    // -----------------------------------------------------------------------

    fun getServerUrl(): String {
        return ServerConfig.getServerUrl(applicationContext)
    }

    fun getActiveModel(): String {
        val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val raw = prefs.getString("active_model", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free")?.trim()
            ?: "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free"
        return if (raw.isBlank() || raw == "openrouter/free") {
            "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free"
        } else {
            raw
        }
    }

    private fun applyChatCredentials(bodyJson: JSONObject, reqBuilder: Request.Builder) {
        val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val apiKey = ServerConfig.getApiKey(applicationContext)
        val activeModel = getActiveModel()
        val (clientTimeStr, clientTimezoneId) = com.sajjad.jarvis.router.domains.UtilityDomain.formatClientClockHeaders(applicationContext)
        reqBuilder.addHeader("X-Client-Time", clientTimeStr)
        reqBuilder.addHeader("X-Client-Timezone", clientTimezoneId)
        bodyJson.put("client_time", clientTimeStr)
        bodyJson.put("client_timezone", clientTimezoneId)
        if (activeModel.isNotBlank()) {
            bodyJson.put("model", activeModel)
            reqBuilder.addHeader("X-OpenJarvis-Model", activeModel)
        }
        if (apiKey.isNotBlank()) {
            bodyJson.put("api_key", apiKey)
            reqBuilder.addHeader("X-OpenJarvis-Api-Key", apiKey)
            reqBuilder.addHeader("Authorization", "Bearer $apiKey")
        }
    }

    private fun applyChatCredentials(bodyJson: JSONObject, conn: HttpURLConnection) {
        val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
        val apiKey = ServerConfig.getApiKey(applicationContext)
        val activeModel = getActiveModel()
        val (clientTimeStr, clientTimezoneId) = com.sajjad.jarvis.router.domains.UtilityDomain.formatClientClockHeaders(applicationContext)
        conn.setRequestProperty("X-Client-Time", clientTimeStr)
        conn.setRequestProperty("X-Client-Timezone", clientTimezoneId)
        bodyJson.put("client_time", clientTimeStr)
        bodyJson.put("client_timezone", clientTimezoneId)
        if (activeModel.isNotBlank()) {
            bodyJson.put("model", activeModel)
            conn.setRequestProperty("X-OpenJarvis-Model", activeModel)
        }
        if (apiKey.isNotBlank()) {
            bodyJson.put("api_key", apiKey)
            conn.setRequestProperty("X-OpenJarvis-Api-Key", apiKey)
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
        }
    }

    private fun getBatteryTelemetry(): Pair<Int, Boolean> {
        return try {
            val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = registerReceiver(null, ifilter)
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                             status == BatteryManager.BATTERY_STATUS_FULL
            Pair(pct, isCharging)
        } catch (_: Exception) {
            Pair(-1, false)
        }
    }

    // -----------------------------------------------------------------------
    // Hardware Acoustic Audio Processors
    // -----------------------------------------------------------------------

    private fun attachAudioProcessors(audioSessionId: Int) {
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = true
                    Log.i(TAG, "Hardware NoiseSuppressor attached and enabled (AEC/AGC disabled).")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed attaching NoiseSuppressor: ${e.message}")
        }
    }

    private fun releaseAudioProcessors() {
        try {
            noiseSuppressor?.release()
            noiseSuppressor = null
        } catch (_: Exception) {}
    }

    // -----------------------------------------------------------------------
    // Pillar 1: Pro-Grade Continuous 16kHz PCM AudioRecord Voice Engine
    // -----------------------------------------------------------------------

    fun startProVoiceEngine() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted yet, cannot start ProVoiceEngine")
            return
        }
        acquireLocks(this)
        if (proVoiceEngine == null) {
            proVoiceEngine = ProVoiceEngine(
                context = applicationContext,
                scope = scope,
                isUserTurnInFlight = {
                    isProcessingUserTurn.get() || isTtsSpeaking || activePendingSpeechCount() > 0
                },
                listener = object : ProVoiceEngine.EngineListener {
                    override fun onMicLevel(level: Float) {
                        broadcastUiUpdate(amplitude = level)
                        serviceListener?.onAmplitudeChanged(level)
                    }

                    override fun onSpeechStarted() {
                        // FIX 1: NEVER duck music volume or request transient audio focus on raw VAD triggers in STANDBY!
                        serviceListener?.onSpeechStarted()
                        val st = if (proVoiceEngine?.currentState == ProVoiceEngine.EngineState.ACTIVE_CONVERSATION) "listening_cmd" else "listening_wake"
                        serviceListener?.onWakeStateChanged(st)
                        broadcastUiUpdate(wakeStatus = st)
                        updateNotification("Listening...")
                    }

                    override fun onSpeechEnded() {
                        serviceListener?.onSpeechEnded()
                        serviceListener?.onWakeStateChanged("processing")
                        broadcastUiUpdate(wakeStatus = "processing")
                        updateNotification("Processing speech...")
                    }

                    override fun onWakeAlone(isFa: Boolean) {
                        // Duck music cleanly once wake word is confirmed; keep reply ultra-short & pre-cached
                        duckExternalAndLocalAudio(true)
                        playActivationChime()
                        val reply = if (isFa) "بله قربان؟" else "Yes, sir?"
                        val turnId = UUID.randomUUID().toString()
                        serviceListener?.onAssistantResponse(reply, turnId, false)
                        broadcastUiUpdate(assistantReply = reply, turnId = turnId, isAppend = false, wakeStatus = "speaking")
                        JarvisOverlayManager.instance?.showOverlay()
                        JarvisOverlayManager.instance?.updateState("speaking", reply)
                        speakBritish(reply)
                    }

                    override fun onCommandCaptured(transcript: String, wavBytes: ByteArray, isFa: Boolean, turnId: String, createdAtMs: Long) {
                        // Duck music cleanly once command is confirmed
                        duckExternalAndLocalAudio(true)
                        dispatchVadUtteranceDirect(transcript, wavBytes, isFa, turnId, createdAtMs)
                    }

                    override fun onSttEmpty() {
                        duckExternalAndLocalAudio(false)
                        broadcastUiUpdate(wakeStatus = "empty_stt")
                        updateNotification("Didn't catch that (empty STT)")
                        JarvisOverlayManager.instance?.updateText("Didn't catch that (empty STT)")
                        scope.launch {
                            delay(1500)
                            val st = if (proVoiceEngine?.currentState == ProVoiceEngine.EngineState.ACTIVE_CONVERSATION) "listening_cmd" else "active"
                            broadcastUiUpdate(wakeStatus = st)
                            val notif = if (proVoiceEngine?.currentState == ProVoiceEngine.EngineState.ACTIVE_CONVERSATION) "Active Conversation Window (8s)" else "J.A.R.V.I.S. Standby — Say 'Jarvis' anytime"
                            updateNotification(notif)
                        }
                    }

                    override fun onStandbyIgnored(transcript: String) {
                        duckExternalAndLocalAudio(false)
                        Log.i(TAG, "Standby audio ignored: $transcript")
                        updateNotification("Ignored (no wake word): $transcript")
                    }

                    override fun onStateChanged(state: ProVoiceEngine.EngineState) {
                        val st = when (state) {
                            ProVoiceEngine.EngineState.STANDBY -> "active"
                            ProVoiceEngine.EngineState.ACTIVE_CONVERSATION -> "listening_cmd"
                            ProVoiceEngine.EngineState.LISTENING_UTTERANCE -> "listening_cmd"
                            ProVoiceEngine.EngineState.PROCESSING -> "processing"
                            ProVoiceEngine.EngineState.SPEAKING -> "speaking"
                            ProVoiceEngine.EngineState.MUTED -> "paused"
                        }
                        serviceListener?.onWakeStateChanged(st)
                        broadcastUiUpdate(wakeStatus = st)
                        when (state) {
                            ProVoiceEngine.EngineState.STANDBY -> {
                                JarvisOverlayManager.instance?.updateState("standby", "Standby")
                            }
                            ProVoiceEngine.EngineState.ACTIVE_CONVERSATION -> {
                                JarvisOverlayManager.instance?.updateState("listening", "Listening...")
                            }
                            ProVoiceEngine.EngineState.LISTENING_UTTERANCE -> {
                                JarvisOverlayManager.instance?.updateState("listening", "Listening...")
                            }
                            ProVoiceEngine.EngineState.PROCESSING -> {
                                JarvisOverlayManager.instance?.updateState("thinking", "Thinking...")
                            }
                            ProVoiceEngine.EngineState.SPEAKING -> {
                                JarvisOverlayManager.instance?.updateState("speaking")
                            }
                            ProVoiceEngine.EngineState.MUTED -> {
                                JarvisOverlayManager.instance?.updateState("paused", "Muted")
                            }
                        }
                        val notifText = when (state) {
                            ProVoiceEngine.EngineState.STANDBY -> "J.A.R.V.I.S. Standby — Say 'Jarvis' anytime"
                            ProVoiceEngine.EngineState.ACTIVE_CONVERSATION -> "Active Conversation Window (8s)"
                            ProVoiceEngine.EngineState.LISTENING_UTTERANCE -> "Listening for command..."
                            ProVoiceEngine.EngineState.PROCESSING -> "Processing command..."
                            ProVoiceEngine.EngineState.SPEAKING -> "Responding..."
                            ProVoiceEngine.EngineState.MUTED -> "J.A.R.V.I.S. Muted"
                        }
                        updateNotification(notifText)
                    }

                    override fun onMicBlocked() {
                        JarvisOverlayManager.instance?.updateText("Mic blocked by OS — open Jarvis once")
                        updateNotification("Mic blocked by OS — tap to reopen Jarvis")
                    }

                    override fun onZeroPcmRecovery(recoveryCount: Int) {
                        Log.w(TAG, "Screen-off / OS zero-PCM AudioRecord recovery triggered (#$recoveryCount)")
                        acquireLocks(applicationContext)
                    }

                    override fun onSttDiagnostic(diagnostic: String) {
                        serviceListener?.onCommandTrace(diagnostic)
                        broadcastUiUpdate(commandTrace = diagnostic)
                    }

                    override fun onWakeBargeInDetected(
                        commandText: String,
                        wavBytes: ByteArray,
                        isFa: Boolean,
                        turnId: String,
                        createdAtMs: Long
                    ) {
                        executeAtomicBargeIn(commandText, wavBytes, isFa, turnId, createdAtMs)
                    }
                }
            )
        }
        proVoiceEngine?.start()
    }

    private fun emitCommandTrace(transcript: String, routeLabel: String, elapsedMs: Long) {
        val durStr = if (elapsedMs >= 1000L) {
            String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
        } else {
            "${elapsedMs}ms"
        }
        val snippet = if (transcript.length > 36) transcript.take(33) + "..." else transcript
        val trace = "Heard: \"$snippet\" -> $routeLabel ($durStr)"
        Log.i(TAG, "CommandTrace: $trace")
        serviceListener?.onCommandTrace(trace)
        broadcastUiUpdate(commandTrace = trace)
    }

    private fun dispatchVadUtteranceDirect(transcript: String, wavBytes: ByteArray, isFa: Boolean, turnId: String = UUID.randomUUID().toString(), createdAtMs: Long = System.currentTimeMillis()) {
        val now = System.currentTimeMillis()
        if (now - createdAtMs > ProVoiceEngine.HARD_STALE_TTL_MS) {
            val expiredMsg = if (isFa) "متاسفانه زمان پاسخ تمام شد قربان." else "Sorry sir, that timed out."
            Log.w(TAG, "Stale command utterance ($transcript), age=${now - createdAtMs}ms > 20s TTL")
            speakBritish(expiredMsg)
            proVoiceEngine?.notifyProcessing(false)
            return
        }
        if (!isProcessingUserTurn.compareAndSet(false, true)) {
            Log.i(TAG, "User turn already in flight, ignoring concurrent VAD noise for '$transcript'")
            return
        }
        isCommandInFlight.set(true)

        val turnStartMs = SystemClock.elapsedRealtime()
        JarvisOverlayManager.instance?.updateState("thinking", "Thinking...")

        val launchedTurnJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(ProVoiceEngine.HARD_STALE_TTL_MS) {
                    serviceListener?.onFinalSpeech(transcript, turnId)
                    broadcastUiUpdate(userText = transcript, turnId = turnId, wakeStatus = "processing")
                    updateNotification("Processing speech: $transcript")

                    // -------------------------------------------------------------
                    // v6.5.0 Strict Dual-Mode Routing:
                    // - ONLINE: NEVER hijack via LocalCommandRouter or legacy [ACTION:...] chat stream!
                    //   Route EVERY utterance straight into UnifiedAgentBrain.runAutonomousGoalLoop.
                    // - OFFLINE: fall back to LocalCommandRouter only.
                    // -------------------------------------------------------------
                    if (BargeInController.isExplicitStopPhrase(transcript)) {
                        emitCommandTrace(transcript, "STOP", SystemClock.elapsedRealtime() - turnStartMs)
                        executeAtomicBargeIn(isFa = isFa)
                        return@withTimeout
                    }
                    val activeRoutingMode = NetworkMonitor.currentMode(applicationContext)
                    if (activeRoutingMode == NetworkMonitor.RoutingMode.ONLINE_AI) {
                        emitCommandTrace(transcript, "AGENT", SystemClock.elapsedRealtime() - turnStartMs)
                        Log.i(TAG, "ONLINE mode: bypassing LocalCommandRouter & legacy chat stream -> UnifiedAgentBrain for '$transcript'")
                        handleStandaloneCommand(transcript)
                        return@withTimeout
                    }

                    // OFFLINE_LOCAL fallback ONLY
                    val localResult = withContext(Dispatchers.IO) {
                        LocalCommandRouter.route(applicationContext, transcript)
                    }
                    if (localResult.handled) {
                        val dt = SystemClock.elapsedRealtime() - turnStartMs
                        Log.i(TAG, "Command handled locally by LocalCommandRouter (category=${localResult.category}, ${dt}ms)")
                        emitCommandTrace(transcript, "LOCAL", dt)

                        if (localResult.category == "session_stop") {
                            return@withTimeout
                        }

                        val replyText = localResult.spokenFeedback
                        val spokenTarget = if (!replyText.isNullOrBlank()) {
                            replyText
                        } else if (!localResult.suppressFallbackSpeech) {
                            if (isFa) "انجام شد قربان." else "Done, sir."
                        } else {
                            ""
                        }

                        if (spokenTarget.isNotBlank()) {
                            serviceListener?.onAssistantResponse(spokenTarget, turnId, false)
                            broadcastUiUpdate(
                                assistantReply = spokenTarget,
                                turnId = turnId,
                                isAppend = false,
                                wakeStatus = "speaking"
                            )
                            JarvisOverlayManager.instance?.updateText(spokenTarget)
                            JarvisOverlayManager.instance?.updateState("speaking")
                            updateNotification("Local Action (0 tokens): ${localResult.category}")
                            if (!localResult.languageHint.isNullOrBlank()) {
                                speakWithLanguage(spokenTarget, localResult.languageHint)
                            } else {
                                speakBritish(spokenTarget)
                            }
                        } else {
                            updateNotification("Local Action (0 tokens): ${localResult.category}")
                        }
                        return@withTimeout
                    }

                    // Hands-Free Language Coach / Pocket Interpreter Session Hook
                    if (LanguageModeManager.isActive) {
                        val dt = SystemClock.elapsedRealtime() - turnStartMs
                        emitCommandTrace(transcript, "LANG", dt)
                        Log.i(TAG, "Routing turn to active LanguageModeManager (${LanguageModeManager.currentMode}/${LanguageModeManager.targetLanguage}): $transcript")
                        updateNotification("Language Mode (${LanguageModeManager.targetLanguage})")
                        LanguageModeManager.handleUserTurn(applicationContext, transcript, turnId)
                        return@withTimeout
                    }

                    // Live Screen Watching Active Session Hook (strictly gated by Standalone Mode)
                    if (com.sajjad.jarvis.live.LiveScreenWatcher.isActive) {
                        val dt = SystemClock.elapsedRealtime() - turnStartMs
                        val allowVisionVps = ServerConfig.shouldHitVpsEndpoint(
                            standaloneMode = ServerConfig.isStandaloneMode(applicationContext),
                            legacyVpsEnabled = ServerConfig.isLegacyVpsEnabled(applicationContext),
                            customEdgeTtsVpsEnabled = false,
                            endpointPath = "/api/vision/live",
                            serverUrl = getServerUrl()
                        )
                        if (!allowVisionVps) {
                            emitCommandTrace(transcript, "HAND", dt)
                            Log.i(TAG, "ROUTE: invisibleHand (bypassed LiveScreenWatcher VPS in Standalone Mode): $transcript")
                            runInvisibleHandGoal(transcript)
                            return@withTimeout
                        }
                        emitCommandTrace(transcript, "SCREEN", dt)
                        Log.i(TAG, "ROUTE: legacyVps (/api/vision/live): $transcript")
                        updateNotification("Screen Vision: $transcript")
                        com.sajjad.jarvis.live.LiveScreenWatcher.askScreenQuestion(applicationContext, transcript) { reply ->
                            serviceListener?.onAssistantResponse(reply, turnId, false)
                            broadcastUiUpdate(assistantReply = reply, turnId = turnId, isAppend = false, wakeStatus = "speaking")
                        }
                        return@withTimeout
                    }

                    // Live Audio Listening Active Session Hook
                    if (com.sajjad.jarvis.live.LiveAudioSessionManager.isActive) {
                        val dt = SystemClock.elapsedRealtime() - turnStartMs
                        emitCommandTrace(transcript, "AUDIO", dt)
                        Log.i(TAG, "User spoke during LiveAudioSessionManager: $transcript")
                        updateNotification("Audio Session: $transcript")
                        com.sajjad.jarvis.live.LiveAudioSessionManager.stopAndAsk(applicationContext, transcript)
                        return@withTimeout
                    }

                    // Fix 3: Direct to AI streaming WITHOUT redundant /api/voice/vad_utterance re-upload!
                    val cleanT = transcript.trim().lowercase(Locale.ROOT)
                    if (cleanT.contains("ghost protocol") || cleanT.contains("پروتکل مخفی") || cleanT.contains("پروتکل شبح")) {
                        ProtocolEngine.executeGhostProtocol(applicationContext)
                        emitCommandTrace(transcript, "GHOST", SystemClock.elapsedRealtime() - turnStartMs)
                        JarvisOverlayManager.instance?.updateState("standby")
                        return@withTimeout
                    }

                    updateNotification("Asking AI: $transcript")
                    streamChatAndPlaySuspend(transcript, turnId)
                    val dt = SystemClock.elapsedRealtime() - turnStartMs
                    emitCommandTrace(transcript, "AI", dt)
                }
            } catch (e: TimeoutCancellationException) {
                val dt = SystemClock.elapsedRealtime() - turnStartMs
                Log.w(TAG, "dispatchVadUtteranceDirect timed out after ${dt}ms")
                emitCommandTrace(transcript, "TIMEOUT", dt)
                val timeoutMsg = if (isFa) "متاسفانه زمان پاسخ تمام شد قربان." else "Sorry sir, that timed out."
                serviceListener?.onAssistantResponse(timeoutMsg, turnId, false)
                broadcastUiUpdate(assistantReply = timeoutMsg, turnId = turnId, isAppend = false)
                speakBritish(timeoutMsg)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Log.i(TAG, "User turn cancelled cleanly for '$transcript'")
            } catch (e: Exception) {
                val dt = SystemClock.elapsedRealtime() - turnStartMs
                Log.e(TAG, "dispatchVadUtteranceDirect error: ${e.message}", e)
                emitCommandTrace(transcript, "ERR:${e.message?.take(24) ?: "Server"}", dt)
                val errMsg = if (isFa) "خطا در برقراری ارتباط با سرور قربان." else "Sorry sir, I could not reach the server."
                speakBritish(errMsg)
            } finally {
                if (activeTurnJob === coroutineContext[Job]) {
                    activeTurnJob = null
                    isProcessingUserTurn.set(false)
                    isCommandInFlight.set(false)
                    isProcessing = false
                    proVoiceEngine?.notifyProcessing(false)
                    if (!isTtsSpeaking && activePendingSpeechCount() <= 0) {
                        duckExternalAndLocalAudio(false)
                    }
                }
            }
        }
        activeTurnJob = launchedTurnJob
        launchedTurnJob.start()
    }

    private fun sendChatPrompt(prompt: String): JSONObject? {
        return try {
            val server = getServerUrl()
            val (batPct, isCharging) = getBatteryTelemetry()
            val body = JSONObject().apply {
                put("message", prompt)
                put("tts", false)
                put("mode", "voice")
                put("is_voice", true)
                put("device_battery", batPct)
                put("device_charging", isCharging)
            }
            val reqBuilder = Request.Builder()
                .url("$server/api/chat")
                .addHeader("Accept", "application/json")
            applyChatCredentials(body, reqBuilder)
            reqBuilder.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            JarvisHttpClient.chatClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val respStr = resp.body?.string() ?: ""
                    JSONObject(respStr)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendChatPrompt error: ${e.message}")
            null
        }
    }

    // -----------------------------------------------------------------------
    // Continuous AudioRecord + Adaptive SNR Voice Gate Loop
    // -----------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startContinuousAudioRecord() {
        if (recordingJob?.isActive == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted yet")
            return
        }

        recordingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val minBufSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufferSize = maxOf(minBufSize, CHUNK_SAMPLES * 2 * 4)

                var record: AudioRecord? = null
                try {
                    // Safe Voice Audio Source: MIC primary for high sensitivity, VOICE_RECOGNITION as fallback
                    record = try {
                        AudioRecord(
                            MediaRecorder.AudioSource.MIC,
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            bufferSize
                        )
                    } catch (e: Exception) {
                        try {
                            AudioRecord(
                                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                                SAMPLE_RATE,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufferSize
                            )
                        } catch (e2: Exception) {
                            Log.e(TAG, "AudioRecord initialization error: ${e2.message}", e2)
                            null
                        }
                    }

                    val activeRecord = record
                    if (activeRecord == null || activeRecord.state != AudioRecord.STATE_INITIALIZED) {
                        Log.e(TAG, "AudioRecord state not initialized, retrying in 1s...")
                        record?.release()
                        delay(1000)
                        continue
                    }

                    audioRecord = activeRecord
                    attachAudioProcessors(activeRecord.audioSessionId)
                    activeRecord.startRecording()
                    isRecordingLoopActive = true
                    Log.i(TAG, "Continuous AudioRecord active (session=${activeRecord.audioSessionId})")

                    val readBuffer = ShortArray(CHUNK_SAMPLES)
                    val preRollSamples = (SAMPLE_RATE * PRE_ROLL_DURATION_MS) / 1000 // 6400 samples
                    val preRoll = ShortRingBuffer(preRollSamples)
                    val utteranceStream = ByteArrayOutputStream()

                    var ambientNoiseFloor = 120.0
                    var lastSpeechTimestamp = 0L
                    var utteranceStartTime = 0L
                    var consecutiveZeroReads = 0

                    withContext(Dispatchers.Main) {
                        val st = if (isServiceMuted) "paused" else "listening_wake"
                        serviceListener?.onWakeStateChanged(st)
                        updateNotification()
                    }

                    while (isActive && isRecordingLoopActive) {
                        // During PROCESSING or MUTED, flush incoming audio bytes
                        if (isServiceMuted || isProcessing || acousticState == AcousticState.PROCESSING) {
                            activeRecord.read(readBuffer, 0, CHUNK_SAMPLES)
                            preRoll.clear()
                            utteranceStream.reset()
                            isUtteranceActive = false
                            delay(20)
                            continue
                        }

                        // During SPEAKING, completely stop reading from mic!
                        // This prevents Xiaomi HyperOS earpiece switching and prevents false self-muting.
                        if (isTtsSpeaking || acousticState == AcousticState.SPEAKING) {
                            preRoll.clear()
                            utteranceStream.reset()
                            isUtteranceActive = false
                            delay(40)
                            continue
                        }

                        val readCount = activeRecord.read(readBuffer, 0, CHUNK_SAMPLES)
                        if (readCount <= 0) {
                            consecutiveZeroReads++
                            if (consecutiveZeroReads > 30) {
                                Log.w(TAG, "AudioRecord stalled in background, recycling...")
                                break
                            }
                            delay(20)
                            continue
                        }
                        consecutiveZeroReads = 0

                        val now = System.currentTimeMillis()

                        // Revert ACTIVE_COMMAND to STANDBY_WAKE_WORD after awake timeout, but NEVER interrupt an ongoing speech utterance!
                        if (currentVadMode == VadMode.ACTIVE_COMMAND && !isUtteranceActive && now > awakeUntilTimestamp) {
                            currentVadMode = VadMode.STANDBY_WAKE_WORD
                            withContext(Dispatchers.Main) {
                                val st = if (isServiceMuted) "paused" else "listening_wake"
                                serviceListener?.onWakeStateChanged(st)
                                updateNotification()
                            }
                        }

                        // 2. Dynamic SNR Voice Activity Detection (VAD):
                        // Continuously calculate the Root Mean Square (RMS) of the audio chunks
                        var sum = 0.0
                        for (i in 0 until readCount) {
                            val s = readBuffer[i].toDouble()
                            sum += s * s
                        }
                        val currentRms = Math.sqrt(sum / readCount)

                        // Compute normalized amplitude 0f..1f and broadcast live for glowing UI orb
                        val normAmp = ((currentRms - ambientNoiseFloor) / 2000.0).coerceIn(0.0, 1.0).toFloat()
                        if (normAmp > 0.05f) {
                            broadcastUiUpdate(amplitude = normAmp)
                            withContext(Dispatchers.Main) {
                                serviceListener?.onAmplitudeChanged(normAmp)
                            }
                        }

                        // Speech Trigger: Speech is ONLY detected when current_rms > (ambient_noise_floor * 1.8)
                        val isSpeechDetected = currentRms > (ambientNoiseFloor * 1.45)

                        if (!isUtteranceActive) {
                            if (isSpeechDetected) {
                                isUtteranceActive = true
                                utteranceAlreadyCommitted = false
                                acousticState = AcousticState.LISTENING
                                utteranceStartTime = now
                                lastSpeechTimestamp = now
                                awakeUntilTimestamp = now + 60000L
                                utteranceStream.reset()
                                utteranceStream.write(preRoll.toByteArray())
                                utteranceStream.write(shortsToBytes(readBuffer, readCount))
                                withContext(Dispatchers.Main) {
                                    serviceListener?.onSpeechStarted()
                                    val st = if (currentVadMode == VadMode.ACTIVE_COMMAND) "listening_cmd" else "listening_wake"
                                    serviceListener?.onWakeStateChanged(st)
                                    updateNotification("Listening...")
                                }
                            } else {
                                // Calculate Ambient Floor: When idle, continuously calculate RMS to establish ambient_noise_floor
                                if (currentRms < ambientNoiseFloor * 1.5) {
                                    ambientNoiseFloor = ambientNoiseFloor * 0.95 + currentRms * 0.05
                                } else {
                                    ambientNoiseFloor = ambientNoiseFloor * 0.99 + currentRms * 0.01
                                }
                                ambientNoiseFloor = ambientNoiseFloor.coerceIn(30.0, 2000.0)
                                preRoll.write(readBuffer, readCount)
                            }
                        } else {
                            // 3. Smart End-of-Speech Detection (The 3.5s Rule):
                            // Once speech has triggered, continuously buffer the audio.
                            utteranceStream.write(shortsToBytes(readBuffer, readCount))

                            if (isSpeechDetected) {
                                // User actively speaking: reset silence timer
                                lastSpeechTimestamp = now
                            }

                            // Layer 1: Semantic Endpointing (Adaptive Silence Cutoff instead of fixed 3.5s)
                            val sessionDuration = now - utteranceStartTime
                            val silenceDuration = now - lastSpeechTimestamp
                            val adaptiveCutoffMs = SemanticEndpointer.getAdaptiveSilenceTimeoutMs(accumulatedTranscript)
                            val shouldStop = (silenceDuration >= adaptiveCutoffMs) || (sessionDuration >= SemanticEndpointer.MAX_COMMAND_DURATION_MS)

                            if (shouldStop) {
                                if (utteranceAlreadyCommitted) {
                                    utteranceStream.reset()
                                    preRoll.clear()
                                    isUtteranceActive = false
                                    continue
                                }
                                utteranceAlreadyCommitted = true

                                // Layer 3: Instant Acoustic Chime (<20ms soft sci-fi dual-tone sine chirp)
                                MediaEngine.playSubtleCaptureChime()

                                isUtteranceActive = false
                                isProcessing = true
                                acousticState = AcousticState.PROCESSING

                                val pcmData = utteranceStream.toByteArray()
                                utteranceStream.reset()
                                preRoll.clear()

                                withContext(Dispatchers.Main) {
                                    serviceListener?.onSpeechEnded()
                                    serviceListener?.onWakeStateChanged("processing")
                                    broadcastUiUpdate(wakeStatus = "processing")
                                    updateNotification("Processing speech...")
                                }

                                if (pcmData.size >= 9600) {
                                    val wavBytes = pcmToWav(pcmData, SAMPLE_RATE)
                                    dispatchVadUtterance(wavBytes)
                                } else {
                                    isProcessing = false
                                    acousticState = AcousticState.IDLE
                                    withContext(Dispatchers.Main) {
                                        val st = if (currentVadMode == VadMode.ACTIVE_COMMAND) "listening_cmd" else "listening_wake"
                                        serviceListener?.onWakeStateChanged(st)
                                        updateNotification()
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "AudioRecord loop exception: ${e.message}", e)
                } finally {
                    releaseAudioProcessors()
                    try {
                        record?.stop()
                        record?.release()
                    } catch (_: Exception) {}
                    audioRecord = null
                    isRecordingLoopActive = false
                }
                delay(500)
            }
        }
    }

    fun isListeningOrRecording(): Boolean {
        return proVoiceEngine?.isRecordingUtterance == true ||
               acousticState == AcousticState.LISTENING ||
               isUtteranceActive
    }

    fun toggleTapToTalk() {
        if (isListeningOrRecording()) {
            Log.i(TAG, "Toggling Tap-to-Talk: stopping current recording and committing")
            proVoiceEngine?.stopTapToTalkAndCommit()
            isUtteranceActive = false
            acousticState = AcousticState.PROCESSING
            serviceListener?.onSpeechEnded()
            broadcastUiUpdate(wakeStatus = "processing")
        } else {
            triggerForceListen()
        }
    }

    fun triggerForceListen() {
        if (isServiceMuted) return
        if (isTtsSpeaking || acousticState == AcousticState.SPEAKING) {
            triggerHardStop(speakAck = false)
            return
        }
        duckExternalAndLocalAudio(true)
        playActivationChime()
        isCommandInFlight.set(false)
        isProcessing = false
        proVoiceEngine?.triggerInstantTapToTalk()
        currentVadMode = VadMode.ACTIVE_COMMAND
        awakeUntilTimestamp = System.currentTimeMillis() + 20000L
        isUtteranceActive = true
        utteranceAlreadyCommitted = false
        acousticState = AcousticState.LISTENING
        scope.launch(Dispatchers.Main) {
            serviceListener?.onWakeStateChanged("listening_cmd")
            serviceListener?.onSpeechStarted()
            broadcastUiUpdate(wakeStatus = "listening_cmd")
            updateNotification("Listening for command...")
        }
    }

    fun isSpeakingActive(): Boolean {
        return isTtsSpeaking ||
            acousticState == AcousticState.SPEAKING ||
            proVoiceEngine?.currentState == ProVoiceEngine.EngineState.SPEAKING
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun triggerBargeInHapticTick() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(35L)
                }
            }
        }
    }

    /**
     * Instant Hard Stop — Flush Entire TTS Queue, Prefetches & Cancel In-Flight Streams
     */
    private fun abortAudioAndQueueState(): Long {
        val newGen = speechGenerationId.incrementAndGet()
        Log.i(TAG, "HARD STOP / BARGE-IN triggered! New speechGenerationId=$newGen")

        // Immediately stop MediaPlayer and local Android TextToSpeech first (< 5ms)
        synchronized(mediaPlayerLock) {
            try {
                activeMediaPlayer?.apply {
                    runCatching { if (isPlaying) stop() }
                    runCatching { reset() }
                    runCatching { release() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "activeMediaPlayer reset error: ${e.message}")
            }
            activeMediaPlayer = null
        }
        isLocalFallbackTtsSpeaking = false
        try { EdgeTtsDirectClient.stop() } catch (_: Exception) {}
        try { localFallbackTts?.stop() } catch (_: Exception) {}
        try { activePlaybackCompletion?.complete(false) } catch (_: Exception) {}
        activePlaybackCompletion = null
        try { activeFallbackTtsCompletion?.complete(false) } catch (_: Exception) {}
        activeFallbackTtsCompletion = null

        // Cancel active /api/chat/stream call, turn job, and drain TTS prefetch queue
        val oldTurnJob = activeTurnJob
        activeTurnJob = null
        try { oldTurnJob?.cancel() } catch (_: Exception) {}
        val oldStreamCall = activeStreamCall
        activeStreamCall = null
        try { oldStreamCall?.cancel() } catch (_: Exception) {}
        DirectLlmClient.cancelActiveCall() // v2.9.0 instant barge-in cancellation for BYOK LLM
        InvisibleHandAgent.requestCancel() // v3.0.0 instant cancel for Invisible Hand loop
        try { fillerJob?.cancel(); fillerJob = null } catch (_: Exception) {}

        try {
            for (call in activeTtsPrefetchCalls) {
                try { call.cancel() } catch (_: Exception) {}
            }
            activeTtsPrefetchCalls.clear()
        } catch (_: Exception) {}

        speechPipeline?.cancelAll()
        StreamGuard.shared.clearAll() // Ensure next command after barge-in is never falsely suppressed
        pendingSpeechCount.set(0)
        currentlySpokenText = ""
        proVoiceEngine?.setSpeakingContext("")
        stopTtsWatchdog()

        isTtsSpeaking = false
        isProcessing = false
        isProcessingUserTurn.set(false)
        isCommandInFlight.set(false)
        isUtteranceActive = false
        return newGen
    }

    fun triggerHardStop(speakAck: Boolean = false, isFa: Boolean = false) {
        abortAudioAndQueueState()

        acousticState = AcousticState.IDLE
        proVoiceEngine?.triggerStandby()
        JarvisLocalAudioPlayer.setDucked(false)
        duckExternalAndLocalAudio(false)
        runOnMainThread {
            serviceListener?.onTtsFinished()
            broadcastUiUpdate(wakeStatus = "active")
            JarvisOverlayManager.instance?.updateState("standby", "Standby")
            updateNotification("J.A.R.V.I.S. Standby — Say 'Jarvis' anytime")
        }

        if (speakAck) {
            proVoiceEngine?.suppressNextActiveConversation()
            val ack = if (isFa) "به حالت استندبای رفتم قربان." else "Standing by, sir."
            enqueueSpeech(ack)
        }
    }

    /**
     * Atomic Hard-Stop & Instant Handoff Sequence (voice wake OR manual orb/HUD tap during SPEAKING):
     * 1. Bumps speechGenerationId atomically
     * 2. Stops & resets/releases MediaPlayer AND stops local Android TextToSpeech
     * 3. Cancels active /api/chat/stream HTTP call & drains TTS prefetch queue
     * 4. Fires crisp 35ms haptic confirmation tick
     * 5. Discards trailing 120ms speaker echo tail in ring buffer
     * 6. Enters ACTIVE_CONVERSATION (LISTENING) immediately, or dispatches inline command!
     */
    fun executeAtomicBargeIn(
        commandText: String = "",
        wavBytes: ByteArray = ByteArray(0),
        isFa: Boolean = false,
        turnId: String = UUID.randomUUID().toString(),
        createdAtMs: Long = System.currentTimeMillis()
    ): Long {
        val strippedCmd = commandText.trim()
        val hasInlineCmd = strippedCmd.isNotBlank()
        val newGen = abortAudioAndQueueState()
        val hasHeadphones = PocketAudioHelper.isHeadphonesConnected(this)
        val threshold = BargeInController.thresholdForOutput(hasHeadphones)
        Log.i(TAG, "Atomic barge-in (headphones=$hasHeadphones, lockedOrOff=${PocketAudioHelper.isLockedOrScreenOff(this)}, rmsThreshold=${threshold.rmsThreshold})")
        triggerBargeInHapticTick()
        proVoiceEngine?.prepareForBargeInHandoff(hasInlineCommand = hasInlineCmd)

        if (!hasInlineCmd) {
            duckExternalAndLocalAudio(true)
            acousticState = AcousticState.LISTENING
            currentVadMode = VadMode.ACTIVE_COMMAND
            awakeUntilTimestamp = System.currentTimeMillis() + ProVoiceEngine.ACTIVE_CONV_WINDOW_MS
            runOnMainThread {
                serviceListener?.onTtsFinished()
                serviceListener?.onWakeStateChanged("listening_cmd")
                serviceListener?.onSpeechStarted()
                broadcastUiUpdate(wakeStatus = "listening_cmd")
                JarvisOverlayManager.instance?.showOverlay()
                JarvisOverlayManager.instance?.updateState("listening", if (isFa) "گوش می‌دهم..." else "Listening...")
                updateNotification(if (isFa) "بفرمایید قربان — گوش می‌دهم..." else "Interrupted — Listening for your command...")
            }
        } else {
            duckExternalAndLocalAudio(true)
            acousticState = AcousticState.PROCESSING
            runOnMainThread {
                serviceListener?.onTtsFinished()
            }
            dispatchVadUtteranceDirect(strippedCmd, wavBytes, isFa, turnId, createdAtMs)
        }
        return newGen
    }

    fun handleLiveWakeBargeIn(
        commandText: String,
        wavBytes: ByteArray,
        isFa: Boolean,
        turnId: String = UUID.randomUUID().toString(),
        createdAtMs: Long = System.currentTimeMillis()
    ) {
        executeAtomicBargeIn(commandText, wavBytes, isFa, turnId, createdAtMs)
    }

    /**
     * Layer 4: Immediate Graceful Barge-In Abort
     */
    fun triggerBargeInAbort() {
        executeAtomicBargeIn()
    }

    fun triggerStealthListen() {
        if (isServiceMuted) return
        if (isTtsSpeaking || acousticState == AcousticState.SPEAKING) {
            triggerHardStop(speakAck = false)
        }
        isCommandInFlight.set(false)
        isProcessing = false
        proVoiceEngine?.triggerInstantTapToTalk()
        currentVadMode = VadMode.ACTIVE_COMMAND
        awakeUntilTimestamp = System.currentTimeMillis() + ProVoiceEngine.ACTIVE_CONV_WINDOW_MS
        isUtteranceActive = true
        utteranceAlreadyCommitted = false
        acousticState = AcousticState.LISTENING
        scope.launch(Dispatchers.Main) {
            serviceListener?.onWakeStateChanged("listening_cmd")
            serviceListener?.onSpeechStarted()
            broadcastUiUpdate(wakeStatus = "listening_cmd")
            JarvisOverlayManager.instance?.updateState("listening", "Stealth Listening...")
            updateNotification("Stealth Listening...")
        }
    }

    fun keepActiveConversationAlive(durationMs: Long = 45000L) {
        proVoiceEngine?.extendActiveConversation(durationMs)
        awakeUntilTimestamp = System.currentTimeMillis() + durationMs
        currentVadMode = VadMode.ACTIVE_COMMAND
    }

    private fun pcmToWav(pcmData: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * 1 * 16 / 8 // 32000
        val blockAlign: Short = 2
        val bitsPerSample: Short = 16
        val channels: Short = 1

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels)
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(bitsPerSample)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmData.size)

        val out = ByteArray(44 + pcmData.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcmData, 0, out, 44, pcmData.size)
        return out
    }

    private fun shortsToBytes(shorts: ShortArray, count: Int): ByteArray {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = shorts[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    // -----------------------------------------------------------------------
    // Utterance Dispatch to Backend & 100% Native Action Execution
    // -----------------------------------------------------------------------

    fun broadcastUiUpdate(
        userText: String? = null,
        assistantReply: String? = null,
        turnId: String? = null,
        isAppend: Boolean = false,
        wakeStatus: String? = null,
        amplitude: Float? = null,
        commandTrace: String? = null
    ) {
        try {
            val intent = Intent("com.openjarvis.ACTION_UI_UPDATE").apply {
                userText?.let { putExtra("user_text", it) }
                assistantReply?.let { putExtra("assistant_reply", it) }
                turnId?.let { putExtra("turn_id", it) }
                putExtra("is_append", isAppend)
                wakeStatus?.let { putExtra("wake_status", it) }
                amplitude?.let { putExtra("amplitude", it) }
                commandTrace?.let { putExtra("command_trace", it) }
                setPackage(packageName)
            }
            sendBroadcast(intent)
        } catch (_: Throwable) {}

        // Part A: Update Floating Sci-Fi HUD Overlay (state first so standby updates never re-open via text)
        try {
            wakeStatus?.let { JarvisOverlayManager.instance?.updateState(it) }
            userText?.let { JarvisOverlayManager.instance?.updateText(it) }
            assistantReply?.let { JarvisOverlayManager.instance?.updateText(it) }
            amplitude?.let { JarvisOverlayManager.instance?.updateMicLevel(it) }
        } catch (_: Throwable) {}
    }

    private fun dispatchVadUtterance(wavBytes: ByteArray) {
        if (!isCommandInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "Command dispatch already in flight, ignoring concurrent audio dispatch")
            return
        }
        val turnId = UUID.randomUUID().toString()
        scope.launch {
            try {
                withTimeout(22_000L) {
                    serviceListener?.onWakeStateChanged("processing")
                    broadcastUiUpdate(wakeStatus = "processing", turnId = turnId)
                    updateNotification("Processing speech...")

                    val (batPct, isCharging) = getBatteryTelemetry()
                    ProactiveMonitor.checkBatteryAlert(applicationContext, batPct, isCharging)

                    var result = withContext(Dispatchers.IO) {
                        sendVadUtterance(wavBytes, batPct, isCharging)
                    }

                    if (result == null) {
                        Log.i(TAG, "sendVadUtterance returned null, trying /api/stt fallback...")
                        val sttText = withContext(Dispatchers.IO) { sendSttAudio(wavBytes) }
                        if (!sttText.isNullOrBlank()) {
                            result = JSONObject().apply {
                                put("status", "executed")
                                put("transcription", sttText)
                                put("response", "")
                            }
                        }
                    }

                    if (result != null) {
                        val status = result.optString("status", "")
                        val action = result.optString("action", "")
                        var transcript = result.optString("transcription", "")
                        val response = result.optString("response", "")
                        val clientActions = result.optJSONArray("client_actions")

                        // Multi-Clause Utterance Accumulator: stitch partial chunks
                        if (accumulatedTranscript.isNotBlank() && transcript.isNotBlank()) {
                            transcript = UtteranceStitcher.stitchUtterances(accumulatedTranscript, transcript)
                        }

                        val cleanTr = transcript.trim().lowercase(Locale.ROOT)
                        val now = System.currentTimeMillis()
                        if (cleanTr.isNotEmpty() && cleanTr == lastCommittedText && (now - lastCommitTimeMs) < 2500L) {
                            Log.i(TAG, "Duplicate transcript '$transcript' within 2500ms suppressed")
                            isProcessing = false
                            acousticState = AcousticState.IDLE
                            return@withTimeout
                        }
                        if (cleanTr.isNotEmpty()) {
                            lastCommittedText = cleanTr
                            lastCommitTimeMs = now
                        }

                        if (transcript.isNotBlank()) {
                            lastSpokenIsPersian = transcript.any { it in '\u0600'..'\u06FF' }
                            serviceListener?.onFinalSpeech(transcript, turnId)
                            broadcastUiUpdate(userText = transcript, turnId = turnId)
                        }

                        // If server ignored the speech (ambient room noise in standby without wake word), discard silently!
                        if (status == "ignored" || status == "no_speech") {
                            isProcessing = false
                            acousticState = AcousticState.IDLE
                            val st = "active"
                            serviceListener?.onWakeStateChanged(st)
                            broadcastUiUpdate(wakeStatus = st)
                            updateNotification("J.A.R.V.I.S. Standby — Say 'Jarvis' anytime")
                            return@withTimeout
                        }

                        // Incomplete-Clause Guard: if trailing conjunction/preposition, buffer and keep listening
                        if (status != "sleep" && transcript.isNotBlank() && UtteranceStitcher.hasIncompleteClause(transcript)) {
                            Log.i(TAG, "Incomplete clause guard tripped for '$transcript'. Buffering and extending pause wait.")
                            accumulatedTranscript = transcript
                            currentVadMode = VadMode.ACTIVE_COMMAND
                            awakeUntilTimestamp = System.currentTimeMillis() + 15000L
                            isProcessing = false
                            acousticState = AcousticState.IDLE
                            val st = "listening_cmd"
                            serviceListener?.onWakeStateChanged(st)
                            broadcastUiUpdate(wakeStatus = st)
                            updateNotification("Listening for completion...")
                            return@withTimeout
                        }

                        accumulatedTranscript = ""

                        val cleanT = transcript.trim().lowercase(Locale.ROOT)

                        // Part C: Ghost Protocol (<300ms fast path, completely silent!)
                        if (cleanT.contains("ghost protocol") || cleanT.contains("پروتکل مخفی") || cleanT.contains("پروتکل شبح")) {
                            ProtocolEngine.executeGhostProtocol(applicationContext)
                            isProcessing = false
                            acousticState = AcousticState.IDLE
                            val st = "active"
                            serviceListener?.onWakeStateChanged(st)
                            broadcastUiUpdate(wakeStatus = st)
                            return@withTimeout
                        }

                        val sleepTriggers = listOf(
                            "stop listening", "bye jarvis", "goodbye jarvis", "go to sleep",
                            "jarvis sleep", "sleep mode", "standby", "that's all jarvis", "mute yourself",
                            "دیگه گوش نده", "گوش نده", "خداحافظ جارویس", "فعلا جارویس", "جارویس بخواب",
                            "بخواب", "استندبای", "خداحافظ"
                        )
                        val isSleep = status == "sleep" || action == "sleep" || sleepTriggers.any { cleanT.contains(it) }

                        // Sleep / Standby Mode Transition (Pillar 4)
                        if (isSleep) {
                            currentVadMode = VadMode.SLEEP_WAKEWORD_ONLY
                            awakeUntilTimestamp = 0L
                            updateNotification("J.A.R.V.I.S. Sleeping — Say 'Jarvis' to wake")
                            serviceListener?.onWakeStateChanged("paused")
                            val isFa = cleanT.any { it in '\u0600'..'\u06FF' }
                            val sleepMsg = if (response.isNotBlank()) response
                                          else if (isFa) "به حالت استندبای می‌روم قربان. هر زمان نیاز داشتید جارویس را صدا بزنید."
                                          else "Going into standby mode, sir. Say Jarvis whenever you need me."
                            serviceListener?.onAssistantResponse(sleepMsg, turnId, false)
                            broadcastUiUpdate(assistantReply = sleepMsg, turnId = turnId, isAppend = false, wakeStatus = "paused")
                            speakBritish(sleepMsg)
                            return@withTimeout
                        }

                        // Strict Single-Location Wake Alone Handler (Zero double speech / zero stream leakage)
                        val wakeOnlyPhrases = setOf(
                            "jarvis", "hey jarvis", "hi jarvis", "ok jarvis", "okay jarvis",
                            "dear jarvis", "hello jarvis", "چاویس", "جارویس", "هی جارویس", "سلام جارویس", "جا رویس", "جارویز"
                        )
                        val isWakeAlone = status == "awake" || action == "wake_alone" || wakeOnlyPhrases.contains(cleanT)
                        if (isWakeAlone) {
                            playActivationChime()
                            currentVadMode = VadMode.ACTIVE_COMMAND
                            awakeUntilTimestamp = System.currentTimeMillis() + 15000L
                            val isFa = cleanT.any { it in '\u0600'..'\u06FF' }
                            val wakeMsg = if (response.isNotBlank()) response
                                          else if (isFa) "در خدمت شما هستم قربان. گوش می‌دهم."
                                          else "At your service, sir. I'm listening."
                            serviceListener?.onAssistantResponse(wakeMsg, turnId, false)
                            broadcastUiUpdate(assistantReply = wakeMsg, turnId = turnId, isAppend = false, wakeStatus = "listening_cmd")
                            speakBritish(wakeMsg)
                            return@withTimeout
                        }

                        if (status == "executed") {
                            currentVadMode = VadMode.STANDBY_WAKE_WORD
                            awakeUntilTimestamp = 0L
                        }

                        // Native Kotlin Fast-Path for Flashlight / Torch
                        val torchTerms = listOf("flashlight", "torch", "چراغ قوه", "فلش")
                        if (torchTerms.any { cleanT.contains(it) }) {
                            val offTerms = listOf("off", "خاموش", "ببند", "قطع", "disable", "stop")
                            val shouldTurnOn = !offTerms.any { cleanT.contains(it) }
                            setTorchState(shouldTurnOn)
                        }

                        // Native Kotlin Fast-Path for Camera (Always launch native camera app fully!)
                        val camTerms = listOf("open camera", "launch camera", "take photo", "take a picture", "take picture", "دوربین رو باز کن", "دوربین باز کن", "عکس بگیر", "یه عکس بگیر")
                        if (camTerms.any { cleanT.contains(it) }) {
                            DeviceController.openCamera(applicationContext)
                        }

                        // 100% Native execution of client actions via ActionDispatcher
                        val hasClientActions = clientActions != null && clientActions.length() > 0
                        if (hasClientActions) {
                            var deferredMediaAction: JSONObject? = null
                            for (i in 0 until clientActions.length()) {
                                val act = clientActions.optJSONObject(i) ?: continue
                                val type = act.optString("type", "")
                                if (type in listOf("media_play", "play_song", "play_music")) {
                                    deferredMediaAction = act
                                } else {
                                    ActionDispatcher.dispatchAction(applicationContext, act) { feedback ->
                                        speakBritish(feedback)
                                    }
                                }
                            }

                            // Audio Ducking / Mute Guard: Wait for Jarvis voice confirmation to finish speaking
                            if (deferredMediaAction != null) {
                                if (response.isNotBlank()) {
                                    serviceListener?.onAssistantResponse(response, turnId, false)
                                    broadcastUiUpdate(assistantReply = response, turnId = turnId, isAppend = false)
                                    speakBritish(response) {
                                        ActionDispatcher.dispatchAction(applicationContext, deferredMediaAction)
                                    }
                                } else {
                                    ActionDispatcher.dispatchAction(applicationContext, deferredMediaAction)
                                }
                                return@withTimeout
                            }
                        }

                        if (response.isNotBlank()) {
                            serviceListener?.onAssistantResponse(response, turnId, false)
                            broadcastUiUpdate(assistantReply = response, turnId = turnId, isAppend = false)
                            speakBritish(response)
                        } else if (transcript.isNotBlank() && status == "executed" && !hasClientActions) {
                            streamChatAndPlay(transcript, turnId)
                        } else {
                            isProcessing = false
                            acousticState = AcousticState.IDLE
                            val st = if (currentVadMode == VadMode.ACTIVE_COMMAND) "listening_cmd" else "active"
                            serviceListener?.onWakeStateChanged(st)
                            broadcastUiUpdate(wakeStatus = st)
                            updateNotification()
                        }
                    } else {
                        isProcessing = false
                        acousticState = AcousticState.IDLE
                        val st = if (currentVadMode == VadMode.ACTIVE_COMMAND) "listening_cmd" else "active"
                        serviceListener?.onWakeStateChanged(st)
                        broadcastUiUpdate(wakeStatus = st)
                        updateNotification()
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "dispatchVadUtterance timed out after 22s watchdog")
                withContext(Dispatchers.Main) {
                    val timeoutMsg = if (lastSpokenIsPersian) "زمان پردازش به پایان رسید قربان." else "Processing timed out, sir."
                    speakBritish(timeoutMsg)
                }
            } catch (e: Exception) {
                Log.e(TAG, "dispatchVadUtterance error: ${e.message}", e)
            } finally {
                isCommandInFlight.set(false)
                isProcessing = false
                if (!isTtsSpeaking && activePendingSpeechCount() <= 0) {
                    acousticState = AcousticState.IDLE
                    val st = if (isServiceMuted) "paused" else if (currentVadMode == VadMode.ACTIVE_COMMAND) "listening_cmd" else "listening_wake"
                    serviceListener?.onWakeStateChanged(st)
                    broadcastUiUpdate(wakeStatus = st)
                    updateNotification()
                }
            }
        }
    }

    private fun sendSttAudio(wavData: ByteArray): String? {
        return try {
            val server = getServerUrl()
            val url = URL("${server.removeSuffix("/")}/api/stt")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 12000
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "audio/wav")
            conn.setRequestProperty("Accept", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(wavData) }
            if (conn.responseCode in 200..299) {
                val respStr = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(respStr)
                val tr = json.optString("transcript", "").trim()
                if (tr.isNotBlank()) tr else json.optString("text", "").trim()
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendSttAudio error: ${e.message}")
            null
        }
    }

    private fun sendVadUtterance(wavData: ByteArray, batteryPct: Int, isCharging: Boolean): JSONObject? {
        return try {
            val server = getServerUrl()
            val url = URL("$server/api/voice/vad_utterance?battery=$batteryPct&charging=$isCharging&direct=true")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "audio/wav")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("X-Direct-Command", "true")
            conn.setRequestProperty("X-Device-Battery", batteryPct.toString())
            conn.setRequestProperty("X-Device-Charging", isCharging.toString())
            val prefs = getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
            val apiKey = ServerConfig.getApiKey(applicationContext)
            if (apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
            }
            conn.connectTimeout = 5000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.outputStream.use { it.write(wavData) }
            val code = conn.responseCode
            if (code in 200..299) {
                val respStr = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(respStr)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendVadUtterance error: ${e.message}")
            null
        }
    }

    private fun findContactNumber(contactName: String): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cleanQuery = contactName.trim().lowercase(Locale.ROOT)
        var matchedNumber: String? = null
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                var exactMatch: String? = null
                var partialMatch: String? = null
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.lowercase(Locale.ROOT) ?: continue
                    val number = cursor.getString(numIdx) ?: continue
                    if (name == cleanQuery) {
                        exactMatch = number
                        break
                    } else if (name.contains(cleanQuery) || cleanQuery.contains(name)) {
                        if (partialMatch == null) {
                            partialMatch = number
                        }
                    }
                }
                matchedNumber = exactMatch ?: partialMatch
            }
        } catch (e: Exception) {
            Log.w(TAG, "Contacts query exception: ${e.message}")
        }
        return matchedNumber
    }

    private var lastSpokenIsPersian: Boolean = false

    private fun executeNativeClientAction(act: JSONObject) {
        ActionDispatcher.dispatchAction(applicationContext, act) { feedback ->
            speakBritish(feedback)
        }
    }

    /**
     * Step 10: Zero Fake Confirmations — Verified Execution Handshake.
     * Resolves the app with dynamic indexer & transliteration, launches with guaranteed background flags,
     * waits 850ms, inspects the active window via Accessibility, and speaks honest verified status.
     */
    fun launchAndVerify(packageName: String, appQuery: String, verifyAndSpeak: Boolean = true) {
        scope.launch(Dispatchers.Main) {
            val isFa = lastSpokenIsPersian || (appQuery + packageName).any { it in '\u0600'..'\u06FF' }
            val resolution = AppLauncher.resolveAppWithScore(applicationContext, appQuery, packageName)
            val resolved = resolution.first
            val closestScore = resolution.second
            val closest = resolution.third

            if (resolved == null) {
                if (verifyAndSpeak) {
                    val notFoundMsg = if (isFa) {
                        if (closest != null && closestScore > 0.55) {
                            "برنامه‌ای به نام $appQuery بین برنامه‌های نصب‌شده گوشیت پیدا نکردم؛ منظورت ${closest.label} بود؟"
                        } else {
                            "برنامه‌ای به نام $appQuery بین برنامه‌های نصب‌شده گوشیت پیدا نکردم."
                        }
                    } else {
                        if (closest != null && closestScore > 0.55) {
                            "I couldn't find '$appQuery' among your installed apps, sir. Did you mean ${closest.label}?"
                        } else {
                            "I couldn't find '$appQuery' among your installed apps, sir."
                        }
                    }
                    serviceListener?.onAssistantResponse(notFoundMsg)
                    broadcastUiUpdate(assistantReply = notFoundMsg)
                    speakBritish(notFoundMsg)
                }
                return@launch
            }

            // Attempt guaranteed background launch
            val launched = AppLauncher.launchPackageGuaranteed(applicationContext, resolved)

            // Wait 850ms for the Android activity transition
            delay(850L)

            val isAccessibilityActive = JarvisAccessibilityService.isServiceRunning()
            val activePkg = JarvisAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()

            val verifiedOpen = if (isAccessibilityActive && activePkg != null) {
                activePkg.equals(resolved.packageName, ignoreCase = true)
            } else {
                launched
            }

            if (verifyAndSpeak) {
                val confirmationMsg = if (verifiedOpen) {
                    if (isFa) "برنامه ${resolved.label} باز شد." else "${resolved.label} is now open, sir."
                } else {
                    if (isFa) {
                        "برنامه ${resolved.label} نصب هست، ولی سیستم‌عامل جلوی باز شدنش در پس‌زمینه رو گرفت؛ لطفاً مجوز باز کردن پنجره در پس‌زمینه رو توی تنظیمات شیائومی برای جارویس فعال کن."
                    } else {
                        "${resolved.label} is installed, but the OS blocked opening it from the background. Please grant background pop-up permission for Jarvis in Xiaomi settings."
                    }
                }
                serviceListener?.onAssistantResponse(confirmationMsg)
                broadcastUiUpdate(assistantReply = confirmationMsg)
                speakBritish(confirmationMsg)
            }
        }
    }

    /**
     * Part A: Summarize unread cached notifications via backend briefing API
     */
    fun handleSummarizeNotificationsAction() {
        scope.launch {
            try {
                val unread = JarvisNotificationListener.getUnreadNotificationsJson()
                if (unread.length() == 0) {
                    val emptyMsg = if (Locale.getDefault().language == "fa") "هیچ اعلان جدیدی وجود ندارد قربان."
                                   else "You have no unread notifications, sir."
                    serviceListener?.onAssistantResponse(emptyMsg)
                    broadcastUiUpdate(assistantReply = emptyMsg)
                    speakBritish(emptyMsg)
                    return@launch
                }
                updateNotification("Summarizing notifications...")
                serviceListener?.onWakeStateChanged("processing")
                broadcastUiUpdate(wakeStatus = "processing")

                val summary = withContext(Dispatchers.IO) {
                    try {
                        val url = URL("${getServerUrl().removeSuffix("/")}/api/notifications/summarize")
                        val conn = url.openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        conn.connectTimeout = 5000
                        conn.readTimeout = 12000
                        conn.doOutput = true

                        val req = JSONObject().apply {
                            put("notifications", unread)
                        }
                        OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(req.toString()) }

                        if (conn.responseCode in 200..299) {
                            val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                            JSONObject(resp).optString("summary", "")
                        } else null
                    } catch (e: Exception) {
                        Log.w(TAG, "Notification summary request failed: ${e.message}")
                        null
                    }
                }

                val finalResp = if (!summary.isNullOrBlank()) {
                    summary
                } else {
                    val count = unread.length()
                    if (Locale.getDefault().language == "fa") "شما $count اعلان جدید دارید قربان."
                    else "You have $count unread notifications, sir."
                }
                serviceListener?.onAssistantResponse(finalResp)
                broadcastUiUpdate(assistantReply = finalResp)
                speakBritish(finalResp)
            } catch (e: Exception) {
                Log.e(TAG, "handleSummarizeNotificationsAction error: ${e.message}", e)
            }
        }
    }

    /**
     * Part B: Handle Live Vision Action (Silent Camera Frame or Zero-Popup Screen)
     */
    fun handleVisionAction(mode: String, prompt: String) {
        val allowVisionVps = ServerConfig.shouldHitVpsEndpoint(
            standaloneMode = ServerConfig.isStandaloneMode(applicationContext),
            legacyVpsEnabled = ServerConfig.isLegacyVpsEnabled(applicationContext),
            customEdgeTtsVpsEnabled = false,
            endpointPath = "/api/vision",
            serverUrl = getServerUrl()
        )
        if (!allowVisionVps && mode != "camera") {
            Log.i(TAG, "ROUTE: invisibleHand (blocked legacy /api/vision in Standalone Mode): $prompt")
            runInvisibleHandGoal(prompt)
            return
        }
        Log.i(TAG, "ROUTE: legacyVps (/api/vision mode=$mode)")
        scope.launch {
            try {
                acousticState = AcousticState.PROCESSING
                isProcessing = true
                serviceListener?.onWakeStateChanged("vision")
                broadcastUiUpdate(
                    userText = prompt,
                    wakeStatus = "vision"
                )
                JarvisOverlayManager.instance?.updateState("vision")
                JarvisOverlayManager.instance?.updateText(
                    if (mode == "camera") "Analyzing camera..." else "Capturing screen..."
                )
                updateNotification("J.A.R.V.I.S. Vision Active...")

                val base64Image: String? = if (mode == "camera") {
                    withContext(Dispatchers.IO) {
                        VisionEngine.captureCameraFrameBase64(applicationContext, useFrontCamera = false)
                    }
                } else {
                    val deferredScreen = CompletableDeferred<String?>()
                    JarvisAccessibilityService.instance?.captureScreenBase64 { b64 ->
                        deferredScreen.complete(b64)
                    } ?: deferredScreen.complete(null)
                    deferredScreen.await()
                }

                if (base64Image.isNullOrBlank()) {
                    Log.w(TAG, "Vision capture returned empty image for mode: $mode")
                    val isFa = isPersianOrArabic(prompt)
                    val errMsg = if (isFa) "متاسفانه امکان دریافت تصویر وجود نداشت قربان." else "Visual capture could not be acquired, sir."
                    speakBritish(errMsg)
                    return@launch
                }

                val serverUrl = getServerUrl()
                val answer = withContext(Dispatchers.IO) {
                    VisionEngine.analyzeVision(applicationContext, serverUrl, base64Image, prompt, mode)
                }

                val finalAnswer = if (!answer.isNullOrBlank()) {
                    answer
                } else {
                    Log.w(TAG, "VisionEngine.analyzeVision returned blank/null (mode=$mode, server=$serverUrl)")
                    val isFa = isPersianOrArabic(prompt)
                    if (isFa) "خطا در سرویس بینایی: پاسخی از $serverUrl دریافت نشد." else "Vision error: empty response from $serverUrl (check API key/model or use standalone UI-tree mode)."
                }

                serviceListener?.onAssistantResponse(finalAnswer)
                broadcastUiUpdate(
                    assistantReply = finalAnswer,
                    wakeStatus = "speaking"
                )
                JarvisOverlayManager.instance?.updateText(finalAnswer)
                speakBritish(finalAnswer)

            } catch (e: Exception) {
                Log.e(TAG, "handleVisionAction error: ${e.message}", e)
                speakBritish("Vision processing encountered an error, sir.")
            }
        }
    }

    private suspend fun sendScreenSummaryRequest(screenText: String) {
        withContext(Dispatchers.IO) {
            try {
                val server = getServerUrl()
                val url = URL("$server/api/chat")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.doOutput = true

                val body = JSONObject().apply {
                    put("message", "Screen Content Analysis:\n$screenText\nPlease summarize what is currently on the screen or answer based on it.")
                    put("tts", true)
                }
                applyChatCredentials(body, conn)
                java.io.OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }

                val code = conn.responseCode
                if (code in 200..299) {
                    val respStr = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(respStr)
                    val reply = json.optString("response", "")
                    if (reply.isNotBlank()) {
                        withContext(Dispatchers.Main) {
                            serviceListener?.onAssistantResponse(reply)
                            broadcastUiUpdate(assistantReply = reply)
                            speakBritish(reply)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "sendScreenSummaryRequest failed: ${e.message}")
            }
            Unit
        }
    }

    fun handleReadScreenAction(screenText: String) {
        scope.launch {
            sendScreenSummaryRequest(screenText)
        }
    }

    fun enterStandbyMode() {
        currentVadMode = VadMode.SLEEP_WAKEWORD_ONLY
        awakeUntilTimestamp = 0L
        updateNotification("paused")
        broadcastUiUpdate(wakeStatus = "paused")
    }

    // -----------------------------------------------------------------------
    // Layer 2: End-to-End Streaming Pipeline & Incremental Audio Playback
    // -----------------------------------------------------------------------

    fun streamChatAndPlay(prompt: String, turnId: String = UUID.randomUUID().toString()) {
        scope.launch(Dispatchers.IO) {
            streamChatAndPlaySuspend(prompt, turnId)
        }
    }

    private suspend fun streamChatAndPlaySuspend(prompt: String, turnId: String = UUID.randomUUID().toString()) {
        if (prompt.isBlank()) {
            withContext(Dispatchers.Main) {
                isProcessing = false
                acousticState = AcousticState.IDLE
            }
            return
        }

        val cleanP = prompt.trim().lowercase(Locale.ROOT)
        // Part C: Ghost Protocol (<300ms fast path, completely silent!)
        if (cleanP.contains("ghost protocol") || cleanP.contains("پروتکل مخفی") || cleanP.contains("پروتکل شبح")) {
            ProtocolEngine.executeGhostProtocol(applicationContext)
            withContext(Dispatchers.Main) {
                isProcessing = false
                acousticState = AcousticState.IDLE
                broadcastUiUpdate(wakeStatus = "active")
            }
            return
        }

        withContext(Dispatchers.Main) {
            isProcessing = true
            acousticState = AcousticState.PROCESSING
            serviceListener?.onWakeStateChanged("processing")
            broadcastUiUpdate(wakeStatus = "processing", turnId = turnId)
            updateNotification("J.A.R.V.I.S. Thinking...")
            JarvisOverlayManager.instance?.updateState("thinking", "Thinking...")

            // Verbal filler after 2.4s only if stream hasn't emitted first sentence yet
            fillerJob?.cancel()
            fillerJob = scope.launch(Dispatchers.Main) {
                delay(2400L)
                if (isProcessing && !isTtsSpeaking) {
                    val isFa = isPersianOrArabic(prompt)
                    val filler = if (isFa) {
                        listOf("یه لحظه...", "الان بررسی می‌کنم قربان...").random()
                    } else {
                        listOf("One moment, sir.", "Checking now, sir.").random()
                    }
                    Log.i(TAG, "Streaming latency > 2400ms. Speaking verbal filler: '$filler'")
                    enqueueSpeech(filler)
                }
            }
        }

        val streamGen = speechGenerationId.get()
        withContext<Unit>(Dispatchers.IO) {
            var call: Call? = null
            var spokenSentences = 0
            try {
                withTimeout<Unit>(25_000L) {
                    val server = getServerUrl()
                    val url = "$server/api/chat/stream"
                    val (batPct, isCharging) = getBatteryTelemetry()
                    ProactiveMonitor.checkBatteryAlert(applicationContext, batPct, isCharging)

                    val bodyJson = JSONObject().apply {
                        put("message", prompt)
                        put("tts", false)
                        put("mode", "voice")
                        put("is_voice", true)
                        put("device_battery", batPct)
                        put("device_charging", isCharging)
                    }

                    val reqBuilder = Request.Builder()
                        .url(url)
                        .addHeader("Accept", "application/x-ndjson, text/event-stream, application/json")
                    applyChatCredentials(bodyJson, reqBuilder)
                    val reqBody = bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    reqBuilder.post(reqBody)

                    val request = reqBuilder.build()
                    val streamCall = JarvisHttpClient.streamClient.newCall(request)
                    call = streamCall
                    activeStreamCall = streamCall

                    streamCall.execute().use { response ->
                        if (response.isSuccessful) {
                            val responseStream = response.body?.byteStream()
                            if (responseStream != null) {
                                responseStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                                    for (rawLine in lines) {
                                        val line = rawLine.trim()
                                        if (line.isBlank()) continue
                                        val jsonStr = if (line.startsWith("data:")) line.removePrefix("data:").trim() else line
                                        val chunkObj = try { JSONObject(jsonStr) } catch (_: Exception) { null } ?: continue

                                        val type = chunkObj.optString("type", "")
                                        if (type == "sentence") {
                                            val sentence = chunkObj.optString("text", "").trim()
                                            if (sentence.isNotBlank()) {
                                                spokenSentences++
                                                withContext(Dispatchers.Main) {
                                                    fillerJob?.cancel()
                                                    serviceListener?.onAssistantResponse(sentence, turnId, true)
                                                    broadcastUiUpdate(assistantReply = sentence, turnId = turnId, isAppend = true, wakeStatus = "speaking")
                                                    JarvisOverlayManager.instance?.updateText(sentence)
                                                    JarvisOverlayManager.instance?.updateState("speaking")
                                                }
                                                enqueueSpeech(sentence)
                                            }
                                        } else if (type == "actions") {
                                            val actions = chunkObj.optJSONArray("client_actions")
                                            if (actions != null) {
                                                withContext(Dispatchers.Main) {
                                                    ActionDispatcher.dispatchActions(applicationContext, actions) { feedback ->
                                                        enqueueSpeech(feedback)
                                                    }
                                                }
                                            }
                                        } else if (type == "done") {
                                            Log.i(TAG, "Stream complete signal received.")
                                        }
                                    }
                                }
                            }
                        }

                        if (spokenSentences == 0) {
                            Log.w(TAG, "Stream produced 0 sentences (code=${response.code}). Falling back to POST /api/chat...")
                            tryFallbackChat(prompt, turnId)
                        }
                        Unit
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "streamChatAndPlay timed out after 20s watchdog")
                withContext(Dispatchers.Main) {
                    fillerJob?.cancel()
                    val isFa = isPersianOrArabic(prompt)
                    val timeoutMsg = if (isFa) "متاسفانه زمان پاسخ تمام شد قربان." else "Sorry sir, that timed out."
                    enqueueSpeech(timeoutMsg)
                }
            } catch (e: Exception) {
                if (call?.isCanceled() == true) {
                    Log.i(TAG, "Stream call canceled due to barge-in.")
                } else {
                    Log.w(TAG, "streamChatAndPlay error: ${e.message}")
                    if (spokenSentences == 0) {
                        tryFallbackChat(prompt, turnId)
                    }
                }
            } finally {
                if (activeStreamCall === call) {
                    activeStreamCall = null
                }
                fillerJob?.cancel()
                withContext(Dispatchers.Main) {
                    if (streamGen == speechGenerationId.get()) {
                        isProcessing = false
                        if (!isTtsSpeaking && activePendingSpeechCount() <= 0) {
                            acousticState = AcousticState.IDLE
                            val isConv = proVoiceEngine?.currentState == ProVoiceEngine.EngineState.ACTIVE_CONVERSATION
                            val st = if (isServiceMuted) "paused" else if (isConv) "listening_cmd" else "listening_wake"
                            serviceListener?.onWakeStateChanged(st)
                            broadcastUiUpdate(wakeStatus = st)
                            updateNotification()
                        }
                    }
                }
            }
            Unit
        }
    }

    private suspend fun tryFallbackChat(prompt: String, turnId: String = UUID.randomUUID().toString()) {
        try {
            val server = getServerUrl()
            val (batPct, isCharging) = getBatteryTelemetry()
            val bodyJson = JSONObject().apply {
                put("message", prompt)
                put("tts", false)
                put("mode", "voice")
                put("is_voice", true)
                put("device_battery", batPct)
                put("device_charging", isCharging)
            }
            val reqBuilder = Request.Builder()
                .url("$server/api/chat")
                .addHeader("Accept", "application/json")
            applyChatCredentials(bodyJson, reqBuilder)
            val reqBody = bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            reqBuilder.post(reqBody)
            JarvisHttpClient.chatClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val respStr = resp.body?.string() ?: ""
                    val json = JSONObject(respStr)
                    val reply = json.optString("response", "").trim()
                    val clientActions = json.optJSONArray("client_actions")
                    if (clientActions != null) {
                        withContext(Dispatchers.Main) {
                            ActionDispatcher.dispatchActions(applicationContext, clientActions) { feedback ->
                                enqueueSpeech(feedback)
                            }
                        }
                    }
                    if (reply.isNotBlank()) {
                        withContext(Dispatchers.Main) {
                            serviceListener?.onAssistantResponse(reply, turnId, false)
                            broadcastUiUpdate(assistantReply = reply, turnId = turnId, isAppend = false)
                        }
                        enqueueSpeech(reply)
                    }
                } else {
                    val isFa = isPersianOrArabic(prompt)
                    val errMsg = if (isFa) "متاسفانه امکان پردازش درخواست وجود ندارد قربان." else "I was unable to complete the request, sir."
                    enqueueSpeech(errMsg)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "tryFallbackChat error: ${e.message}")
            val isFa = isPersianOrArabic(prompt)
            val errMsg = if (isFa) "خطا در برقراری ارتباط با سرور قربان." else "Connection to server failed, sir."
            enqueueSpeech(errMsg)
        }
    }

    // -----------------------------------------------------------------------
    // Unified Parallel TTS Prefetch & Zero-Gap Audio Playback Engine (v2.6.5)
    // -----------------------------------------------------------------------

    private fun startTtsWatchdog(generationId: Long, expectedMaxMs: Long = 20_000L) {
        ttsWatchdogJob?.cancel()
        ttsWatchdogJob = scope.launch {
            val start = SystemClock.elapsedRealtime()
            var noPlayerTicks = 0
            while (isActive && isTtsSpeaking && generationId == speechGenerationId.get()) {
                delay(500)
                if (!isTtsSpeaking || generationId != speechGenerationId.get()) break
                val mpPlaying = isLocalFallbackTtsSpeaking ||
                    (try { activeMediaPlayer?.isPlaying == true } catch (_: Exception) { false })
                val pending = speechPipeline?.pendingCount() ?: 0
                if (!mpPlaying && pending <= 0) {
                    noPlayerTicks++
                    if (noPlayerTicks >= 2) {
                        Log.w(TAG, "TTS safety watchdog forced exit from stale SPEAKING state (>1s idle)")
                        forceExitSpeakingState()
                        break
                    }
                } else {
                    noPlayerTicks = 0
                }
                if (SystemClock.elapsedRealtime() - start > expectedMaxMs + 1500L) {
                    Log.w(TAG, "TTS safety watchdog forced exit after max playback duration exceeded")
                    try { activePlaybackCompletion?.complete(false) } catch (_: Exception) {}
                    forceExitSpeakingState()
                    break
                }
            }
        }
    }

    private fun stopTtsWatchdog() {
        try { ttsWatchdogJob?.cancel() } catch (_: Exception) {}
        ttsWatchdogJob = null
    }

    private fun forceExitSpeakingState() {
        currentlySpokenText = ""
        proVoiceEngine?.setSpeakingContext("")
        pendingSpeechCount.set(0)
        isTtsSpeaking = false
        isProcessing = false
        acousticState = AcousticState.IDLE
        proVoiceEngine?.notifySpeaking(false)
        JarvisLocalAudioPlayer.setDucked(false)
        duckExternalAndLocalAudio(false)
        serviceListener?.onTtsFinished()
        val st = when (proVoiceEngine?.currentState) {
            ProVoiceEngine.EngineState.ACTIVE_CONVERSATION,
            ProVoiceEngine.EngineState.LISTENING_UTTERANCE -> "listening_cmd"
            ProVoiceEngine.EngineState.MUTED -> "paused"
            else -> "listening_wake"
        }
        serviceListener?.onWakeStateChanged(st)
        broadcastUiUpdate(wakeStatus = st)
        updateNotification()
    }

    private fun initSpeechQueue() {
        speechPipeline?.stop()
        speechPipeline = SpeechPrefetchPipeline(
            scope = scope,
            generationProvider = { speechGenerationId.get() },
            fetcher = { text, generationId, languageHint ->
                fetchEdgeTtsBytes(text, generationId, languageHint)
            },
            onBeforePlayChunk = { text, genId ->
                if (genId == speechGenerationId.get()) {
                    currentlySpokenText = text
                    proVoiceEngine?.setSpeakingContext(text)
                    withContext(Dispatchers.Main) {
                        if (genId == speechGenerationId.get()) {
                            isTtsSpeaking = true
                            acousticState = AcousticState.SPEAKING
                            proVoiceEngine?.notifySpeaking(true)
                            JarvisLocalAudioPlayer.setDucked(true)
                            duckExternalAndLocalAudio(true)
                            serviceListener?.onTtsStarted()
                            broadcastUiUpdate(wakeStatus = "speaking")
                            updateNotification("Speaking...")
                            startTtsWatchdog(genId)
                        }
                    }
                }
            },
            player = { _, audioBytes, generationId, _ ->
                playMp3Bytes(audioBytes, generationId)
            },
            onAllDrained = { aborted ->
                if (!aborted) {
                    duckExternalAndLocalAudio(false)
                    withContext(Dispatchers.Main) {
                        stopTtsWatchdog()
                        if ((speechPipeline?.pendingCount() ?: 0) <= 0 &&
                            (isTtsSpeaking || acousticState == AcousticState.SPEAKING)
                        ) {
                            forceExitSpeakingState()
                        }
                    }
                }
            },
            maxConcurrentPrefetch = 2,
            bufferCapacity = 4,
            finalCooldownMs = ProVoiceEngine.POST_SPEECH_COOLDOWN_MS,
            fetchTimeoutMs = 15_500L,
            fallbackPlayer = { text, generationId, languageHint ->
                speakWithAndroidFallbackTts(text, generationId, languageHint)
            },
            onChunkSkipped = { _, _ ->
                val reason = lastTtsErrorDiagnostic.ifBlank { "Timeout / unreachable" }
                val traceMsg = "TTS failed: $reason"
                Log.w(TAG, traceMsg)
                withContext(Dispatchers.Main) {
                    serviceListener?.onCommandTrace(traceMsg)
                    broadcastUiUpdate(commandTrace = traceMsg)
                }
            }
        ).apply { start() }
    }

    fun enqueueSpeech(text: String, onFinished: (() -> Unit)? = null, languageHint: String? = null) {
        val clean = cleanTextForSpeech(text)
        if (clean.isBlank()) {
            onFinished?.invoke()
            return
        }
        val pipeline = speechPipeline ?: run {
            initSpeechQueue()
            speechPipeline!!
        }
        val gen = speechGenerationId.get()
        val rawSentences = splitIntoSpeechSentences(clean)
        val coalesced = SpeechCoalescer.coalesceSentences(rawSentences)
        if (coalesced.isEmpty()) {
            onFinished?.invoke()
            return
        }
        pendingSpeechCount.addAndGet(coalesced.size)
        pipeline.enqueue(coalesced, gen, onFinished, languageHint)
    }

    private fun cleanTextForSpeech(text: String): String {
        var clean = text.replace(Regex("<think(?:ing)?\\b[^>]*>[\\s\\S]*?</think(?:ing)?>", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("<thought\\b[^>]*>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("<(?:think(?:ing)?|thought)\\b[^>]*>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("```[\\s\\S]*?```"), "")
        clean = clean.replace(Regex("`[^`]+`"), "")
        // Replace markdown links: [label](https://...) -> label (or empty if photo/image label)
        clean = clean.replace(Regex("\\[([^\\]]+)\\]\\((?:https?://|www\\.)[^\\)]+\\)")) { mr ->
            val label = mr.groupValues[1].trim()
            val low = label.lowercase(Locale.ROOT)
            if (low.startsWith("photo of") || low.startsWith("image of") || low.startsWith("picture of") || low.startsWith("image") || label.startsWith("عکس") || label.startsWith("تصویر")) {
                ""
            } else {
                label
            }
        }
        clean = clean.replace(Regex("\\[([^\\]]+)\\]\\([^\\)]+\\)"), "$1")
        // Strip raw URLs
        clean = clean.replace(Regex("https?://\\S+"), "")
        clean = clean.replace(Regex("www\\.\\S+"), "")
        // v6.5.0: Defensively strip any raw [ACTION:...] or internal bracket tags before TTS
        clean = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(clean)
        // Strip markdown formatting (*, #, `, ~, _)
        clean = clean.replace(Regex("[*_#~]"), "")
        return clean.trim()
    }

    private fun splitIntoSpeechSentences(text: String): List<String> {
        val trimmedText = text.trim()
        if (trimmedText.isBlank()) return emptyList()
        if (trimmedText.length < 180) {
            return SpeechCoalescer.coalesceSentences(listOf(trimmedText))
        }
        val raw = trimmedText.split(Regex("(?<=[.!?؛؟\\n])\\s+"))
        val rawClean = raw.map { it.trim() }.filter { it.isNotBlank() }
        val coalesced = SpeechCoalescer.coalesceSentences(rawClean)
        return if (coalesced.isEmpty()) listOf(trimmedText) else coalesced
    }

    private fun getSha256(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun pruneTtsCache(dir: File, maxFiles: Int = 100) {
        try {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp3") } ?: return
            if (files.size > maxFiles) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - maxFiles)
                    .forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    /**
     * Fetch Edge-TTS MP3 payload cleanly into RAM (from cache or POST /api/tts)
     * so Producer coroutine prefetches sentence #2 while sentence #1 plays!
     */
    private suspend fun fetchEdgeTtsBytes(
        text: String,
        generationId: Long,
        languageHint: String? = null
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (generationId != 0L && generationId != speechGenerationId.get()) return@withContext null
        val clean = text.trim()
        if (clean.isBlank()) return@withContext null

        val directEdgeTtsEnabled = ServerConfig.isDirectEdgeTtsEnabled(applicationContext)
        val allowTtsVps = ServerConfig.shouldHitVpsEndpoint(
            standaloneMode = ServerConfig.isStandaloneMode(applicationContext),
            legacyVpsEnabled = ServerConfig.isLegacyVpsEnabled(applicationContext),
            customEdgeTtsVpsEnabled = ServerConfig.isCustomEdgeTtsVpsEnabled(applicationContext),
            endpointPath = "/api/tts",
            serverUrl = getServerUrl()
        )
        if (!directEdgeTtsEnabled && !allowTtsVps) return@withContext null

        // 1. Check fast static phrase cache (<5ms)
        val cacheFolder = File(cacheDir, "jarvis_voice_cache")
        val trimmed = clean.trimEnd('.', '!', '?')
        val quickFile = if (languageHint.isNullOrBlank() || languageHint in listOf("en", "fa")) {
            when {
                trimmed.startsWith("At your service") -> File(cacheFolder, "wake_ack.mp3")
                trimmed.startsWith("Right away") -> File(cacheFolder, "action_ack.mp3")
                trimmed.startsWith("All systems are online") -> File(cacheFolder, "online_ack.mp3")
                trimmed.startsWith("Yes, sir") -> File(cacheFolder, "yes_sir.mp3")
                trimmed.startsWith("بله قربان") -> File(cacheFolder, "yes_sir_fa_v2.mp3")
                trimmed.startsWith("بفرمایید قربان") -> File(cacheFolder, "yes_sir_fa.mp3")
                trimmed.startsWith("Flashlight on") -> File(cacheFolder, "torch_on.mp3")
                trimmed.startsWith("Flashlight off") -> File(cacheFolder, "torch_off.mp3")
                trimmed.startsWith("در خدمت شما هستم") -> File(cacheFolder, "wake_ack_fa.mp3")
                trimmed.startsWith("چراغ قوه روشن") -> File(cacheFolder, "torch_on_fa.mp3")
                trimmed.startsWith("چراغ قوه خاموش") -> File(cacheFolder, "torch_off_fa.mp3")
                trimmed.startsWith("Going into standby") -> File(cacheFolder, "standby_ack.mp3")
                trimmed.startsWith("به حالت استندبای") -> File(cacheFolder, "standby_ack_fa.mp3")
                else -> null
            }
        } else {
            null
        }
        if (quickFile != null && quickFile.exists() && quickFile.length() > 500) {
            try {
                return@withContext quickFile.readBytes()
            } catch (_: Exception) {}
        }

        // 2. Check SHA-256 disk TTS cache (<15ms)
        // 100% Male Edge-TTS ONLY (en-GB-RyanNeural, fa-IR-FaridNeural, de-DE-ConradNeural)
        val voice = LanguageModeManager.getVoiceForLanguage(languageHint, clean)
        val ttsDir = File(cacheDir, "tts_cache").apply { if (!exists()) mkdirs() }
        val hash = getSha256("$voice:$clean")
        val cachedFile = File(ttsDir, "$hash.mp3")
        if (cachedFile.exists() && cachedFile.length() > 200) {
            try {
                return@withContext cachedFile.readBytes()
            } catch (_: Exception) {}
        }

        // 3. v3.0.6 Silent Edge-TTS audio synthesis (en-GB-RyanNeural / fa-IR-FaridNeural)
        // Only TTS hits this internal endpoint; LLM, Vision, and screen control stay 100% standalone.
        lastTtsErrorDiagnostic = ""
        val sanitizedText = EdgeTtsDirectClient.stripMarkdownAndEmojis(clean).ifBlank { clean }
        val rate = if (voice == "fa-IR-FaridNeural" || voice == "de-DE-ConradNeural") "+0%" else "+5%"
        val pitch = "-2Hz"
        val ttsEndpointUrl = if (directEdgeTtsEnabled) {
            ServerConfig.buildSilentTtsEndpointUrl()
        } else {
            "${getServerUrl().removeSuffix("/")}/api/tts"
        }

        val fetchedBytes = TtsRetryHelper.fetchWithRetry(
            maxAttempts = 2,
            retryDelayMs = 350L,
            isCancelled = { generationId != 0L && generationId != speechGenerationId.get() },
            attemptBlock = { _ ->
                var activeCall: Call? = null
                try {
                    val reqObj = JSONObject().apply {
                        put("text", sanitizedText)
                        put("voice", voice)
                        put("rate", rate)
                        put("pitch", pitch)
                        if (!languageHint.isNullOrBlank()) {
                            put("language", languageHint)
                        }
                    }
                    val reqBuilder = Request.Builder()
                        .url(ttsEndpointUrl)
                        .post(reqObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .addHeader("Accept", "audio/mpeg")

                    val call = JarvisHttpClient.ttsClient.newCall(reqBuilder.build())
                    activeCall = call
                    activeTtsPrefetchCalls.add(call)

                    call.execute().use { resp ->
                        if (resp.isSuccessful) {
                            val bytes = resp.body?.bytes()
                            if (bytes != null && bytes.size > 200) {
                                lastTtsErrorDiagnostic = ""
                                return@fetchWithRetry bytes
                            } else {
                                lastTtsErrorDiagnostic = "Empty audio payload"
                            }
                        } else {
                            lastTtsErrorDiagnostic = "Voice HTTP ${resp.code}"
                            Log.w(TAG, "Silent TTS synthesis returned HTTP ${resp.code}")
                        }
                        null
                    }
                } catch (e: Exception) {
                    if (activeCall?.isCanceled() == true) {
                        throw CancellationException("TTS prefetch canceled")
                    }
                    lastTtsErrorDiagnostic = "Voice service unavailable"
                    Log.w(TAG, "Silent TTS synthesis unavailable: ${e.javaClass.simpleName}")
                    null
                } finally {
                    activeCall?.let { activeTtsPrefetchCalls.remove(it) }
                }
            }
        )

        if (fetchedBytes != null && fetchedBytes.size > 200) {
            scope.launch(Dispatchers.IO) {
                try {
                    cachedFile.writeBytes(fetchedBytes)
                    pruneTtsCache(ttsDir, maxFiles = 100)
                } catch (_: Exception) {}
            }
            return@withContext fetchedBytes
        }

        Log.e(TAG, "Failed to fetch Edge-TTS audio for '$clean' ($lastTtsErrorDiagnostic)")
        null
    }

    fun speakBritish(text: String, onFinished: (() -> Unit)? = null) {
        val sanitized = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(text)
        val clean = UtteranceStitcher.sanitizeLiteralText(sanitized)
        if (clean.isNotBlank()) {
            lastSpokenText = clean
        }
        if (sanitized.isBlank()) {
            isProcessing = false
            acousticState = AcousticState.IDLE
            onFinished?.invoke()
            return
        }
        enqueueSpeech(sanitized, onFinished)
    }

    fun speakWithLanguage(text: String, languageHint: String?, onFinished: (() -> Unit)? = null) {
        val sanitized = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(text)
        val clean = UtteranceStitcher.sanitizeLiteralText(sanitized)
        if (clean.isNotBlank()) {
            lastSpokenText = clean
        }
        if (sanitized.isBlank()) {
            isProcessing = false
            acousticState = AcousticState.IDLE
            onFinished?.invoke()
            return
        }
        DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.SPEAKING, isFa = languageHint == "fa")
        enqueueSpeech(sanitized, onFinished, languageHint)
    }

    private fun stopCurrentPlayback() {
        triggerHardStop(speakAck = false)
    }

    private suspend fun ensureFallbackTtsReady(): Boolean {
        if (isLocalFallbackTtsReady && localFallbackTts != null) return true
        val existingDeferred = synchronized(fallbackTtsLock) { fallbackTtsInitDeferred }
        if (existingDeferred != null) {
            return withTimeoutOrNull(2500L) { existingDeferred.await() } ?: false
        }

        val deferred = CompletableDeferred<Boolean>()
        synchronized(fallbackTtsLock) {
            fallbackTtsInitDeferred = deferred
        }

        withContext(Dispatchers.Main) {
            try {
                if (localFallbackTts == null) {
                    var createdTts: TextToSpeech? = null
                    createdTts = TextToSpeech(applicationContext) { status ->
                        val ok = status == TextToSpeech.SUCCESS
                        isLocalFallbackTtsReady = ok
                        if (ok) {
                            runCatching {
                                createdTts?.setAudioAttributes(
                                    AudioAttributes.Builder()
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                        .build()
                                )
                            }
                        }
                        deferred.complete(ok)
                    }
                    localFallbackTts = createdTts
                } else {
                    isLocalFallbackTtsReady = true
                    deferred.complete(true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Android TextToSpeech fallback init error: ${e.message}")
                deferred.complete(false)
            }
        }
        return withTimeoutOrNull(2500L) { deferred.await() } ?: false
    }

    /**
     * Built-in native Android TextToSpeech safety fallback ONLY when primary Male Edge-TTS (/api/tts)
     * fails (e.g. HTTP 500 or unreachable VPS). Requests transient AudioFocus cleanly and abandons in finally.
     */
    private suspend fun speakWithAndroidFallbackTts(
        text: String,
        generationId: Long,
        languageHint: String? = null
    ): Boolean {
        if (generationId != 0L && generationId != speechGenerationId.get()) return false
        val clean = text.trim()
        if (clean.isBlank()) return false

        val isStandalonePrimary = ServerConfig.isStandaloneMode(applicationContext) &&
            !ServerConfig.isCustomEdgeTtsVpsEnabled(applicationContext)
        val diagTrace = if (isStandalonePrimary) {
            "TTS: Native Android TextToSpeech (Standalone Mode)"
        } else {
            "TTS fallback: VPS /api/tts ${lastTtsErrorDiagnostic.ifBlank { "unavailable" }}"
        }
        Log.i(TAG, diagTrace)
        withContext(Dispatchers.Main) {
            serviceListener?.onCommandTrace(diagTrace)
            broadcastUiUpdate(commandTrace = diagTrace)
        }

        if (!ensureFallbackTtsReady()) return false
        val tts = localFallbackTts ?: return false
        if (generationId != 0L && generationId != speechGenerationId.get()) return false

        val uttId = "jarvis_fb_${SystemClock.elapsedRealtime()}_${UUID.randomUUID().toString().take(6)}"
        val completed = CompletableDeferred<Boolean>()
        activeFallbackTtsCompletion = completed
        isLocalFallbackTtsSpeaking = true
        duckExternalAndLocalAudio(true)

        return try {
            withContext(Dispatchers.Main) {
                val isFa = languageHint == "fa" || isPersianOrArabic(clean)
                val targetLocale = when {
                    isFa -> Locale("fa", "IR")
                    languageHint == "de" -> Locale.GERMANY
                    else -> Locale.UK
                }
                val res = tts.setLanguage(targetLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(if (isFa) Locale.US else Locale.US)
                }
                // Prefer male system voice if exposed by the device TTS engine
                runCatching {
                    val maleTokens = listOf("male", "iol", "iom", "rjs", "gba", "gbd", "tpd", "fard", "farid", "man")
                    val matchingVoices = tts.voices?.filter {
                        it.locale?.language.equals(targetLocale.language, ignoreCase = true)
                    }.orEmpty()
                    val preferredMale = matchingVoices.firstOrNull { v ->
                        val low = v.name.lowercase(Locale.ROOT)
                        maleTokens.any { low.contains(it) } && !low.contains("female")
                    }
                    if (preferredMale != null) {
                        tts.voice = preferredMale
                    }
                }
                tts.setPitch(0.92f)
                tts.setSpeechRate(1.02f)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == uttId) completed.complete(true)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == uttId) completed.complete(false)
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == uttId) completed.complete(false)
                    }
                })
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uttId)
                }
                if (generationId != 0L && generationId != speechGenerationId.get()) {
                    completed.complete(false)
                    return@withContext
                }
                startTtsWatchdog(generationId, 18_000L)
                val queued = tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uttId)
                if (queued != TextToSpeech.SUCCESS) {
                    completed.complete(false)
                }
            }
            withTimeoutOrNull(18_000L) { completed.await() } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "speakWithAndroidFallbackTts error: ${e.message}")
            false
        } finally {
            isLocalFallbackTtsSpeaking = false
            if (activeFallbackTtsCompletion === completed) {
                activeFallbackTtsCompletion = null
            }
            if ((generationId == 0L || generationId == speechGenerationId.get()) &&
                !isTtsSpeaking &&
                (speechPipeline?.pendingCount() ?: 0) <= 0
            ) {
                duckExternalAndLocalAudio(false)
            }
        }
    }

    private suspend fun playMp3Bytes(bytes: ByteArray, generationId: Long = 0L): Boolean = withContext(Dispatchers.Main) {
        if (generationId != 0L && generationId != speechGenerationId.get()) return@withContext false
        if (bytes.size <= 200) return@withContext false

        duckExternalAndLocalAudio(true)
        val completed = CompletableDeferred<Boolean>()
        activePlaybackCompletion = completed
        var createdPlayer: MediaPlayer? = null
        try {
            synchronized(mediaPlayerLock) {
                try {
                    activeMediaPlayer?.let {
                        if (it.isPlaying) it.stop()
                        it.reset()
                        it.release()
                    }
                } catch (_: Exception) {}
                activeMediaPlayer = null
            }

            if (generationId != 0L && generationId != speechGenerationId.get()) return@withContext false

            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .build()
                )
                setDataSource(InMemoryMediaDataSource(bytes))
                setOnCompletionListener {
                    completed.complete(true)
                }
                setOnErrorListener { _, what, extra ->
                    lastTtsErrorDiagnostic = "MediaPlayer err ($what/$extra)"
                    completed.complete(false)
                    true
                }
                prepare()
            }
            createdPlayer = mp
            val started = synchronized(mediaPlayerLock) {
                if (generationId != 0L && generationId != speechGenerationId.get()) {
                    runCatching { mp.release() }
                    createdPlayer = null
                    false
                } else {
                    activeMediaPlayer = mp
                    mp.start()
                    true
                }
            }
            if (!started) return@withContext false

            val durMs = if (mp.duration > 0) mp.duration.toLong() else 9_000L
            val waitTimeoutMs = (durMs + 1_000L).coerceIn(3_000L, 25_000L)
            startTtsWatchdog(generationId, waitTimeoutMs)
            withTimeoutOrNull(waitTimeoutMs) {
                completed.await()
            } ?: false
        } catch (e: Exception) {
            lastTtsErrorDiagnostic = e.message?.take(36) ?: "MediaPlayer exception"
            Log.w(TAG, "playMp3Bytes error: ${e.message}")
            false
        } finally {
            if (activePlaybackCompletion === completed) {
                activePlaybackCompletion = null
            }
            synchronized(mediaPlayerLock) {
                val target = createdPlayer
                if (target != null && activeMediaPlayer === target) {
                    try {
                        if (target.isPlaying) target.stop()
                        target.reset()
                        target.release()
                    } catch (_: Exception) {}
                    activeMediaPlayer = null
                } else if (target != null && activeMediaPlayer !== target) {
                    runCatching { target.release() }
                }
            }
        }
    }

    private fun preCacheCommonAudio() {
        scope.launch(Dispatchers.IO) {
            val phrases = listOf(
                Pair("At your service, sir. I'm listening.", "wake_ack.mp3"),
                Pair("At your service, sir.", "wake_ack_short.mp3"),
                Pair("Right away, sir.", "action_ack.mp3"),
                Pair("All systems are online, sir.", "online_ack.mp3"),
                Pair("Yes, sir?", "yes_sir.mp3"),
                Pair("بله قربان؟", "yes_sir_fa_v2.mp3"),
                Pair("بفرمایید قربان.", "yes_sir_fa.mp3"),
                Pair("Flashlight on, sir.", "torch_on.mp3"),
                Pair("Flashlight off, sir.", "torch_off.mp3"),
                Pair("در خدمت شما هستم قربان. گوش می‌دهم.", "wake_ack_fa.mp3"),
                Pair("چراغ قوه روشن شد قربان.", "torch_on_fa.mp3"),
                Pair("چراغ قوه خاموش شد قربان.", "torch_off_fa.mp3"),
                Pair("Going into standby mode, sir. Just say Jarvis whenever you need me.", "standby_ack.mp3"),
                Pair("به حالت استندبای می‌روم قربان. هر زمان نیاز داشتید جارویس را صدا بزنید.", "standby_ack_fa.mp3")
            )
            val cacheFolder = File(cacheDir, "jarvis_voice_cache").apply { mkdirs() }
            val server = getServerUrl().removeSuffix("/")
            for ((text, filename) in phrases) {
                val destFile = File(cacheFolder, filename)
                if (destFile.exists() && destFile.length() > 500) continue
                try {
                    val isFa = text.any { it in '\u0600'..'\u06FF' }
                    val voice = if (isFa) "fa-IR-FaridNeural" else "en-GB-RyanNeural"
                    val rate = if (isFa) "+0%" else "+5%"
                    val body = JSONObject().apply {
                        put("text", text)
                        put("voice", voice)
                        put("rate", rate)
                        put("pitch", "-2Hz")
                    }
                    val req = Request.Builder()
                        .url("$server/api/tts")
                        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .addHeader("Accept", "audio/mpeg")
                        .build()
                    JarvisHttpClient.ttsClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val stream = resp.body?.byteStream()
                            if (stream != null) {
                                destFile.outputStream().use { out -> stream.copyTo(out) }
                                Log.i(TAG, "Pre-cached male Edge-TTS audio for '$text'")
                            }
                        }
                        Unit
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun playActivationChime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
            scope.launch {
                delay(300)
                try { tg.release() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    // -----------------------------------------------------------------------
    // Foreground Notification (Status Bar Persistence in Xiaomi HyperOS)
    // -----------------------------------------------------------------------

    private fun startAsForeground() {
        try {
            val notification = buildNotification()
            val hasMicPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = if (hasMicPermission) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        0
                    }
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                } catch (t: Throwable) {
                    Log.w(TAG, "ServiceCompat.startForeground with fgsType $fgsType failed: ${t.message}. Falling back.")
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
                }
            } else {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground fatal error: ${t.message}", t)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Voice Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps J.A.R.V.I.S. always-on voice recognition and audio responses active in background"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(overrideText: String? = null): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pOpenIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, JarvisVoiceService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        val pMuteIntent = PendingIntent.getService(
            this, 1, muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, JarvisVoiceService::class.java).apply {
            action = ACTION_STOP
        }
        val pStopIntent = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = overrideText ?: when {
            isServiceMuted -> "J.A.R.V.I.S. Sleeping — Say 'Jarvis' to wake"
            currentVadMode == VadMode.ACTIVE_COMMAND -> "🟢 Listening for command..."
            else -> "J.A.R.V.I.S. Standby — Say 'Jarvis' anytime"
        }

        val muteLabel = if (isServiceMuted) getString(R.string.voice_action_unmute) else getString(R.string.voice_action_mute)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.voice_service_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_jarvis)
            .setContentIntent(pOpenIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(R.drawable.ic_jarvis, muteLabel, pMuteIntent)
            .addAction(R.drawable.ic_jarvis, getString(R.string.voice_action_stop), pStopIntent)
            .build()
    }

    private fun updateNotification(overrideText: String? = null) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(overrideText))
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        isServiceRunning = false
        isRecordingLoopActive = false
        recordingJob?.cancel()
        try {
            unregisterReceiver(packageReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(batteryWatchdogReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {}
        try {
            headphoneDeviceCallback?.let { cb ->
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.unregisterAudioDeviceCallback(cb)
            }
        } catch (_: Exception) {}
        ArcReactorOverlay.hide()
        DynamicIslandOverlay.hide()
        SpotlightAnswerOverlay.dismiss()
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.removePrimaryClipChangedListener(copilotClipListener)
        } catch (_: Throwable) {}
        ProactiveWatchdog.stopVpsWatchdogLoop()
        speechPipeline?.stop()
        proVoiceEngine?.stop()
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        stopCurrentPlayback()
        try {
            nativeSpeechRecognizer?.stopAndDestroy()
            nativeSpeechRecognizer = null
            DirectLlmClient.cancelActiveCall()
            localFallbackTts?.stop()
            localFallbackTts?.shutdown()
        } catch (_: Exception) {}
        localFallbackTts = null
        isLocalFallbackTtsReady = false
        releaseLocks()
        JarvisOverlayManager.instance?.destroy()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // v2.9.0 Standalone Serverless STT + Direct BYOK LLM Helpers
    // -------------------------------------------------------------------------
    private fun initAndStartNativeStt() {
        val manager = nativeSpeechRecognizer ?: NativeSpeechRecognizerManager(
            context = applicationContext,
            onUtterance = { gate ->
                when (gate) {
                    is NativeSpeechRecognizerManager.WakeGateResult.WakeAlone -> {
                        // v7.0.0: Bare "Jarvis" / "هی جارویس" immediately aborts any active task/TTS and re-listens
                        val busy = (activeTurnJob?.isActive == true) || isProcessing || isTtsSpeaking || isLocalFallbackTtsSpeaking
                        if (busy) {
                            executeHardStop(isFa = gate.isPersian, silent = true)
                        }
                        val listenLabel = if (gate.isPersian) "گوش می‌دهم..." else "Listening..."
                        runOnMainThread {
                            DynamicIslandOverlay.show(
                                applicationContext,
                                DynamicIslandOverlay.IslandState.LISTENING,
                                listenLabel,
                                gate.isPersian
                            )
                            nativeSpeechRecognizer?.triggerTapToTalk()
                        }
                    }
                    is NativeSpeechRecognizerManager.WakeGateResult.Command -> {
                        handleStandaloneCommand(gate.command)
                    }
                    NativeSpeechRecognizerManager.WakeGateResult.Ignored -> Unit
                }
            },
            onPartialTranscript = { partial ->
                val cleanPartial = partial.trim()
                if (cleanPartial.isNotBlank()) {
                    runOnMainThread {
                        DynamicIslandOverlay.show(
                            applicationContext,
                            DynamicIslandOverlay.IslandState.LISTENING,
                            cleanPartial.take(42),
                            isPersianOrArabic(cleanPartial)
                        )
                        broadcastUiUpdate(commandTrace = cleanPartial)
                    }
                }
            },
            onInterruptCue = { cue ->
                if (BargeInController.isExplicitStopPhrase(cue)) {
                    val isFaCue = isPersianOrArabic(cue.ifBlank { currentlySpokenText })
                    executeHardStop(isFa = isFaCue, silent = !BargeInController.isHardStopCommand(cue))
                    if (!BargeInController.isHardStopCommand(cue)) {
                        runOnMainThread {
                            DynamicIslandOverlay.show(
                                applicationContext,
                                DynamicIslandOverlay.IslandState.LISTENING,
                                if (isFaCue) "گوش می‌دهم..." else "Listening...",
                                isFaCue
                            )
                            nativeSpeechRecognizer?.triggerTapToTalk()
                        }
                    }
                }
            },
            onStateChange = { st ->
                runOnMainThread {
                    serviceListener?.onWakeStateChanged(st)
                    broadcastUiUpdate(wakeStatus = st)
                }
            }
        ).also { mgr ->
            mgr.setSpeakingStateProvider { isTtsSpeaking || isLocalFallbackTtsSpeaking }
            mgr.configure(
                language = ServerConfig.getSttLanguage(applicationContext),
                offlinePreferred = ServerConfig.isSttPreferOffline(applicationContext)
            )
            nativeSpeechRecognizer = mgr
        }
        manager.startHandsFree()
    }

    fun triggerStandaloneTapToTalk() {
        if (nativeSpeechRecognizer == null) {
            initAndStartNativeStt()
        }
        nativeSpeechRecognizer?.triggerTapToTalk()
    }

    @Volatile private var lastStandaloneSpokenText: String = ""
    @Volatile private var lastStandaloneSpokenAtMs: Long = 0L

    private fun recordStandaloneSpoken(text: String) {
        lastStandaloneSpokenText = text
        lastStandaloneSpokenAtMs = System.currentTimeMillis()
    }

    fun executeHardStop(isFa: Boolean = false, silent: Boolean = false) {
        UnifiedAgentBrain.abortRequested.set(true)
        activeTurnJob?.cancel()
        activeTurnJob = null
        DirectLlmClient.cancelActiveCall()
        try { stopCurrentPlayback() } catch (_: Throwable) {}
        isProcessingUserTurn.set(false)
        isCommandInFlight.set(false)
        isProcessing = false
        proVoiceEngine?.notifyProcessing(false)
        if (!silent) {
            val label = if (isFa) "متوقف شد" else "Stopped"
            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, label, isFa)
            broadcastUiUpdate(assistantReply = label, isAppend = false, wakeStatus = "idle")
        }
    }

    fun handleStandaloneCommand(commandText: String) {
        val clean = commandText.trim()
        if (clean.isBlank()) return
        val isFa = isPersianOrArabic(clean)

        // v7.0.0 Step 0: Hard Stop ALWAYS bypasses TTS echo gate (0 tokens, <50ms)
        if (BargeInController.isHardStopCommand(clean)) {
            executeHardStop(isFa)
            return
        }

        // v7.0.0 Step 1: Self-echo shield drops TTS feedback & post-TTS cooldown echoes
        val msSinceSpoken = System.currentTimeMillis() - lastStandaloneSpokenAtMs
        val speakingNow = isTtsSpeaking || isLocalFallbackTtsSpeaking
        if (speakingNow || msSinceSpoken < BargeInController.POST_TTS_ECHO_COOLDOWN_MS) {
            val dropReason = if (speakingNow) "speaking" else "cooldown"
            JarvisDiagnostics.log("WAKE", "dropped reason=$dropReason msSince=$msSinceSpoken cmd='${clean.take(24)}'")
            return
        }
        if (BargeInController.isLikelySelfEcho(clean, lastStandaloneSpokenText, msSinceSpoken)) {
            JarvisDiagnostics.log("WAKE", "dropped reason=self_echo msSince=$msSinceSpoken cmd='${clean.take(24)}'")
            return
        }

        UnifiedAgentBrain.abortRequested.set(false)
        awakeUntilTimestamp = System.currentTimeMillis() + ProVoiceEngine.ACTIVE_CONV_WINDOW_MS
        proVoiceEngine?.extendActiveConversation(ProVoiceEngine.ACTIVE_CONV_WINDOW_MS)
        val mode = NetworkMonitor.currentMode(applicationContext)

        AppLauncher.ensureIndexWarmedAsync(applicationContext)
        DeviceAwarenessIndex.refreshAsync(applicationContext)
        JarvisUserMemory.load(applicationContext)

        // v8.0.0 Pillar #2: Zero-token persistent teaching handler ("my boss is Ali", "always use Spotify for music")
        val teachIntent = JarvisUserMemory.parseTeachingCommand(clean)
        if (teachIntent != null) {
            when (teachIntent) {
                is JarvisUserMemory.TeachingIntent.SetPreferredApp ->
                    JarvisUserMemory.setPreferredApp(teachIntent.category, teachIntent.appName, applicationContext)
                is JarvisUserMemory.TeachingIntent.SetRelationship ->
                    JarvisUserMemory.setRelationship(teachIntent.alias, teachIntent.personName, applicationContext)
            }
            val ack = if (isFa) "متوجه شدم، یادم می‌ماند." else "Got it, I'll remember that."
            recordStandaloneSpoken(ack)
            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, ack, isFa)
            broadcastUiUpdate(assistantReply = ack, isAppend = false, wakeStatus = "speaking")
            enqueueSpeech(ack, languageHint = if (isFa) "fa" else "en")
            return
        }

        // v8.0.0 Resolve learned relationship aliases before routing (e.g. "message my boss" -> "message Ali")
        val resolvedClean = JarvisUserMemory.resolveAliasesInGoal(clean)

        // v8.7.0/v8.8.0 Zero-token "play <song>" fast-path: NEVER hijack MX Player/VLC or demonstrative "play this movie"!
        val currentFgPkg = JarvisAccessibilityService.instance?.lastWindowPackage
            ?: JarvisAccessibilityService.instance?.getForegroundAppRoot()?.packageName?.toString().orEmpty()
        val playSongQuery = if (UnifiedAgentBrain.isDemonstrativeOrCurrentAppPlay(resolvedClean, currentFgPkg)) {
            null
        } else {
            UnifiedAgentBrain.parsePlaySongQuery(resolvedClean)
        }
        if (playSongQuery != null) {
            // v9.0.0 Role 4: check 0-token local MediaStore index FIRST before asking/searching online
            DeviceAwarenessIndex.scanLocalMedia(applicationContext)
            val lowPlay = resolvedClean.lowercase(Locale.ROOT)
            val preferType = when {
                lowPlay.contains("video") || lowPlay.contains("movie") || lowPlay.contains("ویدیو") || lowPlay.contains("فیلم") ->
                    DeviceAwarenessIndex.MediaType.VIDEO
                else -> DeviceAwarenessIndex.MediaType.AUDIO
            }
            val localMatch = DeviceAwarenessIndex.findBestLocalMediaMatch(
                query = playSongQuery,
                preferType = preferType
            )
            val started = if (localMatch != null) {
                val mediaUri = DeviceAwarenessIndex.buildMediaPlaybackUri(localMatch)
                val mime = if (localMatch.type == DeviceAwarenessIndex.MediaType.VIDEO) "video/*" else "audio/*"
                if (mediaUri != null) {
                    try {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(mediaUri, mime)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(viewIntent)
                        JarvisDiagnostics.log("MEDIA", "Local play hit type=${localMatch.type} title='${localMatch.title}'")
                        true
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }
            } else {
                false
            }
            val ack = if (started && localMatch != null) {
                if (isFa) "در حال پخش ${localMatch.title} قربان." else "Playing ${localMatch.title}, sir."
            } else {
                JarvisDiagnostics.log("MEDIA", "Local miss for '$playSongQuery' — asking user")
                UnifiedAgentBrain.buildSongNotFoundQuestion(playSongQuery, isFa)
            }
            recordStandaloneSpoken(ack)
            DynamicIslandOverlay.show(
                applicationContext,
                if (started) DynamicIslandOverlay.IslandState.DONE else DynamicIslandOverlay.IslandState.ERROR,
                ack,
                isFa
            )
            broadcastUiUpdate(assistantReply = ack, isAppend = false, wakeStatus = "speaking")
            enqueueSpeech(ack, languageHint = if (isFa) "fa" else "en")
            return
        }

        // v8.2.0 Zero-token standalone "send it" / "بفرست" fast-path: submit immediately without LLM round-trip
        if (UnifiedAgentBrain.isStandaloneSendCommand(resolvedClean)) {
            activeTurnJob?.cancel()
            val sendJob = scope.launch(Dispatchers.IO) {
                isProcessingUserTurn.set(true)
                isCommandInFlight.set(true)
                isProcessing = true
                try {
                    val t0 = System.currentTimeMillis()
                    UnifiedAgentBrain.resetDuplicateGuardState()
                    val sent = UnifiedAgentBrain.submitAndVerify(applicationContext, JarvisAccessibilityService.instance, cmdHint = resolvedClean)
                    val dt = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    JarvisDiagnostics.logTiming(wakeToSttMs = 0L, sttToActionMs = dt, totalMs = dt)
                    val msg = if (sent) {
                        if (isFa) "ارسال شد." else "Sent."
                    } else {
                        if (isFa) "ارسال نشد." else "Typed, couldn't press Send"
                    }
                    DynamicIslandOverlay.show(
                        applicationContext,
                        if (sent) DynamicIslandOverlay.IslandState.IDLE else DynamicIslandOverlay.IslandState.ERROR,
                        if (sent) "" else msg,
                        isFa
                    )
                    broadcastUiUpdate(assistantReply = msg, isAppend = false, wakeStatus = if (sent) "idle" else "speaking")
                    if (!sent) enqueueSpeech(msg, languageHint = if (isFa) "fa" else "en")
                } finally {
                    isProcessingUserTurn.set(false)
                    isCommandInFlight.set(false)
                    isProcessing = false
                    proVoiceEngine?.notifyProcessing(false)
                }
            }
            activeTurnJob = sendJob
            return
        }

        // v6.8.0 Zero-token instant app launch fast-path from ANY screen (even in ONLINE_AI mode!)
        val pureAppTarget = UnifiedAgentBrain.parsePureAppLaunchTarget(resolvedClean)
        if (pureAppTarget != null) {
            val smartRes = DeviceAwarenessIndex.resolveBestAppForQuery(
                query = pureAppTarget,
                apps = DeviceAwarenessIndex.cachedApps,
                preferredByCategory = JarvisUserMemory.getPreferredAppsSnapshot()
            )
            if (smartRes is DeviceAwarenessIndex.ResolutionResult.Ambiguous) {
                val opts = smartRes.options.joinToString(", ") { it.label }
                val ask = if (isFa) "کدام اپ ${smartRes.category}؟ $opts" else "Which ${smartRes.category} app? $opts"
                recordStandaloneSpoken(ask)
                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, ask.take(48), isFa)
                broadcastUiUpdate(assistantReply = ask, isAppend = false, wakeStatus = "speaking")
                enqueueSpeech(ask, languageHint = if (isFa) "fa" else "en")
                return
            }
            val launchQuery = if (smartRes is DeviceAwarenessIndex.ResolutionResult.Exact) {
                smartRes.app.packageName
            } else {
                pureAppTarget
            }
            UnifiedAgentBrain.glideStickerToVisibleLabelOrFallback(
                applicationContext,
                pureAppTarget,
                "Opening $pureAppTarget"
            )
            val launched = if (pureAppTarget.equals("Camera", ignoreCase = true)) {
                DeviceController.openCamera(applicationContext)
                true
            } else {
                AppLauncher.isLaunchSuccessJson(AppLauncher.launchApp(applicationContext, launchQuery))
            }
            if (launched) {
                // v8.1.0 Silent fast completion: immediate Idle/Ready, zero TTS, zero confirmation LLM call
                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, "", isFa)
                broadcastUiUpdate(assistantReply = "", isAppend = false, wakeStatus = "idle")
                return
            }
        }

        // v6.8.0 Universal zero-token instant in-app action fast-path (scroll, swipe, back, home, type, enter, like)
        val fastAction = UnifiedAgentBrain.parseFastInAppAction(clean)
        if (fastAction != null) {
            val (ok, label) = UnifiedAgentBrain.executeFastInAppAction(applicationContext, fastAction)
            if (ok) {
                val silent = UnifiedAgentBrain.shouldCompleteSilently("tap", resolvedClean)
                if (silent) {
                    DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, "", isFa)
                    broadcastUiUpdate(assistantReply = "", isAppend = false, wakeStatus = "idle")
                } else {
                    val spoken = if (isFa) "انجام شد قربان." else label
                    DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, label, isFa)
                    broadcastUiUpdate(assistantReply = spoken, isAppend = false, wakeStatus = "speaking")
                    enqueueSpeech(spoken, languageHint = if (isFa) "fa" else "en")
                }
                return
            }
        }

        // OFFLINE MODE ONLY: route to LocalCommandRouter as offline fallback
        if (mode == NetworkMonitor.RoutingMode.OFFLINE_LOCAL) {
            val local = LocalCommandRouter.route(applicationContext, clean)
            val reply = if (local.handled && !local.spokenFeedback.isNullOrBlank()) {
                local.spokenFeedback
            } else {
                if (isFa) "حالت آفلاین فعال است؛ فقط دستورات پایه محلی در دسترس است." else "Offline mode — only basic local commands are available."
            }
            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, NetworkMonitor.BADGE_OFFLINE, isFa)
            broadcastUiUpdate(assistantReply = reply, isAppend = false, wakeStatus = "speaking")
            enqueueSpeech(reply, languageHint = local.languageHint ?: if (isFa) "fa" else "en")
            return
        }

        // v6.9.0 Zero-token universal compound chaining ("open Telegram and swipe to Personal", "open Chrome and type hello and enter")
        val (compoundSteps, remainingAiGoal) = UnifiedAgentBrain.parseZeroTokenCompoundSteps(clean)
        if (compoundSteps.isNotEmpty()) {
            activeTurnJob?.cancel()
            val compoundJob = scope.launch(Dispatchers.IO) {
                isProcessingUserTurn.set(true)
                isCommandInFlight.set(true)
                isProcessing = true
                try {
                    val (cOk, cLabel) = UnifiedAgentBrain.executeZeroTokenCompoundSteps(applicationContext, compoundSteps)
                    if (cOk && remainingAiGoal.isNullOrBlank()) {
                        if (UnifiedAgentBrain.shouldCompleteSilently("done", resolvedClean)) {
                            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, "", isFa)
                            broadcastUiUpdate(assistantReply = "", isAppend = false, wakeStatus = "idle")
                        } else {
                            val spoken = if (isFa) "انجام شد قربان." else cLabel
                            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, cLabel, isFa)
                            broadcastUiUpdate(assistantReply = spoken, isAppend = false, wakeStatus = "speaking")
                            enqueueSpeech(spoken, languageHint = if (isFa) "fa" else "en")
                        }
                        return@launch
                    }
                    if (!cOk && remainingAiGoal.isNullOrBlank()) {
                        DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.ERROR, cLabel, isFa)
                        broadcastUiUpdate(assistantReply = cLabel, isAppend = false, wakeStatus = "idle")
                        return@launch
                    }
                    val nextGoal = remainingAiGoal ?: clean
                    withTimeout(60_000L) {
                        UnifiedAgentBrain.runAutonomousGoalLoop(
                            context = applicationContext,
                            goal = nextGoal,
                            maxSteps = UnifiedAgentBrain.MAX_STEPS
                        ) { progressReply, _, isDone ->
                            val cleanReply = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(progressReply)
                            if (isDone && cleanReply.isBlank()) {
                                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, "", isFa)
                                broadcastUiUpdate(assistantReply = "", isAppend = false, wakeStatus = "idle")
                            } else if (cleanReply.isNotBlank() && isDone) {
                                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, cleanReply, isFa)
                                broadcastUiUpdate(assistantReply = cleanReply, isAppend = false, wakeStatus = "speaking")
                                enqueueSpeech(cleanReply, languageHint = if (isFa) "fa" else "en")
                            }
                        }
                    }
                } finally {
                    isProcessingUserTurn.set(false)
                    isCommandInFlight.set(false)
                    isProcessing = false
                }
            }
            activeTurnJob = compoundJob
            return
        }

        // ONLINE MODE: COMPLETELY bypass LocalCommandRouter! Every utterance goes straight to the live AI + Pixel Vision loop.
        activeTurnJob?.cancel()
        val agentJob = scope.launch(Dispatchers.IO) {
            isProcessingUserTurn.set(true)
            isCommandInFlight.set(true)
            isProcessing = true
            try {
                withTimeout(60_000L) {
                    UnifiedAgentBrain.runAutonomousGoalLoop(
                        context = applicationContext,
                        goal = clean,
                        maxSteps = UnifiedAgentBrain.MAX_STEPS,
                        onNetworkDrop = { _ ->
                            // Mid-flight network drop: graceful single-command fallback to LocalCommandRouter
                            val fallback = LocalCommandRouter.route(applicationContext, clean)
                            val fbReply = UnifiedAgentBrain.stripRawActionTags(
                                if (fallback.handled && !fallback.spokenFeedback.isNullOrBlank()) {
                                    fallback.spokenFeedback
                                } else {
                                    if (isFa) "ارتباط اینترنت قطع شد — حالت آفلاین فعال شد." else "Connection dropped — switched to offline local mode."
                                }
                            )
                            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.DONE, NetworkMonitor.BADGE_OFFLINE, isFa)
                            broadcastUiUpdate(assistantReply = fbReply, isAppend = false, wakeStatus = "speaking")
                            enqueueSpeech(fbReply, languageHint = fallback.languageHint ?: if (isFa) "fa" else "en")
                        }
                    ) { progressReply, _, isDone ->
                        val cleanReply = UnifiedAgentBrain.sanitizeDisplayAndSpeechText(progressReply)
                        if (isDone && cleanReply.isBlank()) {
                            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.IDLE, "", isFa)
                            broadcastUiUpdate(assistantReply = "", isAppend = false, wakeStatus = "idle")
                        } else if (isDone && cleanReply.isNotBlank()) {
                            broadcastUiUpdate(assistantReply = cleanReply, isAppend = false, wakeStatus = "speaking")
                            enqueueSpeech(cleanReply, languageHint = if (isPersianOrArabic(cleanReply)) "fa" else "en")
                            DynamicIslandOverlay.show(
                                applicationContext,
                                DynamicIslandOverlay.IslandState.DONE,
                                cleanReply.take(38),
                                isFa
                            )
                        } else if (cleanReply.isNotBlank()) {
                            DynamicIslandOverlay.show(
                                applicationContext,
                                DynamicIslandOverlay.IslandState.WORKING,
                                cleanReply.take(38),
                                isFa
                            )
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                val msg = if (isFa) "زمان انجام دستور تمام شد قربان." else "That took too long, sir. Ready for your next command."
                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.ERROR, "Timed out", isFa)
                broadcastUiUpdate(assistantReply = msg, isAppend = false, wakeStatus = "standby")
                enqueueSpeech(msg, languageHint = if (isFa) "fa" else "en")
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.i(TAG, "Standalone agent turn cancelled cleanly for '$clean'")
            } catch (e: Exception) {
                val msg = UnifiedAgentBrain.stripRawActionTags(
                    e.message?.take(60) ?: if (isFa) "خطایی رخ داد قربان." else "Something went wrong, sir."
                )
                DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.ERROR, "Error", isFa)
                broadcastUiUpdate(assistantReply = msg, isAppend = false, wakeStatus = "standby")
                enqueueSpeech(msg, languageHint = if (isFa) "fa" else "en")
            } finally {
                isProcessingUserTurn.set(false)
                isCommandInFlight.set(false)
                isProcessing = false
                proVoiceEngine?.notifyProcessing(false)
                if (activeTurnJob === coroutineContext[Job]) {
                    activeTurnJob = null
                }
            }
        }
        activeTurnJob = agentJob
    }

    /**
     * Direct zero-vision local text typing (v3.0.2).
     * Never waits for Vision API or LLM; uses `scope` (never serviceScope).
     */
    fun runDirectType(text: String, isFa: Boolean = isPersianOrArabic(text)) {
        val acc = JarvisAccessibilityService.instance
        if (acc == null) {
            val msg = if (isFa) "سرویس دسترسی‌پذیری فعال نیست قربان." else "Accessibility Service is disconnected, sir."
            JarvisOverlayManager.instance?.updateText(msg)
            enqueueSpeech(msg, languageHint = if (isFa) "fa" else "en")
            return
        }
        Log.i(TAG, "ROUTE: directType text='$text' isFa=$isFa")
        JarvisOverlayManager.instance?.updateState("thinking", if (isFa) "در حال تایپ..." else "Typing...")
        scope.launch(Dispatchers.IO) {
            val (ok, reason) = acc.directTypeTextSuspend(text, submit = false)
            Log.i(TAG, "runDirectType ok=$ok reason=$reason text='$text'")
            val reply = if (ok) {
                if (isFa) "تایپ شد: $text" else "Typed $text, sir."
            } else {
                if (isFa) "خطا در تایپ: $reason" else "Could not type: $reason"
            }
            withContext(Dispatchers.Main) {
                JarvisOverlayManager.instance?.updateText(reply)
                JarvisOverlayManager.instance?.updateState(if (ok) "standby" else "idle")
            }
            enqueueSpeech(reply, languageHint = if (isFa) "fa" else "en")
        }
    }

    fun runInvisibleHandGoal(goal: String) {
        val acc = JarvisAccessibilityService.instance
        if (acc == null) {
            JarvisSfxEngine.playErrorTone()
            DynamicIslandOverlay.show(applicationContext, DynamicIslandOverlay.IslandState.ERROR, "Enable Accessibility")
            enqueueSpeech("Please enable Accessibility Service for Invisible Hand control, sir.")
            return
        }
        val isFa = isPersianOrArabic(goal)
        val selectedAgents = JarvisSwarmOrchestrator.selectAgents(goal)
        val swarmLabel = JarvisSwarmOrchestrator.formatStatusLabel(selectedAgents.size, isFa)
        DynamicIslandOverlay.onStopRequested = {
            triggerHardStop(speakAck = false)
            SpotlightAnswerOverlay.dismiss()
        }
        JarvisSfxEngine.playWakeChime()
        DynamicIslandOverlay.show(
            applicationContext,
            DynamicIslandOverlay.IslandState.WORKING,
            swarmLabel,
            isFa
        )
        scope.launch(Dispatchers.IO) {
            val outcome = InvisibleHandAgent.runGoal(
                context = applicationContext,
                service = acc,
                goal = goal,
                isFa = isFa,
                onStepUpdate = { stepCaption ->
                    JarvisSfxEngine.playStepTick()
                    DynamicIslandOverlay.show(
                        applicationContext,
                        DynamicIslandOverlay.IslandState.WORKING,
                        stepCaption,
                        isFa
                    )
                }
            )
            if (outcome.reply.isNotBlank()) {
                JarvisSfxEngine.playActionDoneChime()
                DynamicIslandOverlay.show(
                    applicationContext,
                    DynamicIslandOverlay.IslandState.DONE,
                    if (isFa) "انجام شد" else "Done",
                    isFa
                )
                if (AlwaysOnScreenContext.shouldAttachScreenContext(goal)) {
                    SpotlightAnswerOverlay.show(
                        context = applicationContext,
                        question = goal,
                        answer = outcome.reply
                    )
                }
                enqueueSpeech(outcome.reply, languageHint = if (isFa) "fa" else "en")
            } else {
                JarvisSfxEngine.playErrorTone()
                DynamicIslandOverlay.show(
                    applicationContext,
                    DynamicIslandOverlay.IslandState.ERROR,
                    if (isFa) "تکمیل نشد" else "Action stopped",
                    isFa
                )
            }
        }
    }
}
