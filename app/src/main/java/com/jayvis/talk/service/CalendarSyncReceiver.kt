package com.jayvis.talk.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.SecurePrefs

class CalendarSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        Thread {
            try {
                val prefs = SecurePrefs(context)
                val reminders = CalendarSyncManager.syncTodayReminders(context, prefs)
                ReminderScheduler.scheduleTodayReminders(context, reminders)
                ReminderScheduler.scheduleCalendarSyncs(context)
                JayvisRuntimeBus.notifyRemindersUpdated(reminders)
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION_SYNC_CALENDAR = "com.jayvis.talk.ACTION_SYNC_CALENDAR"
    }
}
