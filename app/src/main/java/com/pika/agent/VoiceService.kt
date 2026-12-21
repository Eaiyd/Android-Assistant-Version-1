package com.pika.agent

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

enum class VoiceState {
    STOPPED,
    WAKE_LISTENING,
    COMMAND_LISTENING,
    THINKING,
    SPEAKING,
    DOWNLOADING_MODEL,
    READY_NO_MODEL
}

class VoiceService : Service(), TextToSpeech.OnInitListener, VoskRecognitionListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var storage: PikaStorage
    private lateinit var apiClient: ApiClient
    private lateinit var orchestrator: Orchestrator

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var voskModel: Model? = null
    private var voskService: SpeechService? = null
    private var isListeningCommand = false
    private var commandDispatchedThisTurn = false
    private var useBanglaNext = false
    private var lastWakeTriggerMs = 0L

    // Floating overlay bubble
    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var bubbleDrawable: GradientDrawable? = null

    private val watchdogRunnable = Runnable {
        if (isListeningCommand && !commandDispatchedThisTurn) {
            Log.d(TAG, "Watchdog: command listening timed out; resuming wake word")
            mainHandler.post {
                try {
                    speechRecognizer?.cancel()
                } catch (_: Exception) {
                }
                resumeVoskWakeWord()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        storage = PikaStorage(this)
        apiClient = ApiClient(storage)
        orchestrator = Orchestrator(this, storage, apiClient)

        createNotificationChannel()
        startForegroundCompat()
        acquirePartialWakeLock()
        updateFloatingBubble()

        serviceScope.launch(Dispatchers.IO) { orchestrator.warmAppCache() }

        tts = TextToSpeech(this, this)
        initVoskWakeWord()

        NotificationService.onNewMessage = { msg ->
            if (storage.readNotificationsAloud && !isListeningCommand) {
                val safeText = ActionGuard.sanitizeForApi(msg.text)
                speak("Message from ${msg.sender}: $safeText", resumeWakeAfter = true)
            }
        }
        Log.d(TAG, "VoiceService v2 created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                orchestrator.requestStop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                mainHandler.post { interruptAndListen() }
            }
            ACTION_RELOAD_WAKE -> {
                serviceScope.launch { initVoskWakeWord() }
            }
            ACTION_DOWNLOAD_MODEL -> {
                downloadVoskModelAsync()
            }
            ACTION_UPDATE_BUBBLE -> {
                mainHandler.post { updateFloatingBubble() }
            }
            ACTION_APPLY_TTS -> {
                mainHandler.post { applyTtsPreferences() }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(watchdogRunnable)
        NotificationService.onNewMessage = null
        removeFloatingBubble()
        stopVosk()
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
        tts?.stop()
        tts?.shutdown()
        releasePartialWakeLock()
        serviceScope.cancel()
        if (instance === this) instance = null
        setState(VoiceState.STOPPED, "Stopped")
        Log.d(TAG, "VoiceService destroyed")
    }

    private fun setState(state: VoiceState, text: String? = null) {
        voiceState = state
        if (text != null) statusText = text
        mainHandler.post { refreshBubbleColor() }
    }

    fun interruptAndListen() {
        if (voiceState == VoiceState.SPEAKING || voiceState == VoiceState.THINKING) {
            orchestrator.requestStop()
            tts?.stop()
            Log.d(TAG, "Barge-in triggered")
        }
        isListeningCommand = false
        startCommandListening()
    }

    private fun isLowBatteryPaused(): Boolean {
        if (!storage.lowBatteryGuard) return false
        return try {
            val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 100
            pct < 15 && plugged == 0
        } catch (_: Exception) {
            false
        }
    }

    // ---- Floating Overlay Bubble ----

    @SuppressLint("ClickableViewAccessibility")
    private fun updateFloatingBubble() {
        val prefs = getSharedPreferences(V2_PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(KEY_BUBBLE_ENABLED, true)
        if (!enabled || !Settings.canDrawOverlays(this)) {
            removeFloatingBubble()
            return
        }
        if (bubbleView != null) {
            refreshBubbleColor()
            return
        }
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val sizePx = (44 * density).toInt()
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#10B981"))
                setStroke((2 * density).toInt(), Color.parseColor("#AAFFFFFF"))
            }
            bubbleDrawable = drawable

            val view = View(this).apply {
                background = drawable
                alpha = 0.88f
                elevation = 8 * density
            }

            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (16 * density).toInt()
                y = (220 * density).toInt()
            }

            var initialX = 0
            var initialY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false

            view.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (dx * dx + dy * dy > 36) moved = true
                        params.x = initialX + dx
                        params.y = initialY + dy
                        try { windowManager?.updateViewLayout(view, params) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            playWakeChirp()
                            interruptAndListen()
                        }
                        true
                    }
                    else -> false
                }
            }

            windowManager?.addView(view, params)
            bubbleView = view
            refreshBubbleColor()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show floating bubble", e)
        }
    }

    private fun refreshBubbleColor() {
        val colorHex = when (voiceState) {
            VoiceState.WAKE_LISTENING -> "#10B981" // green
            VoiceState.COMMAND_LISTENING -> "#06B6D4" // cyan
            VoiceState.THINKING -> "#6366F1" // indigo
            VoiceState.SPEAKING -> "#F59E0B" // amber
            VoiceState.DOWNLOADING_MODEL -> "#8B5CF6" // violet
            else -> "#64748B" // slate
        }
        bubbleDrawable?.setColor(Color.parseColor(colorHex))
    }

    private fun removeFloatingBubble() {
        try {
            bubbleView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        } finally {
            bubbleView = null
            bubbleDrawable = null
        }
    }

    private fun playWakeChirp() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            mainHandler.postDelayed({
                try { tone.release() } catch (_: Exception) {}
            }, 250L)
        } catch (e: Exception) {
            Log.e(TAG, "Wake chirp failed", e)
        }
    }

    private fun acquirePartialWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pika:wake_word_cpu").apply {
                    setReferenceCounted(false)
                }
            }
            if (cpuWakeLock?.isHeld == false) {
                cpuWakeLock?.acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire partial wake lock", e)
        }
    }

    private fun releasePartialWakeLock() {
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release partial wake lock", e)
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Starting Pika v2...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Pika v2 Voice Assistant",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Pika v2 hands-free wake word active even when locked"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val listenIntent = Intent(this, VoiceService::class.java).apply {
            action = ACTION_LISTEN_NOW
        }
        val listenPending = PendingIntent.getService(
            this, 2, listenIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val killIntent = Intent(this, VoiceService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val killPending = PendingIntent.getService(
            this, 1, killIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Pika v2 Assistant")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Listen", listenPending).build())
            .addAction(Notification.Action.Builder(null, "Stop", killPending).build())
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    private fun applyTtsPreferences() {
        val prefs = getSharedPreferences(V2_PREFS, Context.MODE_PRIVATE)
        val rate = prefs.getFloat(KEY_TTS_RATE, 1.10f).coerceIn(0.6f, 1.6f)
        tts?.setSpeechRate(rate)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale.US
            applyTtsPreferences()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == UTTERANCE_RESUME_WAKE) {
                        mainHandler.post { resumeVoskWakeWord() }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { resumeVoskWakeWord() }
                }
            })
        } else {
            Log.e(TAG, "TTS init failed status=$status")
        }
    }

    private fun getVoskModelDir(): File = File(filesDir, "vosk-model")

    private fun isVoskModelInstalled(context: Context = this): Boolean {
        val dir = File(context.filesDir, "vosk-model")
        return dir.exists() && dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)
    }

    private fun downloadVoskModelAsync() {
        if (isDownloadingModel) return
        isDownloadingModel = true
        modelDownloadProgress = 0
        setState(VoiceState.DOWNLOADING_MODEL, "Downloading offline wake-word model...")
        updateNotification("Downloading wake-word model (0%)...")

        serviceScope.launch(Dispatchers.IO) {
            val zipFile = File(cacheDir, "vosk-model-small-en-us.zip")
            val targetDir = getVoskModelDir()
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    .readTimeout(120, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder().url(VOSK_MODEL_URL).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
                    val body = resp.body ?: throw Exception("Empty response")
                    val total = body.contentLength()
                    var downloaded = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(zipFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 99)
                                    if (pct != modelDownloadProgress) {
                                        modelDownloadProgress = pct
                                        statusText = "Downloading wake model... $pct%"
                                        if (pct % 10 == 0) updateNotification("Downloading wake model ($pct%)...")
                                    }
                                }
                            }
                        }
                    }
                }

                statusText = "Extracting wake model..."
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()

                ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                    var entry = zis.nextEntry
                    val buffer = ByteArray(16 * 1024)
                    while (entry != null) {
                        val stripped = entry.name.substringAfter('/', "")
                        if (stripped.isNotEmpty()) {
                            val outFile = File(targetDir, stripped)
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val len = zis.read(buffer)
                                        if (len <= 0) break
                                        fos.write(buffer, 0, len)
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                zipFile.delete()
                modelDownloadProgress = 100
                modelInstalled = true
                initVoskWakeWord()
            } catch (e: Exception) {
                Log.e(TAG, "Vosk model download failed", e)
                zipFile.delete()
                setState(VoiceState.READY_NO_MODEL, "Wake model download failed: ${e.message}")
                updateNotification("Model download failed — tap to retry")
            } finally {
                isDownloadingModel = false
            }
        }
    }

    private fun buildWakePhrases(): List<String> {
        val custom = storage.wakeWord.trim().lowercase(Locale.ROOT)
        val base = linkedSetOf(
            "peak",
            "peek",
            "pick",
            "picker",
            "peter",
            "speaker",
            "hey peak",
            "hey peek",
            "hey peter",
            "hey speaker",
            "ok peak",
            "assistant",
            "hello",
            "stop"
        )
        if (custom.isNotEmpty()) {
            base.add(custom)
            base.add("hey $custom")
        }
        return base.toList()
    }

    private fun matchesWakeWord(text: String): Boolean {
        val clean = text.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean == "[unk]") return false
        val custom = storage.wakeWord.trim().lowercase(Locale.ROOT)
        val aliases = listOf(
            custom,
            "pika",
            "pico",
            "peak",
            "peek",
            "picker",
            "peeker",
            "pick",
            "peter",
            "speaker",
            "assistant",
            "peacock"
        ).filter { it.isNotEmpty() }
        return aliases.any { clean.contains(it) }
    }

    private fun initVoskWakeWord() {
        stopVosk()
        val modelDir = getVoskModelDir()
        if (!isVoskModelInstalled(this)) {
            modelInstalled = false
            setState(VoiceState.READY_NO_MODEL, "Download wake model once for hands-free '${storage.wakeWord}'")
            updateNotification("Tap Get Wake Model for hands-free mode")
            return
        }
        modelInstalled = true
        serviceScope.launch(Dispatchers.IO) {
            try {
                if (voskModel == null) {
                    voskModel = Model(modelDir.absolutePath)
                }
                startVoskRecognizer()
                setState(VoiceState.WAKE_LISTENING, "Listening for '${storage.wakeWord}' (or 'peak'/'hey peter')")
                updateNotification("Hands-free active — say '${storage.wakeWord}' or 'peak'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize Vosk model", e)
                setState(VoiceState.READY_NO_MODEL, "Wake word error: ${e.message}")
            }
        }
    }

    private fun startVoskRecognizer() {
        val model = voskModel ?: return
        try {
            val phrases = buildWakePhrases() + "[unk]"
            val grammarJson = phrases.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
            val recognizer = Recognizer(model, 16000.0f, grammarJson)
            voskService = SpeechService(recognizer, 16000.0f).also {
                it.startListening(this)
            }
            Log.d(TAG, "Vosk started with grammar=$grammarJson")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Vosk SpeechService", e)
        }
    }

    private fun stopVosk() {
        try {
            voskService?.stop()
            voskService?.shutdown()
            voskService = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping Vosk", e)
        }
    }

    private fun resumeVoskWakeWord() {
        mainHandler.removeCallbacks(watchdogRunnable)
        isListeningCommand = false
        commandDispatchedThisTurn = false
        if (voskModel != null && voskService == null) {
            serviceScope.launch(Dispatchers.IO) { startVoskRecognizer() }
            setState(VoiceState.WAKE_LISTENING, "Listening for '${storage.wakeWord}' (or 'peak')")
            updateNotification("Hands-free active — say '${storage.wakeWord}' or 'peak'")
        } else if (voskModel == null) {
            setState(VoiceState.READY_NO_MODEL)
        }
    }

    private fun handleVoskText(hypothesisJson: String?) {
        if (hypothesisJson.isNullOrBlank() || isListeningCommand) return
        try {
            val obj = JSONObject(hypothesisJson)
            val text = obj.optString("text").ifBlank { obj.optString("partial") }
                .trim().lowercase(Locale.ROOT)
            if (text.isNotEmpty() && text != "[unk]") {
                lastWakeHeard = text
            }
            val now = System.currentTimeMillis()
            if (now - lastWakeTriggerMs < 1500L) return

            if (matchesWakeWord(text)) {
                lastWakeTriggerMs = now
                Log.d(TAG, "Wake word detected from '$text'")
                playWakeChirp()
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (km.isKeyguardLocked) {
                    UnlockManager.wakeScreen(this)
                }
                mainHandler.post { interruptAndListen() }
            } else if (text.contains("stop")) {
                orchestrator.requestStop()
                tts?.stop()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Vosk JSON parse error", e)
        }
    }

    override fun onPartialResult(hypothesis: String?) = handleVoskText(hypothesis)
    override fun onResult(hypothesis: String?) = handleVoskText(hypothesis)
    override fun onFinalResult(hypothesis: String?) = handleVoskText(hypothesis)

    override fun onError(e: Exception?) {
        Log.e(TAG, "Vosk error", e)
    }

    override fun onTimeout() {
        resumeVoskWakeWord()
    }

    private fun dispatchSpokenCommand(spoken: String) {
        if (commandDispatchedThisTurn || spoken.isBlank()) return
        mainHandler.removeCallbacks(watchdogRunnable)
        commandDispatchedThisTurn = true
        lastTranscript = spoken
        setState(VoiceState.THINKING, "Running: \"$spoken\"")
        updateNotification("Running: $spoken")

        serviceScope.launch {
            try {
                val reply = orchestrator.handleCommand(spoken) { midMsg ->
                    speak(midMsg, resumeWakeAfter = false)
                }
                lastReply = reply
                speak(reply, resumeWakeAfter = true)
            } catch (e: Exception) {
                Log.e(TAG, "Command failed", e)
                lastReply = e.message ?: "Error running command."
                speak(lastReply, resumeWakeAfter = true)
            }
        }
    }

    private fun startCommandListening() {
        if (isListeningCommand) return
        isListeningCommand = true
        commandDispatchedThisTurn = false
        stopVosk()

        if (storage.isWhisperReady() && !isLowBatteryPaused()) {
            setState(VoiceState.COMMAND_LISTENING, "Listening (Whisper STT)...")
            updateNotification("Listening (Whisper STT)...")
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.postDelayed(watchdogRunnable, 12000L)
            recordAndTranscribeWhisper()
            return
        }

        if (storage.isWhisperReady() && isLowBatteryPaused()) {
            lastSttEngine = "Android (low battery <15%)"
        } else {
            lastSttEngine = "Android SpeechRecognizer"
        }
        startAndroidSpeechRecognizer()
    }

    @SuppressLint("MissingPermission")
    private fun recordAndTranscribeWhisper() {
        serviceScope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            if (minBuf <= 0) {
                mainHandler.post { startAndroidSpeechRecognizer() }
                return@launch
            }
            val bufSize = (minBuf * 2).coerceAtLeast(4096)
            var recorder: AudioRecord? = null
            val pcmOut = ByteArrayOutputStream()
            var speechDetected = false
            var lastVoiceMs = System.currentTimeMillis()
            val startMs = lastVoiceMs

            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufSize
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord init failed")
                }
                recorder.startRecording()
                val shortBuf = ShortArray(bufSize / 2)

                while (isListeningCommand && !commandDispatchedThisTurn) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        val bytes = ByteBuffer.allocate(read * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until read) {
                            val s = shortBuf[i]
                            bytes.putShort(s)
                            sumSq += (s * s).toDouble()
                        }
                        pcmOut.write(bytes.array())

                        val rms = sqrt(sumSq / read)
                        val now = System.currentTimeMillis()
                        if (rms > 650.0) {
                            speechDetected = true
                            lastVoiceMs = now
                        }
                        val elapsed = now - startMs
                        if (speechDetected && now - lastVoiceMs > 1100L) break
                        if (!speechDetected && elapsed > 3800L) break
                        if (elapsed > 8000L) break
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Whisper AudioRecord failed, falling back", e)
                mainHandler.post { startAndroidSpeechRecognizer() }
                return@launch
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
            }

            if (!speechDetected || pcmOut.size() < 6400) {
                mainHandler.post { resumeVoskWakeWord() }
                return@launch
            }

            val wavFile = File(cacheDir, "pika_cmd.wav")
            try {
                writeWavFile(wavFile, pcmOut.toByteArray(), sampleRate, 1, 16)
            } catch (e: Exception) {
                mainHandler.post { startAndroidSpeechRecognizer() }
                return@launch
            }

            setState(VoiceState.THINKING, "Transcribing with Whisper...")
            val langHint = when (storage.replyLanguageMode) {
                "bn" -> "bn"
                "en" -> "en"
                else -> null
            }
            val result = apiClient.transcribeAudio(wavFile, langHint)
            if (result.isSuccess) {
                val text = result.getOrThrow()
                lastSttEngine = "Whisper (${storage.whisperModel})"
                mainHandler.post { dispatchSpokenCommand(text) }
            } else {
                Log.w(TAG, "Whisper failed (${result.exceptionOrNull()?.message}), falling back to Android STT")
                lastSttEngine = "Android fallback"
                mainHandler.post { startAndroidSpeechRecognizer() }
            }
        }
    }

    private fun writeWavFile(outFile: File, pcmData: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val totalSize = 36 + dataSize
        FileOutputStream(outFile).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt(totalSize)
                put("WAVE".toByteArray())
                put("fmt ".toByteArray())
                putInt(16)
                putShort(1.toShort())
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((channels * bitsPerSample / 8).toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray())
                putInt(dataSize)
            }
            fos.write(header.array())
            fos.write(pcmData)
        }
    }

    private fun startAndroidSpeechRecognizer() {
        setState(VoiceState.COMMAND_LISTENING, "Listening...")
        updateNotification("Listening to your command...")

        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, 10000L)

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speak("Speech recognizer is not available on this phone.", resumeWakeAfter = true)
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty().trim()
                    if (partial.isNotEmpty()) {
                        lastTranscript = partial
                        if (orchestrator.canExecuteFastLocal(partial)) {
                            cancel()
                            dispatchSpokenCommand(partial)
                        }
                    }
                }

                override fun onError(error: Int) {
                    Log.d(TAG, "SpeechRecognizer error=$error")
                    if (!commandDispatchedThisTurn) {
                        useBanglaNext = !useBanglaNext
                        resumeVoskWakeWord()
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (commandDispatchedThisTurn) return
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty().trim()
                    if (spoken.isEmpty()) {
                        resumeVoskWakeWord()
                        return
                    }
                    dispatchSpokenCommand(spoken)
                }
            })
        }

        val lang = when (storage.replyLanguageMode) {
            "bn" -> "bn-BD"
            "en" -> "en-US"
            else -> if (useBanglaNext) "bn-BD" else "en-US"
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            resumeVoskWakeWord()
        }
    }

    fun speak(text: String, resumeWakeAfter: Boolean) {
        if (!ttsReady || text.isBlank()) {
            if (resumeWakeAfter) mainHandler.post { resumeVoskWakeWord() }
            return
        }
        setState(VoiceState.SPEAKING)
        mainHandler.post {
            val isBangla = text.any { it in '\u0980'..'\u09FF' }
            tts?.language = if (isBangla) Locale("bn", "BD") else Locale.US
            val utteranceId = if (resumeWakeAfter) UTTERANCE_RESUME_WAKE else "pika_mid"
            val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result != TextToSpeech.SUCCESS && resumeWakeAfter) {
                resumeVoskWakeWord()
            }
        }
    }

    companion object {
        private const val TAG = "VoiceService"
        private const val CHANNEL_ID = "pika_voice_channel"
        private const val NOTIF_ID = 1001
        private const val UTTERANCE_RESUME_WAKE = "pika_resume_wake"
        private const val VOSK_MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

        const val V2_PREFS = "pika_v2_prefs"
        const val KEY_BUBBLE_ENABLED = "floating_bubble_enabled"
        const val KEY_TTS_RATE = "tts_speech_rate"

        const val ACTION_STOP_SERVICE = "com.pika.agent.STOP_SERVICE"
        const val ACTION_LISTEN_NOW = "com.pika.agent.LISTEN_NOW"
        const val ACTION_RELOAD_WAKE = "com.pika.agent.RELOAD_WAKE"
        const val ACTION_DOWNLOAD_MODEL = "com.pika.agent.DOWNLOAD_MODEL"
        const val ACTION_UPDATE_BUBBLE = "com.pika.agent.UPDATE_BUBBLE"
        const val ACTION_APPLY_TTS = "com.pika.agent.APPLY_TTS"

        @Volatile
        var instance: VoiceService? = null

        @Volatile
        var voiceState: VoiceState = VoiceState.STOPPED

        @Volatile
        var statusText: String = "Stopped"

        @Volatile
        var lastWakeHeard: String = ""

        @Volatile
        var lastSttEngine: String = "Android SpeechRecognizer"

        @Volatile
        var lastTranscript: String = ""

        @Volatile
        var lastReply: String = ""

        @Volatile
        var isDownloadingModel: Boolean = false

        @Volatile
        var modelDownloadProgress: Int = 0

        @Volatile
        var modelInstalled: Boolean = false
    }
}
