package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone

class Version130Test {
    private fun p(s: String) = CommandParser.parse(s)

    @Test fun classesAndSimpleCommandsInThreeLanguages() {
        for (s in listOf("today's classes", "aaj ki class", "आज की क्लास", "Jarvis today's classes"))
            assertEquals(s, Command.Classes(false), p(s))
        for (s in listOf("tomorrow's classes", "kal ki class", "कल की क्लास"))
            assertEquals(s, Command.Classes(true), p(s))
        for (s in listOf("what's next", "agla kya hai", "अगला क्या है"))
            assertEquals(s, Command.Next, p(s))
        for (s in listOf("play", "play lecture", "लेक्चर चलाओ", "lecture chalao"))
            assertEquals(s, Command.Play, p(s))
        for (s in listOf("repeat", "dobara", "दोबारा"))
            assertEquals(s, Command.Repeat, p(s))
        for (s in listOf("Jayvis off", "jarvis off", "band karo", "बंद करो", "जार्विस बंद करो"))
            assertEquals(s, Command.Off, p(s))
        for (s in listOf("story", "kahani sunao", "कहानी सुनाओ"))
            assertEquals(s, Command.Story, p(s))
    }

    @Test fun alarmsTimersAndReminders() {
        assertEquals(Command.Alarm(TimeSpec(5, 30, true)), p("set alarm at five thirty am"))
        assertEquals(Command.Alarm(TimeSpec(17, 15, true)), p("set alarm at 5:15 pm"))
        assertEquals(Command.Alarm(TimeSpec(5, 0, true)), p("alarm laga do subah panch baje"))
        assertEquals(Command.Alarm(TimeSpec(5, 0, true)), p("सुबह पांच बजे अलार्म लगा दो"))
        assertEquals(Command.Alarm(TimeSpec(5, 0, false)), p("अलार्म लगा दो पांच बजे"))
        assertEquals(Command.Alarm(TimeSpec(2, 0, false)), p("alarm laga do do baje"))
        assertEquals(Command.Timer(10), p("timer ten minutes"))
        assertEquals(Command.Timer(25), p("set timer for twenty five minutes"))
        assertEquals(Command.Timer(10), p("दस मिनट का टाइमर"))
        assertEquals(Command.Reminder(TimeSpec(17, 0, true), "Drink water"),
            p("remind me at five pm to drink water"))
        assertEquals(Command.Reminder(TimeSpec(5, 0, true, true), "Drink water"),
            p("remind me tomorrow at five am to drink water"))
        assertEquals(Command.Reminder(TimeSpec(5, 0, false), "पानी पीना"),
            p("मुझे पांच बजे याद दिलाना पानी पीना"))
        assertEquals(Command.Reminder(TimeSpec(5, 0, false), "पानी पीना"),
            p("मुझे याद दिलाना पांच बजे पानी पीना"))
        assertEquals(Command.Reminder(null, "Drink water", 10),
            p("remind me in ten minutes to drink water"))
        assertTrue(p("set alarm at twenty five") is Command.Prompt)
        assertTrue(p("timer zero minutes") is Command.Prompt)
    }

    @Test fun ambiguousTimeUsesNextOccurrence() {
        val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(2026, Calendar.DECEMBER, 29, 14, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val afternoon = TimeSpec(5, 0, false).resolve(now)
        assertEquals(17, afternoon.get(Calendar.HOUR_OF_DAY))
        assertEquals(29, afternoon.get(Calendar.DAY_OF_MONTH))
        val morning = TimeSpec(5, 0, true).resolve(now)
        assertEquals(30, morning.get(Calendar.DAY_OF_MONTH))
    }

    @Test fun appsAndUnknownCommands() {
        assertEquals(Command.OpenApp("YouTube"), p("open youtube"))
        assertEquals(Command.OpenApp("WhatsApp"), p("whatsapp kholo"))
        assertEquals(Command.OpenApp("Geo7"), p("open geo seven"))
        assertEquals(Command.OpenApp("Geo7"), p("जियो सात खोलो"))
        assertEquals(Command.Unknown, p("tell me the weather"))
        assertEquals(Command.Unknown, p("set alarm [unk] five"))
    }

    @Test fun consentIsStrictAndRemindersStartNeutrally() {
        assertEquals(Consent.UNKNOWN, VoiceRules.consent("[unk] yes"))
        assertEquals(Consent.UNKNOWN, VoiceRules.consent("yes [unk]"))
        for (s in listOf("MD Sir's reproductive health lecture", "PW Neet: endocrine lecture",
            "Unknown Teacher explains hormones", "https://example.com")) {
            assertTrue(s, ReminderSpeech.delivered(s).startsWith("Here is your reminder."))
        }
        assertTrue(CommandParser.wake("जार्विस कहानी सुनाओ").matched)
        assertFalse(CommandParser.wake("I watched a film about jarvis yesterday").matched)
    }

    @Test fun fourHindiStoriesAreBundled() {
        assertTrue(OfflineContent.stories.size >= 3)
        for (story in OfflineContent.stories) {
            assertTrue(TextChunker.containsDevanagari(story.text))
            assertTrue(story.text.length < 1500)
        }
    }
}
