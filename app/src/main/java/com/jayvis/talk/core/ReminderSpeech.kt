package com.jayvis.talk.core

/** Cleans reminder wording so a delivered reminder does not begin with a teacher or channel name. */
object ReminderSpeech {
    private val honorific = """(?:sir|ma'am|maam|mam|madam|ji|सर|मैम|मैडम)"""
    private val word = """[\p{L}\p{M}.]+"""
    private val teacher = word + """(?:\s+""" + word + """){0,2}?\s+""" + honorific + """(?:'s|’s|s')?"""
    private val prefixTeacher = Regex("""^(?:(?:please\s+)?(?:listen\s+to|watch|play|start|open)\s+)?(?:the\s+)?(?:from\s+)?""" + teacher + """(?:\s*[:\-–—,]\s*|\s+)""", setOf(RegexOption.IGNORE_CASE))
    private val labelPrefix = Regex("""^(?:teacher|faculty|channel|youtube|pw|pw\s+neet|physics\s*wallah|youtube\s+channel)\s*[:\-–—|]\s*""", RegexOption.IGNORE_CASE)
    private val channelPrefix = Regex("""^(?:from\s+)?(?:the\s+)?[\p{L}\p{M}\p{N} .&]{1,40}?\s+channel\s*[:\-–—,]\s*""", RegexOption.IGNORE_CASE)
    private val knownChannel = Regex("""^(?:(?:from|on)\s+)?(?:pw\s+neet|physics\s*wallah|pw|youtube|khan\s+academy|unacademy|allen)(?:'s|’s)?(?:\s*[:\-–—,]\s*|\s+(?=(?:lecture|video|one[ -]shot|class|reminder)))""", RegexOption.IGNORE_CASE)
    private val sensitive = Regex("""(?i)(?:^|[^\p{L}])(?:sir|ma'am|maam|mam|madam|सर|मैम|channel|youtube|physics\s*wallah|pw)(?=$|[^\p{L}])""")

    fun clean(input: String): String {
        var s = input.replace(Regex("""https?://\S+"""), "").trim()
        s = s.replace(Regex("""^\[(?:class|direct|announce|announcement|ask|consent)]\s*""", RegexOption.IGNORE_CASE), "").trim()
        repeat(3) {
            var next = s.replace(labelPrefix, "").replace(channelPrefix, "").trim()
            next = next.replace(knownChannel, "").trim()
            val m = prefixTeacher.find(next)
            if (m != null) {
                val lead = m.value.trim().lowercase().removePrefix("please ").trim()
                val rest = next.substring(m.range.last + 1).trim()
                if (rest.isNotEmpty()) {
                    next = when {
                        lead.startsWith("listen") -> "Time to listen to your " + rest
                        lead == "play" || lead == "watch" || lead == "start" || lead == "open" ->
                            lead.replaceFirstChar { it.uppercase() } + " your " + rest
                        else -> rest
                    }
                }
            }
            if (next.isNotEmpty()) s = next
        }
        if (s.isBlank()) return "Here is your reminder."
        s = s.replaceFirstChar { it.uppercase() }
        val first = s.split(Regex("""[.!?।](?:\s|$)"""), limit = 2).first()
        // A neutral opening keeps any remaining teacher or channel mention out of the lead.
        if (sensitive.containsMatchIn(first) || startsWithAttributedTeacher(s)) {
            return "Here is your reminder. " + s
        }
        return s
    }

    /** Delivered reminders always begin with a neutral phrase, regardless of the calendar wording. */
    fun delivered(input: String): String {
        val cleaned = clean(input)
        if (cleaned.startsWith("Here is your reminder.")) return cleaned
        return "Here is your reminder. " + cleaned
    }

    private fun startsWithAttributedTeacher(s: String): Boolean =
        Regex("""^.{0,60}(?:\bby\b|\bfrom\b)""", RegexOption.IGNORE_CASE).containsMatchIn(s.take(60))

    fun isEndConversation(text: String): Boolean {
        var s = VoiceRules.normalize(text)
        s = s.replace(Regex("""^(?:okay|ok|thanks|thank you|acha|accha|अच्छा|ठीक है)\s+"""), "").trim()
        s = s.replace(Regex("""\s+(?:jayvis|jarvis|thanks|thank you)$"""), "").trim()
        s = s.replace(Regex("""^(?:jayvis|jarvis)\s+"""), "").trim()
        return s in setOf(
            "bas", "bas karo", "that's all", "thats all", "that is all", "stop",
            "stop now", "bye", "goodbye", "enough", "end conversation",
            "बस", "बस करो", "बस इतना ही", "बस हो गया", "बस धन्यवाद"
        )
    }
}
