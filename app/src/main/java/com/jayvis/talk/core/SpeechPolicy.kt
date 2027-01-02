package com.jayvis.talk.core

enum class SpeechDecision { SPEAK, OFF, SILENT_NETWORK_ERROR }

object SpeechPolicy {
    private val patterns = listOf(
        """(?:no|without|lost|poor|weak|bad)\s+(?:internet|network|wi-?fi|connection|connectivity|mobile data)""",
        """(?:internet|network|wi-?fi|connectivity|connection|mobile data|gemini|cloud)(?:\s+\w+){0,3}\s+(?:isn't|is not|not|unavailable|failed|fails|down|disconnected|lost|timed out|error|working slowly)""",
        """(?:can't|cannot|couldn't|could not|unable to|failed to)\s+(?:reach|connect|access)(?:\s+\w+){0,4}\s+(?:internet|network|gemini|server|cloud|online)""",
        """(?:check|restore)\s+(?:your\s+|the\s+)?(?:internet|network|wi-?fi|connection|connectivity)""",
        """(?:internet|network|connection|connectivity|gemini|cloud)\s+(?:error|failure|problem|issue|timeout)""",
        """(?:you(?:'re| are)|i(?:'m| am))\s+offline""",
        """इंटरनेट.*(?:नहीं|बंद|समस्या|दिक्कत)|(?:नेटवर्क|वाई-?फाई).*?(?:नहीं|बंद|समस्या)|नेट नहीं""",
        """internet\s+(?:nahi|nahin|band)"""
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    fun isNetworkError(text: String): Boolean {
        if (text == VoiceRules.OPENER) return false
        val t = text.replace('’', '\'')
        return patterns.any { it.containsMatchIn(t) }
    }

    fun decide(text: String, off: Boolean): SpeechDecision = when {
        off -> SpeechDecision.OFF
        isNetworkError(text) -> SpeechDecision.SILENT_NETWORK_ERROR
        else -> SpeechDecision.SPEAK
    }
}
