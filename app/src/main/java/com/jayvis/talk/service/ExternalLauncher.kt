package com.jayvis.talk.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.jayvis.talk.R
import java.util.Collections
import java.util.WeakHashMap

object ExternalLauncher {
    enum class Result { OPENED, NOTIFICATION, UNAVAILABLE }
    private val visible = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    fun resumed(activity: Activity) { visible.add(activity) }
    fun paused(activity: Activity) { visible.remove(activity) }

    fun canLaunch(context: Context): Boolean =
        visible.isNotEmpty() || Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)

    fun url(url: String): Intent? {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" && uri.scheme != "http") return null
        return Intent(Intent.ACTION_VIEW, uri)
    }

    fun alarm(hour: Int, minute: Int) = Intent(AlarmClock.ACTION_SET_ALARM).apply {
        putExtra(AlarmClock.EXTRA_HOUR, hour)
        putExtra(AlarmClock.EXTRA_MINUTES, minute)
        putExtra(AlarmClock.EXTRA_MESSAGE, "MyJayvis alarm")
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    }

    fun timer(minutes: Int) = Intent(AlarmClock.ACTION_SET_TIMER).apply {
        putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
        putExtra(AlarmClock.EXTRA_MESSAGE, "MyJayvis timer")
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    }

    @Suppress("DEPRECATION")
    fun app(context: Context, name: String): Intent? {
        val pm = context.packageManager
        val packages = when (name) {
            "YouTube" -> listOf("com.google.android.youtube")
            "WhatsApp" -> listOf("com.whatsapp", "com.whatsapp.w4b")
            else -> emptyList()
        }
        for (p in packages) {
            pm.getLaunchIntentForPackage(p)?.let { return it }
        }
        val target = name.lowercase().replace(Regex("[^a-z0-9]"), "")
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (info in pm.queryIntentActivities(launcher, 0)) {
            val label = info.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "")
            if (label == target || (target == "geo7" && label.startsWith("geo7"))) {
                val p = info.activityInfo.packageName
                return pm.getLaunchIntentForPackage(p) ?: Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(p, info.activityInfo.name)
            }
        }
        return if (name == "YouTube") url("https://www.youtube.com") else null
    }

    const val EXTRA_TARGET = "launch_target"
    const val EXTRA_CREATED = "launch_created"
    const val EXTRA_LABEL = "launch_label"
    const val LAUNCH_EXPIRY_MS = 120_000L
    private const val NOTIFICATION_ID = 7200

    fun canUseFullScreen(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()
    }

    fun cancelPending(context: Context) {
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun launch(context: Context, intent: Intent?, label: String): Result {
        if (intent == null) return Result.UNAVAILABLE
        if (com.jayvis.talk.data.AssistantControl.isOff(context)) return Result.UNAVAILABLE
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        if (resolved == null && intent.component == null) return Result.UNAVAILABLE

        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        val asleep = !pm.isInteractive || keyguard.isKeyguardLocked
        val alarm = intent.action == AlarmClock.ACTION_SET_ALARM || intent.action == AlarmClock.ACTION_SET_TIMER

        if (asleep && !alarm) {
            val bridge = Intent(context, com.jayvis.talk.ui.LaunchActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_TARGET, intent)
                putExtra(EXTRA_LABEL, label)
                putExtra(EXTRA_CREATED, android.os.SystemClock.elapsedRealtime())
            }
            if (canLaunch(context)) {
                try {
                    // Turn the screen on briefly so the bridge activity becomes visible.
                    try {
                        pm.newWakeLock(
                            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                            android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                            android.os.PowerManager.ON_AFTER_RELEASE,
                            "JayvisTalk:OpenApp"
                        ).acquire(3000L)
                    } catch (_: Exception) {}
                    context.startActivity(bridge)
                    return Result.OPENED
                } catch (_: Exception) {
                    // Try the full-screen notification below.
                }
            }
            if (canUseFullScreen(context) && postNotification(context, bridge, label, true)) {
                return Result.OPENED
            }
            return if (showTapNotification(context, intent, label)) Result.NOTIFICATION else Result.UNAVAILABLE
        }

        if (canLaunch(context)) {
            try {
                context.startActivity(intent)
                return Result.OPENED
            } catch (_: Exception) {
                // Fall back to a notification.
            }
        }
        return if (showTapNotification(context, intent, label)) Result.NOTIFICATION else Result.UNAVAILABLE
    }

    fun showTapNotification(context: Context, intent: Intent, label: String): Boolean =
        postNotification(context, intent, label, false)

    private fun postNotification(context: Context, intent: Intent, label: String, fullScreen: Boolean): Boolean {
        return try {
            if (com.jayvis.talk.data.AssistantControl.isOff(context)) return false
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = "jayvis_open_requested"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel(channel, "Open requested apps and lectures", NotificationManager.IMPORTANCE_HIGH))
                if (nm.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            }
            if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            val pi = PendingIntent.getActivity(
                context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_sun_notif)
                .setContentTitle("MyJayvis • $label")
                .setContentText(if (fullScreen) "Opening…" else "Tap to continue")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setTimeoutAfter(LAUNCH_EXPIRY_MS)
            if (fullScreen) {
                builder.setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setFullScreenIntent(pi, true)
            }
            nm.notify(NOTIFICATION_ID, builder.build())
            true
        } catch (_: Exception) {
            false
        }
    }
}
