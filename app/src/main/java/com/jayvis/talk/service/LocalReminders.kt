package com.jayvis.talk.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.ui.MainActivity
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID

/** Persistent one-time reminders created by voice, independent of calendar sync. */
object LocalReminders {
    const val EXTRA_ID = "extra_local_reminder_id"

    data class Saved(val id: String, val at: Long, val text: String)

    private fun prefs(context: Context) =
        context.getSharedPreferences("jayvis_local_reminders", Context.MODE_PRIVATE)

    @Synchronized
    fun all(context: Context): List<Saved> = prefs(context).all.mapNotNull { (id, value) ->
        try {
            val o = JSONObject(value as String)
            Saved(id, o.getLong("at"), o.getString("text"))
        } catch (_: Exception) { null }
    }.sortedBy { it.at }

    @Synchronized
    fun add(context: Context, at: Long, text: String): Boolean {
        if (all(context).size >= 100) return false
        val saved = Saved(UUID.randomUUID().toString(), at, text)
        val json = JSONObject().put("at", at).put("text", text).toString()
        if (!prefs(context).edit().putString(saved.id, json).commit()) return false
        try {
            schedule(context, saved)
        } catch (e: Exception) {
            prefs(context).edit().remove(saved.id).commit()
            return false
        }
        return true
    }

    @Synchronized
    fun consume(context: Context, id: String): Boolean {
        val p = prefs(context)
        if (!p.contains(id)) return false
        p.edit().remove(id).commit()
        return true
    }

    @Synchronized
    fun restore(context: Context) {
        for (saved in all(context)) {
            try { schedule(context, saved) } catch (_: Exception) {}
        }
    }

    private fun schedule(context: Context, saved: Saved) {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply { timeInMillis = saved.at }
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_FIRE_REMINDER
            data = Uri.parse("jayvis-local://reminder/" + saved.id)
            putExtra(EXTRA_ID, saved.id)
            putExtra(ReminderReceiver.EXTRA_HOUR, c.get(Calendar.HOUR_OF_DAY))
            putExtra(ReminderReceiver.EXTRA_MINUTE, c.get(Calendar.MINUTE))
            putExtra(ReminderReceiver.EXTRA_TEXT, saved.text)
        }
        val pi = PendingIntent.getBroadcast(
            context, 7000, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = maxOf(saved.at, System.currentTimeMillis() + 2000L)
        val show = PendingIntent.getActivity(
            context, 7001, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (ReminderScheduler.canScheduleExactAlarms(context)) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}
