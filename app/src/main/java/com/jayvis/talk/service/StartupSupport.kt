package com.jayvis.talk.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.data.AssistantControl

object StartupSupport {
    private const val ID = 2002
    private const val CHANNEL = "jayvis_startup"

    fun notifyNeeded(context: Context) {
        if (AssistantControl.isOff(context)) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "MyJayvis startup", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                })
            }
            val pi = PendingIntent.getActivity(
                context, ID,
                Intent(context, com.jayvis.talk.ui.StartupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(ID, NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_sun_notif)
                .setContentTitle("MyJayvis")
                .setContentText("Android paused hands-free listening. Tap to resume.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setSilent(true)
                .build())
        } catch (_: Exception) {}
    }

    fun cancel(context: Context) {
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID)
        } catch (_: Exception) {}
    }

    fun restore(context: Context) {
        if (AssistantControl.isOff(context)) return
        val service = Intent(context, JayvisVoiceService::class.java).apply {
            action = JayvisVoiceService.ACTION_START_STANDBY
        }
        try {
            ContextCompat.startForegroundService(context, service)
        } catch (_: Exception) {
            notifyNeeded(context)
        }
    }

    /** A visible activity can restore microphone access when Android blocks a background start. */
    fun tryVisibleRestore(context: Context) {
        if (AssistantControl.isOff(context)) return
        if (Build.VERSION.SDK_INT >= 34 && Settings.canDrawOverlays(context)) {
            try {
                context.startActivity(Intent(context, com.jayvis.talk.ui.StartupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            } catch (_: Exception) {}
        }
    }
}
