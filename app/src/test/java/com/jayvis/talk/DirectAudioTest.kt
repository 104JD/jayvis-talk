package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DirectAudioTest {
    @org.junit.Before fun resetNoise() { AudioVad.resetNoiseFloor() }

    private fun frame(amplitude: Int): ShortArray =
        ShortArray(320) { i -> (if (i % 2 == 0) amplitude else -amplitude).toShort() }

    private fun feed(vad: AudioVad, ms: Int, amplitude: Int): List<AudioVad.Event> {
        val out = mutableListOf<AudioVad.Event>()
        repeat(ms / 20) { out.add(vad.process(frame(amplitude))) }
        return out
    }

    @Test fun speechEndsAfter1200msOfSilenceAndProducesWav() {
        val v = AudioVad(false)
        feed(v, 300, 30)
        val speech = feed(v, 600, 3000)
        assertTrue(speech.any { it is AudioVad.Event.SpeechStart })
        assertTrue(v.level > 50)
        val before = feed(v, 1180, 30)
        assertFalse(before.any { it is AudioVad.Event.Utterance })
        val last = v.process(frame(30))
        assertTrue(last is AudioVad.Event.Utterance)
        val wav = (last as AudioVad.Event.Utterance).wav
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(16000, b.getInt(24))
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(wav.size - 44, b.getInt(40))
        assertEquals(wav.size - 8, b.getInt(4))
    }

    @Test fun briefPauseDoesNotSplitSpeech() {
        val v = AudioVad(false)
        feed(v, 400, 3000)
        feed(v, 600, 30)
        val more = feed(v, 400, 3000)
        assertTrue(v.inSpeech)
        assertFalse(more.any { it is AudioVad.Event.Utterance })
    }

    @Test fun continuousSpeechStopsAtTwentySeconds() {
        val v = AudioVad(false)
        var elapsed = 0
        var start = 0
        var ended = false
        while (elapsed < 25000 && !ended) {
            elapsed += 20
            when (v.process(frame(3000))) {
                is AudioVad.Event.SpeechStart -> start = elapsed
                is AudioVad.Event.Utterance -> ended = true
                else -> {}
            }
        }
        assertTrue(ended)
        assertEquals(20000, elapsed)
        assertTrue(start > 0)
    }

    @Test fun conversationTimesOutAfterEightSeconds() {
        val v = AudioVad(false, ListenLoopPolicy.CONVERSATION_SILENCE_MS)
        assertFalse(feed(v, 7980, 30).any { it is AudioVad.Event.Timeout })
        assertTrue(v.process(frame(30)) is AudioVad.Event.Timeout)
    }

    @Test fun reminderWaitsEighteenSeconds() {
        val v = AudioVad(false, ListenLoopPolicy.REMINDER_LISTEN_MS)
        assertFalse(feed(v, 17980, 30).any { it is AudioVad.Event.Timeout })
        assertTrue(v.process(frame(30)) is AudioVad.Event.Timeout)
    }

    @Test fun zeroAudioReportsSilentMicAtFourSecondsOnce() {
        val v = AudioVad(false)
        assertFalse(feed(v, 3980, 0).contains(AudioVad.Event.SilentMic))
        assertEquals(AudioVad.Event.SilentMic, v.process(frame(0)))
        assertEquals(0, feed(v, 2000, 0).count { it is AudioVad.Event.SilentMic })
    }

    @Test fun constantNonzeroSignalIsAlsoFlat() {
        val v = AudioVad(true)
        val events = (1..200).map { v.process(ShortArray(320) { 50 }) }
        assertEquals(1, events.count { it is AudioVad.Event.SilentMic })
    }

    @Test fun normalQuietRoomIsNotReportedAsSilentMic() {
        val v = AudioVad(true)
        val e = feed(v, 10000, 60)
        assertFalse(e.any { it is AudioVad.Event.SilentMic })
        assertFalse(e.any { it is AudioVad.Event.Utterance || it is AudioVad.Event.Timeout })
    }

    @Test fun wakeModeSendsOnlyShortDetectedSpeech() {
        val v = AudioVad(true)
        assertFalse(feed(v, 2000, 100).any { it is AudioVad.Event.Utterance })
        val e = feed(v, 9000, 4000)
        val clips = e.filterIsInstance<AudioVad.Event.Utterance>()
        assertEquals(1, clips.size)
        assertTrue(clips[0].wav.size <= 44 + 16000 * 2 * 17 / 2)
    }

    @Test fun wakeGateEnforcesCooldownAndRateLimit() {
        val g = WakeGate()
        assertTrue(g.canSend(0))
        g.onSent(0)
        assertFalse(g.canSend(2999))
        assertTrue(g.canSend(3000))
        var now = 3000L
        repeat(WakeGate.MAX_PER_MINUTE - 1) {
            g.onSent(now)
            now += 3000L
        }
        assertFalse(g.canSend(now))
        assertTrue(g.remainingMs(now) > 0)
        assertTrue(g.canSend(60000))
        g.onFailure(60000, 1)
        assertFalse(g.canSend(65000))
        assertTrue(g.canSend(70000))
    }

    @Test fun parsesDelimitedAndFencedReplies() {
        val fence = "\u0060\u0060\u0060json\n"
        val end = "\n\u0060\u0060\u0060"
        val json = AudioPrompt.parseOrNull(fence + "{\"transcript\":\"नमस्ते\",\"reply\":\"Hello\"}" + end) {
            AudioReply("नमस्ते", "Hello")
        }
        assertEquals(AudioReply("नमस्ते", "Hello"), json)
        val delimited = AudioPrompt.parseOrNull("YOU: play ||| JAYVIS: ") { null }
        assertEquals(AudioReply("play", ""), delimited)
        assertNull(AudioPrompt.parseOrNull("{broken", { null }))
    }

    @Test fun audioTranscriptOpensReminderLinkAndMatchesHindiWakeWord() {
        val sm = ConversationStateMachine(alwaysListenInForeground = true, wakePhraseEnabled = true)
        sm.onReminderTriggered(DayReminder(9, 0, "Listen to the lecture", "https://example.com/lecture"))
        sm.onTtsFinished()
        sm.onDirectAudioCaptured()
        val t = sm.onUserSpeech("play।")
        assertTrue(t.actions.any { it is AssistantAction.OpenUrl })

        assertTrue(WakePhraseMatcher.matchWakePhrase("जार्विस, सुनो").matched)
        assertTrue(WakePhraseMatcher.matchWakePhrase("Jayvis").matched)
        assertTrue(WakePhraseMatcher.isPlayIntent("Play!"))
    }
}
