package com.jayvis.talk.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.data.AssistantControl
import com.jayvis.talk.data.SpeakerVerifier
import com.jayvis.talk.service.AssistantUiSnapshot
import com.jayvis.talk.service.JayvisRuntimeBus
import com.jayvis.talk.service.JayvisVoiceService

class AssistantControlsUi(private val activity: Activity, private val requestPermission: () -> Unit) {
    private val power = Button(activity)
    private val voice = Button(activity)
    private var dialog: AlertDialog? = null
    private var renderVoice: (() -> Unit)? = null
    private val listener: (AssistantUiSnapshot) -> Unit = {
        render()
        renderVoice?.invoke()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun background(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(18).toFloat()
    }

    init {
        val root = (activity.findViewById<ViewGroup>(android.R.id.content)).getChildAt(0) as LinearLayout
        power.apply {
            isAllCaps = false
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            contentDescription = "MyJayvis on or off"
        }
        voice.apply {
            isAllCaps = false
            textSize = 14f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setBackgroundResource(R.drawable.pill_pastel_soft)
            minHeight = dp(42)
        }
        root.addView(power, 1, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(60)
        ).apply { topMargin = dp(12) })
        root.addView(voice, 2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(6) })

        root.addView(HelpUi.button(activity, "What MyJayvis can do") { HelpUi.show(activity) }, 3,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(6)
            })

        power.setOnClickListener {
            if (AssistantControl.isOff(activity)) turnOn() else turnOff()
        }
        voice.setOnClickListener { showVoiceDialog() }
        render()
    }

    private fun turnOn() {
        if (!micAllowed()) {
            requestPermission()
            return
        }
        AssistantControl.setOff(activity, false)
        send(JayvisVoiceService.ACTION_TURN_ON)
        render()
    }

    private fun turnOff() {
        AssistantControl.setOff(activity, true)
        if (JayvisVoiceService.powerOffCurrent()) {
            render()
            return
        }
        val running = JayvisRuntimeBus.snapshot.serviceRunning
        if (running) {
            try {
                activity.startService(Intent(activity, JayvisVoiceService::class.java).apply {
                    action = JayvisVoiceService.ACTION_TURN_OFF
                })
            } catch (_: Exception) {
                activity.stopService(Intent(activity, JayvisVoiceService::class.java))
            }
        } else {
            activity.stopService(Intent(activity, JayvisVoiceService::class.java))
        }
        JayvisRuntimeBus.update {
            it.copy(state = AssistantState.IDLE, statusText = "MyJayvis is off • Microphone is off")
        }
        render()
    }

    private fun micAllowed() =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun send(action: String) {
        val intent = Intent(activity, JayvisVoiceService::class.java).apply {
            this.action = action
            putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
        }
        try {
            ContextCompat.startForegroundService(activity, intent)
        } catch (_: Exception) {
            Toast.makeText(activity, "Could not start MyJayvis", Toast.LENGTH_SHORT).show()
        }
    }

    fun render() {
        val off = AssistantControl.isOff(activity)
        power.text = if (off) "MyJayvis is OFF  •  Tap to turn ON" else "MyJayvis is ON  •  Tap to turn OFF"
        power.background = background(
            ContextCompat.getColor(activity, if (off) R.color.pastel_coral else R.color.pastel_mint)
        )
        voice.text = when {
            JayvisRuntimeBus.snapshot.enrolling -> "Learning my voice… Tap to view"
            SpeakerVerifier.enabled(activity) -> "My voice • Ignoring other voices"
            SpeakerVerifier.enrolled(activity) -> "My voice • All voices accepted"
            else -> "Learn my voice"
        }
    }

    @Suppress("DEPRECATION")
    private fun showVoiceDialog() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(8))
            setBackgroundColor(ContextCompat.getColor(activity, R.color.bg_cream))
        }
        fun label(text: String, size: Float = 15f): TextView = TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding(0, dp(6), 0, dp(6))
        }
        content.addView(label(
            "Read three short sentences aloud, one at a time, after MyJayvis asks. Your voice profile stays on this phone.",
        ))
        val status = label("", 18f)
        content.addView(status)

        val learn = Button(activity).apply { isAllCaps = false }
        content.addView(learn)

        val ignore = Switch(activity).apply {
            text = "Ignore other voices"
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding(0, dp(12), 0, dp(12))
        }
        content.addView(ignore)

        val sensitivity = label("")
        content.addView(sensitivity)
        val slider = SeekBar(activity).apply {
            max = 100
            progress = SpeakerVerifier.strictness(activity)
            contentDescription = "Voice matching strictness"
        }
        content.addView(slider)
        content.addView(label(
            "Move left if MyJayvis ignores you. Move right if it responds to other people. Voice recognition is not a security lock and may be less accurate in a noisy car.",
            13f
        ))
        val delete = Button(activity).apply {
            text = "Delete my voice profile"
            isAllCaps = false
        }
        content.addView(delete)

        var updating = false
        renderVoice = {
            val enrolled = SpeakerVerifier.enrolled(activity)
            val snap = JayvisRuntimeBus.snapshot
            status.text = snap.enrollment.ifBlank {
                if (enrolled) "Your voice is saved on this phone." else "MyJayvis has not learned your voice yet."
            }
            status.visibility = android.view.View.VISIBLE
            learn.text = when {
                snap.enrolling -> "Cancel voice learning"
                enrolled -> "Learn my voice again"
                else -> "Learn my voice"
            }
            updating = true
            ignore.isEnabled = enrolled
            ignore.isChecked = enrolled && SpeakerVerifier.ignoreOthers(activity)
            updating = false
            delete.isEnabled = enrolled
            sensitivity.text = when {
                slider.progress < 35 -> "Voice match: relaxed"
                slider.progress > 65 -> "Voice match: strict"
                else -> "Voice match: balanced"
            } + " (" + slider.progress + ")"
        }
        ignore.setOnCheckedChangeListener { _, checked ->
            if (!updating) {
                SpeakerVerifier.setIgnoreOthers(activity, checked)
                if (!AssistantControl.isOff(activity) && JayvisRuntimeBus.snapshot.serviceRunning &&
                    !JayvisRuntimeBus.snapshot.enrolling
                ) send(JayvisVoiceService.ACTION_REFRESH_SETTINGS)
                render()
            }
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) SpeakerVerifier.setStrictness(activity, progress)
                if (fromUser) renderVoice?.invoke()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        learn.setOnClickListener {
            if (JayvisRuntimeBus.snapshot.enrolling) {
                send(JayvisVoiceService.ACTION_CANCEL_ENROLLMENT)
            } else if (!micAllowed()) {
                requestPermission()
            } else if (AssistantControl.isOff(activity)) {
                Toast.makeText(activity, "Turn MyJayvis on first to learn your voice", Toast.LENGTH_LONG).show()
            } else {
                send(JayvisVoiceService.ACTION_ENROLL)
            }
        }
        delete.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("Delete voice profile?")
                .setMessage("MyJayvis will respond to all voices until you teach it your voice again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    if (JayvisRuntimeBus.snapshot.enrolling) {
                        Toast.makeText(activity, "Cancel voice learning first", Toast.LENGTH_SHORT).show()
                    } else {
                        SpeakerVerifier.delete(activity)
                        JayvisRuntimeBus.update { it.copy(enrollment = "") }
                        render()
                        renderVoice?.invoke()
                    }
                }.show()
        }
        val scroll = ScrollView(activity).apply { addView(content) }
        dialog = AlertDialog.Builder(activity)
            .setTitle("My voice")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .create()
        dialog?.setOnDismissListener {
            if (JayvisRuntimeBus.snapshot.enrolling && JayvisRuntimeBus.snapshot.serviceRunning) {
                try {
                    activity.startService(Intent(activity, JayvisVoiceService::class.java).apply {
                        action = JayvisVoiceService.ACTION_CANCEL_ENROLLMENT
                    })
                } catch (_: Exception) {}
            }
            renderVoice = null
            dialog = null
        }
        renderVoice?.invoke()
        dialog?.show()
    }

    fun start() {
        JayvisRuntimeBus.addListener(listener)
        render()
    }

    fun stop() {
        JayvisRuntimeBus.removeListener(listener)
    }

    fun destroy() {
        dialog?.dismiss()
    }
}
