package com.jayvis.talk.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.service.AssistantUiSnapshot
import com.jayvis.talk.service.JayvisRuntimeBus
import com.jayvis.talk.service.JayvisVoiceService
import com.jayvis.talk.service.ReminderReceiver

class ReminderActivity : Activity() {

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        SpeechInterruptUi.volumeKey(event)
        return super.dispatchKeyEvent(event)
    }
    private lateinit var timeBadge: TextView
    private lateinit var reminderMessage: TextView
    private lateinit var reminderStatus: TextView
    private lateinit var reminderOrb: BreathingOrbView
    private lateinit var playUrlBtn: Button
    private lateinit var replySnippet: TextView

    private var reminderUrl: String? = null

    private val snapshotListener: (AssistantUiSnapshot) -> Unit = { snap ->
        reminderOrb.setAssistantState(snap.state)
        reminderStatus.text = snap.statusText + "\n" + snap.micTrail +
            (if (snap.lastError.isNotBlank()) "\nLast issue: " + snap.lastError else "")
        if (snap.lastUserText.isNotBlank()) {
            replySnippet.visibility = View.VISIBLE
            replySnippet.text = "You: ${snap.lastUserText}\nMyJayvis: ${snap.lastJayvisText}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SpeechInterruptUi.consumeNotificationTap(intent)
        configureLockScreenWake()
        setContentView(R.layout.activity_reminder)
        ScreenInsets.apply(this)

        timeBadge = findViewById(R.id.reminderTimeBadge)
        reminderMessage = findViewById(R.id.reminderMessageText)
        reminderStatus = findViewById(R.id.reminderStatusText)
        reminderOrb = findViewById(R.id.reminderOrb)
        playUrlBtn = findViewById(R.id.reminderPlayBtn)
        replySnippet = findViewById(R.id.reminderReplySnippet)

        bindFromIntent(intent)

        reminderOrb.setOnClickListener {
            if (com.jayvis.talk.data.AssistantControl.isOff(this)) return@setOnClickListener
            val svc = Intent(this, JayvisVoiceService::class.java).apply {
                action = JayvisVoiceService.ACTION_BARGE_IN
            }
            try {
                ContextCompat.startForegroundService(this, svc)
            } catch (_: Exception) {
            }
        }

        playUrlBtn.setOnClickListener {
            val u = reminderUrl ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
            } catch (_: Exception) {
            }
        }

        findViewById<Button>(R.id.reminderDoneBtn).setOnClickListener {
            if (com.jayvis.talk.data.AssistantControl.isOff(this)) {
                if (JayvisRuntimeBus.snapshot.serviceRunning) {
                    try {
                        startService(Intent(this, JayvisVoiceService::class.java).apply {
                            action = JayvisVoiceService.ACTION_STOP_AND_STANDBY
                        })
                    } catch (_: Exception) {}
                }
                finish()
                return@setOnClickListener
            }
            val svc = Intent(this, JayvisVoiceService::class.java).apply {
                action = JayvisVoiceService.ACTION_STOP_AND_STANDBY
            }
            try {
                ContextCompat.startForegroundService(this, svc)
            } catch (_: Exception) {
            }
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        SpeechInterruptUi.consumeNotificationTap(intent)
        setIntent(intent)
        bindFromIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        JayvisRuntimeBus.addListener(snapshotListener)
    }

    override fun onStop() {
        JayvisRuntimeBus.removeListener(snapshotListener)
        super.onStop()
    }

    private fun bindFromIntent(intent: Intent?) {
        val hour = intent?.getIntExtra(ReminderReceiver.EXTRA_HOUR, 0) ?: 0
        val minute = intent?.getIntExtra(ReminderReceiver.EXTRA_MINUTE, 0) ?: 0
        val text = intent?.getStringExtra(ReminderReceiver.EXTRA_TEXT).orEmpty()
        reminderUrl = intent?.getStringExtra(ReminderReceiver.EXTRA_URL)

        timeBadge.text = "%02d:%02d".format(hour, minute)
        reminderMessage.text = com.jayvis.talk.core.VoiceRules.OPENER + "\nTap here to show the reminder."
        playUrlBtn.visibility = View.GONE
        reminderMessage.setOnClickListener {
            reminderMessage.text = com.jayvis.talk.core.ReminderSpeech.clean(text)
            playUrlBtn.visibility = if (reminderUrl != null) View.VISIBLE else View.GONE
            reminderMessage.setOnClickListener(null)
        }
    }

    private fun configureLockScreenWake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            try {
                km.requestDismissKeyguard(this, null)
            } catch (_: Exception) {
            }
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onResume() {
        super.onResume()
        com.jayvis.talk.service.ExternalLauncher.resumed(this)
    }
    override fun onPause() {
        com.jayvis.talk.service.ExternalLauncher.paused(this)
        super.onPause()
    }
}
