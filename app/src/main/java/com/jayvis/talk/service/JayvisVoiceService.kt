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
import com.jayvis.talk.core.ListenLoopPolicy
import com.jayvis.talk.core.SystemPromptBuilder
import com.jayvis.talk.core.TranscriptPicker
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.ChatTurn
import com.jayvis.talk.data.GeminiClient
import com.jayvis.talk.data.GeminiResult
import com.jayvis.talk.data.SecurePrefs
import com.jayvis.talk.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Owns the whole hands-free loop: speak -> (short gap) -> listen -> think -> speak -> listen ...
 *
 * All SpeechRecognizer and TTS work happens on the main thread. Every recognizer session gets a
 * generation id; callbacks from an older (destroyed) session are ignored, so a late callback can
 * never kill or confuse the current session.
 */
class JayvisVoiceService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var prefs: SecurePrefs
    private lateinit var tts: AlarmTtsManager
    private lateinit var stateMachine: ConversationStateMachine
    private val gemini = GeminiClient()
    private val chatHistory = mutableListOf<ChatTurn>()

    private var speechRecognizer: SpeechRecognizer? = null
    private var sessionGeneration = 0
    private var sessionIsWake = false
    private var sessionHeardSpeech = false
    private var sessionLastPartial = ""
    private var sessionStartedAtMs = 0L

    private var activeWakeLock: PowerManager.WakeLock? = null
    private var errorStreak = 0
    private var silenceStartMs = 0L
    private var allowedSilenceMs = ListenLoopPolicy.CONVERSATION_SILENCE_MS
    private var todayReminders: List<DayReminder> = emptyList()
    private var geminiRequestId = 0

    private var pendingRestart: Runnable? = null
    private var pendingListenAfterSpeech: Runnable? = null
    private var watchdog: Runnable? = null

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
                    acquireWakeLock(180_000L)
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
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onStartConversation())
            }

            ACTION_BARGE_IN -> {
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onBargeIn())
            }

            ACTION_STOP_AND_STANDBY -> {
                tts.stop()
                stopRecognizerNow()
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
                    stopRecognizerNow()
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
                    cancelPendingListenAfterSpeech()
                    tts.stop()
                    stopRecognizerNow()
                }

                is AssistantAction.Speak -> {
                    cancelPendingListenAfterSpeech()
                    stopRecognizerNow()
                    JayvisRuntimeBus.update { it.copy(lastJayvisText = action.text) }
                    updateNotification("Speaking to you…")
                    tts.speak(
                        text = action.text,
                        preferredLanguage = prefs.languageMode,
                        boostAlarmVolume = action.boostAlarmVolume
                    ) {
                        // Wait a short gap so the speaker tail / audio focus release settles,
                        // then open the mic. No tap needed.
                        scheduleListenAfterSpeech()
                    }
                }

                is AssistantAction.StartListening -> {
                    cancelPendingListenAfterSpeech()
                    stopRecognizerNow()
                    allowedSilenceMs = if (stateMachine.listeningAfterReminder) {
                        ListenLoopPolicy.REMINDER_LISTEN_MS
                    } else {
                        ListenLoopPolicy.CONVERSATION_SILENCE_MS
                    }
                    silenceStartMs = System.currentTimeMillis()
                    errorStreak = 0
                    acquireWakeLock(120_000L)
                    updateNotification("Listening to you…")
                    beginSession(isWakeMode = false)
                }

                is AssistantAction.StartWakeListening -> {
                    cancelPendingListenAfterSpeech()
                    releaseWakeLock()
                    if (hasMicPermission()) {
                        updateNotification("Walking with you • Say \"Jayvis\" anytime")
                        scheduleRestart(ListenLoopPolicy.POST_TTS_GAP_MS)
                    } else {
                        updateNotification("Grant mic permission to talk hands-free")
                        setLastError("Microphone permission missing")
                    }
                }

                is AssistantAction.SendToLlm -> {
                    stopRecognizerNow()
                    JayvisRuntimeBus.update { it.copy(lastUserText = action.userText) }
                    updateNotification("Thinking…")
                    sendToGemini(action.userText)
                }

                is AssistantAction.OpenUrl -> {
                    openUrlInExternalApp(action.url)
                }

                is AssistantAction.GoIdle -> {
                    stopRecognizerNow()
                    releaseWakeLock()
                    updateNotification("Jayvis is ready • Open the app to talk")
                }
            }
        }
    }

    private fun scheduleListenAfterSpeech() {
        cancelPendingListenAfterSpeech()
        val r = Runnable {
            pendingListenAfterSpeech = null
            applyTransition(stateMachine.onTtsFinished())
        }
        pendingListenAfterSpeech = r
        mainHandler.postDelayed(r, ListenLoopPolicy.POST_TTS_GAP_MS)
    }

    private fun cancelPendingListenAfterSpeech() {
        pendingListenAfterSpeech?.let { mainHandler.removeCallbacks(it) }
        pendingListenAfterSpeech = null
    }

    private fun sendToGemini(userText: String) {
        val apiKey = prefs.apiKey
        val model = prefs.modelName
        val lang = prefs.languageMode
        val remindersSnapshot = todayReminders
        val activeRem = stateMachine.activeReminder
        val historySnapshot = synchronized(chatHistory) { chatHistory.toList() }
        val requestId = ++geminiRequestId

        ioExecutor.execute {
            val result = try {
                val systemPrompt = SystemPromptBuilder.build(
                    currentTimeLabel = CalendarSyncManager.currentTimeLabel(),
                    todayReminders = remindersSnapshot,
                    preferredLanguage = lang,
                    activeReminderContext = activeRem
                )
                gemini.generateReply(
                    apiKey = apiKey,
                    model = model,
                    systemPrompt = systemPrompt,
                    history = historySnapshot,
                    userMessage = userText
                )
            } catch (e: Exception) {
                GeminiResult.Failure(
                    friendlyMessage = "Sorry Jaya, I couldn't reach the internet. Please try again.",
                    detail = "Gemini exception: " + (e.message ?: e.javaClass.simpleName)
                )
            }
            mainHandler.post {
                if (requestId != geminiRequestId) return@post
                if (stateMachine.state != AssistantState.THINKING) return@post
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
                        setLastError(result.detail.ifBlank { result.friendlyMessage })
                        // Always speak the problem, then listen again.
                        applyTransition(stateMachine.onLlmError(result.friendlyMessage))
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- recognizer

    private fun beginSession(isWakeMode: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { beginSession(isWakeMode) }
            return
        }
        cancelPendingRestart()
        if (!hasMicPermission()) {
            JayvisRuntimeBus.update {
                it.copy(state = AssistantState.IDLE, statusText = "Microphone permission needed")
            }
            setLastError("Microphone permission missing")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            JayvisRuntimeBus.update {
                it.copy(state = AssistantState.ERROR, statusText = "Speech recognition unavailable on this phone")
            }
            setLastError("Speech recognition service unavailable (Google app / speech services)")
            return
        }

        destroyRecognizer()
        val generation = ++sessionGeneration
        sessionIsWake = isWakeMode
        sessionHeardSpeech = false
        sessionLastPartial = ""
        sessionStartedAtMs = System.currentTimeMillis()

        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(SessionListener(generation))
            recognizer.startListening(buildRecognizerIntent())
            armWatchdog(generation)
        } catch (e: Exception) {
            setLastError("Could not start listening: " + (e.message ?: e.javaClass.simpleName))
            destroyRecognizer()
            scheduleRestart(1500L)
        }
    }

    private inner class SessionListener(private val generation: Int) : RecognitionListener {
        private fun stale() = generation != sessionGeneration

        override fun onReadyForSpeech(params: Bundle?) {
            if (stale()) return
            if (!sessionIsWake) {
                JayvisRuntimeBus.update { it.copy(statusText = "Listening to you, Jaya…") }
            }
        }

        override fun onBeginningOfSpeech() {
            if (stale()) return
            sessionHeardSpeech = true
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (stale()) return
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val heard = matches?.firstOrNull()?.trim().orEmpty()
            if (heard.isEmpty()) return
            sessionLastPartial = heard
            sessionHeardSpeech = true
            if (sessionIsWake) {
                // Don't act on partial wake results: "Jayvis" may be followed by a question.
                // The final result decides, so the question is never cut off.
            } else {
                JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
            }
        }

        override fun onResults(results: Bundle?) {
            if (stale()) return
            cancelWatchdog()
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (sessionIsWake) {
                errorStreak = 0
                val wake = TranscriptPicker.pickWake(matches, sessionLastPartial)
                destroyRecognizer()
                if (wake != null) {
                    acquireWakeLock(120_000L)
                    applyTransition(stateMachine.onWakeSpeechHeard(wake))
                } else if (stateMachine.state == AssistantState.WAKE_LISTENING) {
                    scheduleRestart(300L)
                }
            } else {
                val heard = TranscriptPicker.pick(matches, sessionLastPartial)
                destroyRecognizer()
                if (heard.isNotBlank()) {
                    errorStreak = 0
                    applyTransition(stateMachine.onUserSpeech(heard))
                } else {
                    handleConversationEnd(null)
                }
            }
        }

        override fun onError(error: Int) {
            if (stale()) return
            cancelWatchdog()
            destroyRecognizer()
            if (ListenLoopPolicy.isNoteworthyError(error)) {
                setLastError("Mic: " + ListenLoopPolicy.errorName(error))
            }
            if (sessionIsWake) {
                if (stateMachine.state != AssistantState.WAKE_LISTENING) return
                if (ListenLoopPolicy.onWakeSessionError(error) == ListenLoopPolicy.Decision.STOP_PERMISSION) {
                    setLastError("Microphone permission missing")
                    return
                }
                if (error == ListenLoopPolicy.ERROR_NO_MATCH || error == ListenLoopPolicy.ERROR_SPEECH_TIMEOUT) {
                    errorStreak = 0
                } else {
                    errorStreak = (errorStreak + 1).coerceAtMost(6)
                }
                scheduleRestart(ListenLoopPolicy.restartDelayMs(error, errorStreak))
            } else {
                if (stateMachine.state != AssistantState.LISTENING) return
                // Some engines deliver the words only as partial results and then report NO_MATCH.
                val partial = sessionLastPartial.trim()
                if (partial.isNotBlank() && sessionHeardSpeech &&
                    (error == ListenLoopPolicy.ERROR_NO_MATCH || error == ListenLoopPolicy.ERROR_SPEECH_TIMEOUT)
                ) {
                    errorStreak = 0
                    applyTransition(stateMachine.onUserSpeech(partial))
                    return
                }
                if (error == ListenLoopPolicy.ERROR_NO_MATCH || error == ListenLoopPolicy.ERROR_SPEECH_TIMEOUT) {
                    errorStreak = 0
                } else {
                    errorStreak = (errorStreak + 1).coerceAtMost(6)
                }
                handleConversationEnd(error)
            }
        }
    }

    private fun handleConversationEnd(errorCode: Int?) {
        if (stateMachine.state != AssistantState.LISTENING) return
        val silenceMs = System.currentTimeMillis() - silenceStartMs
        when (ListenLoopPolicy.onConversationSessionEnded(errorCode, silenceMs, allowedSilenceMs, sessionHeardSpeech)) {
            ListenLoopPolicy.Decision.RESTART -> {
                if (sessionHeardSpeech) {
                    // She spoke (even if nothing was understood): restart the silence budget.
                    silenceStartMs = System.currentTimeMillis()
                }
                val delay = if (errorCode == null) 250L else ListenLoopPolicy.restartDelayMs(errorCode, errorStreak)
                scheduleRestart(delay)
            }
            ListenLoopPolicy.Decision.END_TURN -> {
                applyTransition(stateMachine.onListeningSilence())
            }
            ListenLoopPolicy.Decision.STOP_PERMISSION -> {
                setLastError("Microphone permission missing")
                applyTransition(stateMachine.onListeningSilence())
            }
        }
    }

    private fun buildRecognizerIntent(): Intent {
        val primary = if (prefs.languageMode == "hi-IN") "hi-IN" else "en-IN"
        val secondary = if (primary == "hi-IN") "en-IN" else "hi-IN"
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, primary)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, primary)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf(secondary))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Give her time to start and to pause mid-sentence.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        cancelPendingRestart()
        val r = Runnable {
            pendingRestart = null
            when (stateMachine.state) {
                AssistantState.WAKE_LISTENING -> beginSession(isWakeMode = true)
                AssistantState.LISTENING -> {
                    val silenceMs = System.currentTimeMillis() - silenceStartMs
                    if (silenceMs < allowedSilenceMs + 4_000L) {
                        beginSession(isWakeMode = false)
                    } else {
                        applyTransition(stateMachine.onListeningSilence())
                    }
                }
                else -> {}
            }
        }
        pendingRestart = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    /** If a session never calls back (stuck recognizer), restart it. */
    private fun armWatchdog(generation: Int) {
        cancelWatchdog()
        val r = Runnable {
            watchdog = null
            if (generation != sessionGeneration) return@Runnable
            val st = stateMachine.state
            if (st != AssistantState.LISTENING && st != AssistantState.WAKE_LISTENING) return@Runnable
            setLastError("Mic: recognizer did not respond, restarting")
            destroyRecognizer()
            if (st == AssistantState.LISTENING) handleConversationEnd(ListenLoopPolicy.ERROR_CLIENT)
            else scheduleRestart(500L)
        }
        watchdog = r
        mainHandler.postDelayed(r, 25_000L)
    }

    private fun cancelWatchdog() {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
    }

    private fun stopRecognizerNow() {
        cancelPendingRestart()
        cancelWatchdog()
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        sessionGeneration++ // invalidate callbacks from the old session
        val r = speechRecognizer ?: return
        speechRecognizer = null
        try {
            r.cancel()
        } catch (_: Exception) {
        }
        try {
            r.destroy()
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun openUrlInExternalApp(url: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(viewIntent)
        } catch (e: Exception) {
            setLastError("Could not open link: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun updateUiForState(state: AssistantState) {
        val status = when (state) {
            AssistantState.IDLE -> "Ready • say \"Jayvis\" or open the app"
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

    private fun setLastError(message: String) {
        val time = SimpleDateFormat("h:mm:ss a", Locale.ENGLISH).format(Date())
        JayvisRuntimeBus.update { it.copy(lastError = time + " • " + message) }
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
        cancelPendingListenAfterSpeech()
        stopRecognizerNow()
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
