package com.pika.agent

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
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
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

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

        serviceScope.launch(Dispatchers.IO) { orchestrator.warmAppCache() }

        tts = TextToSpeech(this, this)
        initVoskWakeWord()

        NotificationService.onNewMessage = { msg ->
            if (storage.readNotificationsAloud && !isListeningCommand) {
                val safeText = ActionGuard.sanitizeForApi(msg.text)
                speak("Message from ${msg.sender}: $safeText", resumeWakeAfter = true)
            }
        }
        Log.d(TAG, "VoiceService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                orchestrator.requestStop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                mainHandler.post { startCommandListening() }
            }
            ACTION_RELOAD_WAKE -> {
                serviceScope.launch { initVoskWakeWord() }
            }
            ACTION_DOWNLOAD_MODEL -> {
                downloadVoskModelAsync()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(watchdogRunnable)
        NotificationService.onNewMessage = null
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
        voiceState = VoiceState.STOPPED
        statusText = "Stopped"
        Log.d(TAG, "VoiceService destroyed")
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
        val notification = buildNotification("Starting Pika...")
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
            "Pika Voice Assistant",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Pika hands-free wake word active even when locked"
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
            .setContentTitle("Pika Assistant")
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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale.US
            tts?.setSpeechRate(1.12f)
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
        voiceState = VoiceState.DOWNLOADING_MODEL
        statusText = "Downloading offline wake-word model..."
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
                voiceState = VoiceState.READY_NO_MODEL
                statusText = "Wake model download failed: ${e.message}"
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
            voiceState = VoiceState.READY_NO_MODEL
            statusText = "Download wake model once for hands-free '${storage.wakeWord}'"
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
                voiceState = VoiceState.WAKE_LISTENING
                statusText = "Listening for '${storage.wakeWord}' (or 'peak'/'hey peter')"
                updateNotification("Hands-free active — say '${storage.wakeWord}' or 'peak'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize Vosk model", e)
                voiceState = VoiceState.READY_NO_MODEL
                statusText = "Wake word error: ${e.message}"
            }
        }
    }

    private fun startVoskRecognizer() {
        val model = voskModel ?: return
        try {
            // IMPORTANT: vosk-model-small-en-us-0.15 does NOT contain the OOV word "pika" in its vocabulary.
            // Using phonetically similar IN-VOCABULARY words ensures Vosk actually triggers reliably!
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
            voiceState = VoiceState.WAKE_LISTENING
            statusText = "Listening for '${storage.wakeWord}' (or 'peak')"
            updateNotification("Hands-free active — say '${storage.wakeWord}' or 'peak'")
        } else if (voskModel == null) {
            voiceState = VoiceState.READY_NO_MODEL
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
                mainHandler.post { startCommandListening() }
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
        voiceState = VoiceState.THINKING
        statusText = "Running: \"$spoken\""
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
        voiceState = VoiceState.COMMAND_LISTENING
        statusText = "Listening..."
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
        voiceState = VoiceState.SPEAKING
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

        const val ACTION_STOP_SERVICE = "com.pika.agent.STOP_SERVICE"
        const val ACTION_LISTEN_NOW = "com.pika.agent.LISTEN_NOW"
        const val ACTION_RELOAD_WAKE = "com.pika.agent.RELOAD_WAKE"
        const val ACTION_DOWNLOAD_MODEL = "com.pika.agent.DOWNLOAD_MODEL"

        @Volatile
        var instance: VoiceService? = null

        @Volatile
        var voiceState: VoiceState = VoiceState.STOPPED

        @Volatile
        var statusText: String = "Stopped"

        @Volatile
        var lastWakeHeard: String = ""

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
