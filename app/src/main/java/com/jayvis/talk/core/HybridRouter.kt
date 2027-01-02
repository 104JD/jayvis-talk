package com.jayvis.talk.core

enum class AssistantMode(val label: String) {
    ON_DEVICE("Gemini on-device"),
    CLOUD("Gemini cloud"),
    OFFLINE("Offline commands")
}

data class AiTurn(val user: String, val reply: String)
data class AiReply(val text: String, val mode: AssistantMode)

/** Synchronous routing; providers must enforce their own deadlines. Null means use offline commands. */
object HybridRouter {
    const val TIMEOUT_MS = 8_000L
    const val SYSTEM_PROMPT =
        "You are MyJayvis, Jaya's warm and caring chief of staff. Address her as Jaya. " +
        "Reply in the language she used, English or Hindi, in one to three short sentences of plain spoken text. " +
        "Do not use Markdown. You cannot perform device actions; if she asks for an action, suggest a short fixed command such as set alarm or play lecture."

    fun isFreeForm(command: Command): Boolean = command is Command.Unknown

    fun stripWake(text: String): String {
        val w = CommandParser.wake(text)
        return if (w.matched) w.trailingQuery else text.trim()
    }

    fun cleanReply(text: String): String {
        var s = text.replace(Regex("""[*_#`]+"""), "")
            .replace(Regex("""\s+"""), " ").trim()
        if (s.length > 700) {
            val cut = s.take(700)
            val end = maxOf(cut.lastIndexOf('.'), cut.lastIndexOf('!'), cut.lastIndexOf('?'), cut.lastIndexOf('।'))
            s = if (end > 100) cut.take(end + 1) else cut.substringBeforeLast(' ')
        }
        return s
    }

    fun prompt(history: List<AiTurn>, text: String): String {
        if (history.isEmpty()) return text
        return "Previous conversation:\n" + history.takeLast(2).joinToString("\n") {
            "Jaya: " + it.user.take(400) + "\nMyJayvis: " + it.reply.take(500)
        } + "\n\nJaya now says: " + text
    }

    fun reply(
        text: String,
        nano: (() -> String)?,
        cloud: (() -> String)?,
        onFailure: (AssistantMode) -> Unit = {},
        cancelled: () -> Boolean = { false },
        onStart: (BoundedCall.Handle) -> Unit = {}
    ): AiReply? {
        val providers = listOf(AssistantMode.ON_DEVICE to nano, AssistantMode.CLOUD to cloud)
        for ((mode, provider) in providers) {
            if (cancelled()) return null
            if (provider == null) continue
            try {
                val answer = BoundedCall.run(TIMEOUT_MS, onStart = onStart) { provider() }
                if (cancelled()) return null
                val clean = cleanReply(answer)
                if (clean.isNotBlank()) return AiReply(clean, mode)
                onFailure(mode)
            } catch (_: Throwable) {
                if (cancelled()) return null
                onFailure(mode)
            }
        }
        return null
    }
}
