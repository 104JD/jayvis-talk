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
        putExtra(AlarmClock.EXTRA_MESSAGE, "Jayvis alarm")
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    }

    fun timer(minutes: Int) = Intent(AlarmClock.ACTION_SET_TIMER).apply {
        putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
        putExtra(AlarmClock.EXTRA_MESSAGE, "Jayvis timer")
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

    @Suppress("DEPRECATION")
    fun launch(context: Context, intent: Intent?, label: String): Result {
        if (intent == null) return Result.UNAVAILABLE
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        if (resolved == null && intent.component == null) return Result.UNAVAILABLE
        if (canLaunch(context)) {
            return try {
                context.startActivity(intent)
                Result.OPENED
            } catch (_: Exception) {
                Result.UNAVAILABLE
            }
        }
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = "jayvis_open_requested"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel(channel, "Open requested apps and lectures", NotificationManager.IMPORTANCE_HIGH))
            }
            if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                return Result.UNAVAILABLE
            }
            val pi = PendingIntent.getActivity(
                context, 7200, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(7200, NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_sun_notif)
                .setContentTitle("Jayvis • $label")
                .setContentText("Tap to continue")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build())
            Result.NOTIFICATION
        } catch (_: Exception) {
            Result.UNAVAILABLE
        }
    }
}
