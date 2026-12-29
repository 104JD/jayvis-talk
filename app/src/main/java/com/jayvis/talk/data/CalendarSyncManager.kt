package com.jayvis.talk.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.jayvis.talk.core.CalendarParser
import com.jayvis.talk.core.DayReminder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

object CalendarSyncManager {
    private val IST = TimeZone.getTimeZone("Asia/Kolkata")

    fun todayKey(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST }
        return fmt.format(Calendar.getInstance(IST).time)
    }

    fun currentTimeLabel(): String {
        val fmt = SimpleDateFormat("h:mm a, EEEE d MMM yyyy", Locale.ENGLISH).apply { timeZone = IST }
        return fmt.format(Calendar.getInstance(IST).time)
    }

    fun currentHourMinute(): Pair<Int, Int> {
        val cal = Calendar.getInstance(IST)
        return cal.get(Calendar.HOUR_OF_DAY) to cal.get(Calendar.MINUTE)
    }

    fun hasCalendarPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun readDay(context: Context, prefs: SecurePrefs, offset: Int): List<DayReminder> {
        if (offset == 0) return syncDay(context, prefs, 0)
        return syncDay(context, prefs, offset)
    }

    fun syncTodayReminders(context: Context, prefs: SecurePrefs): List<DayReminder> = syncDay(context, prefs, 0)

    private fun syncDay(context: Context, prefs: SecurePrefs, offset: Int): List<DayReminder> {
        val targetDay = Calendar.getInstance(IST).apply { add(Calendar.DAY_OF_MONTH, offset) }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST }
        val key = fmt.format(targetDay.time)
        if (!hasCalendarPermission(context)) {
            return prefs.loadTodayReminders(key)
        }

        val cal = (targetDay.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // Pad window by 12 hours on both sides so UTC-stored all-day events are never missed in IST
        val startMs = cal.timeInMillis - 12L * 3600_000L
        val endMs = cal.timeInMillis + 36L * 3600_000L

        val found = mutableListOf<DayReminder>()
        try {
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(builder, startMs)
            ContentUris.appendId(builder, endMs)

            val projection = arrayOf(
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END
            )

            context.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val descIdx = cursor.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
                val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)

                val todayUtcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                    val istNow = targetDay
                    set(istNow.get(Calendar.YEAR), istNow.get(Calendar.MONTH), istNow.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val todayUtcStart = todayUtcCal.timeInMillis
                val todayUtcEnd = todayUtcStart + 24L * 3600_000L

                while (cursor.moveToNext()) {
                    val desc = if (descIdx >= 0) cursor.getString(descIdx) else null
                    if (!CalendarParser.isJayvisDayDescription(desc)) continue

                    val isAllDay = if (allDayIdx >= 0) cursor.getInt(allDayIdx) == 1 else false
                    val begin = if (beginIdx >= 0) cursor.getLong(beginIdx) else 0L

                    val matchesToday = if (isAllDay) {
                        begin in todayUtcStart until todayUtcEnd
                    } else {
                        begin in cal.timeInMillis until (cal.timeInMillis + 24L * 3600_000L)
                    }

                    if (matchesToday) {
                        found.addAll(CalendarParser.parse(desc))
                    }
                }
            }
        } catch (_: SecurityException) {
            return prefs.loadTodayReminders(key)
        } catch (_: Exception) {
            return prefs.loadTodayReminders(key)
        }

        val deduped = found
            .distinctBy { "${it.hour}:${it.minute}|${it.text}" }
            .sortedBy { it.minuteOfDay }

        if (offset == 0) {
            prefs.saveTodayReminders(key, deduped)
            prefs.lastCalendarSyncEpochMs = System.currentTimeMillis()
        }
        return deduped
    }
}
