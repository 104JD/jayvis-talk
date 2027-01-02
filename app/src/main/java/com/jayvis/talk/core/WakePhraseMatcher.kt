package com.jayvis.talk.core

data class WakeMatch(
    val matched: Boolean,
    val trailingQuery: String = ""
)

object WakePhraseMatcher {
    private val WAKE_REGEX = Regex(
        """(?i)(?:^|\b)(?:(?:hey|ok|okay|hi|hello|get\s+up|wake\s+up|सुनो|अरे|हे|गेट\s+अप)\s+)*(?:my\s*jayvis|my\s+jarvis|my\s+jay\s+vis|jervis|javish|jay\s+vis|माय\s+जार्विस|माई\s+जार्विस|माइ\s+जार्विस|jayvis|jarvis|javis|javes|jayvish|jevis|jeyvis|जेविस|जयविस|जार्विस|जाविस)(?:\b|[\s,!?.:;-]|$)"""
    )

    private val PLAY_INTENT_REGEX = Regex(
        """(?i)^\s*(?:yes\s+|yeah\s+|ok\s+|okay\s+|please\s+|haan\s+|ha\s+)?(?:play(?:\s+it|\s+lecture|\s+video|\s+now|\s+the\s+lecture)?|open\s+(?:it|link|lecture|video)|chalao|chala\s+do|video\s+chalao|lecture\s+chalao|प्ले\s*करो|चलाओ)\s*[.!?]*\s*$"""
    )

    private val STOP_INTENT_REGEX = Regex(
        """(?i)^\s*(?:stop|bye|goodbye|that's\s+all|thats\s+all|thank\s+you|thanks|nothing\s+else|sleep|pause|quiet|bas|band\s+karo|chup|shukriya|dhanyavad|बस|बाय|बंद\s*करो)\s*[.!?]*\s*$"""
    )

    fun matchWakePhrase(transcript: String): WakeMatch {
        if (transcript.isBlank()) return WakeMatch(false)
        val match = WAKE_REGEX.find(transcript) ?: return WakeMatch(false)
        val after = transcript.substring(match.range.last + 1)
            .trimStart(' ', ',', '.', '!', '?', ':', ';', '-')
            .trim()
        return WakeMatch(matched = true, trailingQuery = after)
    }

    private fun cleanCommand(text: String): String =
        text.trim().replace(",", "").replace("’", "'").trimEnd('।', '.', '!', '?', ' ')

    fun isPlayIntent(transcript: String): Boolean {
        val clean = cleanCommand(transcript)
        if (clean.isBlank()) return false
        return PLAY_INTENT_REGEX.matches(clean) || clean == "प्ले" || clean == "हाँ, प्ले करो"
    }

    fun isStopIntent(transcript: String): Boolean {
        val clean = cleanCommand(transcript)
        if (clean.isBlank()) return false
        return STOP_INTENT_REGEX.matches(clean)
    }
}
