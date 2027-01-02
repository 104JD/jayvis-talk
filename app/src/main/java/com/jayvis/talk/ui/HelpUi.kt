package com.jayvis.talk.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.core.OfflineContent

object HelpUi {
    fun button(activity: Activity, title: String, action: () -> Unit): Button =
        Button(activity).apply {
            text = title
            isAllCaps = false
            textSize = 14f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setBackgroundResource(R.drawable.pill_pastel_soft)
            setOnClickListener { action() }
        }

    fun show(activity: Activity) {
        val dp = activity.resources.displayMetrics.density
        val text = TextView(activity).apply {
            this.text = OfflineContent.HELP
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding((22 * dp).toInt(), (12 * dp).toInt(), (22 * dp).toInt(), (12 * dp).toInt())
            setLineSpacing(0f, 1.15f)
        }
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.bg_cream))
            addView(text)
        }
        AlertDialog.Builder(activity)
            .setTitle("What MyJayvis can do")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun open(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(activity, "This setting is not available on your phone", Toast.LENGTH_LONG).show()
        }
    }

    fun addButtons(activity: Activity, parent: LinearLayout) {
        val buttons = listOf(
            button(activity, "Hands-free setup checklist") {
                activity.startActivity(Intent(activity, SetupActivity::class.java))
            },
            button(activity, "What MyJayvis can do") { show(activity) },
            button(activity, "Allow opening apps and lectures in background") {
                open(activity, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.packageName)))
            },
            button(activity, "Offline voice settings") {
                open(activity, Intent("com.android.settings.TTS_SETTINGS"))
            }
        )
        for (b in buttons) {
            parent.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * activity.resources.displayMetrics.density).toInt() })
        }
    }
}
