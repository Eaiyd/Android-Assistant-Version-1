package com.pika.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.util.Locale

class VoiceService : Service(), TextToSpeech.OnInitListener, VoskRecognitionListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var storage: PikaStorage
    private lateinit var apiClient: ApiClient
    private lateinit var orchestrator: Orchestrator

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var voskModel: Model? = null
    private var voskService: SpeechService? = null
    private var isListeningCommand = false
    private var useBanglaNext = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        storage = PikaStorage(this)
        apiClient = ApiClient(storage)
        orchestrator = Orchestrator(this, storage, apiClient)

        createNotificationChannel()
        startForegroundCompat()

        tts = TextToSpeech(this, this)
        initVoskWakeWord()

        NotificationService.onNewMessage = { msg ->
            if (storage.readNotificationsAloud && !isListeningCommand) {
                val safeText = ActionGuard.sanitizeForApi(msg.text)
                speak("Message from ${msg.sender}: $safeText", resumeWakeAfter = true)
            }
        }
        statusText = "Running"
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
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        NotificationService.onNewMessage = null
        stopVosk()
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
        tts?.stop()
        tts?.shutdown()
        serviceScope.cancel()
        if (instance === this) instance = null
        statusText = "Stopped"
        Log.d(TAG, "VoiceService destroyed")
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Listening for '${storage.wakeWord}'")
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
            description = "Keeps Pika wake word detection active"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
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
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    killPending
                ).build()
            )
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

    private fun initVoskWakeWord() {
        stopVosk()
        val modelDir = File(filesDir, "vosk-model")
        if (!modelDir.exists() || !modelDir.isDirectory) {
            statusText = "Ready (tap Listen Now; add vosk-model for wake word)"
            updateNotification("Tap Listen Now (no Vosk model installed)")
            Log.d(TAG, "Vosk model directory not found at ${modelDir.absolutePath}")
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                voskModel = Model(modelDir.absolutePath)
                startVoskRecognizer()
                statusText = "Wake word active: '${storage.wakeWord}'"
                updateNotification("Listening for '${storage.wakeWord}'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize Vosk model", e)
                statusText = "Vosk error: ${e.message}"
            }
        }
    }

    private fun startVoskRecognizer() {
        val model = voskModel ?: return
        try {
            val wake = storage.wakeWord
            val grammar = "[\"$wake\", \"stop\", \"[unk]\"]"
            val recognizer = Recognizer(model, 16000.0f, grammar)
            voskService = SpeechService(recognizer, 16000.0f).also {
                it.startListening(this)
            }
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
        isListeningCommand = false
        if (voskModel != null && voskService == null) {
            serviceScope.launch(Dispatchers.IO) { startVoskRecognizer() }
            updateNotification("Listening for '${storage.wakeWord}'")
        }
    }

    private fun handleVoskText(hypothesisJson: String?) {
        if (hypothesisJson.isNullOrBlank() || isListeningCommand) return
        try {
            val obj = JSONObject(hypothesisJson)
            val text = obj.optString("text").ifBlank { obj.optString("partial") }
                .trim().lowercase(Locale.ROOT)
            val wake = storage.wakeWord
            if (text.contains(wake)) {
                Log.d(TAG, "Wake word detected: $text")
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

    private fun startCommandListening() {
        if (isListeningCommand) return
        isListeningCommand = true
        stopVosk()
        updateNotification("Listening to your command...")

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
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onError(error: Int) {
                    Log.d(TAG, "SpeechRecognizer error=$error")
                    useBanglaNext = !useBanglaNext
                    resumeVoskWakeWord()
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = matches?.firstOrNull().orEmpty().trim()
                    if (spoken.isEmpty()) {
                        resumeVoskWakeWord()
                        return
                    }
                    lastTranscript = spoken
                    serviceScope.launch {
                        val reply = orchestrator.handleCommand(spoken) { midMsg ->
                            speak(midMsg, resumeWakeAfter = false)
                        }
                        lastReply = reply
                        speak(reply, resumeWakeAfter = true)
                    }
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
        mainHandler.post {
            val isBangla = text.any { it in '\u0980'..'\u09FF' }
            tts?.language = if (isBangla) Locale("bn", "BD") else Locale.US
            val utteranceId = if (resumeWakeAfter) UTTERANCE_RESUME_WAKE else "pika_mid"
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
    }

    companion object {
        private const val TAG = "VoiceService"
        private const val CHANNEL_ID = "pika_voice_channel"
        private const val NOTIF_ID = 1001
        private const val UTTERANCE_RESUME_WAKE = "pika_resume_wake"

        const val ACTION_STOP_SERVICE = "com.pika.agent.STOP_SERVICE"
        const val ACTION_LISTEN_NOW = "com.pika.agent.LISTEN_NOW"
        const val ACTION_RELOAD_WAKE = "com.pika.agent.RELOAD_WAKE"

        @Volatile
        var instance: VoiceService? = null

        @Volatile
        var statusText: String = "Stopped"

        @Volatile
        var lastTranscript: String = ""

        @Volatile
        var lastReply: String = ""
    }
}
