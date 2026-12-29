package com.jayvis.talk.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.ui.MainActivity
import java.util.Calendar
import java.util.TimeZone

object ReminderScheduler {
    private val IST = TimeZone.getTimeZone("Asia/Kolkata")
    private const val REQ_BASE_REMINDER = 4000
    private const val REQ_DAILY_SYNC_540 = 3100
    private const val REQ_PERIODIC_SYNC = 3101
    private const val REQ_TEST_REMINDER = 3999
    private const val MAX_REMINDERS = 40

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return am.canScheduleExactAlarms()
    }

    fun scheduleTodayReminders(context: Context, reminders: List<DayReminder>): Int {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        cancelAllReminders(context, am)

        val now = Calendar.getInstance(IST).timeInMillis
        var scheduledCount = 0

        for ((index, reminder) in reminders.take(MAX_REMINDERS).withIndex()) {
            val fireCal = Calendar.getInstance(IST).apply {
                set(Calendar.HOUR_OF_DAY, reminder.hour)
                set(Calendar.MINUTE, reminder.minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (fireCal.timeInMillis <= now + 5_000L) continue

            val pi = reminderPendingIntent(context, REQ_BASE_REMINDER + index, reminder)
            scheduleExact(context, am, fireCal.timeInMillis, pi)
            scheduledCount++
        }
        return scheduledCount
    }

    private fun snoozes(context: Context) =
        context.getSharedPreferences("jayvis_snoozes", Context.MODE_PRIVATE)

    @Synchronized
    fun scheduleSnooze(context: Context, reminder: DayReminder) {
        val now = System.currentTimeMillis()
        val at = now + com.jayvis.talk.core.VoiceRules.SNOOZE_MS
        val id = java.util.UUID.randomUUID().toString()
        val sp = snoozes(context)
        val o = org.json.JSONObject().apply {
            put("hour", reminder.hour)
            put("minute", reminder.minute)
            put("text", reminder.text)
            if (reminder.url != null) put("url", reminder.url)
            put("at", at)
        }
        sp.edit().putString(id, o.toString()).commit()
        setSnoozeAlarm(context, id, reminder, at)
    }

    private fun setSnoozeAlarm(context: Context, id: String, reminder: DayReminder, at: Long) {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_FIRE_REMINDER
            data = android.net.Uri.parse("jayvis-snooze://reminder/" + id)
            putExtra(EXTRA_SNOOZE_ID, id)
            putExtra(ReminderReceiver.EXTRA_HOUR, reminder.hour)
            putExtra(ReminderReceiver.EXTRA_MINUTE, reminder.minute)
            putExtra(ReminderReceiver.EXTRA_TEXT, reminder.text)
            if (reminder.url != null) putExtra(ReminderReceiver.EXTRA_URL, reminder.url)
        }
        val pi = PendingIntent.getBroadcast(
            context, 6000, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        scheduleExact(context, am, at, pi)
    }

    @Synchronized
    fun completeSnooze(context: Context, id: String?) {
        if (id != null) snoozes(context).edit().remove(id).commit()
    }

    @Synchronized
    fun restoreSnoozes(context: Context) {
        for ((id, value) in snoozes(context).all) {
            try {
                val o = org.json.JSONObject(value as String)
                val reminder = DayReminder(
                    o.getInt("hour"), o.getInt("minute"), o.getString("text"),
                    if (o.has("url")) o.getString("url") else null
                )
                setSnoozeAlarm(context, id, reminder, maxOf(o.getLong("at"), System.currentTimeMillis() + 2000L))
            } catch (_: Exception) {
                snoozes(context).edit().remove(id).apply()
            }
        }
    }

    const val EXTRA_SNOOZE_ID = "extra_snooze_id"

    fun scheduleTestReminder(context: Context, delaySeconds: Int = 5) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val cal = Calendar.getInstance(IST)
        val testReminder = DayReminder(
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
            text = "Good day Jaya. This is your Jayvis Talk reminder test. I am listening right now if you want to reply.",
            url = null
        )
        val pi = reminderPendingIntent(context, REQ_TEST_REMINDER, testReminder)
        scheduleExact(context, am, System.currentTimeMillis() + delaySeconds * 1000L, pi)
    }

    fun scheduleCalendarSyncs(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // 1. Daily 5:40 AM IST sync
        val next540 = Calendar.getInstance(IST).apply {
            set(Calendar.HOUR_OF_DAY, 5)
            set(Calendar.MINUTE, 40)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 10_000L) {
                add(Calendar.DAY_OF_MONTH, 1)
            }
        }
        val dailyPi = syncPendingIntent(context, REQ_DAILY_SYNC_540)
        scheduleExact(context, am, next540.timeInMillis, dailyPi)

        // 2. Periodic re-sync in 3 hours
        val in3Hours = System.currentTimeMillis() + 3L * 3600_000L
        val periodicPi = syncPendingIntent(context, REQ_PERIODIC_SYNC)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, in3Hours, periodicPi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, in3Hours, periodicPi)
            }
        } catch (_: Exception) {
        }
    }

    private fun scheduleExact(
        context: Context,
        am: AlarmManager,
        triggerAtMs: Long,
        operation: PendingIntent
    ) {
        try {
            val showIntent = PendingIntent.getActivity(
                context,
                99,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (canScheduleExactAlarms(context)) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, showIntent), operation)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
            }
        } catch (_: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
            }
        }
    }

    private fun cancelAllReminders(context: Context, am: AlarmManager) {
        for (i in 0 until MAX_REMINDERS) {
            val intent = Intent(context, ReminderReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                REQ_BASE_REMINDER + i,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
            }
        }
    }

    private fun reminderPendingIntent(
        context: Context,
        requestCode: Int,
        reminder: DayReminder
    ): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_FIRE_REMINDER
            putExtra(ReminderReceiver.EXTRA_HOUR, reminder.hour)
            putExtra(ReminderReceiver.EXTRA_MINUTE, reminder.minute)
            putExtra(ReminderReceiver.EXTRA_TEXT, reminder.text)
            if (reminder.url != null) putExtra(ReminderReceiver.EXTRA_URL, reminder.url)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun syncPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, CalendarSyncReceiver::class.java).apply {
            action = CalendarSyncReceiver.ACTION_SYNC_CALENDAR
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
