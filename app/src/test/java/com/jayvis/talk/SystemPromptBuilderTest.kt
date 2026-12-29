package com.jayvis.talk

import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.core.SystemPromptBuilder
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPromptBuilderTest {
    @Test
    fun buildsPersonaWithScheduleAndSafetyRules() {
        val reminders = listOf(
            DayReminder(7, 10, "Leave for work", "https://www.youtube.com/watch?v=test"),
            DayReminder(9, 0, "Morning class")
        )
        val prompt = SystemPromptBuilder.build(
            currentTimeLabel = "7:05 AM, Tuesday 29 Dec 2026",
            todayReminders = reminders,
            preferredLanguage = "auto",
            activeReminderContext = reminders[0]
        )

        assertTrue(prompt.contains("Jayvis"))
        assertTrue(prompt.contains("Jaya"))
        assertTrue(prompt.contains("07:10: Leave for work"))
        assertTrue(prompt.contains("NEVER prescribe or state supplement dosages"))
        assertTrue(prompt.contains("two clear options"))
        assertTrue(prompt.contains("bedtime story"))
        assertTrue(prompt.contains("NEET Biology"))
    }
}
