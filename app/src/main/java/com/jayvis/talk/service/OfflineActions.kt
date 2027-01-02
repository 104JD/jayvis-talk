package com.jayvis.talk.service

import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.jayvis.talk.core.Command
import com.jayvis.talk.core.CommandParser
import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.core.OfflineContent
import com.jayvis.talk.core.ReminderSpeech
import com.jayvis.talk.data.CalendarSyncManager
import com.jayvis.talk.data.SecurePrefs
import java.util.Calendar
import java.util.TimeZone

class OfflineActions(
    private val context: Context,
    private val prefs: SecurePrefs,
    private val speak: (String, Boolean, Boolean) -> Unit
) {
    var lectureUrl: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")

    private fun say(text: String, final: Boolean = false, remember: Boolean = true) = speak(text, final, remember)
    private fun now() = Calendar.getInstance(ist)
    private fun label(c: Calendar) = CommandParser.spokenTime(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    private fun day(c: Calendar): String {
        val n = now()
        return if (n.get(Calendar.YEAR) == c.get(Calendar.YEAR) &&
            n.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)) "today" else "tomorrow"
    }
    private fun at(offset: Int, r: DayReminder): Long = now().apply {
        add(Calendar.DAY_OF_MONTH, offset)
        set(Calendar.HOUR_OF_DAY, r.hour)
        set(Calendar.MINUTE, r.minute)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }.timeInMillis

    fun execute(command: Command, previous: String?, valid: () -> Boolean) {
        when (command) {
            is Command.Unknown -> say(CommandParser.UNKNOWN, remember = false)
            is Command.Prompt -> say(command.message)
            is Command.Help -> say("I can do classes, alarms, reminders, lectures and stories.", remember = false)
            is Command.Repeat -> {
                if (previous != null) say(previous, final = com.jayvis.talk.core.TextChunker.containsDevanagari(previous), remember = false)
                else say("There is nothing to repeat yet.", remember = false)
            }
            is Command.Classes -> calendar(valid) { today, tomorrow ->
                val entries = if (command.tomorrow) tomorrow else today
                val classes = entries.filter { it.isClassAnnouncement }
                val selected = classes.ifEmpty { entries }
                val dayName = if (command.tomorrow) "tomorrow" else "today"
                if (selected.isEmpty()) say("I found no classes for " + dayName + ".")
                else {
                    val prefix = if (classes.isNotEmpty()) "Your classes for $dayName. " else "Your schedule for $dayName. "
                    say(prefix + selected.joinToString(". ") {
                        CommandParser.spokenTime(it.hour, it.minute) + ", " + ReminderSpeech.clean(it.spokenText)
                    })
                    selected.firstOrNull { it.url != null }?.url?.let { lectureUrl = it }
                }
            }
            is Command.Next -> calendar(valid) { today, tomorrow ->
                val entries = today.map { Triple(at(0, it), it, "today") } +
                    tomorrow.map { Triple(at(1, it), it, "tomorrow") } +
                    LocalReminders.all(context).map { saved ->
                        val c = now().apply { timeInMillis = saved.at }
                        Triple(saved.at, DayReminder(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), saved.text), day(c))
                    }
                val next = entries.filter { it.first >= System.currentTimeMillis() }.minByOrNull { it.first }
                if (next == null) say("Nothing else is scheduled for today or tomorrow.")
                else {
                    val r = next.second
                    if (r.url != null) lectureUrl = r.url
                    say("Next, " + next.third + " at " + CommandParser.spokenTime(r.hour, r.minute) + ". " +
                        ReminderSpeech.clean(r.spokenText))
                }
            }
            is Command.Play -> {
                val current = lectureUrl
                if (current != null) play(current)
                else calendar(valid) { today, _ ->
                    val n = now()
                    val minute = n.get(Calendar.HOUR_OF_DAY) * 60 + n.get(Calendar.MINUTE)
                    val candidate = today.lastOrNull { it.url != null && it.minuteOfDay <= minute && minute - it.minuteOfDay <= 120 }
                        ?: today.firstOrNull { it.url != null && it.minuteOfDay >= minute }
                    if (candidate?.url != null) play(candidate.url)
                    else say("I couldn't find a lecture link for today.")
                }
            }
            is Command.Alarm -> {
                val whenAt = command.time.resolve()
                val time = label(whenAt)
                val result = ExternalLauncher.launch(
                    context,
                    ExternalLauncher.alarm(whenAt.get(Calendar.HOUR_OF_DAY), whenAt.get(Calendar.MINUTE)),
                    "Set alarm for $time"
                )
                when (result) {
                    ExternalLauncher.Result.OPENED -> say("Setting an alarm for $time.")
                    ExternalLauncher.Result.NOTIFICATION -> say("Tap the notification to set your alarm for $time.", final = true)
                    ExternalLauncher.Result.UNAVAILABLE -> {
                        if (LocalReminders.add(context, whenAt.timeInMillis, "Time to wake up."))
                            say("The clock app is unavailable. I saved your reminder in MyJayvis for $time.")
                        else say("I couldn't set the alarm. Please try again.")
                    }
                }
            }
            is Command.Timer -> {
                val duration = if (command.minutes == 1) "one minute" else " ${command.minutes} minutes".trim()
                val result = ExternalLauncher.launch(context, ExternalLauncher.timer(command.minutes), "Start $duration timer")
                if (result == ExternalLauncher.Result.OPENED) say("Starting a timer for $duration.")
                else {
                    if (result == ExternalLauncher.Result.NOTIFICATION) {
                        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(7200)
                    }
                    if (LocalReminders.add(context, System.currentTimeMillis() + command.minutes * 60_000L, "Your timer of $duration is finished."))
                        say("Timer started for $duration. I will remind you when it finishes.")
                    else say("I couldn't start the timer. Please try again.")
                }
            }
            is Command.Reminder -> {
                val whenAt = if (command.delayMinutes != null) {
                    now().apply { timeInMillis = System.currentTimeMillis() + command.delayMinutes * 60_000L }
                } else command.time!!.resolve()
                if (LocalReminders.add(context, whenAt.timeInMillis, command.text))
                    say("I'll remind you " + day(whenAt) + " at " + label(whenAt) + ". " + command.text)
                else say("I couldn't save the reminder. Please try again.")
            }
            is Command.OpenApp -> {
                when (ExternalLauncher.launch(context, ExternalLauncher.app(context, command.name), command.name)) {
                    ExternalLauncher.Result.OPENED -> say("Opening " + command.name + ".", final = true)
                    ExternalLauncher.Result.NOTIFICATION -> say("Tap the notification to open " + command.name + ".", final = true)
                    ExternalLauncher.Result.UNAVAILABLE -> say("I couldn't open " + command.name + ". Please check that it is installed.")
                }
            }
            is Command.Dial -> {
                val uri = if (command.number.isEmpty()) android.net.Uri.parse("tel:")
                    else android.net.Uri.fromParts("tel", command.number, null)
                val intent = if (command.number.isEmpty()) android.content.Intent(android.content.Intent.ACTION_DIAL)
                    else android.content.Intent(android.content.Intent.ACTION_DIAL, uri)
                when (ExternalLauncher.launch(context, intent, "Dial number")) {
                    ExternalLauncher.Result.OPENED -> say("Jaya, the dialer is open. Tap call when you are ready.", final = true)
                    ExternalLauncher.Result.NOTIFICATION -> say("Tap the notification to open the dialer.", final = true)
                    ExternalLauncher.Result.UNAVAILABLE -> say("I couldn't open the dialer.")
                }
            }
            is Command.Story -> {
                val store = context.getSharedPreferences("jayvis_stories", Context.MODE_PRIVATE)
                val stories = OfflineContent.stories
                val index = store.getInt("next", 0).mod(stories.size)
                store.edit().putInt("next", (index + 1) % stories.size).apply()
                val story = stories[index]
                say(story.title + "। " + story.text, final = true)
            }
            is Command.Off, is Command.End -> Unit
        }
    }

    private fun play(url: String) {
        when (ExternalLauncher.launch(context, ExternalLauncher.url(url), "Play lecture")) {
            ExternalLauncher.Result.OPENED -> say("Opening your lecture.", final = true)
            ExternalLauncher.Result.NOTIFICATION -> say("Tap the notification to open your lecture.", final = true)
            ExternalLauncher.Result.UNAVAILABLE -> say("I couldn't open the lecture link.")
        }
    }

    private fun calendar(valid: () -> Boolean, done: (List<DayReminder>, List<DayReminder>) -> Unit) {
        Thread({
            try {
                val today = CalendarSyncManager.readDay(context, prefs, 0)
                val tomorrow = CalendarSyncManager.readDay(context, prefs, 1)
                val allowed = CalendarSyncManager.hasCalendarPermission(context)
                main.post {
                    if (valid()) {
                        if (!allowed && today.isEmpty() && tomorrow.isEmpty())
                            say("Please allow calendar access in Settings so I can read your classes.")
                        else done(today, tomorrow)
                    }
                }
            } catch (_: Exception) {
                main.post { if (valid()) say("I couldn't read your calendar.") }
            }
        }, "Jayvis-Calendar").start()
    }
}
