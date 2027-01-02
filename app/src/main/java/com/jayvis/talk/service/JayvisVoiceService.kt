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
import com.jayvis.talk.data.CalendarSyncManager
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
    private val requestExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Jayvis-OfflineSpeech").apply { isDaemon = true }
    }
    private var requestWatchdog: Runnable? = null
    private var consentDeadline: Runnable? = null
    private var consentDeadlineAt = 0L
    private var consentSpeechStarted = false
    @Volatile private var halted = false
    @Volatile private var destroyed = false
    private var offAnnouncement = false
    private var enrolling = false
    private var enrollmentId = 0
    private val enrollmentSamples = mutableListOf<FloatArray>()
    private val reminderQueue = ArrayDeque<DayReminder>()

    private fun isPoweredOff() = com.jayvis.talk.data.AssistantControl.isOff(this)

    private lateinit var prefs: SecurePrefs
    private lateinit var tts: AlarmTtsManager
    private lateinit var stateMachine: ConversationStateMachine

    private val recovery = RecognizerRecovery()
    private val trail = MicTrail()
    private val engines = EngineRotation()
    private val silentMic = SilentMicDetector()
    private var silentWarningsSpoken = false
    private var silentRotations = 0
    private var sessionReady = false
    private var silenceClockStarted = false
    private var lastSpeechAtMs = 0L
    @Volatile private var sessionGeneration = 0
    private var sessionIsWake = false
    private var sessionHeardSpeech = false
    private var sessionLastPartial = ""
    private var sessionStartedAtMs = 0L

    private var activeWakeLock: PowerManager.WakeLock? = null
    private var errorStreak = 0
    private var silenceStartMs = 0L
    private var allowedSilenceMs = ListenLoopPolicy.CONVERSATION_SILENCE_MS
    private var todayReminders: List<DayReminder> = emptyList()
    @Volatile private var voiceRequestId = 0

    private var pendingRestart: Runnable? = null
    private var pendingListenAfterSpeech: Runnable? = null
    private var watchdog: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = java.lang.ref.WeakReference(this)
        prefs = SecurePrefs(this)
        com.jayvis.talk.data.GeminiAssistant.refresh(applicationContext)
        BeepSilencer.restore(this)
        tts = AlarmTtsManager(this)
        stateMachine = ConversationStateMachine(
            alwaysListenInForeground = prefs.alwaysListenInApp,
            wakePhraseEnabled = prefs.wakePhraseEnabled
        )
        ensureNotificationChannel()
        startForegroundSafe("Walking with you • Ready")
        if (isPoweredOff()) {
            halted = true
            DirectAudioController.block()
        } else {
            BluetoothAudio.start(this)
            bindAudioRoutes()
            DirectAudioController.unblock()
        }
        registerVolumeReceiver()

        requestExecutor.execute {
            try { com.jayvis.talk.data.OfflineSpeech.prepare(applicationContext) }
            catch (e: Throwable) {
                mainHandler.post {
                    if (!destroyed) setLastError("Offline speech model: " + (e.message ?: e.javaClass.simpleName))
                }
            }
        }

        ioExecutor.execute {
            todayReminders = CalendarSyncManager.syncTodayReminders(this, prefs)
            ReminderScheduler.scheduleTodayReminders(this, todayReminders)
            ReminderScheduler.scheduleCalendarSyncs(this)
            JayvisRuntimeBus.update {
                it.copy(
                    todayReminders = todayReminders,
                    serviceRunning = !halted && !destroyed && !isPoweredOff()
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
        if (intent?.action == ACTION_STOP_SPEAKING) {
            if (isPoweredOff()) powerOff(save = false) else interruptSpeech()
            return if (isPoweredOff()) START_NOT_STICKY else START_STICKY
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
                bindAudioRoutes()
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
                if (reminder != null) showReminderCard(reminder)
                if (!offAnnouncement) powerOff(save = false)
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
            bindAudioRoutes()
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
                        preferredLanguage = if (action.text == com.jayvis.talk.core.VoiceRules.OPENER || action.text == com.jayvis.talk.core.WakeDetection.REPLY) "en-IN" else prefs.languageMode,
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
                        // Bridge the short delay before the listening wake lock takes over.
                        acquireWakeLock(3000L)
                        updateNotification("Walking with you • Say \"MyJayvis\" anytime")
                        scheduleRestart(ListenLoopPolicy.POST_TTS_GAP_MS)
                    } else {
                        updateNotification("Grant mic permission to talk hands-free")
                        setLastError("Microphone permission missing")
                    }
                }

                is AssistantAction.SendToLlm -> {
                    JayvisRuntimeBus.update { it.copy(lastUserText = action.userText) }
                    executeCommand(action.userText)
                }

                is AssistantAction.OpenUrl -> {
                    openUrlInExternalApp(action.url)
                }

                is AssistantAction.GoIdle -> {
                    stopRecognizerNow()
                    DirectAudioController.close()
                    releaseWakeLock()
                    updateNotification("MyJayvis is ready • Open the app to talk")
                }
            }
        }
        if (reminderQueue.isNotEmpty() &&
            (transition.newState == AssistantState.WAKE_LISTENING || transition.newState == AssistantState.IDLE)
        ) {
            val next = reminderQueue.removeFirst()
            mainHandler.postDelayed({
                if (!halted && !destroyed && !isPoweredOff() && !enrolling && !micTesting) deliverReminder(next)
                else if (!halted && !destroyed && !isPoweredOff()) reminderQueue.addFirst(next)
            }, 700L)
        }
    }

    private var volumeReceiverRegistered = false
    private var routedSpeechRevision = -1

    private fun bindAudioRoutes() {
        routedSpeechRevision = BluetoothAudio.revision
        BluetoothAudio.onChanged = {
            if (!halted && !destroyed && !isPoweredOff()) {
                lastRouteDescription = BluetoothAudio.description
                publishTrail()
                if (routedSpeechRevision != BluetoothAudio.revision) {
                    routedSpeechRevision = BluetoothAudio.revision
                    tts.reroute()
                }
            }
        }
    }

    private val volumeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) ?: -1
            val value = intent?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1) ?: -1
            val previous = intent?.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1) ?: -1
            if (stream < 0 || value < 0 || previous < 0) return
            if (value < previous && !tts.restoringVolume() && tts.isSpeaking()) {
                interruptSpeech()
            }
        }
    }

    private fun registerVolumeReceiver() {
        try {
            ContextCompat.registerReceiver(
                this, volumeReceiver,
                android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            volumeReceiverRegistered = true
        } catch (_: Exception) {}
    }

    /** Stop only the current utterance; the assistant itself remains on. */
    private fun interruptSpeech() {
        if (halted || destroyed || isPoweredOff() || !tts.isSpeaking()) return
        if (stateMachine.awaitingConsent != null) {
            // Interrupting the permission question drops that reminder without revealing it.
            consentToNotification()
            return
        }
        if (enrolling) {
            cancelEnrollment("Voice learning stopped.")
            applyTransition(stateMachine.returnToStandby())
            return
        }
        speechGeneration++
        cancelPendingListenAfterSpeech()
        tts.stop()
        applyTransition(stateMachine.returnToStandby())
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
        if (busy) {
            reminderQueue.addLast(reminder)
            return
        }
        cancelConsentTimer()
        cancelRequestWatchdog()
        acquireWakeLock(180_000L)
        val transition = stateMachine.onProactiveReminder(reminder)
        activeLectureUrl = null
        offlineActions.lectureUrl = null
        JayvisRuntimeBus.update {
            it.copy(
                activeReminder = null,
                lastJayvisText = if (stateMachine.awaitingConsent != null)
                    com.jayvis.talk.core.VoiceRules.OPENER else com.jayvis.talk.core.ReminderSpeech.clean(reminder.spokenText),
                serviceRunning = true
            )
        }
        consentSpeechStarted = false
        applyTransition(transition)
        // If the permission question cannot be spoken, drop this reminder silently.
        val check = object : Runnable {
            var elapsed = 0L
            override fun run() {
                if (halted || destroyed || stateMachine.awaitingConsent !== reminder || consentDeadline != null) return
                elapsed += 500L
                if (tts.lastVoiceMissing || elapsed >= 40_000L) {
                    consentToNotification()
                } else mainHandler.postDelayed(this, 500L)
            }
        }
        mainHandler.postDelayed(check, 500L)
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
        stateMachine.takeConsentReminder() ?: return
        cancelConsentTimer()
        cancelRequestWatchdog()
        cancelPendingListenAfterSpeech()
        speechGeneration++
        tts.stop()
        stopRecognizerNow()
        ReminderReceiver.dismiss(this)
        JayvisRuntimeBus.update {
            it.copy(lastJayvisText = "Reminder skipped.")
        }
        applyTransition(stateMachine.dismissReminder())
        if (message != null) setLastError(message)
    }

    private fun handleConsentText(heard: String, reminder: DayReminder) {
        if (heard.isNotBlank() && com.jayvis.talk.core.VoiceRules.isOffCommand(heard)) {
            stateMachine.takeConsentReminder()
            powerOff()
            return
        }
        when (com.jayvis.talk.core.VoiceRules.consent(heard)) {
            com.jayvis.talk.core.Consent.YES -> {
                cancelConsentTimer()
                stateMachine.takeConsentReminder()
                activeLectureUrl = reminder.url
                offlineActions.lectureUrl = reminder.url
                lastCommandReply = com.jayvis.talk.core.ReminderSpeech.delivered(reminder.spokenText)
                JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
                applyTransition(stateMachine.onReminderTriggered(reminder))
            }
            com.jayvis.talk.core.Consent.NO -> {
                cancelConsentTimer()
                cancelRequestWatchdog()
                stateMachine.takeConsentReminder()
                stopRecognizerNow()
                ReminderReceiver.dismiss(this)
                JayvisRuntimeBus.update {
                    it.copy(lastUserText = heard, lastJayvisText = "Reminder skipped.")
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

    /** Drop an unanswered reminder when the user interrupts the permission question. */
    private fun preserveInterruptedConsent() {
        stateMachine.takeConsentReminder() ?: return
        cancelConsentTimer()
        ReminderReceiver.dismiss(this)
        JayvisRuntimeBus.update { it.copy(lastJayvisText = "Reminder skipped.") }
    }

    private fun saveOffForControl() {
        com.jayvis.talk.data.AssistantControl.setOff(this, true)
    }

    private fun powerOff(save: Boolean = true) {
        // Stop audible output before doing any other shutdown work.
        speechGeneration++
        try { tts.stop() } catch (_: Exception) {}
        com.jayvis.talk.data.GeminiAssistant.clearHistory()
        if (save) com.jayvis.talk.data.AssistantControl.setOff(this, true)
        stateMachine.takeConsentReminder()
        reminderQueue.clear()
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
        
        BluetoothAudio.stop()
        BeepSilencer.restore(this)
        stateMachine.dismissReminder()
        releaseWakeLock()
        JayvisRuntimeBus.update {
            it.copy(
                state = AssistantState.IDLE,
                statusText = "MyJayvis is off • Microphone is off",
                serviceRunning = false,
                micTrail = "Off • Microphone released",
                enrollment = ""
            )
        }
        StartupSupport.cancel(this)
        ExternalLauncher.cancelPending(this)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID_SERVICE)
        } catch (_: Exception) {}
        stopSelf()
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

    private var directFailures = 0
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
        if (foregroundBlocked) {
            StartupSupport.notifyNeeded(this)
            StartupSupport.tryVisibleRestore(this)
            DirectAudioController.close()
            releaseWakeLock()
            try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            stopSelf()
            return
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
                if (isWakeMode) StartupSupport.notifyNeeded(this@JayvisVoiceService)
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
        val recorderWait = 0L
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
                    if (!isWakeMode || !sessionReady) mainHandler.postDelayed(this, if (isWakeMode) 5000L else 1000L)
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
        JayvisRuntimeBus.update { it.copy(statusText = message) }
        // Unsolicited warnings stay on screen; all proactive speech must ask permission first.
        if (force) {
            if (stateMachine.state == AssistantState.WAKE_LISTENING) scheduleRestart(1000L)
            else if (stateMachine.state == AssistantState.LISTENING || stateMachine.state == AssistantState.THINKING)
                applyTransition(stateMachine.returnToStandby())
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
        val wait = 0L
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
        val generation = sessionGeneration
        val requestId = ++voiceRequestId
        val mode = when {
            stateMachine.awaitingConsent != null -> com.jayvis.talk.data.OfflineSpeech.Mode.CONSENT
            isWakeMode -> com.jayvis.talk.data.OfflineSpeech.Mode.WAKE
            else -> com.jayvis.talk.data.OfflineSpeech.Mode.COMMAND
        }
        val language = prefs.languageMode
        trail.add("offline recognition")
        publishTrail()
        acquireWakeLock(60_000L)
        armRequestWatchdog(requestId, isWakeMode, 45_000L)
        try {
            requestExecutor.execute {
                var result: com.jayvis.talk.data.OfflineSpeech.Candidate? = null
                var error = ""
                try {
                    result = com.jayvis.talk.data.OfflineSpeech.recognize(
                        applicationContext, wav, mode, language,
                        cancelled = { halted || destroyed || generation != sessionGeneration || requestId != voiceRequestId }
                    )
                } catch (_: InterruptedException) {
                    return@execute
                } catch (e: Throwable) {
                    error = e.message ?: e.javaClass.simpleName
                }
                var aiAttempted = false
                var aiReply: com.jayvis.talk.core.AiReply? = null
                var aiText = ""
                var freeText = ""
                val initial = result
                if (initial != null && mode != com.jayvis.talk.data.OfflineSpeech.Mode.CONSENT) {
                    val cancelled = { halted || destroyed || generation != sessionGeneration || requestId != voiceRequestId }
                    try {
                        val extra = prepareAdditionalSpeech(wav, initial, isWakeMode, language, cancelled)
                        if (extra.dial != null) result = extra.dial
                        if (extra.free.isNotBlank()) {
                            freeText = extra.free
                            aiText = extra.free
                            aiAttempted = true
                            mainHandler.post {
                                if (!cancelled()) {
                                    cancelRequestWatchdog()
                                    val silentFallback = Runnable {
                                        requestWatchdog = null
                                        if (cancelled()) return@Runnable
                                        voiceRequestId++
                                        aiHandle?.cancel()
                                        aiHandle = null
                                        offlineActions.execute(
                                            com.jayvis.talk.core.Command.Unknown, lastCommandReply
                                        ) { !halted && !destroyed && !isPoweredOff() }
                                    }
                                    requestWatchdog = silentFallback
                                    mainHandler.postDelayed(silentFallback, 17_000L)
                                }
                            }
                            aiReply = com.jayvis.talk.data.GeminiAssistant.generate(
                                applicationContext, aiText, cancelled
                            ) { handle ->
                                aiHandle = handle
                                if (cancelled()) handle.cancel()
                            }
                        }
                    } catch (_: InterruptedException) {
                        return@execute
                    } catch (_: Throwable) {
                        // Keep the original offline result.
                    }
                    if (cancelled()) return@execute
                }
                val recognized = result
                val attemptedAi = aiAttempted
                val answer = aiReply
                val transcribed = freeText
                val failure = error
                mainHandler.post {
                    if (halted || destroyed || isPoweredOff() ||
                        requestId != voiceRequestId || generation != sessionGeneration) return@post
                    cancelRequestWatchdog()
                    if (recognized == null) {
                        setLastError("Offline recognition: " + failure.take(140))
                        when {
                            stateMachine.awaitingConsent != null -> consentToNotification()
                            isWakeMode -> resumeWakeAfterCheck()
                            else -> failToIdle("I couldn't start offline speech recognition. Please check that your phone has free storage.")
                        }
                        return@post
                    }
                    if (mode == com.jayvis.talk.data.OfflineSpeech.Mode.CONSENT) {
                        val reminder = stateMachine.awaitingConsent ?: return@post
                        if (consentDeadlineAt > 0L && SystemClock.elapsedRealtime() >= consentDeadlineAt) {
                            consentToNotification()
                        } else handleConsentText(recognized.text, reminder)
                    } else if (answer != null || (attemptedAi && transcribed.isNotBlank())) {
                        stopRecognizerNow()
                        JayvisRuntimeBus.update { it.copy(lastUserText = transcribed) }
                        val reply = answer?.text ?: com.jayvis.talk.core.CommandParser.UNKNOWN
                        if (answer != null) lastCommandReply = reply
                        acquireWakeLock(120_000L)
                        applyTransition(stateMachine.onLlmReply(reply))
                    } else handleOfflineText(recognized.text, isWakeMode)
                }
            }
        } catch (_: Exception) {
            cancelRequestWatchdog()
            if (stateMachine.awaitingConsent != null) consentToNotification()
            else if (isWakeMode) resumeWakeAfterCheck()
            else failToIdle("Offline speech recognition is unavailable. Please try again.")
        }
    }

    private data class AdditionalSpeech(
        val dial: com.jayvis.talk.data.OfflineSpeech.Candidate? = null,
        val free: String = ""
    )

    private fun prepareAdditionalSpeech(
        wav: ByteArray,
        initial: com.jayvis.talk.data.OfflineSpeech.Candidate,
        isWakeMode: Boolean,
        language: String,
        cancelled: () -> Boolean
    ): AdditionalSpeech {
        val parser = com.jayvis.talk.core.CommandParser
        val speech = com.jayvis.talk.data.OfflineSpeech
        val text = initial.text
        if (com.jayvis.talk.core.VoiceRules.isOffCommand(text)) return AdditionalSpeech()
        if (parser.parse(text) !is com.jayvis.talk.core.Command.Unknown) return AdditionalSpeech()

        val wake = parser.wake(text)
        // Without the wake word, background speech is never transcribed further or sent to Gemini.
        if (isWakeMode && !wake.matched) return AdditionalSpeech()

        val wakeOnly = isWakeMode && wake.matched && wake.trailingQuery.isBlank()
        val short = wav.size < 44 + 48_000
        if (wakeOnly && short) return AdditionalSpeech()

        val preferred = initialLanguage(initial, language)
        val dial = speech.recognizeDial(applicationContext, wav, preferred, cancelled)
        if (!com.jayvis.talk.data.GeminiAssistant.available(applicationContext)) {
            return AdditionalSpeech(dial = prefixWake(dial, isWakeMode))
        }

        val free = speech.transcribeFree(applicationContext, wav, preferred, requireWake = false, cancelled = cancelled)
        if (free == null) return AdditionalSpeech(dial = prefixWake(dial, isWakeMode))
        val query = com.jayvis.talk.core.HybridRouter.stripWake(free.text)
        if (query.isBlank()) return AdditionalSpeech(dial = prefixWake(dial, isWakeMode))

        if (dial != null) {
            return AdditionalSpeech(dial = prefixWake(dial, isWakeMode))
        }

        // Don't turn a single wake word into a question because of a short transcription error.
        if (wakeOnly && (query.trim().split(" ").filter { it.isNotBlank() }.size < 3 || free.confidence < 0.55)) return AdditionalSpeech()

        val command = parser.parse(query)
        if (command !is com.jayvis.talk.core.Command.Unknown) {
            return AdditionalSpeech(dial = prefixWake(free, isWakeMode))
        }
        return AdditionalSpeech(free = query)
    }

    private fun prefixWake(
        candidate: com.jayvis.talk.data.OfflineSpeech.Candidate?,
        isWakeMode: Boolean
    ): com.jayvis.talk.data.OfflineSpeech.Candidate? {
        if (candidate == null || !isWakeMode) return candidate
        val query = com.jayvis.talk.core.HybridRouter.stripWake(candidate.text)
        return candidate.copy(text = "jarvis " + query)
    }

    private fun initialLanguage(initial: com.jayvis.talk.data.OfflineSpeech.Candidate, preferred: String): String {
        if (preferred == "en-IN" || preferred == "hi-IN") return preferred
        return if (initial.language == "hi" && initial.text.isNotBlank() && initial.confidence >= 0.6) "hi-IN" else "auto"
    }

    private fun verifyAndForward(wav: ByteArray, isWakeMode: Boolean) {
        val generation = sessionGeneration
        val requestId = ++voiceRequestId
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
                    if (halted || destroyed || requestId != voiceRequestId || generation != sessionGeneration) return@post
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
            if (stateMachine.state == AssistantState.WAKE_LISTENING) {
                acquireWakeLock(3000L)
                scheduleRestart(200L)
            }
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
        detail: String = "Offline recognition timed out",
        spoken: String = "Offline recognition took too long. Please try again."
    ) {
        cancelRequestWatchdog()
        val task = Runnable {
            requestWatchdog = null
            if (halted || destroyed || requestId != voiceRequestId) return@Runnable
            voiceRequestId++
            
            setLastError(detail)
            trail.add("timeout")
            publishTrail()
            when {
                stateMachine.awaitingConsent != null -> consentToNotification(detail)
                isWakeMode -> {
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

    private fun resumeWakeAfterCheck() {
        releaseWakeLock()
        if (stateMachine.state == AssistantState.WAKE_LISTENING) {
            acquireWakeLock(3000L)
            scheduleRestart(300L)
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

    private var lastCommandReply: String? = null
    private var activeLectureUrl: String? = null
    private val offlineActions by lazy {
        OfflineActions(this, prefs) { text, final, remember ->
            if (remember) lastCommandReply = text
            acquireWakeLock(120_000L)
            applyTransition(if (final) stateMachine.onLlmError(text) else stateMachine.onLlmReply(text))
        }
    }

    private fun handleOfflineText(heard: String, isWakeMode: Boolean) {
        if (heard.isBlank()) {
            trail.add("no words")
            publishTrail()
            if (isWakeMode) resumeWakeAfterCheck() else resumeAfterUnclearAudio()
            return
        }
        var commandText = heard
        if (isWakeMode) {
            val wake = com.jayvis.talk.core.CommandParser.wake(heard)
            val directOff = heard in setOf("band karo", "band kar do", "बंद करो", "बंद कर दो", "सुनना बंद करो", "stop listening")
            if (!wake.matched && !directOff) {
                trail.add("no wake word")
                publishTrail()
                resumeWakeAfterCheck()
                return
            }
            if (wake.matched && wake.trailingQuery.isBlank()) {
                JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
                acquireWakeLock(120_000L)
                applyTransition(stateMachine.onLlmReply("Yes ma'am?"))
                return
            }
            if (wake.matched) commandText = wake.trailingQuery
        }
        trail.add("got text")
        publishTrail()
        JayvisRuntimeBus.update { it.copy(lastUserText = heard) }
        executeCommand(heard, commandText)
    }

    private fun executeCommand(heard: String, commandText: String = heard) {
        stopRecognizerNow()
        val command = if (com.jayvis.talk.core.VoiceRules.isOffCommand(heard))
            com.jayvis.talk.core.Command.Off
        else com.jayvis.talk.core.CommandParser.parse(commandText)
        if (command is com.jayvis.talk.core.Command.Off) {
            powerOff()
            return
        }
        if (command is com.jayvis.talk.core.Command.End) {
            applyTransition(stateMachine.returnToStandby())
            return
        }
        val generation = sessionGeneration
        offlineActions.execute(command, lastCommandReply) {
            !halted && !destroyed && !isPoweredOff() && generation == sessionGeneration
        }
    }

    // ---------------------------------------------------------------- recognizer

    private fun beginSession(isWakeMode: Boolean, delayMs: Long = 0L) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { beginSession(isWakeMode) }
            return
        }
        destroyRecognizer()
        if (halted || destroyed || isPoweredOff()) return
        if (micTesting || enrolling) return
        if (delayMs > 0L) {
            val generation = sessionGeneration
            cancelPendingRestart()
            val r = Runnable {
                pendingRestart = null
                if (generation == sessionGeneration && !halted && !destroyed && !micTesting && !enrolling) {
                    beginDirectSession(isWakeMode)
                }
            }
            pendingRestart = r
            mainHandler.postDelayed(r, delayMs)
        } else {
            beginDirectSession(isWakeMode)
        }
    }

    private fun showPaused() {
        if (halted || destroyed) return
        stopRecognizerNow()
        applyTransition(stateMachine.onListeningPaused())
        val msg = if (!hasMicPermission()) "Microphone permission needed"
        else "Listening paused. Tap the sun to try again."
        JayvisRuntimeBus.update { it.copy(statusText = msg) }
        updateNotification("Listening paused")
        releaseWakeLock()
    }

    private fun scheduleRestart(delayMs: Long) {
        cancelPendingRestart()
        if (halted || destroyed || isPoweredOff()) return
        val r = Runnable {
            pendingRestart = null
            if (halted || destroyed || isPoweredOff() || enrolling) return@Runnable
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

    @Volatile private var aiHandle: com.jayvis.talk.core.BoundedCall.Handle? = null

    private fun destroyRecognizer() {
        aiHandle?.cancel()
        aiHandle = null
        cancelRequestWatchdog()
        sessionGeneration++ // invalidate callbacks from the old session
        cancelWatchdog()
        voiceRequestId++
        DirectAudioController.stop()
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
        if (ExternalLauncher.launch(this, ExternalLauncher.url(url), "Play lecture") == ExternalLauncher.Result.UNAVAILABLE) {
            setLastError("Could not open link")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun updateUiForState(state: AssistantState) {
        val status = when (state) {
            AssistantState.IDLE -> "Ready • say \"MyJayvis\" or open the app"
            AssistantState.WAKE_LISTENING -> "Say \"MyJayvis\" anytime — I'm right here"
            AssistantState.REMINDER_SPEAKING -> "Speaking your reminder…"
            AssistantState.LISTENING -> "Opening the microphone…"
            AssistantState.THINKING -> "Thinking…"
            AssistantState.SPEAKING -> "MyJayvis is speaking…"
            AssistantState.ERROR -> "Check connection or speech settings"
        }
        JayvisRuntimeBus.update {
            it.copy(
                state = state,
                statusText = status,
                activeReminder = if (stateMachine.awaitingConsent != null) null else stateMachine.activeReminder,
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
                "MyJayvis Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps MyJayvis ready to speak reminders and listen hands-free"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val speaking = text == "Speaking to you…"
        val openPi = PendingIntent.getActivity(
            this,
            if (speaking) 103 else 100,
            Intent(this, MainActivity::class.java).apply {
                if (speaking) putExtra(EXTRA_STOP_SPEAKING, true)
            },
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
            .setContentTitle("MyJayvis")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Talk Now", talkPi)
            .addAction(0, "Stop", offPi)
            .build()
    }

    private var foregroundBlocked = false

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
            foregroundBlocked = false
            if (!isPoweredOff()) StartupSupport.cancel(this)
        } catch (_: Exception) {
            foregroundBlocked = true
            StartupSupport.notifyNeeded(this)
            // Satisfy Android's foreground-start requirement with a non-microphone type if possible.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceCompat.startForeground(
                        this, NOTIF_ID_SERVICE, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIF_ID_SERVICE, notif)
                }
            } catch (_: Exception) {}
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
        "MyJayvis, can you tell me about my day?",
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
        val wait = 0L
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
        if (instance?.get() === this) instance = null
        if (volumeReceiverRegistered) {
            try { unregisterReceiver(volumeReceiver) } catch (_: Exception) {}
            volumeReceiverRegistered = false
        }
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
        
        if (instance == null) BluetoothAudio.stop()
        BeepSilencer.restore(this)
        tts.shutdown()
        releaseWakeLock()
        ioExecutor.shutdownNow()
        requestExecutor.shutdownNow()
        voiceExecutor.shutdownNow()
        Thread { com.jayvis.talk.data.OfflineSpeech.release() }.start()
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
        const val ACTION_STOP_SPEAKING = "com.jayvis.talk.ACTION_STOP_SPEAKING"
        const val EXTRA_STOP_SPEAKING = "stop_speaking_from_notification"

        private var instance: java.lang.ref.WeakReference<JayvisVoiceService>? = null

        fun interruptCurrentSpeech(): Boolean {
            val service = instance?.get() ?: return false
            if (service.halted || service.destroyed || !service.tts.isSpeaking()) return false
            service.interruptSpeech()
            return true
        }

        fun powerOffCurrent(): Boolean {
            val service = instance?.get() ?: return false
            if (service.destroyed) return false
            service.saveOffForControl()
            service.powerOff(save = false)
            return true
        }

        const val ACTION_TURN_OFF = "com.jayvis.talk.ACTION_TURN_OFF"
        const val ACTION_TURN_ON = "com.jayvis.talk.ACTION_TURN_ON"
        const val ACTION_ENROLL = "com.jayvis.talk.ACTION_ENROLL"
        const val ACTION_CANCEL_ENROLLMENT = "com.jayvis.talk.ACTION_CANCEL_ENROLLMENT"
    }
}
