package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test

class EngineRotationTest {
    private val google = RecognizerComponent(EngineRotation.GOOGLE_APP, "GoogleRecognitionService")
    private val tts = RecognizerComponent(EngineRotation.SPEECH_SERVICES, "SpeechServices")

    @Test
    fun googleAppComesFirstThenDefaultThenLastFallbacks() {
        assertEquals(
            listOf(RecognizerBackend.GOOGLE_APP, RecognizerBackend.SYSTEM_DEFAULT, RecognizerBackend.SPEECH_SERVICES, RecognizerBackend.ON_DEVICE),
            EngineRotation.order(listOf(tts, google), true)
        )
    }

    @Test
    fun missingGoogleAppUsesSystemDefaultBeforeSpeechServices() {
        val order = EngineRotation.order(listOf(tts), true)
        assertEquals(RecognizerBackend.SYSTEM_DEFAULT, EngineRotation().choose(order))
        assertEquals(listOf(RecognizerBackend.SYSTEM_DEFAULT, RecognizerBackend.SPEECH_SERVICES, RecognizerBackend.ON_DEVICE), order)
        assertEquals(listOf(RecognizerBackend.SYSTEM_DEFAULT), EngineRotation.order(emptyList(), false))
    }

    @Test
    fun rotatesThroughEnginesAndWraps() {
        val order = EngineRotation.order(listOf(google, tts), false)
        val r = EngineRotation()
        assertEquals(RecognizerBackend.SYSTEM_DEFAULT, r.rotate(r.choose(order), order))
        assertEquals(RecognizerBackend.SPEECH_SERVICES, r.rotate(r.choose(order), order))
        assertEquals(RecognizerBackend.GOOGLE_APP, r.rotate(r.choose(order), order))
        r.rotate(r.choose(order), order)
        r.reset()
        assertEquals(RecognizerBackend.GOOGLE_APP, r.choose(order))
    }

    @Test
    fun flatOrMissingLevelsAreSilentAfterFourSeconds() {
        val d = SilentMicDetector()
        assertFalse(d.isSilent(10_000))
        d.onReady(1000)
        assertFalse(d.isSilent(4999))
        assertTrue(d.isSilent(5000))
        d.onRms(-2f)
        d.onRms(-1.8f)
        d.onRms(Float.NaN)
        assertTrue(d.isSilent(5000))
        d.onRms(3f)
        assertFalse(d.isSilent(5000))
        d.reset()
        assertFalse(d.isSilent(9000))
    }

    @Test
    fun recognizedWordsCountAsAudio() {
        val d = SilentMicDetector()
        d.onReady(0)
        d.markAudio()
        assertFalse(d.isSilent(4000))
    }

    @Test
    fun silentWarningResumesPreviousMode() {
        val sm = ConversationStateMachine(wakePhraseEnabled = true)
        sm.onStartConversation()
        sm.onSilentMicWarning()
        assertEquals(AssistantState.SPEAKING, sm.state)
        assertEquals(AssistantState.LISTENING, sm.onSilentMicWarningFinished().newState)
        sm.returnToStandby()
        sm.onSilentMicWarning()
        assertEquals(AssistantState.WAKE_LISTENING, sm.onSilentMicWarningFinished().newState)
    }

    @Test
    fun recordingNoteStaysVisibleInTrail() {
        val t = MicTrail()
        t.start(false, "Google app")
        t.setNote("another app may be recording (1)")
        repeat(8) { t.add("event " + it) }
        assertTrue(t.text().contains("Google app"))
        assertTrue(t.text().contains("another app may be recording (1)"))
        t.start(true, "phone default")
        assertFalse(t.text().contains("another app"))
    }
}
