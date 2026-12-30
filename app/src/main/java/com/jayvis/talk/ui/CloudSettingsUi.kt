package com.jayvis.talk.ui

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.data.CloudKeyStore
import com.jayvis.talk.data.GeminiAssistant

object CloudSettingsUi {
    fun add(activity: Activity, parent: LinearLayout) {
        val dp = activity.resources.displayMetrics.density
        fun params() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (10 * dp).toInt() }

        parent.addView(TextView(activity).apply {
            text = "Optional cloud Gemini"
            textSize = 17f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, params())

        val description = TextView(activity).apply {
            textSize = 14f
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
        }
        parent.addView(description, params())
        fun render() {
            description.text = if (CloudKeyStore.hasKey(activity))
                "A cloud key is saved on this phone. Cloud Gemini is used only for free-form talk when on-device Gemini is unavailable."
            else
                "No key is needed for Gemini on supported phones or for offline commands. If you save your own Gemini API key, free-form talk is sent to Google when on-device Gemini is unavailable."
        }
        render()

        val input = EditText(activity).apply {
            hint = "Enter Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setBackgroundResource(R.drawable.input_cream_box)
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            if (android.os.Build.VERSION.SDK_INT >= 26)
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        parent.addView(input, params())
        lateinit var remove: android.widget.Button
        parent.addView(HelpUi.button(activity, "Save cloud key") {
            val value = input.text.toString().trim()
            if (value.isEmpty() || value.any { it.isWhitespace() }) {
                Toast.makeText(activity, "Enter a valid key without spaces", Toast.LENGTH_SHORT).show()
            } else if (CloudKeyStore.save(activity, value)) {
                input.text.clear()
                GeminiAssistant.cloudChanged(activity)
                render()
                remove.visibility = View.VISIBLE
                Toast.makeText(activity, "Cloud key saved", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "Could not save the key on this phone", Toast.LENGTH_SHORT).show()
            }
        }, params())
        remove = HelpUi.button(activity, "Remove cloud key") {
            CloudKeyStore.clear(activity)
            GeminiAssistant.cloudChanged(activity)
            input.text.clear()
            render()
            remove.visibility = View.GONE
            Toast.makeText(activity, "Cloud key removed", Toast.LENGTH_SHORT).show()
        }
        remove.visibility = if (CloudKeyStore.hasKey(activity)) View.VISIBLE else View.GONE
        parent.addView(remove, params())
    }
}
