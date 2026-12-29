package com.jayvis.talk

import com.jayvis.talk.core.AssistantAction
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.core.ConversationStateMachine
import com.jayvis.talk.core.DayReminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationStateMachineTest {
    @Test
    fun reminderSpeaksThenAutoListensThenPlaysUrlOnVoiceCommand() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        val rem = DayReminder(7, 10, "Time to leave", "https://www.youtube.com/watch?v=demo")

        val t1 = sm.onReminderTriggered(rem)
        assertEquals(AssistantState.REMINDER_SPEAKING, t1.newState)
        val speakAction = t1.actions.filterIsInstance<AssistantAction.Speak>().single()
        assertTrue(speakAction.boostAlarmVolume)
        assertTrue(speakAction.text.contains("Say play"))

        val t2 = sm.onTtsFinished()
        assertEquals(AssistantState.LISTENING, t2.newState)
        assertTrue(t2.actions.any { it is AssistantAction.StartListening })

        val t3 = sm.onUserSpeech("play")
        assertEquals(AssistantState.WAKE_LISTENING, t3.newState)
        val openAction = t3.actions.filterIsInstance<AssistantAction.OpenUrl>().single()
        assertEquals("https://www.youtube.com/watch?v=demo", openAction.url)
    }

    @Test
    fun multiTurnConversationReturnsToStandbyOnSilence() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)

        val t1 = sm.onWakeSpeechHeard("Jayvis what's next today?")
        assertEquals(AssistantState.THINKING, t1.newState)
        val llm = t1.actions.filterIsInstance<AssistantAction.SendToLlm>().single()
        assertEquals("what's next today?", llm.userText)

        val t2 = sm.onLlmReply("Your next session is at nine.")
        assertEquals(AssistantState.SPEAKING, t2.newState)

        val t3 = sm.onTtsFinished()
        assertEquals(AssistantState.LISTENING, t3.newState)

        val t4 = sm.onListeningSilence()
        assertEquals(AssistantState.WAKE_LISTENING, t4.newState)
        assertTrue(t4.actions.any { it is AssistantAction.StartWakeListening })
    }

    @Test
    fun bargeInInterruptsSpeechAndStartsListening() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        sm.onLlmReply("Long answer being spoken.")
        assertEquals(AssistantState.SPEAKING, sm.state)

        val barge = sm.onBargeIn()
        assertEquals(AssistantState.LISTENING, barge.newState)
        assertTrue(barge.actions.any { it is AssistantAction.StopTts })
        assertTrue(barge.actions.any { it is AssistantAction.StartListening })
    }
}
