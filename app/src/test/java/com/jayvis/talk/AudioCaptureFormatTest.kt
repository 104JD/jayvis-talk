package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test

class AudioCaptureFormatTest {
    @Test fun sourceOrderStartsWithCommunicationAndRemembersWorkingSource() {
        assertEquals(
            listOf(F.VOICE_COMMUNICATION, F.MIC, F.VOICE_RECOGNITION, F.CAMCORDER, F.UNPROCESSED),
            F.order(null)
        )
        assertEquals(F.CAMCORDER, F.order(F.CAMCORDER).first())
        assertEquals(5, F.order(F.CAMCORDER).distinct().size)
        assertEquals(F.SOURCES, F.order(123))
        assertEquals(listOf(16000, 48000, 44100), F.RATES)
    }

    @Test fun resamplesAlternativeRatesToSixteenKhz() {
        for (rate in F.RATES) {
            val r = AudioResampler(rate)
            var total = 0
            val chunk = ShortArray(rate / 50) { 1200 }
            repeat(50) {
                val out = r.convert(chunk)
                total += out.size
                assertTrue(out.all { it.toInt() == 1200 })
            }
            assertTrue("rate " + rate + " produced " + total, kotlin.math.abs(total - 16000) <= 2)
        }
    }

    @Test fun measuresSignedPcmAndLabelsSource() {
        val samples = shortArrayOf(-3200, 3200, 0, 0)
        assertEquals(3200, F.peak(samples))
        assertEquals(2262.7, F.rms(samples), 1.0)
        assertEquals(32768, F.peak(shortArrayOf(Short.MIN_VALUE)))
        assertEquals(0.0, F.rms(ShortArray(0)), 0.0)
        assertEquals("direct mic VOICE_COMMUNICATION 16k peak 3200", F.label(F.VOICE_COMMUNICATION, 16000, 3200))
        assertEquals(0, AudioVad.levelOf(0.0))
        assertTrue(AudioVad.levelOf(1000.0) > 50)
    }

    @Test fun flatMonitorReportsAfterFourSecondsAndResetsOnSound() {
        val m = FlatAudioMonitor()
        m.startIfNeeded(1000)
        assertFalse(m.shouldReport(4999))
        assertTrue(m.shouldReport(5000))
        assertFalse(m.shouldReport(6000))
        m.sound(6500)
        assertFalse(m.shouldReport(10499))
        assertTrue(m.shouldReport(10500))
    }
}

private typealias F = AudioCaptureFormat
