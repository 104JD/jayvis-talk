package com.jayvis.talk.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.SecurePrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val pendingResult = goAsync()
        Thread {
            try {
                val prefs = SecurePrefs(context)
                val reminders = CalendarSyncManager.syncTodayReminders(context, prefs)
                ReminderScheduler.scheduleTodayReminders(context, reminders)
                ReminderScheduler.scheduleCalendarSyncs(context)
                ReminderScheduler.restoreSnoozes(context)
                LocalReminders.restore(context)

                if (!com.jayvis.talk.data.AssistantControl.isOff(context)) {
                val svcIntent = Intent(context, JayvisVoiceService::class.java).apply {
                    this.action = JayvisVoiceService.ACTION_START_STANDBY
                }
                try {
                    ContextCompat.startForegroundService(context, svcIntent)
                } catch (_: Exception) {
                }
                }
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
