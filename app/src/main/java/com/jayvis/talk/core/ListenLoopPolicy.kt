package com.jayvis.talk.core

/**
 * Pure decision logic for re-arming the microphone after a recognition session ends.
 * Android SpeechRecognizer error codes are passed in as plain ints so this stays unit-testable.
 */
object ListenLoopPolicy {
    const val ERROR_NETWORK_TIMEOUT = 1
    const val ERROR_NETWORK = 2
    const val ERROR_AUDIO = 3
    const val ERROR_SERVER = 4
    const val ERROR_CLIENT = 5
    const val ERROR_SPEECH_TIMEOUT = 6
    const val ERROR_NO_MATCH = 7
    const val ERROR_RECOGNIZER_BUSY = 8
    const val ERROR_INSUFFICIENT_PERMISSIONS = 9
    const val ERROR_TOO_MANY_REQUESTS = 10
    const val ERROR_SERVER_DISCONNECTED = 11
    const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
    const val ERROR_LANGUAGE_UNAVAILABLE = 13

    /** Gap after TTS finishes before the mic opens, so the speaker tail is not captured. */
    const val POST_TTS_GAP_MS = 450L

    /** Conversation stays open until this much continuous silence. */
    const val CONVERSATION_SILENCE_MS = 8_000L

    /** After a reminder, keep listening at least this long for "play" or a reply. */
    const val REMINDER_LISTEN_MS = 18_000L

    enum class Decision { RESTART, END_TURN, STOP_PERMISSION }

    fun errorName(code: Int): String = when (code) {
        ERROR_NETWORK_TIMEOUT -> "network timeout"
        ERROR_NETWORK -> "network error"
        ERROR_AUDIO -> "audio recording error"
        ERROR_SERVER -> "speech server error"
        ERROR_CLIENT -> "speech client error"
        ERROR_SPEECH_TIMEOUT -> "no speech heard"
        ERROR_NO_MATCH -> "speech not understood"
        ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        ERROR_INSUFFICIENT_PERMISSIONS -> "microphone permission missing"
        ERROR_TOO_MANY_REQUESTS -> "too many recognition requests"
        ERROR_SERVER_DISCONNECTED -> "speech service disconnected"
        ERROR_LANGUAGE_NOT_SUPPORTED -> "language not supported"
        ERROR_LANGUAGE_UNAVAILABLE -> "language unavailable"
        else -> "speech error " + code
    }

    /** Errors worth showing on the status line (silence/no-match are normal). */
    fun isNoteworthyError(code: Int): Boolean =
        code != ERROR_SPEECH_TIMEOUT && code != ERROR_NO_MATCH

    fun restartDelayMs(code: Int, errorStreak: Int): Long = when (code) {
        ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT -> 250L
        ERROR_RECOGNIZER_BUSY, ERROR_CLIENT -> 600L
        ERROR_TOO_MANY_REQUESTS -> 1500L
        else -> (500L * errorStreak.coerceIn(1, 6)).coerceAtMost(3000L)
    }

    /**
     * Conversation mode: keep listening until [silenceMs] reaches the allowed silence.
     * [heardSpeech] means the recognizer detected speech onset in this session.
     */
    fun onConversationSessionEnded(
        errorCode: Int?,
        silenceMs: Long,
        allowedSilenceMs: Long,
        heardSpeech: Boolean
    ): Decision {
        if (errorCode == ERROR_INSUFFICIENT_PERMISSIONS) return Decision.STOP_PERMISSION
        // If she started speaking, give her a fresh window even if the silence budget ran out.
        if (heardSpeech) return Decision.RESTART
        return if (silenceMs < allowedSilenceMs) Decision.RESTART else Decision.END_TURN
    }

    fun onWakeSessionError(errorCode: Int): Decision =
        if (errorCode == ERROR_INSUFFICIENT_PERMISSIONS) Decision.STOP_PERMISSION else Decision.RESTART

    fun allowedSilenceMs(afterReminder: Boolean): Long =
        if (afterReminder) REMINDER_LISTEN_MS else CONVERSATION_SILENCE_MS
}
