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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.jayvis.talk.core.MicTrail
import com.jayvis.talk.core.EngineRotation
import com.jayvis.talk.core.SilentMicDetector
import com.jayvis.talk.core.RecognizerBackend
import com.jayvis.talk.core.RecognizerRecovery
import android.speech.RecognizerIntent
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
    private val requestExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "Jayvis-Request").apply { isDaemon = true }
    }
    private var requestWatchdog: Runnable? = null
    private var consentDeadline: Runnable? = null
    private var consentDeadlineAt = 0L
    private var consentSpeechStarted = false
    private var halted = false
    private var destroyed = false
    private var offAnnouncement = false
    private var enrolling = false
    private var enrollmentId = 0
    private val enrollmentSamples = mutableListOf<FloatArray>()
    private val reminderQueue = ArrayDeque<DayReminder>()

    private fun isPoweredOff() = com.jayvis.talk.data.AssistantControl.isOff(this)

    private lateinit var prefs: SecurePrefs
    private lateinit var tts: AlarmTtsManager
    private lateinit var stateMachine: ConversationStateMachine
    private val gemini by lazy { GeminiClient(applicationContext) }
    private val chatHistory = mutableListOf<ChatTurn>()

    private val recovery = RecognizerRecovery()
    private val trail = MicTrail()
    private val engines = EngineRotation()
    private val silentMic = SilentMicDetector()
    private var silentWarningsSpoken = false
    private var silentRotations = 0
    private var sessionReady = false
    private var silenceClockStarted = false
    private var lastSpeechAtMs = 0L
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
        BeepSilencer.restore(this)
        tts = AlarmTtsManager(this)
        stateMachine = ConversationStateMachine(
            alwaysListenInForeground = prefs.alwaysListenInApp,
            wakePhraseEnabled = prefs.wakePhraseEnabled
        )
        ensureNotificationChannel()
        startForegroundSafe("Walking with you • Ready")
        BluetoothAudio.start(this)
        BluetoothAudio.onChanged = {
            val route = BluetoothAudio.description
            if (route != lastRouteDescription) {
                lastRouteDescription = route
                publishTrail()
            }
        }
        DirectAudioController.unblock()

        ioExecutor.execute {
            todayReminders = CalendarSyncManager.syncTodayReminders(this, prefs)
            ReminderScheduler.scheduleTodayReminders(this, todayReminders)
            ReminderScheduler.scheduleCalendarSyncs(this)
            JayvisRuntimeBus.update {
                it.copy(
                    todayReminders = todayReminders,
                    serviceRunning = !halted
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        if (intent?.action == ACTION_TURN_OFF) {
            powerOff()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TURN_ON) {
            com.jayvis.talk.data.AssistantControl.setOff(this, false)
            if (halted || offAnnouncement) {
                offAnnouncement = false
                halted = false
                tts.stop()
                cancelPendingListenAfterSpeech()
                DirectAudioController.unblock()
                BluetoothAudio.start(this)
                BluetoothAudio.onChanged = { publishTrail() }
            }
            lastRouteDescription = ""
            startForegroundSafe("Walking with you • Ready")
            recovery.reset()
            engines.reset()
            applyTransition(stateMachine.returnToStandby())
            return START_STICKY
        }

        if (isPoweredOff()) {
            if (intent?.action == ACTION_SPEAK_REMINDER) {
                val reminder = reminderFrom(intent)
                if (reminder != null && reminder.isClassAnnouncement) {
                    speakReminderWhileOff(reminder)
                } else {
                    if (reminder != null) showReminderCard(reminder)
                    if (!offAnnouncement) powerOff(save = false)
                }
                return START_NOT_STICKY
            }
            if (intent?.action == ACTION_STOP_AND_STANDBY) {
                powerOff(save = false)
                return START_NOT_STICKY
            }
            if (offAnnouncement) return START_NOT_STICKY
            powerOff(save = false)
            return START_NOT_STICKY
        }

        if (halted) {
            // The user may have turned Jayvis on from the UI before this instance was destroyed.
            halted = false
            DirectAudioController.unblock()
            BluetoothAudio.start(this)
            BluetoothAudio.onChanged = { publishTrail() }
            startForegroundSafe("Walking with you • Ready")
        }

        if (enrolling) {
            when (intent?.action) {
                ACTION_CANCEL_ENROLLMENT -> {
                    cancelEnrollment("Voice learning cancelled. Previous voice profile kept.")
                    applyTransition(stateMachine.returnToStandby())
                    return START_STICKY
                }
                ACTION_SPEAK_REMINDER -> cancelEnrollment("Voice learning interrupted by a reminder. Previous voice profile kept.")
                ACTION_START_CONVERSATION, ACTION_BARGE_IN, ACTION_STOP_AND_STANDBY, ACTION_TEST_MIC ->
                    cancelEnrollment("Voice learning cancelled. Previous voice profile kept.")
                else -> return START_STICKY
            }
        }

        if (intent?.action == ACTION_ENROLL) {
            startEnrollment()
            return START_STICKY
        }
        if (intent?.action == ACTION_CANCEL_ENROLLMENT) return START_STICKY

        if (intent?.getBooleanExtra(EXTRA_FROM_VISIBLE_APP, false) == true && hasMicPermission()) {
            startForegroundSafe("Walking with you • Ready")
        }
        stateMachine.alwaysListenInForeground = prefs.alwaysListenInApp
        stateMachine.wakePhraseEnabled = prefs.wakePhraseEnabled

        if (micTesting) {
            when (intent?.action) {
                ACTION_SPEAK_REMINDER, ACTION_START_CONVERSATION, ACTION_BARGE_IN, ACTION_STOP_AND_STANDBY -> {
                    cancelMicTest()
                    JayvisRuntimeBus.update { it.copy(micTest = "Mic test stopped") }
                }
                else -> return START_STICKY
            }
        }

        when (intent?.action) {
            ACTION_TEST_MIC -> startMicTest()

            ACTION_SPEAK_REMINDER -> {
                if (recovery.paused) {
                    recovery.reset()
                    engines.reset()
                }
                val reminder = reminderFrom(intent)
                if (reminder != null) deliverReminder(reminder)
            }

            ACTION_START_CONVERSATION -> {
                preserveInterruptedConsent()
                if (recovery.paused) {
                    recovery.reset()
                    engines.reset()
                }
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onStartConversation())
            }

            ACTION_BARGE_IN -> {
                preserveInterruptedConsent()
                if (recovery.paused) {
                    recovery.reset()
                    engines.reset()
                }
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onBargeIn())
            }

            ACTION_STOP_AND_STANDBY -> {
                preserveInterruptedConsent()
                speechGeneration++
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
                preserveInterruptedConsent()
                stateMachine.alwaysListenInForeground = prefs.alwaysListenInApp
                stateMachine.wakePhraseEnabled = prefs.wakePhraseEnabled
                if (stateMachine.state == AssistantState.IDLE || stateMachine.state == AssistantState.WAKE_LISTENING ||
                    stateMachine.state == AssistantState.LISTENING) {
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
        if (halted || destroyed || isPoweredOff()) return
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
                    val speakingGeneration = ++speechGeneration
                    updateNotification("Speaking to you…")
                    BeepSilencer.restore(this)
                    tts.speak(
                        text = action.text,
                        preferredLanguage = if (action.text == com.jayvis.talk.core.VoiceRules.OPENER) "en-IN" else prefs.languageMode,
                        boostAlarmVolume = action.boostAlarmVolume
                    ) {
                        if (!halted && !destroyed && speakingGeneration == speechGeneration) {
                            // Wait a short gap so the speaker tail / audio focus release settles,
                            // then open the mic. No tap needed.
                            scheduleListenAfterSpeech()
                        }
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
                    if (stateMachine.awaitingConsent != null) {
                        allowedSilenceMs = com.jayvis.talk.core.VoiceRules.CONSENT_LISTEN_MS
                    }
                    silenceStartMs = SystemClock.elapsedRealtime()
                    silenceClockStarted = false
                    errorStreak = 0
                    directWaitedMs = 0L
                    acquireWakeLock(120_000L)
                    updateNotification("Listening to you…")
                    beginSession(isWakeMode = false)
                }

                is AssistantAction.StartWakeListening -> {
                    cancelPendingListenAfterSpeech()
                    stopRecognizerNow()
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
                    if (com.jayvis.talk.core.VoiceRules.isOffCommand(action.userText)) {
                        powerOff()
                        return
                    }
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
                    DirectAudioController.close()
                    releaseWakeLock()
                    updateNotification("Jayvis is ready • Open the app to talk")
                }
            }
        }
        if (reminderQueue.isNotEmpty() &&
            (transition.newState == AssistantState.WAKE_LISTENING || transition.newState == AssistantState.IDLE)
        ) {
            val next = reminderQueue.removeFirst()
            mainHandler.postDelayed({
                if (!halted && !destroyed && !isPoweredOff() && !enrolling && !micTesting) deliverReminder(next)
                else showReminderCard(next)
            }, 700L)
        }
    }

    private var speechGeneration = 0
    private var lastRouteDescription = ""

    private fun reminderFrom(intent: Intent): DayReminder? {
        val text = intent.getStringExtra(ReminderReceiver.EXTRA_TEXT).orEmpty()
        if (text.isBlank()) return null
        return DayReminder(
            intent.getIntExtra(ReminderReceiver.EXTRA_HOUR, 0),
            intent.getIntExtra(ReminderReceiver.EXTRA_MINUTE, 0),
            text,
            intent.getStringExtra(ReminderReceiver.EXTRA_URL)
        )
    }

    private fun showReminderCard(reminder: DayReminder) {
        ReminderReceiver().showFullScreenReminderNotification(
            this, reminder.hour, reminder.minute, reminder.text, reminder.url
        )
    }

    private fun deliverReminder(reminder: DayReminder) {
        val busy = stateMachine.awaitingConsent != null ||
            stateMachine.state == AssistantState.REMINDER_SPEAKING
        if (busy && !reminder.isClassAnnouncement) {
            reminderQueue.addLast(reminder)
            return
        }
        if (busy && reminder.isClassAnnouncement) {
            stateMachine.takeConsentReminder()?.let { reminderQueue.addLast(it) }
        }
        cancelConsentTimer()
        cancelRequestWatchdog()
        acquireWakeLock(180_000L)
        val transition = stateMachine.onProactiveReminder(reminder)
        JayvisRuntimeBus.update {
            it.copy(
                activeReminder = reminder,
                lastJayvisText = if (stateMachine.awaitingConsent != null)
                    com.jayvis.talk.core.VoiceRules.OPENER else reminder.spokenText,
                serviceRunning = true
            )
        }
        consentSpeechStarted = false
        applyTransition(transition)
    }

    private fun cancelConsentTimer() {
        consentDeadline?.let { mainHandler.removeCallbacks(it) }
        consentDeadline = null
        consentDeadlineAt = 0L
    }

    private var consentStartedAt = 0L

    private fun startConsentTimer() {
        if (consentDeadline != null || stateMachine.awaitingConsent == null) return
        consentStartedAt = SystemClock.elapsedRealtime()
        consentDeadlineAt = SystemClock.elapsedRealtime() + com.jayvis.talk.core.VoiceRules.CONSENT_LISTEN_MS
        acquireWakeLock(60_000L)
        val tick = object : Runnable {
            override fun run() {
                if (halted || destroyed || stateMachine.awaitingConsent == null) {
                    consentDeadline = null
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now >= consentDeadlineAt) {
                    consentDeadline = null
                    consentToNotification()
                    return
                }
                mainHandler.postDelayed(this, minOf(500L, consentDeadlineAt - now))
                consentDeadline = this
            }
        }
        consentDeadline = tick
        mainHandler.postDelayed(tick, 500L)
    }

    private fun consentToNotification(message: String? = null) {
        val reminder = stateMachine.takeConsentReminder() ?: return
        cancelConsentTimer()
        cancelRequestWatchdog()
        cancelPendingListenAfterSpeech()
        stopRecognizerNow()
        showReminderCard(reminder)
        JayvisRuntimeBus.update {
            it.copy(lastJayvisText = reminder.spokenText)
        }
        applyTransition(stateMachine.dismissReminder())
        if (message != null) setLastError(message)
    }

    private fun handleConsentAudio(result: GeminiResult) {
        val reminder = stateMachine.awaitingConsent ?: return
        if (result is GeminiResult.Failure) {
            consentToNotification(result.detail.ifBlank { result.friendlyMessage })
            return
        }
        val raw = (result as GeminiResult.Success).reply
        val heard = com.jayvis.talk.core.AudioPrompt.parseOrNull(raw) { json ->
            try {
                val o = org.json.JSONObject(json)
                com.jayvis.talk.core.AudioReply(o.optString("transcript", ""), o.optString("reply", ""))
            } catch (_: Exception) { null }
        }?.transcript.orEmpty()
        handleConsentText(heard, reminder)
    }

    private fun handleConsentText(heard: String, reminder: DayReminder) {
        if (heard.isNotBlank() && com.jayvis.talk.core.VoiceRules.isOffCommand(heard)) {
            showReminderCard(reminder)
            stateMachine.takeConsentReminder()
            powerOff()
            return
        }
        when (com.jayvis.talk.core.VoiceRules.consent(heard)) {
            com.jayvis.talk.core.Consent.YES -> {
                cancelConsentTimer()
                stateMachine.takeConsentReminder()
                JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
                applyTransition(stateMachine.onReminderTriggered(reminder))
            }
            com.jayvis.talk.core.Consent.NO -> {
                cancelConsentTimer()
                cancelRequestWatchdog()
                stateMachine.takeConsentReminder()
                stopRecognizerNow()
                ReminderScheduler.scheduleSnooze(this, reminder)
                ReminderReceiver.dismiss(this)
                JayvisRuntimeBus.update {
                    it.copy(lastUserText = heard, lastJayvisText = "I'll ask again in 10 minutes.")
                }
                applyTransition(stateMachine.dismissReminder())
            }
            com.jayvis.talk.core.Consent.UNKNOWN -> continueConsentListening()
        }
    }

    private fun continueConsentListening() {
        if (stateMachine.awaitingConsent == null) return
        if (consentDeadlineAt > 0L && SystemClock.elapsedRealtime() >= consentDeadlineAt) {
            consentToNotification()
            return
        }
        applyTransition(stateMachine.onDirectAudioUnclear())
        scheduleRestart(300L)
    }

    /** Preserve an unanswered reminder when the user interrupts the permission question. */
    private fun preserveInterruptedConsent() {
        val pending = stateMachine.takeConsentReminder() ?: return
        cancelConsentTimer()
        showReminderCard(pending)
    }

    private fun speakReminderWhileOff(reminder: DayReminder) {
        DirectAudioController.block()
        halted = false
        offAnnouncement = true
        cancelPendingListenAfterSpeech()
        acquireWakeLock(120_000L)
        BluetoothAudio.start(this)
        startForegroundSafe("Class announcement • Jayvis is off")
        JayvisRuntimeBus.update {
            it.copy(
                lastJayvisText = reminder.spokenText,
                statusText = "Jayvis is off • Microphone is off",
                activeReminder = reminder
            )
        }
        tts.speak(
            text = reminder.spokenText,
            preferredLanguage = prefs.languageMode,
            boostAlarmVolume = true
        ) {
            if (isPoweredOff() && !destroyed) powerOff(save = false)
        }
    }

    private fun powerOff(save: Boolean = true) {
        if (save) com.jayvis.talk.data.AssistantControl.setOff(this, true)
        stateMachine.takeConsentReminder()?.let { showReminderCard(it) }
        while (reminderQueue.isNotEmpty()) showReminderCard(reminderQueue.removeFirst())
        halted = true
        offAnnouncement = false
        enrolling = false
        enrollmentId++
        speechGeneration++
        cancelConsentTimer()
        cancelRequestWatchdog()
        cancelPendingListenAfterSpeech()
        cancelMicTest()
        tts.stop()
        stopRecognizerNow()
        DirectAudioController.block()
        cancelGemini()
        BluetoothAudio.stop()
        BeepSilencer.restore(this)
        stateMachine.dismissReminder()
        releaseWakeLock()
        JayvisRuntimeBus.update {
            it.copy(
                state = AssistantState.IDLE,
                statusText = "Jayvis is off • Microphone is off",
                serviceRunning = false,
                micTrail = "Off • Microphone released",
                enrollment = ""
            )
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
    }

    private var geminiCreated = false

    private fun cancelGemini() {
        if (geminiCreated) try { gemini.cancelActive() } catch (_: Exception) {}
    }

    private fun scheduleListenAfterSpeech() {
        cancelPendingListenAfterSpeech()
        val r = Runnable {
            pendingListenAfterSpeech = null
            if (halted || destroyed || isPoweredOff()) return@Runnable
            if (offAnnouncement) return@Runnable
            val transition = stateMachine.onTtsFinished()
            applyTransition(transition)
            if (stateMachine.awaitingConsent != null && stateMachine.state == AssistantState.LISTENING) {
                startConsentTimer()
            }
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

        armRequestWatchdog(requestId, false)
        runRequest({
            try {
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
                    friendlyMessage = "Something went wrong in Jayvis while preparing the Gemini request.",
                    detail = "App error: " + com.jayvis.talk.core.GeminiSupport.redact(
                        e.javaClass.simpleName + ": " + (e.message ?: ""),
                        com.jayvis.talk.core.GeminiSupport.cleanKey(apiKey)
                    ).take(120)
                )
            }
        }, { result ->

                if (requestId != geminiRequestId) return@runRequest
                cancelRequestWatchdog()
                if (stateMachine.state != AssistantState.THINKING) return@runRequest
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
                        // Always speak the problem, then return to standby.
                        applyTransition(stateMachine.onLlmError(result.friendlyMessage))
                    }
                }
        })
    }

    private val wakeGate = com.jayvis.talk.core.WakeGate()
    private var directFailures = 0
    private var wakeFailures = 0
    private var directWaitedMs = 0L
    private var directStartedMs = 0L
    private var directSpeechAtMs = 0L

    private fun beginDirectSession(isWakeMode: Boolean) {
        if (halted || destroyed || isPoweredOff()) return
        recovery.reset()
        if (!hasMicPermission()) {
            setLastError("Microphone permission missing")
            showPaused()
            return
        }
        if (prefs.apiKey.isBlank()) {
            setLastError("Missing API key")
            applyTransition(stateMachine.onListeningPaused())
            val msg = "Jaya, please paste your free Gemini key in Settings first so I can answer you."
            JayvisRuntimeBus.update { it.copy(statusText = msg) }
            if (!isWakeMode) {
                JayvisRuntimeBus.update { it.copy(lastJayvisText = msg) }
                tts.speak(text = msg, preferredLanguage = "en-IN", boostAlarmVolume = false) {}
            }
            return
        }
        if (isWakeMode) {
            val wait = wakeGate.remainingMs(SystemClock.elapsedRealtime())
            if (wait > 0L) {
                scheduleRestart(wait)
                return
            }
        }
        val generation = ++sessionGeneration
        sessionIsWake = isWakeMode
        sessionHeardSpeech = false
        sessionLastPartial = ""
        startsTrail(isWakeMode)
        updateListeningStatus(false)

        val remaining = (allowedSilenceMs - directWaitedMs).coerceAtLeast(1000L)
        val listener = object : DirectAudioController.Callbacks {
            private fun stale() = generation != sessionGeneration

            override fun onStarted(description: String) {
                if (stale()) return
                val parts = description.split("\n", limit = 2)
                if (!sessionReady) directStartedMs = SystemClock.elapsedRealtime()
                trail.updateBackend(parts[0])
                if (parts.size > 1) trail.setNote(parts[1])
                sessionReady = true
                trail.add("ready")
                publishTrail()
                updateListeningStatus(true)
            }

            override fun onLevel(level: Int) {
                if (stale()) return
                JayvisRuntimeBus.updateLevel(level)
                if (level > 0) directFailures = 0
            }

            override fun onSpeechStart() {
                if (stale()) return
                sessionHeardSpeech = true
                if (stateMachine.awaitingConsent != null && consentDeadlineAt > 0L) {
                    consentDeadlineAt = maxOf(
                        consentDeadlineAt,
                        minOf(consentStartedAt + 28_000L, SystemClock.elapsedRealtime() + 6000L)
                    )
                }
                directSpeechAtMs = SystemClock.elapsedRealtime()
                if (!isWakeMode) directWaitedMs += maxOf(0L, directSpeechAtMs - directStartedMs)
                trail.add("hearing")
                publishTrail()
                val err = JayvisRuntimeBus.snapshot.lastError
                if (err.contains(com.jayvis.talk.core.AudioVad.NO_SOUND_MESSAGE) ||
                    err.contains(DirectAudioController.SILENCED_MESSAGE)) {
                    JayvisRuntimeBus.update { it.copy(lastError = "") }
                    directWarningAt = 0L
                }
            }

            override fun onLevelStats(description: String) {
                if (stale()) return
                trail.updateBackend(description)
                publishTrail()
            }

            override fun onSilenced(message: String) {
                if (stale()) return
                setLastError(message)
                JayvisRuntimeBus.update { it.copy(statusText = message) }
            }

            override fun onSilentMic() {
                if (stale()) return
                warnDirectSilentMic()
            }

            override fun onTimeout() {
                if (stale()) return
                endSessionCallbacks()
                trail.add("quiet")
                publishTrail()
                if (stateMachine.awaitingConsent != null) {
                    continueConsentListening()
                    return
                }
                if (stateMachine.state == AssistantState.LISTENING) {
                    applyTransition(stateMachine.onListeningSilence())
                }
            }

            override fun onUtterance(wav: ByteArray) {
                if (stale()) return
                endSessionCallbacks()
                if (!isWakeMode) applyTransition(stateMachine.onDirectAudioCaptured())
                if (stateMachine.awaitingConsent != null && consentDeadlineAt > 0L) {
                    consentDeadlineAt = maxOf(consentDeadlineAt, SystemClock.elapsedRealtime() + 36_000L)
                }
                if (com.jayvis.talk.data.SpeakerVerifier.enabled(this@JayvisVoiceService)) {
                    verifyAndForward(wav, isWakeMode)
                } else {
                    forwardAudio(wav, isWakeMode)
                }
            }

            override fun onError(message: String) {
                if (stale()) return
                endSessionCallbacks()
                directFailures++
                setLastError("Microphone: " + message)
                trail.add("error")
                publishTrail()
                if (directFailures < 3) {
                    scheduleRestart(1000L * directFailures)
                } else {
                    directFailures = 0
                    if (isWakeMode) {
                        scheduleRestart(60_000L)
                    } else {
                        applyTransition(stateMachine.onListeningPaused())
                        JayvisRuntimeBus.update { it.copy(statusText = "Microphone stopped: " + message) }
                    }
                }
            }
        }
        sessionReady = false
        val recorderWait = RecognizerController.cooldownRemainingMs()
        val arm = Runnable {
            pendingRestart = null
            if (generation != sessionGeneration) return@Runnable
            DirectAudioController.start(this, isWakeMode, remaining, listener)
            cancelWatchdog()
            val monitor = object : Runnable {
                override fun run() {
                    if (generation != sessionGeneration) return
                    val now = SystemClock.elapsedRealtime()
                    val notReady = !sessionReady && now - sessionStartedAtMs >
                        (if (BluetoothAudio.bluetooth) 14000L else 6000L)
                    val conversationStuck = !isWakeMode && sessionReady &&
                        now - directStartedMs > remaining + com.jayvis.talk.core.AudioVad.MAX_UTTERANCE_MS + 15000L
                    if (notReady || conversationStuck) {
                        destroyRecognizer()
                        DirectAudioController.close()
                        warnDirectSilentMic(force = true)
                        return
                    }
                    watchdog = this
                    mainHandler.postDelayed(this, 1000L)
                }
            }
            sessionStartedAtMs = SystemClock.elapsedRealtime()
            watchdog = monitor
            mainHandler.postDelayed(monitor, 1000L)
        }
        if (recorderWait > 0L) {
            pendingRestart = arm
            mainHandler.postDelayed(arm, recorderWait)
        } else {
            arm.run()
        }
    }

    private var micTesting = false
    private var micTestId = 0
    private var micTestPlayer: android.media.MediaPlayer? = null
    private var directWarningAt = 0L

    private fun warnDirectSilentMic(force: Boolean = false) {
        if (halted || destroyed || isPoweredOff()) return
        if (stateMachine.awaitingConsent != null) {
            consentToNotification(com.jayvis.talk.core.AudioVad.NO_SOUND_MESSAGE)
            return
        }
        val existing = JayvisRuntimeBus.snapshot.lastError
        val message = if (existing.contains(DirectAudioController.SILENCED_MESSAGE)) {
            existing.substringAfter(" • ", existing)
        } else {
            com.jayvis.talk.core.AudioVad.NO_SOUND_MESSAGE
        }
        setLastError(message)
        trail.add("no sound")
        publishTrail()

        val now = SystemClock.elapsedRealtime()
        if (!force && directWarningAt != 0L && now - directWarningAt < 60_000L) {
            JayvisRuntimeBus.update { it.copy(statusText = message) }
            return
        }
        directWarningAt = now
        stopRecognizerNow()
        cancelPendingListenAfterSpeech()
        stateMachine.onSilentMicWarning()
        updateUiForState(stateMachine.state)
        JayvisRuntimeBus.update { it.copy(statusText = message, lastJayvisText = message) }
        tts.speak(text = message, preferredLanguage = "en-IN", boostAlarmVolume = false) {
            cancelPendingListenAfterSpeech()
            val r = Runnable {
                pendingListenAfterSpeech = null
                if (!micTesting) applyTransition(stateMachine.onSilentMicWarningFinished())
            }
            pendingListenAfterSpeech = r
            mainHandler.postDelayed(r, ListenLoopPolicy.POST_TTS_GAP_MS)
        }
    }

    private fun startMicTest() {
        if (micTesting) return
        preserveInterruptedConsent()
        speechGeneration++
        cancelPendingListenAfterSpeech()
        tts.stop()
        stopRecognizerNow()
        stateMachine.returnToStandby()
        if (!hasMicPermission()) {
            JayvisRuntimeBus.update { it.copy(micTest = "Microphone permission missing") }
            applyTransition(stateMachine.returnToStandby())
            return
        }
        micTesting = true
        val id = ++micTestId
        acquireWakeLock(30_000L)
        JayvisRuntimeBus.update { it.copy(micTest = "Testing mic: speak now for 3 seconds…", statusText = "Testing microphone…") }

        // The optional Google recognizer may still be releasing the microphone.
        val wait = RecognizerController.cooldownRemainingMs()
        val begin = Runnable {
            if (!micTesting || id != micTestId) return@Runnable
            DirectAudioController.beginTest(
                this,
                done = { result ->
                    if (id != micTestId || !micTesting) return@beginTest
                    val rate = if (result.rate % 1000 == 0) (result.rate / 1000).toString() + "k" else result.rate.toString() + " Hz"
                    val numbers = "Source: " + result.source + " " + rate +
                        " • Peak: " + result.peak + " • RMS: " + result.rms
                    val extra = result.silenced?.let { "\n" + it }
                        ?: if (result.peak < com.jayvis.talk.core.AudioCaptureFormat.MIN_PEAK)
                            "\n" + com.jayvis.talk.core.AudioVad.NO_SOUND_MESSAGE else ""
                    // Silence-free playback: detach listening; the controller discards audio while no listener is attached.
                    DirectAudioController.endTest()
                    JayvisRuntimeBus.updateLevel(0)
                    JayvisRuntimeBus.update { it.copy(micTest = numbers + extra + "\nPlaying back…") }
                    playMicTest(id, result.wav, numbers + extra)
                },
                error = { message ->
                    if (id == micTestId && micTesting) {
                        finishMicTest("Mic test failed: " + message)
                    }
                }
            )
            mainHandler.postDelayed({
                if (micTesting && id == micTestId) {
                    finishMicTest("Mic test timed out. " + com.jayvis.talk.core.AudioVad.NO_SOUND_MESSAGE)
                }
            }, 24_000L)
        }
        if (wait > 0L) mainHandler.postDelayed(begin, wait) else begin.run()
    }

    private fun playMicTest(id: Int, wav: ByteArray, summary: String) {
        try {
            val file = java.io.File(cacheDir, "mic-test.wav")
            file.writeBytes(wav)
            val player = android.media.MediaPlayer()
            micTestPlayer = player
            player.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(
                        if (BluetoothAudio.bluetooth && BluetoothAudio.communicationOutput)
                            android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION
                        else android.media.AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener {
                if (micTesting && id == micTestId) finishMicTest(summary + "\nPlayback finished")
            }
            player.setOnErrorListener { _, _, _ ->
                if (micTesting && id == micTestId) finishMicTest(summary + "\nPlayback failed")
                true
            }
            player.prepare()
            player.start()
        } catch (e: Exception) {
            finishMicTest(summary + "\nPlayback failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun cancelMicTest() {
        if (!micTesting) return
        micTesting = false
        micTestId++
        DirectAudioController.endTest()
        try { micTestPlayer?.release() } catch (_: Exception) {}
        micTestPlayer = null
        try { java.io.File(cacheDir, "mic-test.wav").delete() } catch (_: Exception) {}
        JayvisRuntimeBus.updateLevel(0)
    }

    private fun finishMicTest(message: String) {
        cancelMicTest()
        JayvisRuntimeBus.update { it.copy(micTest = message) }
        applyTransition(stateMachine.returnToStandby())
    }

    private fun startsTrail(isWakeMode: Boolean) {
        trail.start(isWakeMode, "direct mic")
        publishTrail()
    }

    private val voiceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Jayvis-VoiceCheck").apply { isDaemon = true }
    }

    private fun forwardAudio(wav: ByteArray, isWakeMode: Boolean) {
        if (halted || destroyed || isPoweredOff()) return
        if (isWakeMode) {
            val now = SystemClock.elapsedRealtime()
            if (!wakeGate.canSend(now)) {
                scheduleRestart(maxOf(500L, wakeGate.remainingMs(now)))
                return
            }
            wakeGate.onSent(now)
        }
        trail.add("sending to Gemini")
        publishTrail()
        sendAudioToGemini(wav, isWakeMode)
    }

    private fun verifyAndForward(wav: ByteArray, isWakeMode: Boolean) {
        val generation = sessionGeneration
        val requestId = ++geminiRequestId
        trail.add("checking voice")
        publishTrail()
        acquireWakeLock(30_000L)
        armRequestWatchdog(requestId, isWakeMode, 20_000L, "Checking your voice took too long.")
        try {
            voiceExecutor.execute {
                var score: Double? = null
                var failure = ""
                try {
                    score = com.jayvis.talk.data.SpeakerVerifier.score(applicationContext, wav)
                } catch (e: Throwable) {
                    failure = e.message ?: e.javaClass.simpleName
                }
                mainHandler.post {
                    if (halted || destroyed || requestId != geminiRequestId || generation != sessionGeneration) return@post
                    cancelRequestWatchdog()
                    val expected = if (isWakeMode) AssistantState.WAKE_LISTENING else AssistantState.THINKING
                    if (stateMachine.state != expected) return@post
                    if (com.jayvis.talk.data.SpeakerVerifier.enabled(this)) {
                        if (score == null) {
                            // Never upload unverified audio while voice filtering is enabled.
                            setLastError("Voice check: " + failure.take(120))
                            trail.add("voice not verified")
                            publishTrail()
                            if (isWakeMode || stateMachine.awaitingConsent != null) {
                                ignoreUtterance(isWakeMode)
                            } else if (failure.contains("slightly longer")) {
                                ignoreUtterance(isWakeMode)
                            } else {
                                failToIdle("I couldn't check your voice. You can relearn your voice or turn off Ignore other voices.")
                            }
                            return@post
                        }
                        val threshold = com.jayvis.talk.core.SpeakerFeatures.threshold(
                            com.jayvis.talk.data.SpeakerVerifier.strictness(this)
                        )
                        if (score < threshold) {
                            trail.add("other voice ignored " + String.format(Locale.ENGLISH, "%.2f", score))
                            publishTrail()
                            ignoreUtterance(isWakeMode)
                            return@post
                        }
                        trail.add("your voice " + String.format(Locale.ENGLISH, "%.2f", score))
                        publishTrail()
                    }
                    forwardAudio(wav, isWakeMode)
                }
            }
        } catch (e: Exception) {
            cancelRequestWatchdog()
            if (isWakeMode) resumeWakeAfterCheck()
            else failToIdle("I couldn't check your voice. Please try again.")
        }
    }

    private fun ignoreUtterance(isWakeMode: Boolean) {
        if (stateMachine.awaitingConsent != null) {
            continueConsentListening()
        } else if (isWakeMode) {
            releaseWakeLock()
            if (stateMachine.state == AssistantState.WAKE_LISTENING) scheduleRestart(200L)
        } else {
            resumeAfterUnclearAudio()
        }
    }

    private fun cancelRequestWatchdog() {
        requestWatchdog?.let { mainHandler.removeCallbacks(it) }
        requestWatchdog = null
    }

    private fun armRequestWatchdog(
        requestId: Int,
        isWakeMode: Boolean,
        timeoutMs: Long = 35_000L,
        detail: String = "Gemini timeout: no answer within 35 seconds",
        spoken: String = "Gemini took too long to answer. Please try again."
    ) {
        cancelRequestWatchdog()
        val task = Runnable {
            requestWatchdog = null
            if (halted || destroyed || requestId != geminiRequestId) return@Runnable
            geminiRequestId++
            cancelGemini()
            setLastError(detail)
            trail.add("timeout")
            publishTrail()
            when {
                stateMachine.awaitingConsent != null -> consentToNotification(detail)
                isWakeMode -> {
                    wakeFailures++
                    wakeGate.onFailure(SystemClock.elapsedRealtime(), wakeFailures)
                    resumeWakeAfterCheck()
                }
                else -> failToIdle(spoken)
            }
        }
        requestWatchdog = task
        mainHandler.postDelayed(task, timeoutMs)
    }

    private fun failToIdle(message: String) {
        if (halted || destroyed || isPoweredOff()) return
        cancelRequestWatchdog()
        stopRecognizerNow()
        applyTransition(stateMachine.onLlmError(message))
    }

    private fun runRequest(work: () -> GeminiResult, done: (GeminiResult) -> Unit) {
        geminiCreated = true
        try {
            requestExecutor.execute {
                var result: GeminiResult = try {
                    work()
                } catch (e: Throwable) {
                    GeminiResult.Failure(
                        "Something went wrong while asking Gemini. Please try again.",
                        "App error: " + e.javaClass.simpleName
                    )
                }
                mainHandler.post {
                    if (!halted && !destroyed) {
                        cancelRequestWatchdogForDone(done, result)
                    }
                }
            }
        } catch (e: Exception) {
            mainHandler.post {
                if (!halted && !destroyed) done(
                    GeminiResult.Failure("Jayvis could not start the Gemini request.", "App error: request worker unavailable")
                )
            }
        }
    }

    private fun cancelRequestWatchdogForDone(done: (GeminiResult) -> Unit, result: GeminiResult) {
        done(result)
    }

    private fun sendAudioToGemini(wav: ByteArray, isWakeMode: Boolean) {
        val apiKey = prefs.apiKey
        val model = prefs.modelName
        val lang = prefs.languageMode
        val remindersSnapshot = todayReminders
        val activeRem = stateMachine.activeReminder
        val hasPlayLink = stateMachine.pendingUrl != null
        val historySnapshot = synchronized(chatHistory) { chatHistory.toList() }
        val requestId = ++geminiRequestId
        val generation = sessionGeneration
        val consent = stateMachine.awaitingConsent != null
        acquireWakeLock(60_000L)

        armRequestWatchdog(requestId, isWakeMode)
        runRequest({
            try {
                val systemPrompt = if (consent)
                    "Jayvis asked: Can I talk to you, ma'am? Transcribe the speaker's exact answer. Leave reply empty."
                else SystemPromptBuilder.build(
                    currentTimeLabel = CalendarSyncManager.currentTimeLabel(),
                    todayReminders = remindersSnapshot,
                    preferredLanguage = lang,
                    activeReminderContext = activeRem
                )
                gemini.generateReply(
                    apiKey = apiKey,
                    model = model,
                    systemPrompt = systemPrompt,
                    history = if (consent) emptyList() else historySnapshot,
                    userMessage = "Listen to this recording from Jaya and respond." +
                        if (hasPlayLink) " A media link is available; if she asks to play it, transcribe her words as play." else "",
                    wav = wav,
                    wakeCheck = isWakeMode
                )
            } catch (e: Exception) {
                GeminiResult.Failure(
                    friendlyMessage = "Something went wrong in Jayvis while preparing the Gemini request.",
                    detail = "App error: " + com.jayvis.talk.core.GeminiSupport.redact(
                        e.javaClass.simpleName + ": " + (e.message ?: ""),
                        com.jayvis.talk.core.GeminiSupport.cleanKey(apiKey)
                    ).take(120)
                )
            }
        }, { result ->

                if (requestId != geminiRequestId || generation != sessionGeneration) return@runRequest
                cancelRequestWatchdog()
                val expected = if (isWakeMode) AssistantState.WAKE_LISTENING else AssistantState.THINKING
                if (stateMachine.state != expected) return@runRequest
                if (consent) handleConsentAudio(result) else handleAudioResult(result, isWakeMode)
        })
    }

    private fun resumeWakeAfterCheck() {
        releaseWakeLock()
        if (stateMachine.state == AssistantState.WAKE_LISTENING) {
            scheduleRestart(maxOf(500L, wakeGate.remainingMs(SystemClock.elapsedRealtime())))
        }
    }

    private fun resumeAfterUnclearAudio() {
        applyTransition(stateMachine.onDirectAudioUnclear())
        if (allowedSilenceMs - directWaitedMs > 1000L) {
            scheduleRestart(300L)
        } else {
            applyTransition(stateMachine.onListeningSilence())
        }
    }

    private fun handleAudioResult(result: GeminiResult, isWakeMode: Boolean) {
        if (result is GeminiResult.Failure) {
            setLastError(result.detail.ifBlank { result.friendlyMessage })
            trail.add("Gemini error")
            publishTrail()
            if (isWakeMode) {
                wakeFailures++
                wakeGate.onFailure(SystemClock.elapsedRealtime(), wakeFailures)
                resumeWakeAfterCheck()
            } else {
                applyTransition(stateMachine.onLlmError(result.friendlyMessage))
            }
            return
        }
        val raw = (result as GeminiResult.Success).reply
        val parsed = com.jayvis.talk.core.AudioPrompt.parseOrNull(raw) { json ->
            try {
                val o = org.json.JSONObject(json)
                if (!o.has("transcript") || !o.has("reply")) null
                else com.jayvis.talk.core.AudioReply(o.optString("transcript", ""), o.optString("reply", ""))
            } catch (_: Exception) {
                null
            }
        }
        if (parsed == null) {
            setLastError("Gemini returned an unreadable audio reply")
            if (isWakeMode) {
                wakeFailures++
                wakeGate.onFailure(SystemClock.elapsedRealtime(), wakeFailures)
                resumeWakeAfterCheck()
            } else {
                failToIdle("Gemini sent back an answer I couldn't read. Please try again.")
            }
            return
        }
        if (isWakeMode) wakeFailures = 0
        val heard = parsed.transcript.trim()
        if (heard.isEmpty()) {
            trail.add("no words")
            publishTrail()
            if (isWakeMode) resumeWakeAfterCheck() else resumeAfterUnclearAudio()
            return
        }

        if (com.jayvis.talk.core.VoiceRules.isOffCommand(heard)) {
            powerOff()
            return
        }

        var command = heard
        if (isWakeMode) {
            val wake = com.jayvis.talk.core.WakePhraseMatcher.matchWakePhrase(heard)
            if (!wake.matched) {
                trail.add("no wake word")
                publishTrail()
                resumeWakeAfterCheck()
                return
            }
            JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
            if (wake.trailingQuery.isBlank()) {
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onWakeSpeechHeard(heard))
                return
            }
            command = wake.trailingQuery
        } else {
            val wake = com.jayvis.talk.core.WakePhraseMatcher.matchWakePhrase(heard)
            if (wake.matched && wake.trailingQuery.isNotBlank() &&
                (com.jayvis.talk.core.WakePhraseMatcher.isPlayIntent(wake.trailingQuery) ||
                 com.jayvis.talk.core.WakePhraseMatcher.isStopIntent(wake.trailingQuery))) {
                command = wake.trailingQuery
            }
        }

        trail.add("got text")
        publishTrail()
        JayvisRuntimeBus.update { it.copy(lastUserText = heard) }

        val isPlay = stateMachine.pendingUrl != null && com.jayvis.talk.core.WakePhraseMatcher.isPlayIntent(command)
        val isStop = com.jayvis.talk.core.WakePhraseMatcher.isStopIntent(command)
        if (isPlay || isStop) {
            applyTransition(stateMachine.onUserSpeech(command))
            return
        }
        if (parsed.reply.isBlank()) {
            // The clip was transcribed but no answer came back; ask Gemini with the transcript.
            applyTransition(stateMachine.onUserSpeech(command))
            return
        }
        synchronized(chatHistory) {
            chatHistory.add(ChatTurn("user", command))
            chatHistory.add(ChatTurn("model", parsed.reply))
            while (chatHistory.size > 24) chatHistory.removeAt(0)
        }
        acquireWakeLock(120_000L)
        applyTransition(stateMachine.onLlmReply(parsed.reply))
    }

    // ---------------------------------------------------------------- recognizer

    private fun beginSession(isWakeMode: Boolean, delayMs: Long = 0L) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { beginSession(isWakeMode, delayMs) }
            return
        }
        destroyRecognizer()
        if (halted || destroyed || isPoweredOff()) return
        if (micTesting || enrolling) return
        if (!prefs.useGoogleSpeechEngine ||
            com.jayvis.talk.data.SpeakerVerifier.enabled(this) ||
            stateMachine.awaitingConsent != null) {
            beginDirectSession(isWakeMode)
            return
        }
        DirectAudioController.close()
        if (recovery.paused) {
            showPaused()
            return
        }
        if (!hasMicPermission()) {
            setLastError("Microphone permission missing")
            recovery.onFailure(ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS, isWakeMode, RecognizerBackend.GOOGLE_OR_DEFAULT, false)
            showPaused()
            return
        }

        val generation = ++sessionGeneration
        sessionIsWake = isWakeMode
        sessionHeardSpeech = false
        sessionLastPartial = ""
        sessionReady = false
        silentMic.reset()

        val backend = engines.choose(RecognizerController.availableEngines(this))
        // Count the quiet period only once the recognizer is actually ready.
        val googleIntent = buildRecognizerIntent()
        val googleListener = SessionListener(generation, backend)
        DirectAudioController.afterRelease {
            if (generation == sessionGeneration && prefs.useGoogleSpeechEngine) {
                RecognizerController.start(this, googleIntent, backend, delayMs, googleListener)
            }
        }
    }

    private inner class SessionListener(
        private val generation: Int,
        private val backend: RecognizerBackend
    ) : RecognizerController.Callbacks {
        private fun stale() = generation != sessionGeneration

        private var recordingNote = ""

        override fun onExistingRecording(description: String) {
            if (stale()) return
            recordingNote = description
        }

        override fun onRms(rms: Float) {
            if (stale()) return
            silentMic.onRms(rms)
            if (silentMic.heardAudio) {
                silentWarningsSpoken = false
                silentRotations = 0
            }
        }

        override fun onStarting(backendLabel: String) {
            if (stale()) return
            trail.start(sessionIsWake, backendLabel)
            trail.setNote(recordingNote)
            sessionStartedAtMs = SystemClock.elapsedRealtime()
            lastSpeechAtMs = sessionStartedAtMs
            publishTrail()
            armWatchdog(generation, backend)
        }

        override fun onReady() {
            if (stale()) return
            sessionReady = true
            silentMic.onReady(SystemClock.elapsedRealtime())
            trail.add("ready")
            publishTrail()
            if (!sessionIsWake && !silenceClockStarted) {
                silenceStartMs = SystemClock.elapsedRealtime()
                silenceClockStarted = true
            }
            updateListeningStatus(true)
        }

        override fun onBeginning() {
            if (stale()) return
            sessionHeardSpeech = true
            lastSpeechAtMs = SystemClock.elapsedRealtime()
            trail.add("hearing")
            publishTrail()
        }

        override fun onLevel(level: Int) {
            if (stale()) return
            JayvisRuntimeBus.updateLevel(level)
        }

        override fun onEnd() {
            if (stale()) return
            trail.add("end of speech")
            publishTrail()
            JayvisRuntimeBus.updateLevel(0)
        }

        override fun onPartial(matches: List<String>) {
            if (stale()) return
            val heard = matches.map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            if (heard.isEmpty()) return
            sessionLastPartial = heard
            silentMic.markAudio()
            sessionHeardSpeech = true
            lastSpeechAtMs = SystemClock.elapsedRealtime()
            if (!trailHas("heard text")) {
                trail.add("heard text")
                publishTrail()
            }
            if (!sessionIsWake) {
                JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
            }
        }

        private fun trailHas(event: String) = trail.text().contains(event)

        override fun onResults(results: List<String>) {
            if (stale()) return
            endSessionCallbacks()
            if (results.none { it.isNotBlank() } && sessionLastPartial.isBlank()) rotateEngine(backend)
            trail.add(if (results.any { it.isNotBlank() } || sessionLastPartial.isNotBlank()) "got text" else "no text")
            publishTrail()
            recovery.onSuccess()
            errorStreak = 0

            val offCandidate = results.firstOrNull { com.jayvis.talk.core.VoiceRules.isOffCommand(it) }
                ?: sessionLastPartial.takeIf { results.isEmpty() && com.jayvis.talk.core.VoiceRules.isOffCommand(it) }
            if (offCandidate != null) {
                powerOff()
                return
            }
            if (sessionIsWake) {
                val wake = TranscriptPicker.pickWake(results, sessionLastPartial)
                if (wake != null) {
                    acquireWakeLock(120_000L)
                    applyTransition(stateMachine.onWakeSpeechHeard(wake))
                } else if (stateMachine.state == AssistantState.WAKE_LISTENING) {
                    scheduleRestart(RecognizerRecovery.WAKE_RESTART_GAP_MS)
                }
            } else {
                val heard = TranscriptPicker.pick(results, sessionLastPartial)
                if (heard.isNotBlank()) {
                    applyTransition(stateMachine.onUserSpeech(heard))
                } else {
                    handleConversationEnd()
                }
            }
        }

        override fun onError(error: Int) {
            if (stale()) return
            endSessionCallbacks()
            trail.add(ListenLoopPolicy.errorName(error))
            publishTrail()

            val normalSilence = error == ListenLoopPolicy.ERROR_NO_MATCH ||
                error == ListenLoopPolicy.ERROR_SPEECH_TIMEOUT
            val partial = sessionLastPartial.trim()

            if (normalSilence || (partial.isNotBlank() &&
                    error == ListenLoopPolicy.ERROR_SERVER_DISCONNECTED)) {
                if (partial.isNotBlank()) {
                    recovery.onSuccess()
                    if (sessionIsWake) {
                        val wake = TranscriptPicker.pickWake(null, partial)
                        if (wake != null) {
                            acquireWakeLock(120_000L)
                            applyTransition(stateMachine.onWakeSpeechHeard(wake))
                            return
                        }
                    } else {
                        applyTransition(stateMachine.onUserSpeech(partial))
                        return
                    }
                }
                if (normalSilence) {
                    // A completed quiet session proves the speech service is responding,
                    // but don't erase repeated failures unless the recognizer became ready.
                    if (error == ListenLoopPolicy.ERROR_NO_MATCH) rotateEngine(backend)
                    if (sessionReady) recovery.onSuccess()
                    errorStreak = 0
                    if (sessionIsWake) {
                        if (stateMachine.state == AssistantState.WAKE_LISTENING) {
                            scheduleRestart(RecognizerRecovery.WAKE_RESTART_GAP_MS)
                        }
                    } else {
                        handleConversationEnd()
                    }
                    return
                }
            }
            handleFailure(error, backend)
        }

        override fun onUnavailable(message: String) {
            if (stale()) return
            endSessionCallbacks()
            trail.add("unavailable")
            publishTrail()
            setLastError(message)
            if (message.startsWith("Could not start")) {
                handleFailure(ListenLoopPolicy.ERROR_CLIENT, backend)
            } else {
                recovery.onFailure(ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS, sessionIsWake, backend, false)
                showPaused()
            }
        }
    }

    private fun handleFailure(error: Int, backend: RecognizerBackend) {
        val st = stateMachine.state
        if (st != AssistantState.LISTENING && st != AssistantState.WAKE_LISTENING) return
        val wake = st == AssistantState.WAKE_LISTENING
        val action = recovery.onFailure(error, wake, backend, RecognizerController.onDeviceAvailable(this))
        if (error != ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS) rotateEngine(backend)
        val detail = if (error == RecognizerRecovery.WATCHDOG_NO_RESPONSE) {
            "Mic opened but no speech service response"
        } else {
            "Mic: " + ListenLoopPolicy.errorName(error) + " (" + error + ")"
        }
        errorStreak = recovery.consecutiveFailures
        RecognizerController.release(maxOf(action.delayMs, RecognizerRecovery.RELEASE_GAP_MS))

        if (action.stop) {
            if (error == ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS) {
                setLastError(detail)
                showPaused()
            } else {
                setLastError(detail + ". " + RecognizerRecovery.UPDATE_MESSAGE)
                speakPausedWarning(RecognizerRecovery.UPDATE_MESSAGE)
            }
            return
        }

        setLastError(detail + ". Retrying in " + (action.delayMs / 1000L) + " s")
        // Failures are not silence: give the next attempt a full conversation window.
        silenceClockStarted = false
        silenceStartMs = SystemClock.elapsedRealtime()
        updateListeningStatus(false)
        scheduleRestart(action.delayMs)
    }

    private fun speakPausedWarning(message: String) {
        stopRecognizerNow()
        cancelPendingListenAfterSpeech()
        applyTransition(stateMachine.onListeningPaused())
        JayvisRuntimeBus.update { it.copy(lastJayvisText = message, statusText = message) }
        updateNotification("Listening paused • " + message)
        tts.speak(text = message, preferredLanguage = "en-IN", boostAlarmVolume = false) {
            if (stateMachine.state == AssistantState.IDLE && recovery.paused) showPaused()
        }
    }

    private fun showPaused() {
        if (halted || destroyed) return
        stopRecognizerNow()
        applyTransition(stateMachine.onListeningPaused())
        val msg = if (!hasMicPermission()) "Microphone permission needed"
        else "Listening paused. " + RecognizerRecovery.UPDATE_MESSAGE
        JayvisRuntimeBus.update { it.copy(statusText = msg) }
        updateNotification("Listening paused")
        releaseWakeLock()
    }

    private fun handleConversationEnd() {
        if (stateMachine.state != AssistantState.LISTENING) return
        val silenceMs = SystemClock.elapsedRealtime() - silenceStartMs
        // Only recognized words extend the window; noise alone must not keep it open forever.
        val heard = sessionLastPartial.isNotBlank()
        when (ListenLoopPolicy.onConversationSessionEnded(null, silenceMs, allowedSilenceMs, heard)) {
            ListenLoopPolicy.Decision.RESTART -> {
                if (heard) silenceStartMs = SystemClock.elapsedRealtime()
                scheduleRestart(RecognizerRecovery.RELEASE_GAP_MS)
            }
            ListenLoopPolicy.Decision.END_TURN -> applyTransition(stateMachine.onListeningSilence())
            ListenLoopPolicy.Decision.STOP_PERMISSION -> showPaused()
        }
    }

    private fun buildRecognizerIntent(): Intent {
        val primary = if (prefs.languageMode == "hi-IN") "hi-IN" else "en-IN"
        val secondary = if (primary == "hi-IN") "en-IN" else "hi-IN"
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, primary)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, primary)
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf(secondary))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            removeExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE)
            // No custom silence-length extras: let the recognition service decide when speech ends.
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        cancelPendingRestart()
        if (halted || destroyed || isPoweredOff()) return
        val r = Runnable {
            pendingRestart = null
            if (halted || destroyed || isPoweredOff() || enrolling) return@Runnable
            if (recovery.paused && prefs.useGoogleSpeechEngine) return@Runnable
            when (stateMachine.state) {
                AssistantState.WAKE_LISTENING -> beginSession(isWakeMode = true)
                AssistantState.LISTENING -> {
                    val silenceMs = SystemClock.elapsedRealtime() - silenceStartMs
                    if (!silenceClockStarted || silenceMs < allowedSilenceMs + 2_000L) {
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

    private fun armWatchdog(generation: Int, backend: RecognizerBackend) {
        cancelWatchdog()
        val tick = object : Runnable {
            override fun run() {
                if (generation != sessionGeneration) return
                val st = stateMachine.state
                if (st != AssistantState.LISTENING && st != AssistantState.WAKE_LISTENING) return
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - sessionStartedAtMs

                if (!sessionReady && !sessionHeardSpeech && elapsed >= RecognizerRecovery.READY_TIMEOUT_MS) {
                    watchdogTimeout(backend)
                    return
                }

                if (sessionReady && sessionLastPartial.isBlank() && silentMic.isSilent(now)) {
                    val engineCount = RecognizerController.availableEngines(this@JayvisVoiceService).size
                    // Limit silent-mic rotations so a quiet room or blocked mic can't cause a fast loop.
                    if (silentRotations < maxOf(1, engineCount - 1)) {
                        onSilentMic(backend)
                        return
                    }
                }

                // Leave a quiet conversation after about 8 seconds without speech.
                if (st == AssistantState.LISTENING && silenceClockStarted &&
                    sessionLastPartial.isBlank() &&
                    now - maxOf(silenceStartMs, if (sessionHeardSpeech) lastSpeechAtMs else 0L) >= allowedSilenceMs
                ) {
                    destroyRecognizer()
                    trail.add("quiet, waiting for Jayvis")
                    publishTrail()
                    applyTransition(stateMachine.onListeningSilence())
                    return
                }

                // If partial text arrived but the final result never does, use the partial text.
                if (sessionLastPartial.isNotBlank() && now - lastSpeechAtMs >= 3000L) {
                    val partial = sessionLastPartial
                    destroyRecognizer()
                    recovery.onSuccess()
                    trail.add("got text")
                    publishTrail()
                    deliverPartial(partial)
                    return
                }

                if (elapsed >= RecognizerRecovery.RESULT_TIMEOUT_MS) {
                    if (sessionLastPartial.isNotBlank()) {
                        // Allow a long utterance while words are still arriving, up to a limit.
                        if (elapsed < 30_000L) {
                            watchdog = this
                            mainHandler.postDelayed(this, 500L)
                            return
                        }
                        val partial = sessionLastPartial
                        destroyRecognizer()
                        deliverPartial(partial)
                        return
                    }
                    if (st == AssistantState.WAKE_LISTENING && sessionReady) {
                        // Wake listening can sit quietly; cycle it without treating quiet as a failure.
                        if (backend == RecognizerBackend.ON_DEVICE || !sessionHeardSpeech) {
                            destroyRecognizer()
                            if (!sessionHeardSpeech) {
                                scheduleRestart(RecognizerRecovery.WAKE_RESTART_GAP_MS)
                                return
                            }
                        }
                    }
                    if (st == AssistantState.LISTENING && sessionReady && !sessionHeardSpeech) {
                        // The reminder window is 18 seconds long. Restart quietly to use the rest.
                        destroyRecognizer()
                        recovery.onSuccess()
                        handleConversationEnd()
                        return
                    }
                    watchdogTimeout(backend)
                    return
                }
                watchdog = this
                mainHandler.postDelayed(this, 500L)
            }
        }
        watchdog = tick
        mainHandler.postDelayed(tick, 500L)
    }

    private fun rotateEngine(from: RecognizerBackend) {
        engines.rotate(from, RecognizerController.availableEngines(this))
    }

    private fun onSilentMic(backend: RecognizerBackend) {
        stopRecognizerNow()
        silentRotations++
        rotateEngine(backend)
        trail.add("mic silent, switching engine")
        publishTrail()
        setLastError(SilentMicDetector.MESSAGE)

        if (!silentWarningsSpoken) {
            silentWarningsSpoken = true
            cancelPendingListenAfterSpeech()
            stateMachine.onSilentMicWarning()
            updateUiForState(stateMachine.state)
            BeepSilencer.restore(this)
            JayvisRuntimeBus.update { it.copy(lastJayvisText = SilentMicDetector.MESSAGE) }
            updateNotification("Microphone is silent")
            tts.speak(
                text = "Jaya, I can't hear anything from the microphone. Another app, a call, a screen recorder or a floating bubble may be using it. I'll try another way to listen.",
                preferredLanguage = "en-IN",
                boostAlarmVolume = false
            ) {
                cancelPendingListenAfterSpeech()
                val r = Runnable {
                    pendingListenAfterSpeech = null
                    applyTransition(stateMachine.onSilentMicWarningFinished())
                }
                pendingListenAfterSpeech = r
                mainHandler.postDelayed(r, ListenLoopPolicy.POST_TTS_GAP_MS)
            }
        } else {
            silenceClockStarted = false
            silenceStartMs = SystemClock.elapsedRealtime()
            scheduleRestart(1000L)
        }
    }

    private fun deliverPartial(partial: String) {
        if (com.jayvis.talk.core.VoiceRules.isOffCommand(partial)) {
            powerOff()
            return
        }
        if (stateMachine.state == AssistantState.WAKE_LISTENING) {
            val wake = TranscriptPicker.pickWake(null, partial)
            if (wake != null) {
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onWakeSpeechHeard(wake))
            } else {
                scheduleRestart(RecognizerRecovery.WAKE_RESTART_GAP_MS)
            }
        } else if (stateMachine.state == AssistantState.LISTENING) {
            applyTransition(stateMachine.onUserSpeech(partial))
        }
    }

    private fun watchdogTimeout(backend: RecognizerBackend) {
        trail.add("no speech service response")
        publishTrail()
        destroyRecognizer()
        handleFailure(RecognizerRecovery.WATCHDOG_NO_RESPONSE, backend)
    }

    private fun cancelWatchdog() {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
    }

    private fun endSessionCallbacks() {
        sessionGeneration++
        cancelWatchdog()
        JayvisRuntimeBus.updateLevel(0)
    }

    private fun stopRecognizerNow() {
        cancelPendingRestart()
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        cancelRequestWatchdog()
        sessionGeneration++ // invalidate callbacks from the old session
        cancelWatchdog()
        geminiRequestId++
        DirectAudioController.stop()
        RecognizerController.release()
        JayvisRuntimeBus.updateLevel(0)
    }

    private fun publishTrail() {
        if (halted || destroyed) return
        val route = BluetoothAudio.description
        val text = trail.text() + "\n" + route
        JayvisRuntimeBus.update { it.copy(micTrail = text) }
    }

    private fun updateListeningStatus(ready: Boolean) {
        if (stateMachine.state == AssistantState.LISTENING) {
            JayvisRuntimeBus.update {
                it.copy(statusText = if (ready) "Listening to you, Jaya…" else "Opening the microphone…")
            }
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
            AssistantState.LISTENING -> "Opening the microphone…"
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
        val offPi = PendingIntent.getService(
            this,
            102,
            Intent(this, JayvisVoiceService::class.java).apply { action = ACTION_TURN_OFF },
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
            .addAction(0, "Turn off", offPi)
            .build()
    }

    private fun startForegroundSafe(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isPoweredOff()) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID_SERVICE,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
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
        if (halted || destroyed) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_SERVICE, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private val enrollmentSentences = listOf(
        "Jayvis, can you tell me about my day?",
        "I am teaching biology to my students today.",
        "आज मैं बहुत अच्छे से अपना काम करूँगी।"
    )

    private fun setEnrollment(message: String, active: Boolean = enrolling) {
        JayvisRuntimeBus.update { it.copy(enrollment = message, enrolling = active) }
    }

    private fun startEnrollment() {
        preserveInterruptedConsent()
        cancelMicTest()
        speechGeneration++
        cancelPendingListenAfterSpeech()
        tts.stop()
        stopRecognizerNow()
        stateMachine.returnToStandby()
        if (!hasMicPermission()) {
            setEnrollment("Allow microphone permission first.", false)
            applyTransition(stateMachine.returnToStandby())
            return
        }
        enrolling = true
        enrollmentId++
        enrollmentSamples.clear()
        acquireWakeLock(120_000L)
        enrollmentStep(enrollmentId, false)
    }

    private fun cancelEnrollment(message: String) {
        if (!enrolling) return
        enrolling = false
        enrollmentId++
        enrollmentSamples.clear()
        cancelPendingListenAfterSpeech()
        speechGeneration++
        tts.stop()
        stopRecognizerNow()
        setEnrollment(message, false)
    }

    private fun failEnrollment(message: String) {
        cancelEnrollment(message)
        applyTransition(stateMachine.returnToStandby())
    }

    private fun enrollmentStep(id: Int, retry: Boolean) {
        if (!enrolling || id != enrollmentId || halted || destroyed) return
        val index = enrollmentSamples.size
        val sentence = enrollmentSentences[index]
        val instruction = (if (retry) "Please try again. " else "") +
            "Sentence " + (index + 1) + " of 3. Say:\n" + sentence
        setEnrollment(instruction)
        // Speak a short prompt; the sentence itself is displayed on screen.
        val spoken = (if (retry) "I didn't catch that. Please try again. " else "") +
            when (index) {
                0 -> "Read the first sentence after I finish."
                1 -> "Now read the second sentence."
                else -> "Now read the third sentence."
            }
        val listen = {
            mainHandler.postDelayed({
                if (enrolling && id == enrollmentId && !halted && !destroyed) recordEnrollment(id, retry)
            }, 450L)
        }
        tts.speak(text = spoken, preferredLanguage = "en-IN", boostAlarmVolume = false) { listen() }
    }

    private fun recordEnrollment(id: Int, retry: Boolean) {
        val index = enrollmentSamples.size
        setEnrollment(
            "Listening now • Sentence " + (index + 1) + " of 3\n" + enrollmentSentences[index]
        )
        var finished = false
        fun retryOrFail(reason: String) {
            if (finished || !enrolling || id != enrollmentId) return
            finished = true
            DirectAudioController.stop()
            if (!retry) enrollmentStep(id, true)
            else failEnrollment(reason + " Previous voice profile kept.")
        }
        val callbacks = object : DirectAudioController.Callbacks {
            override fun onStarted(description: String) {}
            override fun onLevel(level: Int) {
                if (enrolling && id == enrollmentId) JayvisRuntimeBus.updateLevel(level)
            }
            override fun onSpeechStart() {}
            override fun onTimeout() = retryOrFail("No speech heard.")
            override fun onSilentMic() {}
            override fun onError(message: String) = retryOrFail("Microphone: " + message + ".")
            override fun onUtterance(wav: ByteArray) {
                if (finished || !enrolling || id != enrollmentId) return
                finished = true
                setEnrollment("Learning your voice on this phone…")
                voiceExecutor.execute {
                    var embedding: FloatArray? = null
                    var error = ""
                    try {
                        val samples = com.jayvis.talk.core.SpeakerFeatures.trimSilence(
                            com.jayvis.talk.core.SpeakerFeatures.pcm(wav)
                        )
                        if (samples.size < 12000) throw IllegalArgumentException("Sentence too short.")
                        embedding = com.jayvis.talk.data.SpeakerVerifier.embed(applicationContext, wav)
                    } catch (e: Throwable) {
                        error = e.message ?: e.javaClass.simpleName
                    }
                    mainHandler.post {
                        if (!enrolling || id != enrollmentId || halted || destroyed) return@post
                        val e = embedding
                        if (e == null) {
                            if (!retry) enrollmentStep(id, true)
                            else failEnrollment("Could not learn voice: " + error.take(100) + ". Previous voice profile kept.")
                            return@post
                        }
                        if (enrollmentSamples.isNotEmpty()) {
                            val best = enrollmentSamples.maxOf {
                                com.jayvis.talk.core.SpeakerFeatures.cosine(it, e).toFloat()
                            }
                            if (best < 0.25f) {
                                if (!retry) enrollmentStep(id, true)
                                else failEnrollment("The recordings did not sound like the same voice. Previous voice profile kept.")
                                return@post
                            }
                        }
                        enrollmentSamples.add(e)
                        if (enrollmentSamples.size < 3) {
                            enrollmentStep(id, false)
                        } else {
                            try {
                                com.jayvis.talk.data.SpeakerVerifier.save(applicationContext, enrollmentSamples.toList())
                                enrolling = false
                                enrollmentSamples.clear()
                                setEnrollment("Voice saved on this phone. Ignore other voices is on.", false)
                                applyTransition(stateMachine.returnToStandby())
                            } catch (ex: Exception) {
                                failEnrollment("Could not save voice profile: " + ex.javaClass.simpleName)
                            }
                        }
                    }
                }
            }
        }
        val wait = RecognizerController.cooldownRemainingMs()
        val begin = Runnable {
            if (enrolling && id == enrollmentId && !finished && !halted && !destroyed) {
                DirectAudioController.start(this, false, 12_000L, callbacks)
            }
        }
        if (wait > 0) mainHandler.postDelayed(begin, wait) else begin.run()
        mainHandler.postDelayed({
            if (enrolling && id == enrollmentId && !finished) {
                retryOrFail("Voice learning timed out.")
            }
        }, 40_000L)
    }

    override fun onDestroy() {
        destroyed = true
        halted = true
        enrolling = false
        enrollmentId++
        speechGeneration++
        cancelConsentTimer()
        cancelRequestWatchdog()
        cancelPendingListenAfterSpeech()
        cancelMicTest()
        stopRecognizerNow()
        DirectAudioController.close()
        cancelGemini()
        BluetoothAudio.stop()
        BeepSilencer.restore(this)
        tts.shutdown()
        releaseWakeLock()
        ioExecutor.shutdownNow()
        requestExecutor.shutdownNow()
        voiceExecutor.shutdownNow()
        JayvisRuntimeBus.update { it.copy(serviceRunning = false, enrolling = false) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_FROM_VISIBLE_APP = "from_visible_app"
        const val CHANNEL_SERVICE = "jayvis_service_channel"
        const val NOTIF_ID_SERVICE = 2001

        const val ACTION_START_STANDBY = "com.jayvis.talk.ACTION_START_STANDBY"
        const val ACTION_START_CONVERSATION = "com.jayvis.talk.ACTION_START_CONVERSATION"
        const val ACTION_BARGE_IN = "com.jayvis.talk.ACTION_BARGE_IN"
        const val ACTION_STOP_AND_STANDBY = "com.jayvis.talk.ACTION_STOP_AND_STANDBY"
        const val ACTION_SPEAK_REMINDER = "com.jayvis.talk.ACTION_SPEAK_REMINDER"
        const val ACTION_SYNC_NOW = "com.jayvis.talk.ACTION_SYNC_NOW"
        const val ACTION_REFRESH_SETTINGS = "com.jayvis.talk.ACTION_REFRESH_SETTINGS"
        const val ACTION_TEST_MIC = "com.jayvis.talk.ACTION_TEST_MIC"
        const val ACTION_TURN_OFF = "com.jayvis.talk.ACTION_TURN_OFF"
        const val ACTION_TURN_ON = "com.jayvis.talk.ACTION_TURN_ON"
        const val ACTION_ENROLL = "com.jayvis.talk.ACTION_ENROLL"
        const val ACTION_CANCEL_ENROLLMENT = "com.jayvis.talk.ACTION_CANCEL_ENROLLMENT"
    }
}
