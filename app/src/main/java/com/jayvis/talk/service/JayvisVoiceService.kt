package com.jayvis.talk.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.core.AssistantAction
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.core.ConversationStateMachine
import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.core.SystemPromptBuilder
import com.jayvis.talk.core.WakePhraseMatcher
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.ChatTurn
import com.jayvis.talk.data.GeminiClient
import com.jayvis.talk.data.GeminiResult
import com.jayvis.talk.data.SecurePrefs
import com.jayvis.talk.ui.MainActivity
import java.util.concurrent.Executors

class JayvisVoiceService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var prefs: SecurePrefs
    private lateinit var tts: AlarmTtsManager
    private lateinit var stateMachine: ConversationStateMachine
    private val gemini = GeminiClient()
    private val chatHistory = mutableListOf<ChatTurn>()

    private var speechRecognizer: SpeechRecognizer? = null
    private var activeWakeLock: PowerManager.WakeLock? = null
    private var isListeningActive = false
    private var listeningDeadlineMs = 0L
    private var wakeErrorStreak = 0
    private var todayReminders: List<DayReminder> = emptyList()

    private val restartRunnable = Runnable {
        if (stateMachine.state == AssistantState.WAKE_LISTENING) {
            startSpeechRecognizer(isWakeMode = true)
        } else if (stateMachine.state == AssistantState.LISTENING) {
            if (System.currentTimeMillis() < listeningDeadlineMs) {
                startSpeechRecognizer(isWakeMode = false)
            } else {
                applyTransition(stateMachine.onListeningSilence())
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = SecurePrefs(this)
        tts = AlarmTtsManager(this)
        stateMachine = ConversationStateMachine(
            alwaysListenInForeground = prefs.alwaysListenInApp,
            wakePhraseEnabled = prefs.wakePhraseEnabled
        )
        ensureNotificationChannel()
        startForegroundSafe("Walking with you • Ready")

        ioExecutor.execute {
            todayReminders = CalendarSyncManager.syncTodayReminders(this, prefs)
            ReminderScheduler.scheduleTodayReminders(this, todayReminders)
            ReminderScheduler.scheduleCalendarSyncs(this)
            JayvisRuntimeBus.update {
                it.copy(
                    todayReminders = todayReminders,
                    serviceRunning = true
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stateMachine.alwaysListenInForeground = prefs.alwaysListenInApp
        stateMachine.wakePhraseEnabled = prefs.wakePhraseEnabled

        when (intent?.action) {
            ACTION_SPEAK_REMINDER -> {
                val hour = intent.getIntExtra(ReminderReceiver.EXTRA_HOUR, 0)
                val minute = intent.getIntExtra(ReminderReceiver.EXTRA_MINUTE, 0)
                val text = intent.getStringExtra(ReminderReceiver.EXTRA_TEXT).orEmpty()
                val url = intent.getStringExtra(ReminderReceiver.EXTRA_URL)
                if (text.isNotBlank()) {
                    acquireWakeLock(120_000L)
                    val reminder = DayReminder(hour, minute, text, url)
                    JayvisRuntimeBus.update {
                        it.copy(
                            activeReminder = reminder,
                            lastJayvisText = reminder.text,
                            serviceRunning = true
                        )
                    }
                    applyTransition(stateMachine.onReminderTriggered(reminder))
                }
            }

            ACTION_START_CONVERSATION -> {
                acquireWakeLock(90_000L)
                applyTransition(stateMachine.onBargeIn())
            }

            ACTION_BARGE_IN -> {
                acquireWakeLock(90_000L)
                applyTransition(stateMachine.onBargeIn())
            }

            ACTION_STOP_AND_STANDBY -> {
                tts.stop()
                stopRecognizer()
                applyTransition(stateMachine.returnToStandby())
            }

            ACTION_SYNC_NOW -> {
                ioExecutor.execute {
                    todayReminders = CalendarSyncManager.syncTodayReminders(this, prefs)
                    ReminderScheduler.scheduleTodayReminders(this, todayReminders)
                    ReminderScheduler.scheduleCalendarSyncs(this)
                    JayvisRuntimeBus.notifyRemindersUpdated(todayReminders)
                }
            }

            ACTION_REFRESH_SETTINGS -> {
                stateMachine.alwaysListenInForeground = prefs.alwaysListenInApp
                stateMachine.wakePhraseEnabled = prefs.wakePhraseEnabled
                if (stateMachine.state == AssistantState.IDLE || stateMachine.state == AssistantState.WAKE_LISTENING) {
                    stopRecognizer()
                    applyTransition(stateMachine.returnToStandby())
                }
            }

            ACTION_START_STANDBY, null -> {
                if (stateMachine.state == AssistantState.IDLE) {
                    applyTransition(stateMachine.returnToStandby())
                }
            }
        }
        return START_STICKY
    }

    private fun applyTransition(transition: com.jayvis.talk.core.StateTransition) {
        updateUiForState(transition.newState)
        for (action in transition.actions) {
            when (action) {
                is AssistantAction.StopTts -> {
                    tts.stop()
                    stopRecognizer()
                }

                is AssistantAction.Speak -> {
                    stopRecognizer()
                    JayvisRuntimeBus.update { it.copy(lastJayvisText = action.text) }
                    updateNotification("Speaking to you…")
                    tts.speak(
                        text = action.text,
                        preferredLanguage = prefs.languageMode,
                        boostAlarmVolume = action.boostAlarmVolume
                    ) {
                        applyTransition(stateMachine.onTtsFinished())
                    }
                }

                is AssistantAction.StartListening -> {
                    listeningDeadlineMs = System.currentTimeMillis() + action.windowMs
                    wakeErrorStreak = 0
                    updateNotification("Listening to you…")
                    startSpeechRecognizer(isWakeMode = false)
                }

                is AssistantAction.StartWakeListening -> {
                    releaseWakeLock()
                    if (hasMicPermission()) {
                        updateNotification("Walking with you • Say \"Jayvis\" anytime")
                        scheduleRecognizerRestart(600L)
                    } else {
                        updateNotification("Grant mic permission to talk hands-free")
                    }
                }

                is AssistantAction.SendToLlm -> {
                    stopRecognizer()
                    JayvisRuntimeBus.update { it.copy(lastUserText = action.userText) }
                    updateNotification("Thinking…")
                    sendToGemini(action.userText)
                }

                is AssistantAction.OpenUrl -> {
                    openUrlInExternalApp(action.url)
                }

                is AssistantAction.GoIdle -> {
                    stopRecognizer()
                    releaseWakeLock()
                    updateNotification("Jayvis is ready • Tap or open to talk")
                }
            }
        }
    }

    private fun sendToGemini(userText: String) {
        val apiKey = prefs.apiKey
        val model = prefs.modelName
        val lang = prefs.languageMode
        val remindersSnapshot = todayReminders
        val activeRem = stateMachine.activeReminder
        val historySnapshot = synchronized(chatHistory) { chatHistory.toList() }

        ioExecutor.execute {
            val systemPrompt = SystemPromptBuilder.build(
                currentTimeLabel = CalendarSyncManager.currentTimeLabel(),
                todayReminders = remindersSnapshot,
                preferredLanguage = lang,
                activeReminderContext = activeRem
            )
            val result = gemini.generateReply(
                apiKey = apiKey,
                model = model,
                systemPrompt = systemPrompt,
                history = historySnapshot,
                userMessage = userText
            )
            mainHandler.post {
                when (result) {
                    is GeminiResult.Success -> {
                        synchronized(chatHistory) {
                            chatHistory.add(ChatTurn("user", userText))
                            chatHistory.add(ChatTurn("model", result.reply))
                            while (chatHistory.size > 24) chatHistory.removeAt(0)
                        }
                        applyTransition(stateMachine.onLlmReply(result.reply))
                    }

                    is GeminiResult.Failure -> {
                        applyTransition(stateMachine.onLlmError(result.friendlyMessage))
                    }
                }
            }
        }
    }

    private fun startSpeechRecognizer(isWakeMode: Boolean) {
        mainHandler.post {
            mainHandler.removeCallbacks(restartRunnable)
            if (!hasMicPermission()) {
                JayvisRuntimeBus.update {
                    it.copy(
                        state = AssistantState.IDLE,
                        statusText = "Microphone permission needed"
                    )
                }
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                JayvisRuntimeBus.update {
                    it.copy(
                        state = AssistantState.ERROR,
                        statusText = "Speech recognition unavailable on this phone"
                    )
                }
                return@post
            }

            stopRecognizerInternal()

            try {
                val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer = recognizer
                isListeningActive = true

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (!isWakeMode) return
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val heard = matches?.firstOrNull().orEmpty()
                        if (heard.isNotBlank() && WakePhraseMatcher.matchWakePhrase(heard).matched) {
                            // Wait briefly for full phrase unless it's a bare wake word
                            val m = WakePhraseMatcher.matchWakePhrase(heard)
                            if (m.trailingQuery.isEmpty()) {
                                stopRecognizerInternal()
                                wakeErrorStreak = 0
                                acquireWakeLock(90_000L)
                                applyTransition(stateMachine.onWakeSpeechHeard(heard))
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListeningActive = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val heard = matches?.firstOrNull().orEmpty().trim()

                        if (isWakeMode) {
                            wakeErrorStreak = 0
                            if (heard.isNotBlank() && WakePhraseMatcher.matchWakePhrase(heard).matched) {
                                acquireWakeLock(90_000L)
                                applyTransition(stateMachine.onWakeSpeechHeard(heard))
                            } else if (stateMachine.state == AssistantState.WAKE_LISTENING) {
                                scheduleRecognizerRestart(700L)
                            }
                        } else {
                            if (heard.isNotBlank()) {
                                applyTransition(stateMachine.onUserSpeech(heard))
                            } else if (System.currentTimeMillis() < listeningDeadlineMs) {
                                scheduleRecognizerRestart(350L)
                            } else {
                                applyTransition(stateMachine.onListeningSilence())
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        isListeningActive = false
                        if (isWakeMode) {
                            if (stateMachine.state != AssistantState.WAKE_LISTENING) return
                            wakeErrorStreak = (wakeErrorStreak + 1).coerceAtMost(6)
                            val delayMs = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH,
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 700L
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> return
                                else -> (900L * wakeErrorStreak).coerceAtMost(4000L)
                            }
                            scheduleRecognizerRestart(delayMs)
                        } else {
                            if (stateMachine.state != AssistantState.LISTENING) return
                            val remaining = listeningDeadlineMs - System.currentTimeMillis()
                            if (remaining > 1500L && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
                                scheduleRecognizerRestart(400L)
                            } else {
                                applyTransition(stateMachine.onListeningSilence())
                            }
                        }
                    }
                })

                val recognitionLang = when (prefs.languageMode) {
                    "hi-IN" -> "hi-IN"
                    else -> "en-IN"
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, recognitionLang)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, recognitionLang)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, isWakeMode)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                        if (isWakeMode) 1200L else 2200L
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        if (isWakeMode) 1000L else 1800L
                    )
                }
                recognizer.startListening(intent)
            } catch (_: Exception) {
                isListeningActive = false
                if (isWakeMode && stateMachine.state == AssistantState.WAKE_LISTENING) {
                    scheduleRecognizerRestart(2000L)
                } else {
                    applyTransition(stateMachine.onListeningSilence())
                }
            }
        }
    }

    private fun scheduleRecognizerRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun stopRecognizer() {
        mainHandler.post {
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizerInternal()
        }
    }

    private fun stopRecognizerInternal() {
        isListeningActive = false
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun openUrlInExternalApp(url: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(viewIntent)
        } catch (_: Exception) {
        }
    }

    private fun updateUiForState(state: AssistantState) {
        val status = when (state) {
            AssistantState.IDLE -> "Tap the sun or open Settings to begin"
            AssistantState.WAKE_LISTENING -> "Say \"Jayvis\" anytime — I'm right here"
            AssistantState.REMINDER_SPEAKING -> "Speaking your reminder…"
            AssistantState.LISTENING -> "Listening to you, Jaya…"
            AssistantState.THINKING -> "Thinking…"
            AssistantState.SPEAKING -> "Jayvis is speaking…"
            AssistantState.ERROR -> "Check connection or speech settings"
        }
        JayvisRuntimeBus.update {
            it.copy(
                state = state,
                statusText = status,
                activeReminder = stateMachine.activeReminder,
                serviceRunning = true
            )
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            if (activeWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                activeWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JayvisTalk:VoiceLoop")
            }
            activeWakeLock?.let { wl ->
                if (!wl.isHeld) wl.acquire(timeoutMs)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            activeWakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_SERVICE,
                "Jayvis Talk Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Jayvis Talk ready to speak reminders and listen hands-free"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val talkPi = PendingIntent.getService(
            this,
            101,
            Intent(this, JayvisVoiceService::class.java).apply { action = ACTION_START_CONVERSATION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_sun_notif)
            .setContentTitle("Jayvis Talk")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Talk Now", talkPi)
            .build()
    }

    private fun startForegroundSafe(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID_SERVICE,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID_SERVICE, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID_SERVICE, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_SERVICE, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        stopRecognizerInternal()
        tts.shutdown()
        releaseWakeLock()
        ioExecutor.shutdownNow()
        JayvisRuntimeBus.update { it.copy(serviceRunning = false) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_SERVICE = "jayvis_service_channel"
        const val NOTIF_ID_SERVICE = 2001

        const val ACTION_START_STANDBY = "com.jayvis.talk.ACTION_START_STANDBY"
        const val ACTION_START_CONVERSATION = "com.jayvis.talk.ACTION_START_CONVERSATION"
        const val ACTION_BARGE_IN = "com.jayvis.talk.ACTION_BARGE_IN"
        const val ACTION_STOP_AND_STANDBY = "com.jayvis.talk.ACTION_STOP_AND_STANDBY"
        const val ACTION_SPEAK_REMINDER = "com.jayvis.talk.ACTION_SPEAK_REMINDER"
        const val ACTION_SYNC_NOW = "com.jayvis.talk.ACTION_SYNC_NOW"
        const val ACTION_REFRESH_SETTINGS = "com.jayvis.talk.ACTION_REFRESH_SETTINGS"
    }
}
