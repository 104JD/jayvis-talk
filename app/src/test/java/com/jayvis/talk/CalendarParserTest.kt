package com.jayvis.talk

import com.jayvis.talk.core.CalendarParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarParserTest {
    @Test
    fun parsesValidLinesWithAndWithoutUrls() {
        val desc = """
            [jayvis-day]
            07:10 | Time to leave for work. https://www.youtube.com/watch?v=abc123
            06:00 | Good morning, hydrate and stretch.
            # comment line ignored
            bad line without pipe
            25:99 | Invalid time ignored
            13:30 | Lunch break and short walk
        """.trimIndent()

        assertTrue(CalendarParser.isJayvisDayDescription(desc))
        val items = CalendarParser.parse(desc)
        assertEquals(3, items.size)

        assertEquals("06:00", items[0].timeLabel)
        assertEquals("Good morning, hydrate and stretch.", items[0].text)
        assertNull(items[0].url)

        assertEquals("07:10", items[1].timeLabel)
        assertEquals("Time to leave for work.", items[1].text)
        assertEquals("https://www.youtube.com/watch?v=abc123", items[1].url)

        assertEquals("13:30", items[2].timeLabel)
        assertEquals("Lunch break and short walk", items[2].text)
        assertNull(items[2].url)
    }

    @Test
    fun rejectsNonJayvisEvents() {
        assertFalse(CalendarParser.isJayvisDayDescription("Regular meeting notes"))
        assertTrue(CalendarParser.parse("09:00 | Without header").isEmpty())
    }

    @Test
    fun findsNextReminderCorrectly() {
        val items = CalendarParser.parse(
            """
            [jayvis-day]
            06:00 | Wake up
            09:00 | First class
            15:15 | Study session
            """.trimIndent()
        )
        assertEquals("09:00", CalendarParser.findNextReminder(items, 7, 30)?.timeLabel)
        assertEquals("15:15", CalendarParser.findNextReminder(items, 15, 15)?.timeLabel)
        assertNull(CalendarParser.findNextReminder(items, 18, 0))
    }
}
