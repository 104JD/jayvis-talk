package com.jayvis.talk.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.service.AssistantUiSnapshot
import com.jayvis.talk.service.JayvisRuntimeBus
import com.jayvis.talk.service.JayvisVoiceService

/** Adds the same microphone test control to the main and settings screens. */
class MicTestUi(private val activity: Activity, anchorId: Int) {
    private val result = TextView(activity)
    private val listener: (AssistantUiSnapshot) -> Unit = { snap -> render(snap.micTest) }

    init {
        val anchor = activity.findViewById<android.view.View>(anchorId)
        val parent = anchor.parent as ViewGroup
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val button = Button(activity).apply {
            text = "Test mic"
            isAllCaps = false
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setBackgroundResource(R.drawable.pill_pastel_soft)
            minHeight = (40 * activity.resources.displayMetrics.density).toInt()
            val pad = (16 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
        }
        result.apply {
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            visibility = android.view.View.GONE
        }
        box.addView(button, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            (40 * activity.resources.displayMetrics.density).toInt()
        ))
        box.addView(result, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        parent.addView(box, parent.indexOfChild(anchor) + 1, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        button.setOnClickListener {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(activity, "Allow microphone permission first", Toast.LENGTH_SHORT).show()
            } else if (com.jayvis.talk.data.AssistantControl.isOff(activity)) {
                Toast.makeText(activity, "Turn MyJayvis on to test the microphone", Toast.LENGTH_SHORT).show()
            } else {
                val intent = Intent(activity, JayvisVoiceService::class.java).apply {
                    action = JayvisVoiceService.ACTION_TEST_MIC
                    putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
                }
                try {
                    ContextCompat.startForegroundService(activity, intent)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Could not start microphone test", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun render(text: String) {
        result.text = text
        result.visibility = if (text.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    fun start() {
        render(JayvisRuntimeBus.snapshot.micTest)
        JayvisRuntimeBus.addListener(listener)
    }

    fun stop() {
        JayvisRuntimeBus.removeListener(listener)
    }
}
