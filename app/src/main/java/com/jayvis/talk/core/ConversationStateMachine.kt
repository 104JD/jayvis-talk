package com.jayvis.talk.core

enum class AssistantState {
    IDLE,
    WAKE_LISTENING,
    REMINDER_SPEAKING,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR
}

sealed class AssistantAction {
    data class Speak(
        val text: String,
        val isReminder: Boolean = false,
        val boostAlarmVolume: Boolean = false
    ) : AssistantAction()

    data class StartListening(val windowMs: Long = 18_000L) : AssistantAction()
    data object StartWakeListening : AssistantAction()
    data class SendToLlm(val userText: String) : AssistantAction()
    data class OpenUrl(val url: String) : AssistantAction()
    data object StopTts : AssistantAction()
    data object GoIdle : AssistantAction()
}

data class StateTransition(
    val newState: AssistantState,
    val actions: List<AssistantAction>
)

class ConversationStateMachine(
    var alwaysListenInForeground: Boolean = true,
    var wakePhraseEnabled: Boolean = true
) {
    var state: AssistantState = AssistantState.IDLE
        private set

    var activeReminder: DayReminder? = null
        private set

    var pendingUrl: String? = null
        private set

    private var consecutiveSilences: Int = 0

    fun onReminderTriggered(reminder: DayReminder): StateTransition {
        activeReminder = reminder
        pendingUrl = reminder.url
        consecutiveSilences = 0
        state = AssistantState.REMINDER_SPEAKING
        val spoken = if (reminder.url != null) {
            "${reminder.text}. Say play if you want me to open it."
        } else {
            reminder.text
        }
        return StateTransition(
            newState = state,
            actions = listOf(
                AssistantAction.StopTts,
                AssistantAction.Speak(
                    text = spoken,
                    isReminder = true,
                    boostAlarmVolume = true
                )
            )
        )
    }

    fun onTtsFinished(): StateTransition {
        return when (state) {
            AssistantState.REMINDER_SPEAKING, AssistantState.SPEAKING -> {
                state = AssistantState.LISTENING
                StateTransition(
                    newState = state,
                    actions = listOf(AssistantAction.StartListening(windowMs = 18_000L))
                )
            }
            else -> returnToStandby()
        }
    }

    fun onBargeIn(): StateTransition {
        consecutiveSilences = 0
        state = AssistantState.LISTENING
        return StateTransition(
            newState = state,
            actions = listOf(
                AssistantAction.StopTts,
                AssistantAction.StartListening(windowMs = 18_000L)
            )
        )
    }

    fun onWakeSpeechHeard(transcript: String): StateTransition {
        val match = WakePhraseMatcher.matchWakePhrase(transcript)
        if (!match.matched) {
            return StateTransition(state, emptyList())
        }
        consecutiveSilences = 0
        return if (match.trailingQuery.isNotEmpty()) {
            onUserSpeech(match.trailingQuery)
        } else {
            state = AssistantState.SPEAKING
            StateTransition(
                newState = state,
                actions = listOf(
                    AssistantAction.Speak(
                        text = "Yes Jaya, I am listening.",
                        isReminder = false,
                        boostAlarmVolume = false
                    )
                )
            )
        }
    }

    fun onUserSpeech(transcript: String): StateTransition {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            return onListeningSilence()
        }
        consecutiveSilences = 0

        val url = pendingUrl
        if (url != null && WakePhraseMatcher.isPlayIntent(clean)) {
            pendingUrl = null
            state = AssistantState.IDLE
            val standby = returnToStandby()
            return StateTransition(
                newState = standby.newState,
                actions = listOf(
                    AssistantAction.OpenUrl(url)
                ) + standby.actions
            )
        }

        if (WakePhraseMatcher.isStopIntent(clean)) {
            pendingUrl = null
            activeReminder = null
            return returnToStandby()
        }

        state = AssistantState.THINKING
        return StateTransition(
            newState = state,
            actions = listOf(AssistantAction.SendToLlm(clean))
        )
    }

    fun onLlmReply(replyText: String): StateTransition {
        state = AssistantState.SPEAKING
        return StateTransition(
            newState = state,
            actions = listOf(
                AssistantAction.Speak(
                    text = replyText,
                    isReminder = false,
                    boostAlarmVolume = false
                )
            )
        )
    }

    fun onLlmError(friendlyMessage: String): StateTransition {
        state = AssistantState.SPEAKING
        return StateTransition(
            newState = state,
            actions = listOf(
                AssistantAction.Speak(
                    text = friendlyMessage,
                    isReminder = false,
                    boostAlarmVolume = false
                )
            )
        )
    }

    fun onListeningSilence(): StateTransition {
        consecutiveSilences++
        return if (consecutiveSilences < 1) {
            state = AssistantState.LISTENING
            StateTransition(
                newState = state,
                actions = listOf(AssistantAction.StartListening(windowMs = 15_000L))
            )
        } else {
            activeReminder = null
            returnToStandby()
        }
    }

    fun returnToStandby(): StateTransition {
        consecutiveSilences = 0
        return if (wakePhraseEnabled) {
            state = AssistantState.WAKE_LISTENING
            StateTransition(
                newState = state,
                actions = listOf(AssistantAction.StartWakeListening)
            )
        } else {
            state = AssistantState.IDLE
            StateTransition(
                newState = state,
                actions = listOf(AssistantAction.GoIdle)
            )
        }
    }
}
