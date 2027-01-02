package com.jayvis.talk.core

enum class Consent { YES, NO, UNKNOWN }

object VoiceRules {
    const val OPENER = "Ma'am, can I talk to you?"
    const val CONSENT_LISTEN_MS = 15_000L

    fun normalize(text: String): String =
        text.lowercase()
            .replace("’", "'")
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}' ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun isOffCommand(text: String): Boolean {
        var s = normalize(text)
        val original = s
        val prefixed = CommandParser.wake(s)
        if (prefixed.matched && prefixed.trailingQuery.isNotBlank()) {
            s = prefixed.trailingQuery
        }
        s = s.replace(Regex("^(hey |ok |okay |please )?(myjayvis|my jayvis|my jarvis|my jay vis|my jay vice|माय जार्विस|माई जार्विस|माइ जार्विस|मेरा जार्विस|माय जेविस|माई जेविस|jayvis|jarvis|javis|jevis|jeyvis|jay vis|jay vice|जार्विस|जेविस|जयविस) ?"), "").trim()
        s = s.replace(Regex("^(please|ab|abhi) "), "").trim()
        s = s.replace(Regex(" (please|now|myjayvis|my jayvis|my jarvis|jayvis|jarvis)$"), "").trim()
        if ((s == "off" || s == "ऑफ" || s == "ऑफ़") && original == s) return false
        return s in setOf(
            "off", "turn off", "turn yourself off", "switch off", "shut down", "shut off",
            "band karo", "band kar do", "band kardo", "band kar", "bandh karo",
            "stop listening", "stop listening to me", "turn off listening",
            "बंद करो", "बंद कर दो", "बंद कर", "ऑफ", "ऑफ़", "सुनना बंद करो", "सुनना बंद कर दो"
        )
    }

    fun consent(text: String): Consent {
        // Only a clear, complete answer grants permission.
        if (text.contains("[unk]")) return Consent.UNKNOWN
        val s = CommandParser.clean(text)
        if (s.isBlank()) return Consent.UNKNOWN
        fun normalized(values: List<String>) = values.map { CommandParser.clean(it) }.toSet()

        val no = normalized(listOf(
            "ok but later","no don't","no","nope","no thanks","no thank you","not now","later","later please","skip",
            "baad mein","baad me","baad men","nahi","nahin","nai","don't","dont","busy","i'm busy",
            "abhi nahi","stop","नहीं","नही","ना","बाद में","बाद मे","अभी नहीं","रुको",
            "बाद में बताना","नहीं अभी नहीं","बस"
        ))
        if (s in no) return Consent.NO
        val yes = normalized(listOf(
            "yes","yes please","yeah","yep","yup","sure","haan","han","ha","haa","haan ji",
            "ok","okay","bolo","boliye","bol","go ahead","tell me","please","of course",
            "sure go ahead","जी बोलिए","ji","ji haan","yes tell me","yes go ahead","yes jarvis",
            "हाँ","हां","हा","हाँ जी","हां जी","जी हाँ","जी हां","जी","बोलो","बोलिए",
            "बताओ","बताइए","ओके","ठीक है","theek hai","हाँ बोलो","हां बोलो"
        ))
        return if (s in yes) Consent.YES else Consent.UNKNOWN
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
