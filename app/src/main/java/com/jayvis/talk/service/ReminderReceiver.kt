package com.jayvis.talk.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.ui.ReminderActivity

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val hour = intent.getIntExtra(EXTRA_HOUR, 0)
        val minute = intent.getIntExtra(EXTRA_MINUTE, 0)
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL)
        if (text.isBlank()) return
        val localId = intent.getStringExtra(LocalReminders.EXTRA_ID)
        if (localId != null && !LocalReminders.consume(context, localId)) return

        // Brief wake lock to ensure service & activity wake cleanly from Doze
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JayvisTalk:ReminderReceiver")
        try {
            wl.acquire(15_000L)
        } catch (_: Exception) {
        }

        val oldSnooze = intent.getStringExtra(ReminderScheduler.EXTRA_SNOOZE_ID)
        if (oldSnooze != null) {
            ReminderScheduler.completeSnooze(context, oldSnooze)
            return
        }
        // When Jayvis is off, never open the microphone and never speak without permission.
        if (com.jayvis.talk.data.AssistantControl.isOff(context)) {
            showFullScreenReminderNotification(context, hour, minute, text, url)
            return
        }

        val svcIntent = Intent(context, JayvisVoiceService::class.java).apply {
            action = JayvisVoiceService.ACTION_SPEAK_REMINDER
            putExtra(EXTRA_HOUR, hour)
            putExtra(EXTRA_MINUTE, minute)
            putExtra(EXTRA_TEXT, text)
            if (url != null) putExtra(EXTRA_URL, url)
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (_: Exception) {
            try {
                context.startService(svcIntent)
            } catch (_: Exception) {
                // Do not reveal the reminder or speak it without permission.
            }
        }
    }

    fun showFullScreenReminderNotification(
        context: Context,
        hour: Int,
        minute: Int,
        text: String,
        url: String?
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_REMINDER,
                "MyJayvis Spoken Reminders",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Full-screen bright spoken reminders from MyJayvis"
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }

        val fullScreenIntent = Intent(context, ReminderActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_HOUR, hour)
            putExtra(EXTRA_MINUTE, minute)
            putExtra(EXTRA_TEXT, text)
            if (url != null) putExtra(EXTRA_URL, url)
        }
        val pi = PendingIntent.getActivity(
            context,
            5100,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val displayText = com.jayvis.talk.core.VoiceRules.OPENER
        val timeLabel = "%02d:%02d".format(hour, minute)
        val notification = NotificationCompat.Builder(context, CHANNEL_REMINDER)
            .setSmallIcon(R.drawable.ic_sun_notif)
            .setContentTitle("MyJayvis • $timeLabel")
            .setContentText(displayText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(displayText))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .build()

        try {
            nm.notify(NOTIF_ID_REMINDER, notification)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        fun dismiss(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID_REMINDER)
        }

        const val ACTION_FIRE_REMINDER = "com.jayvis.talk.ACTION_FIRE_REMINDER"
        const val EXTRA_HOUR = "extra_hour"
        const val EXTRA_MINUTE = "extra_minute"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_URL = "extra_url"
        const val CHANNEL_REMINDER = "jayvis_reminder_channel"
        const val NOTIF_ID_REMINDER = 2002
    }
}
