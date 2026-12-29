package com.jayvis.talk.core

import kotlin.math.abs
import kotlin.math.sqrt

object AudioCaptureFormat {
    // Android MediaRecorder.AudioSource values.
    const val MIC = 1
    const val VOICE_COMMUNICATION = 7
    const val VOICE_RECOGNITION = 6
    const val CAMCORDER = 5
    const val UNPROCESSED = 9
    val SOURCES = listOf(VOICE_COMMUNICATION, MIC, VOICE_RECOGNITION, CAMCORDER, UNPROCESSED)
    val RATES = listOf(16000, 48000, 44100)
    const val PROBE_MS = 1500L
    const val MIN_PEAK = 50

    fun order(saved: Int?): List<Int> =
        if (saved != null && saved in SOURCES) listOf(saved) + SOURCES.filter { it != saved } else SOURCES

    fun name(source: Int): String = when (source) {
        MIC -> "MIC"
        VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        CAMCORDER -> "CAMCORDER"
        UNPROCESSED -> "UNPROCESSED"
        0 -> "DEFAULT"
        else -> "source " + source
    }

    fun label(source: Int, rate: Int, peak: Int): String {
        val r = if (rate % 1000 == 0) (rate / 1000).toString() + "k" else (rate / 1000.0).toString() + "k"
        return "direct mic " + name(source) + " " + r + " peak " + peak
    }

    fun peak(samples: ShortArray, count: Int = samples.size): Int {
        var p = 0
        for (i in 0 until count) {
            val v = abs(samples[i].toInt())
            if (v > p) p = v
        }
        return p
    }

    fun rms(samples: ShortArray, count: Int = samples.size): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / count)
    }
}

/** Converts captured mono PCM to the 16 kHz stream used by the voice detector and WAV encoder. */
class AudioResampler(private val inputRate: Int) {
    private var phase = 0
    private var sum = 0L
    private var n = 0

    fun convert(input: ShortArray, count: Int = input.size): ShortArray {
        if (inputRate == AudioVad.SAMPLE_RATE) return input.copyOf(count)
        val out = ShortArray(count * AudioVad.SAMPLE_RATE / inputRate + 2)
        var written = 0
        for (i in 0 until count) {
            sum += input[i].toLong()
            n++
            phase += AudioVad.SAMPLE_RATE
            if (phase >= inputRate) {
                phase -= inputRate
                out[written++] = (sum / n).toInt().toShort()
                sum = 0
                n = 0
            }
        }
        return out.copyOf(written)
    }
}

/** Wall-clock detector, independent of listening-mode changes. */
class FlatAudioMonitor {
    private var since = -1L
    private var lastSound = -1L
    var reported = false
        private set

    fun startIfNeeded(now: Long) {
        if (since < 0) {
            since = now
            lastSound = now
            reported = false
        }
    }

    fun sound(now: Long) {
        since = now
        lastSound = now
        reported = false
    }

    fun pause(now: Long) {
        // Discard paused time, but keep track of whether this silent episode was already reported.
        if (since >= 0) {
            lastSound = now
        }
    }

    fun shouldReport(now: Long): Boolean {
        if (since < 0 || reported) return false
        if (now - lastSound >= 4000L) {
            reported = true
            return true
        }
        return false
    }

    fun reset() {
        since = -1L
        lastSound = -1L
        reported = false
    }
}
