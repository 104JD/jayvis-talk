package com.jayvis.talk.core

enum class Consent { YES, NO, UNKNOWN }

object VoiceRules {
    const val OPENER = "Can I talk to you, ma'am?"
    const val CONSENT_LISTEN_MS = 15_000L
    const val SNOOZE_MS = 10 * 60_000L

    fun normalize(text: String): String =
        text.lowercase()
            .replace("’", "'")
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}' ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun isOffCommand(text: String): Boolean {
        var s = normalize(text)
        val original = s
        s = s.replace(Regex("^(hey |ok |okay |please )?(jayvis|jarvis|javis|jevis|jeyvis|जार्विस|जेविस|जयविस) ?"), "").trim()
        s = s.replace(Regex("^(please|ab|abhi) "), "").trim()
        s = s.replace(Regex(" (please|now|jayvis|jarvis)$"), "").trim()
        if ((s == "off" || s == "ऑफ" || s == "ऑफ़") && original == s) return false
        return s in setOf(
            "off", "turn off", "turn yourself off", "switch off", "shut down", "shut off",
            "band karo", "band kar do", "band kardo", "band kar", "bandh karo",
            "stop listening", "stop listening to me", "turn off listening",
            "बंद करो", "बंद कर दो", "बंद कर", "ऑफ", "ऑफ़", "सुनना बंद करो", "सुनना बंद कर दो"
        )
    }

    fun consent(text: String): Consent {
        val s = normalize(text)
        if (s.isBlank()) return Consent.UNKNOWN
        val padded = " $s "
        fun has(words: List<String>) = words.any { padded.contains(" $it ") }

        val no = listOf(
            "no", "nope", "not now", "later", "baad mein", "baad me", "baad men",
            "nahi", "nahin", "nai", "don't", "dont", "busy", "abhi nahi", "stop",
            "नहीं", " नही", "नही", "ना", "बाद में", "बाद मे", "अभी नहीं", "रुको"
        )
        if (has(no)) return Consent.NO
        val yes = listOf(
            "yes", "yeah", "yep", "yup", "sure", "haan", "han", "ha", "haa", "haan ji",
            "ok", "okay", "bolo", "boliye", "bol", "go ahead", "tell me", "please",
            "of course", "ji", "ji haan", "kya hai", "saying", "हाँ", "हां", "हा",
            "हाँ जी", "जी", "बोलो", "बोलिए", "बताओ", "ओके", "ठीक है", "theek hai", "play"
        )
        return if (has(yes)) Consent.YES else Consent.UNKNOWN
    }

    private val directFlags = Regex("(?i)\\[(class|direct|announce|announcement)\\]")
    private val askFlags = Regex("(?i)\\[(ask|consent)\\]")
    private val classWords = Regex(
        "(?i)(^|[^\\p{L}\\p{N}])(class|classes|classroom|room|rooms|doubt|doubts|camp|lecture hall|बैच|क्लास|कक्षा|कक्षा में|रूम|डाउट)($|[^\\p{L}\\p{N}])"
    )
    private val batch = Regex("(?i)(^|[^A-Za-z0-9])(YN|FN|AN)[ -]?\\d{2,4}[A-Z]*($|[^A-Za-z0-9])")

    fun isClassAnnouncement(text: String): Boolean {
        if (askFlags.containsMatchIn(text)) return false
        if (directFlags.containsMatchIn(text)) return true
        return classWords.containsMatchIn(text) || batch.containsMatchIn(text)
    }

    fun stripFlags(text: String): String =
        text.replace(directFlags, "").replace(askFlags, "").replace(Regex("\\s{2,}"), " ").trim()
}
