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

    /** True while the current listening turn follows a spoken reminder (longer "play" window). */
    var listeningAfterReminder: Boolean = false
        private set

    var awaitingConsent: DayReminder? = null
        private set
    private var returnIdleAfterSpeech = false

    fun onProactiveReminder(reminder: DayReminder): StateTransition {
        returnIdleAfterSpeech = false
        if (reminder.isClassAnnouncement) {
            awaitingConsent = null
            return onReminderTriggered(reminder)
        }
        awaitingConsent = reminder
        activeReminder = reminder
        pendingUrl = null
        listeningAfterReminder = false
        state = AssistantState.SPEAKING
        return StateTransition(
            state,
            listOf(
                AssistantAction.StopTts,
                AssistantAction.Speak(VoiceRules.OPENER, isReminder = false, boostAlarmVolume = true)
            )
        )
    }

    fun takeConsentReminder(): DayReminder? {
        val r = awaitingConsent
        awaitingConsent = null
        return r
    }

    fun clearConsent() {
        awaitingConsent = null
        returnIdleAfterSpeech = false
    }

    fun dismissReminder(): StateTransition {
        awaitingConsent = null
        activeReminder = null
        pendingUrl = null
        listeningAfterReminder = false
        return returnToStandby()
    }

    fun onReminderTriggered(reminder: DayReminder): StateTransition {
        awaitingConsent = null
        activeReminder = reminder
        pendingUrl = reminder.url
        listeningAfterReminder = true
        state = AssistantState.REMINDER_SPEAKING
        val spoken = if (reminder.url != null) {
            reminder.spokenText + ". Say play if you want me to open it."
        } else {
            reminder.spokenText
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
        if (returnIdleAfterSpeech) {
            returnIdleAfterSpeech = false
            return returnToStandby()
        }
        return when (state) {
            AssistantState.REMINDER_SPEAKING, AssistantState.SPEAKING -> {
                if (state == AssistantState.SPEAKING) listeningAfterReminder = false
                state = AssistantState.LISTENING
                StateTransition(
                    newState = state,
                    actions = listOf(AssistantAction.StartListening(windowMs = 18_000L))
                )
            }
            else -> returnToStandby()
        }
    }

    /** Starts (or restarts) a hands-free conversation turn: Jayvis listens without any tap. */
    fun onStartConversation(): StateTransition {
        clearConsent()
        listeningAfterReminder = false
        state = AssistantState.LISTENING
        return StateTransition(
            newState = state,
            actions = listOf(
                AssistantAction.StopTts,
                AssistantAction.StartListening(windowMs = ListenLoopPolicy.CONVERSATION_SILENCE_MS)
            )
        )
    }

    fun onBargeIn(): StateTransition {
        clearConsent()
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
        listeningAfterReminder = false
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

    /** A recorded clip is being sent directly to Gemini. */
    fun onDirectAudioCaptured(): StateTransition {
        state = AssistantState.THINKING
        return StateTransition(state, emptyList())
    }

    fun onDirectAudioUnclear(): StateTransition {
        state = AssistantState.LISTENING
        return StateTransition(state, emptyList())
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
        returnIdleAfterSpeech = true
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

    /** Called once the conversation has had about 8 s of continuous silence. */
    fun onListeningSilence(): StateTransition {
        activeReminder = null
        listeningAfterReminder = false
        return returnToStandby()
    }

    private var resumeWakeAfterWarning = false

    /** Warn once about a silent microphone, then listen again in the same mode. */
    fun onSilentMicWarning(): StateTransition {
        resumeWakeAfterWarning = state == AssistantState.WAKE_LISTENING
        state = AssistantState.SPEAKING
        return StateTransition(state, emptyList())
    }

    fun onSilentMicWarningFinished(): StateTransition {
        val wake = resumeWakeAfterWarning
        resumeWakeAfterWarning = false
        if (state != AssistantState.SPEAKING) return StateTransition(state, emptyList())
        return if (wake) returnToStandby() else {
            state = AssistantState.LISTENING
            StateTransition(state, listOf(AssistantAction.StartListening()))
        }
    }

    /** Stop listening after repeated speech-service failures; reminders and a new conversation can retry. */
    fun onListeningPaused(): StateTransition {
        state = AssistantState.IDLE
        listeningAfterReminder = false
        return StateTransition(state, listOf(AssistantAction.GoIdle))
    }

    fun returnToStandby(): StateTransition {
        awaitingConsent = null
        returnIdleAfterSpeech = false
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
