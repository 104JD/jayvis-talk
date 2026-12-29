package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test

class Version120Test {
    private fun spoken(t: StateTransition) = t.actions.filterIsInstance<AssistantAction.Speak>().single().text

    @Test fun offCommandsAreRecognizedWithoutCatchingUnrelatedSentences() {
        for (s in listOf("Jayvis off", "Jayvis, off!", "band karo", "Jayvis band karo",
            "stop listening", "बंद करो", "hey Jarvis turn off", "please stop listening")) {
            assertTrue(s, VoiceRules.isOffCommand(s))
        }
        for (s in listOf("off", "what is the next class", "Jayvis", "turn off the lights",
            "don't stop listening to this song", "Jayvis tell me about cells")) {
            assertFalse(s, VoiceRules.isOffCommand(s))
        }
    }

    @Test fun consentAnswersInEnglishAndHindi() {
        for (s in listOf("yes", "haan", "हाँ", "ok", "bolo", "sure, go ahead", "जी बोलिए")) {
            assertEquals(s, Consent.YES, VoiceRules.consent(s))
        }
        for (s in listOf("no", "later", "baad mein", "नहीं", "बाद में", "ok but later", "no, don't")) {
            assertEquals(s, Consent.NO, VoiceRules.consent(s))
        }
        assertEquals(Consent.UNKNOWN, VoiceRules.consent(""))
        assertEquals(Consent.UNKNOWN, VoiceRules.consent("the weather today"))
        assertEquals(15_000L, VoiceRules.CONSENT_LISTEN_MS)
    }

    @Test fun proactiveReminderAsksBeforeSpeakingContent() {
        val sm = ConversationStateMachine()
        val reminder = DayReminder(8, 0, "Drink some water", "https://example.com")
        assertEquals("Ma'am, can I talk to you?", spoken(sm.onProactiveReminder(reminder)))
        assertEquals(reminder, sm.awaitingConsent)
        assertNull(sm.pendingUrl)
        assertEquals(AssistantState.LISTENING, sm.onTtsFinished().newState)
        assertTrue(spoken(sm.onReminderTriggered(reminder)).startsWith("Here is your reminder. Drink some water"))
        assertNull(sm.awaitingConsent)
    }

    @Test fun classAnnouncementsAndFlaggedLinesAlsoAskPermission() {
        val lines = listOf(
            "Your class starts now", "Go to YN501MA", "FN302 batch", "AN405",
            "Room 204", "Doubt session", "CAMP assembly", "[class] Meet the students",
            "[direct] Time to leave"
        )
        for (line in lines) {
            val reminder = CalendarParser.parse("[jayvis-day]" + "\n" + "09:00 | " + line).single()
            assertTrue(line, reminder.isClassAnnouncement)
            val sm = ConversationStateMachine()
            val text = spoken(sm.onProactiveReminder(reminder))
            assertEquals("Ma'am, can I talk to you?", text)
            assertEquals(reminder, sm.awaitingConsent)
            assertNull(sm.pendingUrl)
        }
        for (line in listOf("Drink water", "Take your calcium", "An apple a day", "[ask] Prepare for class")) {
            assertFalse(line, VoiceRules.isClassAnnouncement(line))
        }
    }

    @Test fun userInitiatedWakeDoesNotAskForPermission() {
        val sm = ConversationStateMachine()
        sm.returnToStandby()
        assertEquals("Yes Jaya, I am listening.", spoken(sm.onWakeSpeechHeard("Jayvis")))
    }

    @Test fun dismissingUnansweredReminderReturnsToStandby() {
        val sm = ConversationStateMachine()
        sm.onProactiveReminder(DayReminder(8, 0, "Drink water"))
        sm.onTtsFinished()
        sm.takeConsentReminder()
        assertEquals(AssistantState.WAKE_LISTENING, sm.dismissReminder().newState)
        assertNull(sm.activeReminder)
    }

    @Test fun speakerProfileMatchesEnrolledVector() {
        val profile = SpeakerFeatures.average(listOf(floatArrayOf(1f, 0f), floatArrayOf(0.9f, 0.1f)))
        val same = SpeakerFeatures.cosine(profile, floatArrayOf(1f, 0.05f))
        val other = SpeakerFeatures.cosine(profile, floatArrayOf(0f, 1f))
        assertTrue(same > SpeakerFeatures.threshold(50))
        assertTrue(other < SpeakerFeatures.threshold(50))
        assertTrue(SpeakerFeatures.threshold(0) < SpeakerFeatures.threshold(100))
    }

    @Test fun speakerFeaturesHaveExpectedShapeAndZeroMean() {
        val samples = ShortArray(16000) { (3000 * kotlin.math.sin(2 * Math.PI * 440 * it / 16000)).toInt().toShort() }
        val f = SpeakerFeatures.extract(samples)
        assertEquals(SpeakerFeatures.FRAMES * SpeakerFeatures.BINS, f.size)
        assertTrue(f.all { it.isFinite() })
        for (b in 0 until SpeakerFeatures.BINS) {
            var sum = 0.0
            for (t in 0 until SpeakerFeatures.FRAMES) sum += f[t * SpeakerFeatures.BINS + b]
            assertEquals(0.0, sum / SpeakerFeatures.FRAMES, 0.001)
        }
    }

    @Test fun boundedCallReturnsValueAndTimesOutHungWork() {
        assertEquals(7, BoundedCall.run(1000L) { 7 })
        val latch = java.util.concurrent.CountDownLatch(1)
        var handle: BoundedCall.Handle? = null
        try {
            BoundedCall.run(100L, onStart = { handle = it }) {
                latch.await()
                1
            }
            fail("Expected timeout")
        } catch (_: BoundedCall.DeadlineException) {
            assertTrue(handle!!.cancelled)
        } finally {
            latch.countDown()
        }
        assertEquals("next", BoundedCall.run(1000L) { "next" })
    }

    @Test fun backgroundNoiseRaisesDetectionThreshold() {
        AudioVad.resetNoiseFloor()
        val v = AudioVad(true, 60_000L)
        fun frame(a: Int) = ShortArray(320) { i -> (if (i % 2 == 0) a else -a).toShort() }
        repeat(150) { v.process(frame(300)) }
        var started = false
        repeat(10) { if (v.process(frame(600)) is AudioVad.Event.SpeechStart) started = true }
        assertFalse(started)
        repeat(10) { if (v.process(frame(3000)) is AudioVad.Event.SpeechStart) started = true }
        assertTrue(started)
        AudioVad.resetNoiseFloor()
    }
}
