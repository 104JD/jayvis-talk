package com.jayvis.talk.core

data class DayReminder(
    val hour: Int,
    val minute: Int,
    val text: String,
    val url: String? = null
) {
    val isClassAnnouncement: Boolean
        get() = VoiceRules.isClassAnnouncement(text)

    val spokenText: String
        get() = VoiceRules.stripFlags(text)

    val timeLabel: String
        get() = "%02d:%02d".format(hour, minute)

    val minuteOfDay: Int
        get() = hour * 60 + minute
}

object CalendarParser {
    const val HEADER_TAG = "[jayvis-day]"

    private val LINE_REGEX = Regex("""^\s*(\d{1,2}):(\d{2})\s*\|\s*(.+?)\s*$""")
    private val TRAILING_URL_REGEX = Regex("""\s+(https?://\S+)\s*$""")
    private val ANY_URL_REGEX = Regex("""(https?://\S+)""")

    fun isJayvisDayDescription(description: String?): Boolean {
        if (description.isNullOrBlank()) return false
        return description.trimStart().startsWith(HEADER_TAG, ignoreCase = true)
    }

    fun parse(description: String?): List<DayReminder> {
        if (!isJayvisDayDescription(description)) return emptyList()
        val lines = description!!.lines()
        val out = mutableListOf<DayReminder>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.equals(HEADER_TAG, ignoreCase = true) || line.startsWith("#")) {
                continue
            }
            val match = LINE_REGEX.matchEntire(line) ?: continue
            val hour = match.groupValues[1].toIntOrNull() ?: continue
            val minute = match.groupValues[2].toIntOrNull() ?: continue
            if (hour !in 0..23 || minute !in 0..59) continue

            val payload = match.groupValues[3].trim()
            if (payload.isEmpty()) continue

            val trailingUrlMatch = TRAILING_URL_REGEX.find(payload)
            val url: String?
            val cleanText: String
            if (trailingUrlMatch != null) {
                url = trailingUrlMatch.groupValues[1].trimEnd('.', ',', ')')
                cleanText = payload.substring(0, trailingUrlMatch.range.first).trim()
            } else {
                val anyUrl = ANY_URL_REGEX.find(payload)
                if (anyUrl != null) {
                    url = anyUrl.groupValues[1].trimEnd('.', ',', ')')
                    cleanText = payload.replace(anyUrl.value, "").replace(Regex("""\s{2,}"""), " ").trim()
                } else {
                    url = null
                    cleanText = payload
                }
            }

            if (cleanText.isNotEmpty() || url != null) {
                out.add(
                    DayReminder(
                        hour = hour,
                        minute = minute,
                        text = cleanText.ifEmpty { "Your scheduled link is ready." },
                        url = url
                    )
                )
            }
        }
        return out.sortedBy { it.minuteOfDay }
    }

    fun findNextReminder(reminders: List<DayReminder>, currentHour: Int, currentMinute: Int): DayReminder? {
        val nowMinutes = currentHour * 60 + currentMinute
        return reminders
            .sortedBy { it.minuteOfDay }
            .firstOrNull { it.minuteOfDay >= nowMinutes }
    }

    fun formatScheduleForPrompt(reminders: List<DayReminder>): String {
        if (reminders.isEmpty()) return "No calendar reminders loaded for today."
        return reminders.joinToString("\n") { r ->
            val linkNote = if (r.url != null) " [has playable link]" else ""
            "- ${r.timeLabel}: ${r.text}$linkNote"
        }
    }
}
