package com.jayvis.talk.core

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class TimeSpec(val hour: Int, val minute: Int, val explicit: Boolean, val tomorrow: Boolean = false) {
    fun resolve(now: Calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"))): Calendar {
        val candidates = mutableListOf<Calendar>()
        val hours = if (explicit) listOf(hour) else {
            val h = hour % 12
            listOf(h, h + 12)
        }
        for (offset in 0..2) {
            for (h in hours) {
                val c = now.clone() as Calendar
                c.set(Calendar.HOUR_OF_DAY, 0)
                c.set(Calendar.MINUTE, 0)
                c.set(Calendar.SECOND, 0)
                c.set(Calendar.MILLISECOND, 0)
                c.add(Calendar.DAY_OF_MONTH, offset)
                c.set(Calendar.HOUR_OF_DAY, h)
                c.set(Calendar.MINUTE, minute)
                if (tomorrow) {
                    if (offset == 1) candidates.add(c)
                } else if (c.timeInMillis > now.timeInMillis) {
                    candidates.add(c)
                }
            }
        }
        candidates.sortBy { it.timeInMillis }
        return candidates.first()
    }
}

sealed class Command {
    data class Classes(val tomorrow: Boolean) : Command()
    data object Next : Command()
    data object Play : Command()
    data class Alarm(val time: TimeSpec) : Command()
    data class Timer(val minutes: Int) : Command()
    data class Reminder(val time: TimeSpec?, val text: String, val delayMinutes: Int? = null) : Command()
    data class OpenApp(val name: String) : Command()
    data class Dial(val number: String) : Command()
    data object Repeat : Command()
    data object Off : Command()
    data object End : Command()
    data object Story : Command()
    data object Help : Command()
    data class Prompt(val message: String) : Command()
    data object Unknown : Command()
}

object CommandParser {
    const val DIAL_PROMPT = "Please say dial, followed by the phone number digit by digit."
    const val UNKNOWN = "Sorry ma'am, I can do classes, alarms, reminders, lectures and stories."

    private fun unicode(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        .replace("\u093C", "")
        .let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) }

    fun clean(input: String): String {
        var s = unicode(input.lowercase(Locale.ROOT).replace('’', '\''))
        val digits = StringBuilder()
        for (ch in s) digits.append(if (ch in '०'..'९') ('0' + (ch - '०')) else ch)
        s = digits.toString()
        s = s.replace(Regex("""\b([ap])\.\s*m\.?"""), "$1m")
        s = s.replace(Regex("""(\d):(\d)"""), "$1 $2")
        s = s.replace(Regex("""[^\p{L}\p{M}\p{N}' ]+"""), " ")
        s = s.replace(Regex("""\s+"""), " ").trim()
        s = s.replace(Regex("""\ba m\b"""), "am").replace(Regex("""\bp m\b"""), "pm")
        return s
    }

    private val wakeNames = listOf(
        "jayvis", "jarvis", "jervis", "javish", "my javish", "my javis", "my jayvish", "my jervis", "myjavis", "javis", "javes", "jayvish", "jevis", "jeyvis",
        "myjayvis", "my jayvis", "my jarvis", "myjay vis", "my jay vis", "my jay vice",
        "माय जार्विस", "माई जार्विस", "माइ जार्विस", "मेरा जार्विस", "माय जेविस", "माई जेविस",
        "jay vis", "jay vice", "जार्विस", "जेविस", "जयविस", "जाविस", "जे विस"
    )

    fun wake(input: String): WakeMatch {
        if (input.contains("[unk]")) {
            val trimmed = input.trim()
            // Unknown speech before the wake word is not a wake-up.
            if (trimmed.startsWith("[unk]")) return WakeMatch(false)
        }
        val s = clean(input.replace("[unk]", " unknowncommand "))
        val stripped = s.replace(Regex("""^(?:(?:hey|hi|hello|ok|okay|wake up|get up|सुनो|अरे|हे|गेट अप|उठ जाओ|उठो|जागो)\s+)+"""), "")
        for (name in wakeNames.sortedByDescending { it.length }) {
            val n = clean(name)
            if (stripped == n) return WakeMatch(true, "")
            if (stripped.startsWith("$n ")) return WakeMatch(true, stripped.substring(n.length).trim())
        }
        return WakeMatch(false)
    }

    private val singleNumbers: Map<String, Int> by lazy {
        val m = linkedMapOf<String, Int>()
        val english = listOf(
            "zero","one","two","three","four","five","six","seven","eight","nine","ten",
            "eleven","twelve","thirteen","fourteen","fifteen","sixteen","seventeen","eighteen","nineteen"
        )
        english.forEachIndexed { i, w -> m[w] = i }
        listOf("twenty","thirty","forty","fifty","sixty","seventy","eighty","ninety").forEachIndexed { i, w ->
            m[w] = (i + 2) * 10
        }
        // Hindi vocabulary is supplied explicitly to avoid shifting values if spacing changes.
        hindiNumbers.forEach { (k, v) -> m[clean(k)] = v }
        val roman = mapOf(
            "ek" to 1, "do" to 2, "teen" to 3, "char" to 4, "chaar" to 4, "panch" to 5,
            "paanch" to 5, "chhe" to 6, "che" to 6, "saat" to 7, "aath" to 8, "nau" to 9,
            "das" to 10, "gyarah" to 11, "barah" to 12, "pandrah" to 15, "bees" to 20,
            "pachchis" to 25, "tees" to 30, "chalis" to 40, "paintalis" to 45, "pachas" to 50
        )
        m.putAll(roman)
        m["o"] = 0
        m["oh"] = 0
        m
    }

    private val hindiNumbers: Map<String, Int> = mapOf(
        "शून्य" to 0,"एक" to 1,"दो" to 2,"तीन" to 3,"चार" to 4,"पांच" to 5,"पाँच" to 5,
        "छह" to 6,"छः" to 6,"छे" to 6,"छै" to 6,"सात" to 7,"आठ" to 8,"नौ" to 9,"दस" to 10,
        "ग्यारह" to 11,"बारह" to 12,"तेरह" to 13,"चौदह" to 14,"पंद्रह" to 15,"पन्रह" to 15,
        "सोलह" to 16,"सत्रह" to 17,"अठारह" to 18,"उन्नीस" to 19,"बीस" to 20,
        "इक्कीस" to 21,"बाईस" to 22,"तेईस" to 23,"चौबीस" to 24,"पच्चीस" to 25,"छब्बीस" to 26,
        "सत्ताईस" to 27,"अट्ठाईस" to 28,"उनतीस" to 29,"तीस" to 30,"इकतीस" to 31,"बत्तीस" to 32,
        "तैंतीस" to 33,"चौंतीस" to 34,"पैंतीस" to 35,"छत्तीस" to 36,"सैंतीस" to 37,"अड़तीस" to 38,
        "उनतालीस" to 39,"चालीस" to 40,"इकतालीस" to 41,"बयालीस" to 42,"तैंतालीस" to 43,
        "चौवालीस" to 44,"पैंतालीस" to 45,"छियालीस" to 46,"सैंतालीस" to 47,"अड़तालीस" to 48,
        "उनचास" to 49,"पचास" to 50,"इक्यावन" to 51,"बावन" to 52,"तिरपन" to 53,"चौवन" to 54,
        "पचपन" to 55,"छप्पन" to 56,"सत्तावन" to 57,"अट्ठावन" to 58,"उनसठ" to 59,"साठ" to 60,
        "सत्तर" to 70,"अस्सी" to 80,"नब्बे" to 90,"सौ" to 100
    )

    private fun numberAt(t: List<String>, i: Int): Pair<Int, Int>? {
        if (i >= t.size) return null
        val w = t[i]
        var value = w.toIntOrNull() ?: singleNumbers[w] ?: return null
        if (value < 0) return null
        var end = i + 1
        if (value in listOf(20, 30, 40, 50, 60, 70, 80, 90) && w.toIntOrNull() == null && end < t.size) {
            val next = singleNumbers[t[end]]
            if (next != null && next in 1..9 && t[end].toIntOrNull() == null) {
                value += next
                end++
            }
        }
        if (end < t.size && t[end] in setOf("hundred", "सौ") && value in 1..9) {
            value *= 100
            end++
            val rest = numberAt(t, end)
            if (rest != null && rest.first < 100) {
                value += rest.first
                end = rest.second
            }
        } else if (w == "hundred" || w == "सौ") {
            value = 100
        }
        return value to end
    }

    private val morning = setOf("am", "morning", "subah", "सुबह", "सवेरे")
    private val afternoon = setOf("pm", "afternoon", "evening", "night", "shaam", "sham", "raat", "dopahar", "शाम", "रात", "दोपहर")
    private val timeFillers by lazy {
        setOf("at","for","in","the","on","o'clock","clock","baje","baja","baj","बजे","बजा","कर","मिनट",
            "minutes","minute","par","pe","par","को","पर","पे","के","ka","ke","of","and")
    }

    /** Parse a clock time. If allowTail, consume only the leading time and return remaining words. */
    data class ParsedTime(val time: TimeSpec, val rest: String)

    fun parseTime(text: String, allowTail: Boolean = false): ParsedTime? {
        val normalized = clean(text)
        if (normalized == "noon" || normalized == "at noon") return ParsedTime(TimeSpec(12, 0, true), "")
        if (normalized == "midnight" || normalized == "at midnight") return ParsedTime(TimeSpec(0, 0, true), "")
        val t = normalized.split(' ').filter { it.isNotBlank() }
        if (t.isEmpty()) return null
        var i = 0
        var tomorrow = false
        var period: String? = null

        fun skipPrefix() {
            while (i < t.size) {
                val w = t[i]
                when {
                    w == "tomorrow" || w == "kal" || w == "कल" -> { tomorrow = true; i++ }
                    w == "today" || w == "aaj" || w == "आज" -> i++
                    w in morning || w in afternoon -> {
                        if (period != null && period != w && !((period in morning && w in morning))) {
                            // Keep conflicting periods invalid below by recording a sentinel.
                            period = "conflict"
                        } else period = w
                        i++
                    }
                    w in setOf("at","for","in","the","on","को","के","noon_unused") -> i++
                    else -> return
                }
            }
        }
        skipPrefix()
        if (i >= t.size) return null

        // Fractional Hindi times: साढ़े पाँच, सवा पाँच, पौने पाँच.
        var fractional: Int? = null
        if (t[i] in setOf("साढ़े","साढे","साढे़","sadhe","sawa","सवा","paune","पौने","डेढ़","ढाई")) {
            val f = t[i]
            if (f == "डेढ़" || f == "ढाई") {
                // Handled as special whole clock expressions.
            } else {
                fractional = when (f) {
                    "सवा","sawa" -> 15
                    "पौने","paune" -> -15
                    else -> 30
                }
                i++
            }
        }

        var hour: Int
        var minute = 0
        if (t.getOrNull(i) == clean("डेढ़")) { hour = 1; minute = 30; i++ }
        else if (t.getOrNull(i) == clean("ढाई")) { hour = 2; minute = 30; i++ }
        else {
            if (t.getOrNull(i) in setOf("o","oh")) return null
            val h = numberAt(t, i) ?: return null
            hour = h.first
            i = h.second
            if (fractional != null) {
                if (fractional == -15) {
                    hour = if (hour == 1) 12 else if (hour == 0) 23 else hour - 1
                    minute = 45
                } else minute = fractional
            } else if (i < t.size) {
                val original = inputOriginalMinute(text)
                if (t[i] == "o" || t[i] == "oh" || t[i] == "zero" || t[i] == "शून्य") {
                    i++
                    val n = numberAt(t, i)
                    if (n != null && n.first in 1..9) {
                        minute = n.first
                        i = n.second
                    }
                } else {
                    val n = numberAt(t, i)
                    if (n != null) {
                        // In reminders, a following number belongs to minutes only if it precedes
                        // the end, a period marker, or "to". Consume it as a minute consistently.
                        minute = n.first
                        i = n.second
                    }
                }
                if (original != null) minute = original
            }
        }

        // Consume only suffix markers directly attached to the time.
        while (i < t.size) {
            val w = t[i]
            if (w in morning || w in afternoon) {
                val isMorning = w in morning
                if (period == "conflict") return null
                if (period != null && ((period in morning) != isMorning)) return null
                period = w
                i++
            } else if (w == "tomorrow" || w == "kal" || w == "कल") {
                tomorrow = true; i++
            } else if (w in setOf("o'clock","baje","baj","बजे","बजा","बजकर","और")) {
                i++
                if (w == "बजकर" || w == "और") {
                    val n = numberAt(t, i)
                    if (n != null) { minute = n.first; i = n.second }
                }
            } else if (w in setOf("in","the","at") && i + 1 < t.size &&
                (t[i + 1] in morning || t[i + 1] in afternoon || t[i + 1] == "the")) {
                i++
            } else if (w in setOf("पर","पे","को","par","pe","को")) {
                if (allowTail) { i++; break } else i++
            } else if (w in setOf("minute","minutes","मिनट") && minute > 0) {
                i++
            } else break
        }
        if (hour !in 0..23 || minute !in 0..59 || period == "conflict") return null
        val rest = t.drop(i).joinToString(" ")
        if (!allowTail && rest.isNotBlank()) return null

        var explicit = hour == 0 || hour >= 13
        if (period != null) {
            if (hour !in 0..23) return null
            if (period in morning) {
                if (hour == 12) hour = 0
                else if (hour > 12) return null
            } else {
                if (period == "रात" || period == "raat" || period == "night") {
                    if (hour == 12) hour = 0
                    else if (hour in 6..11) hour += 12
                } else if (hour < 12) hour += 12
            }
            explicit = true
        }
        return ParsedTime(TimeSpec(hour, minute, explicit, tomorrow), rest)
    }

    private fun inputOriginalMinute(text: String): Int? {
        val m = Regex("""\d{1,2}:(\d{1,2})""").find(text) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun set(vararg values: String): Set<String> = values.map { clean(it) }.toSet()

    private val todayPhrases = set(
        "today's classes","todays classes","today classes","today's class","today class",
        "classes today","my classes today","my classes","today's schedule","today schedule",
        "show today's classes","read today's classes","tell me today's classes",
        "what are today's classes","what are my classes today","what are my classes",
        "aaj ki class","aaj ki classes","aaj ki klas","aaj ki classes batao","aaj ki class batao",
        "aaj ki classes sunao","aaj ki class sunao",
        "आज की क्लास","आज की क्लासेस","आज की क्लासेज़","आज की कक्षा","आज की कक्षाएं",
        "आज की कक्षाएँ","आज के क्लास","आज का क्लास","आज का शेड्यूल",
        "आज की क्लास बताओ","आज की क्लासेस बताओ","आज की क्लास सुनाओ","आज की कक्षा बताओ"
    )
    private val tomorrowPhrases = set(
        "tomorrow's classes","tomorrows classes","tomorrow classes","tomorrow's class","tomorrow class",
        "classes tomorrow","my classes tomorrow","tomorrow's schedule","tomorrow schedule",
        "show tomorrow's classes","read tomorrow's classes","tell me tomorrow's classes",
        "what are tomorrow's classes","what are my classes tomorrow",
        "kal ki class","kal ki classes","kal ki class batao","kal ki classes batao","kal ki class sunao",
        "कल की क्लास","कल की क्लासेस","कल की क्लासेज़","कल की कक्षा","कल की कक्षाएं",
        "कल की कक्षाएँ","कल के क्लास","कल का शेड्यूल","कल की क्लास बताओ","कल की क्लासेस बताओ","कल की क्लास सुनाओ"
    )
    private val phonetic = mapOf(
        "age ki class" to "आज की क्लास",
        "ash ki class" to "आज की क्लास",
        "kal key class" to "kal ki class",
        "call key class" to "kal ki class"
    )

    fun parse(input: String): Command {
        // Never act on a partially recognized command.
        if (input.contains("[unk]")) return Command.Unknown
        var s = clean(input)
        val w = wake(s)
        if (w.matched) {
            if (w.trailingQuery.isBlank()) return Command.Unknown
            s = w.trailingQuery
        }
        s = s.replace(Regex("""^(please|प्लीज|प्लीज़|can you|could you)\s+"""), "")
            .replace(Regex("""\s+(please|प्लीज|प्लीज़)$"""), "").trim()
        phonetic[clean(s)]?.let { s = it }
        if (s.isBlank()) return Command.Unknown

        val originalClean = clean(input)
        if (VoiceRules.isOffCommand(originalClean) || VoiceRules.isOffCommand(s)) return Command.Off
        if (ReminderSpeech.isEndConversation(s) || s in set("thank you","thanks","nothing","nothing else","रुको","शुक्रिया")) return Command.End
        if (s in todayPhrases) return Command.Classes(false)
        if (s in tomorrowPhrases) return Command.Classes(true)
        if (s in set("what's next","whats next","what next","what is next","what's up next","next",
                "next class","what's my next class","agla kya hai","ab agla kya hai","aage kya hai",
                "अगला क्या है","अब अगला क्या है","आगे क्या है","अगली क्लास","अगला काम क्या है","अगली क्लास क्या है")) return Command.Next
        if (s in set("play","play lecture","play the lecture","play it","play video","play the video",
                "play now","open lecture","open the lecture","open it","open link","chalao","chala do",
                "lecture chalao","lecture chala do","video chalao","प्ले","प्ले करो","प्ले लेक्चर",
                "लेक्चर चलाओ","लेक्चर चला दो","लेक्चर प्ले करो","लेक्चर शुरू करो","वीडियो चलाओ","चलाओ","चला दो")) return Command.Play
        if (s in set("repeat","repeat that","repeat it","say again","say that again","again","dobara",
                "dobara bolo","dobara batao","phir se","phir se bolo","दोबारा","दोबारा बोलो",
                "दोबारा बताओ","दोबारा सुनाओ","फिर से","फिर से बोलो","फिर से सुनाओ")) return Command.Repeat
        if (s in set("story","a story","tell story","tell me a story","tell a story","bedtime story",
                "tell me a bedtime story","play story","read a story","kahani","kahani sunao","ek kahani sunao",
                "कहानी","कहानी सुनाओ","एक कहानी","एक कहानी सुनाओ","सोने से पहले कहानी","स्टोरी","स्टोरी सुनाओ")) return Command.Story
        if (s in set("help","what can you do","मदद","तुम क्या कर सकते हो")) return Command.Help

        if (s in set("play youtube","play the youtube","play you tube","youtube play",
                "यूट्यूब चलाओ","यूट्यूब चला दो","प्ले यूट्यूब","यूट्यूब प्ले करो"))
            return Command.OpenApp("YouTube")
        if (s in set("open dialer","open the dialer","open phone dialer","open phone","dialer kholo","dialer"))
            return Command.Dial("")

        val apps = mapOf(
            "youtube" to "YouTube","you tube" to "YouTube","यूट्यूब" to "YouTube",
            "whatsapp" to "WhatsApp","whats app" to "WhatsApp","what's app" to "WhatsApp",
            "व्हाट्सएप" to "WhatsApp","व्हाट्सऐप" to "WhatsApp","व्हाट्सअप" to "WhatsApp","व्हाटसएप" to "WhatsApp",
            "geo7" to "Geo7","geo 7" to "Geo7","geo seven" to "Geo7","geo" to "Geo7",
            "जियो सात" to "Geo7","जियो सेवन" to "Geo7","जियो 7" to "Geo7","जियो" to "Geo7"
        ).mapKeys { clean(it.key) }
        val openPrefix = Regex("""^(?:open|launch|start|खोलो|खोल दो|ओपन)\s+(.+?)(?:\s+(?:app|ऐप))?$""")
        val openSuffix = Regex("""^(.+?)(?:\s+(?:app|ऐप))?\s+(?:kholo|khol do|open karo|खोलो|खोल दो|ओपन करो|चालू करो)$""")
        val appName = openPrefix.matchEntire(s)?.groupValues?.get(1) ?: openSuffix.matchEntire(s)?.groupValues?.get(1)
        if (appName != null) return apps[appName]?.let { Command.OpenApp(it) } ?: Command.Unknown

        parseDial(s)?.let { return it }
        parseReminder(s)?.let { return it }
        parseTimer(s)?.let { return it }
        parseAlarm(s)?.let { return it }
        return Command.Unknown
    }

    private fun parseDial(s: String): Command? {
        if (s in set("open dialer","open the dialer","open phone dialer","open phone","dialer kholo","dialer"))
            return Command.Dial("")
        if (s in set("dial","dial a number","dial number","make a call","phone karo","call karo",
                "फ़ोन करो","फोन करो","कॉल करो","डायल करो")) return Command.Prompt(DIAL_PROMPT)

        val english = Regex("""^(?:dial|call|phone)(?:\s+(?:the\s+)?(?:phone\s+)?number)?\s+(.+)$""").matchEntire(s)
        val hindi = Regex("""^(.+?)\s+(?:(?:ko|par|pe|को|पर)\s+)?(?:(?:phone|call|dial)\s+(?:karo|kar do|lagao|laga do|milao|mila do)|(?:फ़ोन|फोन|कॉल|डायल)\s+(?:करो|कर दो|लगाओ|लगा दो|मिलाओ|मिला दो))$""").matchEntire(s)
        val hindiPrefix = Regex("""^(?:डायल|डा़यल|नंबर मिलाओ|नंबर डायल करो|डायल करो|नंबर)\s+(.+)$""").matchEntire(s)
        val body = english?.groupValues?.get(1) ?: hindi?.groupValues?.get(1) ?: hindiPrefix?.groupValues?.get(1)
            ?: return null
        val tokens = body.split(" ").filter { it.isNotBlank() }.toMutableList()
        while (tokens.isNotEmpty() && tokens[0] in set("number","नंबर","to")) tokens.removeAt(0)
        while (tokens.isNotEmpty() && tokens.last() in set("ko","को","पर")) tokens.removeAt(tokens.lastIndex)
        if (tokens.isEmpty()) return null

        val digits = mapOf(
            "zero" to "0","o" to "0","oh" to "0","one" to "1","two" to "2","three" to "3",
            "four" to "4","five" to "5","six" to "6","seven" to "7","eight" to "8","nine" to "9",
            "shunya" to "0","shoonya" to "0","ek" to "1","do" to "2","teen" to "3",
            "char" to "4","chaar" to "4","paanch" to "5","panch" to "5","chhe" to "6","chhah" to "6",
            "saat" to "7","aath" to "8","nau" to "9",
            "शून्य" to "0","जीरो" to "0","एक" to "1","दो" to "2","तीन" to "3","चार" to "4",
            "पाँच" to "5","पांच" to "5","छह" to "6","छः" to "6","छे" to "6","सात" to "7","आठ" to "8","नौ" to "9"
        ).mapKeys { clean(it.key) }
        val out = StringBuilder()
        var repeat = 1
        for ((i,t) in tokens.withIndex()) {
            if ((t == "plus" || t == "प्लस") && i == 0) {
                out.append('+')
                continue
            }
            if (t in set("double","डबल","triple","ट्रिपल")) {
                if (repeat != 1) return null
                repeat = if (t == "double" || t == "डबल") 2 else 3
                continue
            }
            val digit = if (t.all { it in '0'..'9' }) t else digits[t] ?: return null
            out.append(digit.repeat(repeat))
            repeat = 1
        }
        if (repeat != 1) return null
        val number = out.toString()
        val count = number.removePrefix("+").length
        if (count < 3 || count > 15) return Command.Prompt(DIAL_PROMPT)
        return Command.Dial(number)
    }

    private fun duration(text: String): Int? {
        var s = text.trim()
        if (s in set("आधा घंटा","half an hour","half hour")) return 30
        val t = s.split(' ').filter { it.isNotBlank() }
        if (t.isEmpty()) return null
        val n = numberAt(t, 0) ?: return null
        val unit = t.drop(n.second).joinToString(" ")
        val minutes = when (unit) {
            "minute","minutes","min","mins","मिनट" -> n.first
            "hour","hours","घंटा","घंटे" -> n.first * 60
            else -> return null
        }
        return minutes.takeIf { it in 1..1440 }
    }

    private fun parseTimer(s: String): Command? {
        val before = Regex("""^(?:(?:set|start|put)\s+)?(?:a\s+|an\s+)?(?:timer|टाइमर)(?:\s+(?:for|of))?(?:\s+(.+))?$""").matchEntire(s)
        if (before != null) {
            var body = before.groupValues[1]
            body = body.replace(Regex("""\s+(?:laga do|lagao|शुरू करो|लगा दो|लगाओ|सेट करो)$"""), "").trim()
            val d = duration(body)
            return if (d != null) Command.Timer(d) else Command.Prompt("Please say a timer between one minute and twenty four hours. For example, timer five minutes.")
        }
        val after = Regex("""^(.+?)\s+(?:(?:ka|का|के लिए)\s+)?(?:timer|टाइमर)(?:\s+(?:laga do|lagao|शुरू करो|लगा दो|लगाओ|सेट करो))?$""").matchEntire(s)
        if (after != null) {
            val d = duration(after.groupValues[1])
            return if (d != null) Command.Timer(d) else Command.Prompt("Please say a timer between one minute and twenty four hours. For example, timer five minutes.")
        }
        return null
    }

    private fun parseAlarm(s: String): Command? {
        val patterns = listOf(
            Regex("""^(?:set\s+(?:an?\s+|my\s+)?alarm|set\s+alarm|alarm|wake me(?: up)?)(?:\s+(?:laga do|lagao|लगा दो|लगाओ|लगा देना|सेट करो))?(?:\s+(.+))?$"""),
            Regex("""^(?:अलार्म)(?:\s+(?:लगा दो|लगाओ|लगा दो|लगा देना|सेट करो|लगाएं))?(?:\s+(.+))?$"""),
            Regex("""^(.+?)\s+(?:alarm|अलार्म)(?:\s+(?:laga do|lagao|लगा दो|लगाओ|लगा देना|सेट करो))?$""")
        )
        for (p in patterns) {
            val m = p.matchEntire(s) ?: continue
            val body = m.groupValues[1].trim()
                .replace(Regex("""\s+(?:laga do|lagao|लगा दो|लगाओ)$"""), "")
            val time = parseTime(body)
            return if (time != null && !time.time.tomorrow) Command.Alarm(time.time)
            else if (time != null && time.time.tomorrow) {
                // AlarmClock cannot set a specific date beyond the next occurrence.
                Command.Prompt("Please set this alarm without saying tomorrow, and include morning or evening. For example, set alarm at five am.")
            } else Command.Prompt("What time should I set the alarm? Say, for example, set alarm at five thirty am.")
        }
        return null
    }

    private fun reminderText(text: String): String =
        text.trim().replace(Regex("""^(?:to|about|that|के लिए|कि|को)\s+"""), "").trim()
            .ifBlank { "This is the reminder you asked for." }
            .replaceFirstChar { it.uppercase() }

    private fun parseReminder(s: String): Command? {
        val english = Regex("""^(?:remind me|set (?:a )?reminder)(?:\s+(.+))?$""").matchEntire(s)
        if (english != null) {
            val body = english.groupValues[1].trim()
            if (body.startsWith("in ")) {
                val tokens = body.removePrefix("in ").split(' ')
                for (n in 1..tokens.size) {
                    val d = duration(tokens.take(n).joinToString(" "))
                    if (d != null) return Command.Reminder(null, reminderText(tokens.drop(n).joinToString(" ")), d)
                }
            }
            val time = parseTime(body, allowTail = true)
            if (time != null) return Command.Reminder(time.time, reminderText(time.rest))
            // Also accept "remind me to drink water at five".
            val idx = body.lastIndexOf(" at ")
            if (idx >= 0) {
                val later = parseTime(body.substring(idx + 1))
                if (later != null) return Command.Reminder(later.time, reminderText(body.substring(0, idx)))
            }
            return Command.Prompt("Please say remind me, then the time and what to remember. For example, remind me at five pm to drink water.")
        }

        val marker = Regex("""(?:^|\s)(?:मुझे याद दिला देना|मुझे याद दिलाना|मुझे याद दिलाओ|मुझे याद दिला दो|मुझे याद दिलाइए|याद दिला देना|याद दिलाना|याद दिलाओ|याद दिला दो|याद दिलाइए|mujhe yaad dilana|mujhe yaad dila dena|yaad dilana|yaad dila dena|रिमाइंडर लगा दो|रिमाइंडर)(?=\s|$)""")
        val m = marker.find(s) ?: return null
        val before = s.substring(0, m.range.first).trim().replace(Regex("""^(?:मुझे|mujhe)\s*"""), "").trim()
        val after = s.substring(m.range.last + 1).trim()

        if (before.isNotEmpty()) {
            val direct = parseTime(before)
            if (direct != null) return Command.Reminder(direct.time, reminderText(after))
            val leading = parseTime(before, allowTail = true)
            if (leading != null) {
                val rest = listOf(leading.rest, after).filter { it.isNotBlank() }.joinToString(" ")
                return Command.Reminder(leading.time, reminderText(rest))
            }
        }
        val time = parseTime(after, allowTail = true)
        if (time != null) {
            val rest = listOf(time.rest, before).filter { it.isNotBlank() }.joinToString(" ")
            return Command.Reminder(time.time, reminderText(rest))
        }
        return Command.Prompt("Please say the reminder time and what to remember. For example, remind me at five pm to drink water.")
    }

    fun spokenTime(hour: Int, minute: Int): String {
        val h = when (hour % 12) { 0 -> 12; else -> hour % 12 }
        val suffix = if (hour < 12) "AM" else "PM"
        return if (minute == 0) "$h $suffix" else "%d:%02d %s".format(Locale.ENGLISH, h, minute, suffix)
    }
}
