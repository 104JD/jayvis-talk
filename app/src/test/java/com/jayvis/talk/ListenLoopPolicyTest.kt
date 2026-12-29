package com.jayvis.talk

import com.jayvis.talk.core.AssistantAction
import com.jayvis.talk.core.AssistantState
import com.jayvis.talk.core.ConversationStateMachine
import com.jayvis.talk.core.DayReminder
import com.jayvis.talk.core.ListenLoopPolicy
import com.jayvis.talk.core.TranscriptPicker
import com.jayvis.talk.core.RecognizerRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenLoopPolicyTest {
    private val P = ListenLoopPolicy

    @Test
    fun conversationKeepsListeningThroughErrorsUntilSilenceBudgetEnds() {
        // Busy / client / network errors early in the window must re-arm, not end the turn.
        for (e in listOf(P.ERROR_RECOGNIZER_BUSY, P.ERROR_CLIENT, P.ERROR_NETWORK, P.ERROR_AUDIO, P.ERROR_SERVER, P.ERROR_NO_MATCH, P.ERROR_SPEECH_TIMEOUT)) {
            assertEquals("error " + e, ListenLoopPolicy.Decision.RESTART, P.onConversationSessionEnded(e, 2_000L, P.CONVERSATION_SILENCE_MS, false))
        }
        assertEquals(ListenLoopPolicy.Decision.RESTART, P.onConversationSessionEnded(P.ERROR_SPEECH_TIMEOUT, 7_900L, P.CONVERSATION_SILENCE_MS, false))
        assertEquals(ListenLoopPolicy.Decision.END_TURN, P.onConversationSessionEnded(P.ERROR_SPEECH_TIMEOUT, 8_100L, P.CONVERSATION_SILENCE_MS, false))
    }

    @Test
    fun speechOnsetExtendsTheWindow() {
        assertEquals(ListenLoopPolicy.Decision.RESTART, P.onConversationSessionEnded(P.ERROR_NO_MATCH, 12_000L, P.CONVERSATION_SILENCE_MS, true))
    }

    @Test
    fun missingPermissionStops() {
        assertEquals(ListenLoopPolicy.Decision.STOP_PERMISSION, P.onConversationSessionEnded(P.ERROR_INSUFFICIENT_PERMISSIONS, 0L, P.CONVERSATION_SILENCE_MS, false))
        assertEquals(ListenLoopPolicy.Decision.STOP_PERMISSION, P.onWakeSessionError(P.ERROR_INSUFFICIENT_PERMISSIONS))
        assertEquals(ListenLoopPolicy.Decision.RESTART, P.onWakeSessionError(P.ERROR_CLIENT))
    }

    @Test
    fun reminderWindowIsLongerThanConversationWindow() {
        assertEquals(P.CONVERSATION_SILENCE_MS, P.allowedSilenceMs(false))
        assertEquals(P.REMINDER_LISTEN_MS, P.allowedSilenceMs(true))
        assertTrue(P.REMINDER_LISTEN_MS > P.CONVERSATION_SILENCE_MS)
        assertTrue(P.POST_TTS_GAP_MS in 300L..600L)
    }

    @Test
    fun restartDelaysAreShort() {
        assertTrue(P.restartDelayMs(P.ERROR_NO_MATCH, 0) <= 400L)
        assertTrue(RecognizerRecovery.backoffMs(2) == 2000L)
        assertTrue(P.restartDelayMs(P.ERROR_NETWORK, 6) <= 3000L)
    }
}

class TranscriptPickerTest {
    @Test
    fun fallsBackToPartialWhenFinalIsEmpty() {
        assertEquals("play the lecture", TranscriptPicker.pick(listOf("", "  "), "play the lecture"))
        assertEquals("what's next", TranscriptPicker.pick(listOf("what's next", "what next"), "what"))
        assertEquals("", TranscriptPicker.pick(null, null))
    }

    @Test
    fun findsWakePhraseInAnyCandidate() {
        assertEquals("jarvis what is next", TranscriptPicker.pickWake(listOf("service what is next", "jarvis what is next"), null))
        assertNull(TranscriptPicker.pickWake(listOf("good morning"), "hello"))
        assertEquals("Jayvis", TranscriptPicker.pickWake(emptyList(), "Jayvis"))
    }
}

class TalkLoopStateMachineTest {
    @Test
    fun afterSpeakingItListensAndSilenceReturnsToWakeListening() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        sm.onStartConversation()
        assertEquals(AssistantState.LISTENING, sm.state)
        sm.onUserSpeech("what is next today")
        assertEquals(AssistantState.THINKING, sm.state)
        val reply = sm.onLlmReply("Your next class is at nine.")
        assertEquals(AssistantState.SPEAKING, reply.newState)
        val after = sm.onTtsFinished()
        assertEquals(AssistantState.LISTENING, after.newState)
        assertTrue(after.actions.any { it is AssistantAction.StartListening })
        assertFalse(sm.listeningAfterReminder)

        val end = sm.onListeningSilence()
        assertEquals(AssistantState.WAKE_LISTENING, end.newState)
    }

    @Test
    fun reminderTurnIsMarkedSoPlayWindowIsLonger() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        sm.onReminderTriggered(DayReminder(7, 12, "Time to leave", "https://example.com/lecture"))
        sm.onTtsFinished()
        assertEquals(AssistantState.LISTENING, sm.state)
        assertTrue(sm.listeningAfterReminder)
    }

    @Test
    fun geminiErrorIsSpokenThenReturnsToStandby() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        sm.onStartConversation()
        sm.onUserSpeech("hello")
        val err = sm.onLlmError("Sorry Jaya, I couldn't reach the internet.")
        val speak = err.actions.filterIsInstance<AssistantAction.Speak>().single()
        assertTrue(speak.text.contains("internet"))
        assertEquals(AssistantState.WAKE_LISTENING, sm.onTtsFinished().newState)
    }
}
