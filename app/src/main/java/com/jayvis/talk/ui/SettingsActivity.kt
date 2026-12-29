package com.jayvis.talk.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.SecurePrefs
import com.jayvis.talk.service.JayvisVoiceService
import com.jayvis.talk.service.ReminderScheduler

class SettingsActivity : Activity() {
    private lateinit var prefs: SecurePrefs

    private lateinit var apiKeyInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var langGroup: RadioGroup
    private lateinit var alwaysListenSwitch: Switch
    private lateinit var wakeSwitch: Switch
    private lateinit var googleSpeechSwitch: Switch
    private var micTestUi: MicTestUi? = null

    override fun onStart() {
        super.onStart()
        micTestUi?.start()
    }

    override fun onStop() {
        micTestUi?.stop()
        super.onStop()
    }
    private lateinit var reliabilitySummary: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        ScreenInsets.apply(this)
        prefs = SecurePrefs(this)

        apiKeyInput = findViewById(R.id.apiKeyInput)
        modelInput = findViewById(R.id.modelInput)
        langGroup = findViewById(R.id.langRadioGroup)
        alwaysListenSwitch = findViewById(R.id.alwaysListenSwitch)
        wakeSwitch = findViewById(R.id.wakePhraseSwitch)
        googleSpeechSwitch = findViewById(R.id.googleSpeechSwitch)
        micTestUi = MicTestUi(this, R.id.googleSpeechSwitch)
        reliabilitySummary = findViewById(R.id.reliabilitySummary)

        apiKeyInput.setText(prefs.apiKey)
        modelInput.setText(prefs.modelName)
        alwaysListenSwitch.isChecked = prefs.alwaysListenInApp
        wakeSwitch.isChecked = prefs.wakePhraseEnabled
        googleSpeechSwitch.isChecked = prefs.useGoogleSpeechEngine

        when (prefs.languageMode) {
            "en-IN" -> langGroup.check(R.id.radioEnIn)
            "hi-IN" -> langGroup.check(R.id.radioHiIn)
            else -> langGroup.check(R.id.radioAuto)
        }

        run {
            val parent = modelInput.parent as android.widget.LinearLayout
            val button = Button(this).apply {
                text = "Test Gemini"
                isAllCaps = false
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
                setBackgroundResource(R.drawable.pill_pastel_soft)
            }
            val resultView = TextView(this).apply {
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
                textSize = 14f
                visibility = android.view.View.GONE
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = (10 * resources.displayMetrics.density).toInt()
            parent.addView(button, lp)
            parent.addView(resultView, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            button.setOnClickListener {
                // Test an edited field if present; otherwise use the key saved on the phone.
                val entered = com.jayvis.talk.core.GeminiSupport.cleanKey(apiKeyInput.text.toString())
                val saved = com.jayvis.talk.core.GeminiSupport.cleanKey(prefs.apiKey)
                val key = if (entered.isNotEmpty()) entered else saved
                val model = modelInput.text.toString().trim().ifBlank { prefs.modelName }
                button.isEnabled = false
                resultView.visibility = android.view.View.VISIBLE
                resultView.text = "Testing Gemini…"
                val app = applicationContext
                Thread {
                    val client = com.jayvis.talk.data.GeminiClient(app)
                    val result = client.testText(key, model)
                    if (key != saved) com.jayvis.talk.data.GeminiClient.clearCache(app)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        button.isEnabled = true
                        val nl = System.lineSeparator()
                        resultView.text = when (result) {
                            is com.jayvis.talk.data.GeminiResult.Success ->
                                listOf(
                                    "Gemini works",
                                    "Model: " + result.model,
                                    "HTTP " + result.httpCode,
                                    "Reply: " + com.jayvis.talk.core.GeminiSupport.redact(result.reply, key).take(120)
                                ).joinToString(nl)
                            is com.jayvis.talk.data.GeminiResult.Failure ->
                                listOf(
                                    "Gemini test failed",
                                    "Model: " + result.model.ifBlank { "none selected" },
                                    com.jayvis.talk.core.GeminiSupport.redact(result.detail, key),
                                    result.friendlyMessage
                                ).joinToString(nl)
                        }
                    }
                }.start()
            }
        }

        findViewById<TextView>(R.id.apiKeyHelpText).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
            } catch (_: Exception) {
            }
        }

        findViewById<Button>(R.id.saveSettingsBtn).setOnClickListener {
            prefs.apiKey = apiKeyInput.text.toString().trim()
            prefs.modelName = modelInput.text.toString().trim().ifBlank { SecurePrefs.DEFAULT_MODEL }
            prefs.languageMode = when (langGroup.checkedRadioButtonId) {
                R.id.radioEnIn -> "en-IN"
                R.id.radioHiIn -> "hi-IN"
                else -> "auto"
            }
            prefs.alwaysListenInApp = alwaysListenSwitch.isChecked
            prefs.wakePhraseEnabled = wakeSwitch.isChecked
            prefs.useGoogleSpeechEngine = googleSpeechSwitch.isChecked

            sendServiceAction(JayvisVoiceService.ACTION_REFRESH_SETTINGS)
            Toast.makeText(this, "Saved securely!", Toast.LENGTH_SHORT).show()
            finish()
        }

        findViewById<Button>(R.id.fixPermissionsBtn).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CALENDAR
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 2001)
        }

        findViewById<Button>(R.id.fixBatteryBtn).setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }

        findViewById<Button>(R.id.fixExactAlarmBtn).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    })
                } catch (_: Exception) {
                }
            } else {
                Toast.makeText(this, "Exact alarms are already enabled on this Android version.", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.syncCalendarBtn).setOnClickListener {
            Thread {
                val reminders = CalendarSyncManager.syncTodayReminders(this, prefs)
                val scheduled = ReminderScheduler.scheduleTodayReminders(this, reminders)
                ReminderScheduler.scheduleCalendarSyncs(this)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Synced ${reminders.size} reminders (${scheduled} upcoming).",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.start()
        }

        findViewById<Button>(R.id.testReminderBtn).setOnClickListener {
            ReminderScheduler.scheduleTestReminder(this, delaySeconds = 5)
            Toast.makeText(this, "Test reminder will speak in 5 seconds — you can lock your screen!", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.backBtn).setOnClickListener {
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshReliabilityStatus()
    }

    private fun refreshReliabilityStatus() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val cal = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val exact = ReminderScheduler.canScheduleExactAlarms(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryFree = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(packageName)
        } else true

        fun mark(ok: Boolean) = if (ok) "Ready" else "Needs fix"
        reliabilitySummary.text =
            "Microphone: ${mark(mic)}  •  Calendar: ${mark(cal)}\n" +
            "Exact Alarms: ${mark(exact)}  •  Battery Unrestricted: ${mark(batteryFree)}"
    }

    private fun sendServiceAction(action: String) {
        if (com.jayvis.talk.data.AssistantControl.isOff(this)) return
        val intent = Intent(this, JayvisVoiceService::class.java).apply {
            this.action = action
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
        }
    }
}
