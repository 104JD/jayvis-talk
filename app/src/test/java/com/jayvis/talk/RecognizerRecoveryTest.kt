package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test

class RecognizerRecoveryTest {
    private val disconnected = ListenLoopPolicy.ERROR_SERVER_DISCONNECTED

    @Test
    fun backoffDoublesAndCapsAtEightSeconds() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 8000L), (1..5).map { RecognizerRecovery.backoffMs(it) })
    }

    @Test
    fun conversationFallsBackToOnDeviceThenStopsAfterThreeFailures() {
        val r = RecognizerRecovery()
        assertEquals(RecognizerBackend.GOOGLE_OR_DEFAULT, r.choose(false, true))
        val first = r.onFailure(disconnected, false, RecognizerBackend.GOOGLE_OR_DEFAULT, true)
        assertFalse(first.stop)
        assertEquals(1000L, first.delayMs)
        assertEquals(RecognizerBackend.GOOGLE_OR_DEFAULT, r.choose(false, true))

        val second = r.onFailure(disconnected, false, RecognizerBackend.GOOGLE_OR_DEFAULT, true)
        assertFalse(second.stop)
        assertEquals(2000L, second.delayMs)
        assertEquals(RecognizerBackend.ON_DEVICE, r.choose(false, true))

        val third = r.onFailure(disconnected, false, RecognizerBackend.ON_DEVICE, true)
        assertTrue(third.stop)
        assertTrue(r.paused)

        r.reset()
        assertFalse(r.paused)
        assertEquals(0, r.consecutiveFailures)
        assertEquals(RecognizerBackend.GOOGLE_OR_DEFAULT, r.choose(false, true))
    }

    @Test
    fun wakeModePrefersOnDeviceAndPausesAfterRepeatedFailures() {
        val r = RecognizerRecovery()
        assertEquals(RecognizerBackend.ON_DEVICE, r.choose(true, true))
        r.onFailure(disconnected, true, RecognizerBackend.ON_DEVICE, true)
        assertEquals(RecognizerBackend.ON_DEVICE, r.choose(true, true))
        r.onFailure(ListenLoopPolicy.ERROR_RECOGNIZER_BUSY, true, RecognizerBackend.ON_DEVICE, true)
        val last = r.onFailure(disconnected, true, r.choose(true, true), true)
        assertTrue(last.stop)
        assertTrue(r.paused)
    }

    @Test
    fun olderPhonesStayOnSystemRecognizerAndStillStop() {
        val r = RecognizerRecovery()
        repeat(3) { r.onFailure(RecognizerRecovery.WATCHDOG_NO_RESPONSE, true, RecognizerBackend.GOOGLE_OR_DEFAULT, false) }
        assertEquals(RecognizerBackend.GOOGLE_OR_DEFAULT, r.choose(true, false))
        assertTrue(r.paused)
    }

    @Test
    fun successfulRecognitionResetsConsecutiveCount() {
        val r = RecognizerRecovery()
        r.onFailure(disconnected, false, RecognizerBackend.GOOGLE_OR_DEFAULT, true)
        r.onFailure(disconnected, false, RecognizerBackend.GOOGLE_OR_DEFAULT, true)
        r.onSuccess()
        val next = r.onFailure(disconnected, false, RecognizerBackend.ON_DEVICE, true)
        assertFalse(next.stop)
        assertEquals(1000L, next.delayMs)
    }

    @Test
    fun missingMicrophonePermissionStopsImmediately() {
        val r = RecognizerRecovery()
        assertTrue(r.onFailure(ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS, false, RecognizerBackend.GOOGLE_OR_DEFAULT, true).stop)
    }

    @Test
    fun choosesGoogleAppFirstThenSpeechServices() {
        val other = RecognizerComponent("com.example.speech", "Other")
        val tts = RecognizerComponent("com.google.android.tts", "Tts")
        val google = RecognizerComponent("com.google.android.googlequicksearchbox", "Google")
        assertEquals(google, RecognizerRecovery.selectGoogle(listOf(other, tts, google)))
        assertEquals(tts, RecognizerRecovery.selectGoogle(listOf(other, tts)))
        assertNull(RecognizerRecovery.selectGoogle(listOf(other)))
    }

    @Test
    fun trailShowsRecognitionStagesAndMicLevelIsBounded() {
        val t = MicTrail()
        t.start(false, "Google")
        t.add("ready")
        t.add("hearing")
        t.add("hearing")
        t.add("got text")
        assertEquals("Mic #1 (conversation, Google): opening → ready → hearing → got text", t.text())
        t.start(true, "on-device")
        assertEquals("Mic #2 (wake word, on-device): opening", t.text())
        assertEquals(0, RecognizerRecovery.micLevel(-10f))
        assertEquals(100, RecognizerRecovery.micLevel(20f))
        assertEquals(0, RecognizerRecovery.micLevel(Float.NaN))
    }

    @Test
    fun pausedStateStopsListeningUntilNewConversation() {
        val sm = ConversationStateMachine()
        sm.onStartConversation()
        val paused = sm.onListeningPaused()
        assertEquals(AssistantState.IDLE, paused.newState)
        assertTrue(paused.actions.contains(AssistantAction.GoIdle))
        assertEquals(AssistantState.LISTENING, sm.onStartConversation().newState)
    }
}
