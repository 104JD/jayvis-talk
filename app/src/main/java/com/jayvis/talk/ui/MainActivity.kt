package com.jayvis.talk.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.core.CalendarParser
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.SecurePrefs
import com.jayvis.talk.service.AssistantUiSnapshot
import com.jayvis.talk.service.JayvisRuntimeBus
import com.jayvis.talk.service.JayvisVoiceService

class MainActivity : Activity() {
    private lateinit var prefs: SecurePrefs

    private lateinit var greetingText: TextView
    private lateinit var statusText: TextView
    private lateinit var lastErrorText: TextView
    private lateinit var orbView: BreathingOrbView
    private lateinit var langPill: TextView
    private lateinit var wakePill: TextView
    private lateinit var setupBanner: LinearLayout
    private lateinit var setupBannerText: TextView
    private lateinit var setupFixBtn: Button
    private lateinit var userText: TextView
    private lateinit var jayvisText: TextView
    private lateinit var nextReminderCard: LinearLayout
    private lateinit var nextReminderText: TextView
    private lateinit var nextReminderPlayBtn: Button

    private var currentNextUrl: String? = null
    private var autoStartedThisResume = false

    private val snapshotListener: (AssistantUiSnapshot) -> Unit = { snap ->
        renderSnapshot(snap)
    }

    private var openedByStoppingNotification = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedByStoppingNotification = SpeechInterruptUi.consumeNotificationTap(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        ScreenInsets.apply(this)
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        findViewById<TextView>(R.id.versionText).text = "MyJayvis v" + version + " • Hands-free voice assistant"

        prefs = SecurePrefs(this)

        greetingText = findViewById(R.id.greetingText)
        statusText = findViewById(R.id.statusText)
        lastErrorText = findViewById(R.id.lastErrorText)
        orbView = findViewById(R.id.orbView)
        langPill = findViewById(R.id.langPill)
        wakePill = findViewById(R.id.wakePill)
        setupBanner = findViewById(R.id.setupBanner)
        setupBannerText = findViewById(R.id.setupBannerText)
        setupFixBtn = findViewById(R.id.setupFixBtn)
        userText = findViewById(R.id.userText)
        jayvisText = findViewById(R.id.jayvisText)
        nextReminderCard = findViewById(R.id.nextReminderCard)
        nextReminderText = findViewById(R.id.nextReminderText)
        nextReminderPlayBtn = findViewById(R.id.nextReminderPlayBtn)

        controlsUi = AssistantControlsUi(this) { requestEssentialPermissions() }

        findViewById<View>(R.id.settingsBtn).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Tapping the glowing sun acts as instant barge-in or starts listening
        orbView.setOnClickListener {
            if (com.jayvis.talk.data.AssistantControl.isOff(this)) {
                android.widget.Toast.makeText(this, "Tap the top button to turn MyJayvis on", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!hasMicPermission()) {
                requestEssentialPermissions()
                return@setOnClickListener
            }
            sendServiceAction(JayvisVoiceService.ACTION_BARGE_IN)
        }

        langPill.setOnClickListener {
            prefs.languageMode = when (prefs.languageMode) {
                "auto" -> "en-IN"
                "en-IN" -> "hi-IN"
                else -> "auto"
            }
            refreshPills()
            sendServiceAction(JayvisVoiceService.ACTION_REFRESH_SETTINGS)
        }

        wakePill.setOnClickListener {
            prefs.wakePhraseEnabled = !prefs.wakePhraseEnabled
            refreshPills()
            sendServiceAction(JayvisVoiceService.ACTION_REFRESH_SETTINGS)
        }

        nextReminderPlayBtn.setOnClickListener {
            val url = currentNextUrl ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
            }
        }

        setupFixBtn.setOnClickListener {
            if (!hasMicPermission()) {
                requestEssentialPermissions()
            } else {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        }

        if (!hasMicPermission()) {
            requestEssentialPermissions()
        }
    }

    private var micTestUi: MicTestUi? = null
    private var controlsUi: AssistantControlsUi? = null

    private val levelListener: (Int) -> Unit = { level ->
        val bar = findViewById<android.widget.ProgressBar>(R.id.micLevelBar)
        bar.isIndeterminate = false
        bar.progress = level.coerceIn(0, 100)
        bar.invalidate()
    }

    private val aiModeListener: (com.jayvis.talk.core.AssistantMode) -> Unit = { mode ->
        findViewById<TextView>(R.id.aiModeChip).text = mode.label
    }

    override fun onStart() {
        super.onStart()
        com.jayvis.talk.data.GeminiAssistant.addListener(this, aiModeListener)
        if (micTestUi == null) micTestUi = MicTestUi(this, R.id.micTrailText)
        micTestUi?.start()
        controlsUi?.start()
        JayvisRuntimeBus.addLevelListener(levelListener)
        JayvisRuntimeBus.addListener(snapshotListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (SpeechInterruptUi.consumeNotificationTap(intent)) openedByStoppingNotification = true
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        SpeechInterruptUi.volumeKey(event)
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        com.jayvis.talk.data.GeminiAssistant.refresh(this, foreground = true)
        com.jayvis.talk.service.ExternalLauncher.resumed(this)
        updateGreeting()
        refreshPills()
        updateSetupBanner()
        controlsUi?.render()

        if (com.jayvis.talk.data.AssistantControl.isOff(this)) {
            statusText.text = "MyJayvis is off • Microphone is off"
            return
        }
        if (openedByStoppingNotification) {
            openedByStoppingNotification = false
            return
        }
        if (JayvisRuntimeBus.snapshot.enrolling ||
            (JayvisRuntimeBus.snapshot.serviceRunning &&
                JayvisRuntimeBus.snapshot.activeReminder != null &&
                JayvisRuntimeBus.snapshot.state != AssistantState.IDLE &&
                JayvisRuntimeBus.snapshot.state != AssistantState.WAKE_LISTENING)) {
            return
        }

        if (SetupActivity.showFirstSetup(this)) {
            sendServiceAction(JayvisVoiceService.ACTION_START_STANDBY)
            return
        }

        // Zero-touch startup: once mic permission is granted, keep service alive and listen immediately
        if (hasMicPermission()) {
            val currentState = JayvisRuntimeBus.snapshot.state
            if (!autoStartedThisResume && prefs.alwaysListenInApp &&
                (currentState == AssistantState.IDLE || currentState == AssistantState.WAKE_LISTENING)
            ) {
                autoStartedThisResume = true
                sendServiceAction(JayvisVoiceService.ACTION_START_CONVERSATION)
            } else {
                sendServiceAction(JayvisVoiceService.ACTION_START_STANDBY)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        com.jayvis.talk.service.ExternalLauncher.paused(this)
        autoStartedThisResume = false
    }

    override fun onStop() {
        com.jayvis.talk.data.GeminiAssistant.removeListener(aiModeListener)
        micTestUi?.stop()
        controlsUi?.stop()
        JayvisRuntimeBus.removeLevelListener(levelListener)
        JayvisRuntimeBus.removeListener(snapshotListener)
        super.onStop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updateSetupBanner()
        if (hasMicPermission()) {
            sendServiceAction(JayvisVoiceService.ACTION_SYNC_NOW)
            if (prefs.alwaysListenInApp) {
                sendServiceAction(JayvisVoiceService.ACTION_START_CONVERSATION)
            } else {
                sendServiceAction(JayvisVoiceService.ACTION_START_STANDBY)
            }
        }
    }

    private fun renderSnapshot(snap: AssistantUiSnapshot) {
        controlsUi?.render()
        orbView.setAssistantState(snap.state)
        statusText.text = if (com.jayvis.talk.data.AssistantControl.isOff(this))
            "MyJayvis is off • Microphone is off" else snap.statusText
        findViewById<TextView>(R.id.micTrailText).text = snap.micTrail
        lastErrorText.text = if (snap.lastError.isNotBlank()) "Last issue: ${snap.lastError}" else "Last issue: none"

        userText.text = if (snap.lastUserText.isNotBlank()) {
            "You: ${snap.lastUserText}"
        } else {
            "You: Say MyJayvis, then give a voice command."
        }

        jayvisText.text = if (snap.lastJayvisText.isNotBlank()) {
            "MyJayvis: ${snap.lastJayvisText}"
        } else {
            "MyJayvis: Good day, Jaya! Say MyJayvis, then ask for your classes, set an alarm, play a lecture, or ask for a story."
        }

        val (h, m) = CalendarSyncManager.currentHourMinute()
        val reminders = snap.todayReminders.ifEmpty {
            prefs.loadTodayReminders(CalendarSyncManager.todayKey())
        }
        val next = CalendarParser.findNextReminder(reminders, h, m)
        if (next != null) {
            nextReminderCard.visibility = View.VISIBLE
            nextReminderText.text = "Next at ${next.timeLabel} • ${next.text}"
            currentNextUrl = next.url
            nextReminderPlayBtn.visibility = if (next.url != null) View.VISIBLE else View.GONE
        } else {
            nextReminderCard.visibility = View.VISIBLE
            nextReminderText.text = if (reminders.isEmpty()) {
                "Today's [jayvis-day] schedule will appear here once synced."
            } else {
                "All ${reminders.size} reminders for today are complete. Enjoy your evening!"
            }
            currentNextUrl = null
            nextReminderPlayBtn.visibility = View.GONE
        }
    }

    private fun updateGreeting() {
        val (hour, _) = CalendarSyncManager.currentHourMinute()
        greetingText.text = when {
            hour < 12 -> "Good morning, Jaya"
            hour < 17 -> "Good afternoon, Jaya"
            else -> "Good evening, Jaya"
        }
    }

    private fun refreshPills() {
        langPill.text = when (prefs.languageMode) {
            "en-IN" -> "EN-IN"
            "hi-IN" -> "HI-IN"
            else -> "Auto EN/HI"
        }
        wakePill.text = if (prefs.wakePhraseEnabled) "\"MyJayvis\" ON" else "\"MyJayvis\" OFF"
    }

    private fun updateSetupBanner() {
        when {
            !hasMicPermission() -> {
                setupBanner.visibility = View.VISIBLE
                setupBannerText.text = "Allow Microphone & Calendar so MyJayvis can speak reminders and listen hands-free."
                setupFixBtn.text = "Allow"
            }
            else -> {
                setupBanner.visibility = View.GONE
            }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestEssentialPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CALENDAR)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1001)
        }
    }

    private fun sendServiceAction(action: String) {
        if (com.jayvis.talk.data.AssistantControl.isOff(this)) return
        val intent = Intent(this, JayvisVoiceService::class.java).apply {
            this.action = action
            putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            try {
                startService(intent)
            } catch (_: Exception) {
            }
        }
    }
}
