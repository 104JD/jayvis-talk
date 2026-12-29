package com.jayvis.talk.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Energy-based voice activity detection for 16 kHz mono PCM16. Pure Kotlin for unit tests. */
class AudioVad(
    private val wakeMode: Boolean,
    private val initialSilenceMs: Long = ListenLoopPolicy.CONVERSATION_SILENCE_MS
) {
    sealed class Event {
        data object None : Event()
        data object SpeechStart : Event()
        data object SilentMic : Event()
        data object Timeout : Event()
        data class Utterance(val wav: ByteArray) : Event()
    }

    private var noiseFloor = rememberedNoise
    private val recentLevels = ArrayDeque<Double>()
    private var startFrames = 0
    private var speechMs = 0L
    private var voicedMs = 0L
    private var silenceMs = 0L
    private var idleMs = 0L
    private var flatMs = 0L
    private var flatReported = false
    private var rollingMin = Int.MAX_VALUE
    private var rollingMax = Int.MIN_VALUE
    fun extendSilence() {
        idleMs = max(0L, initialSilenceMs - 1000L)
    }

    private val preRoll = ArrayDeque<ByteArray>()
    private var clip = ByteArrayOutputStream()

    var inSpeech: Boolean = false
        private set
    var level: Int = 0
        private set

    fun process(samples: ShortArray, count: Int = samples.size): Event {
        if (count <= 0) return Event.None
        var sum = 0.0
        var frameMin = Int.MAX_VALUE
        var frameMax = Int.MIN_VALUE
        for (i in 0 until count) {
            val sample = samples[i].toInt()
            val v = sample.toDouble()
            sum += v * v
            if (sample < frameMin) frameMin = sample
            if (sample > frameMax) frameMax = sample
        }
        val rms = sqrt(sum / count)
        val ms = max(1L, count * 1000L / SAMPLE_RATE)
        level = levelOf(rms)
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xff).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }

        var diagnostic: Event = Event.None
        val nextMin = min(rollingMin, frameMin)
        val nextMax = max(rollingMax, frameMax)
        val veryQuiet = rms < 8.0
        if (veryQuiet || nextMax - nextMin <= 4) {
            flatMs += ms
            rollingMin = nextMin
            rollingMax = nextMax
        } else {
            flatMs = if (frameMax - frameMin <= 4) ms else 0L
            rollingMin = frameMin
            rollingMax = frameMax
            flatReported = false
        }
        if (flatMs >= 4000L && !flatReported) {
            flatReported = true
            diagnostic = Event.SilentMic
        }

        recentLevels.addLast(rms)
        while (recentLevels.size > 100) recentLevels.removeFirst() // about 2 seconds

        if (recentLevels.size >= 50 && !inSpeech) {
            val sorted = recentLevels.toDoubleArray()
            java.util.Arrays.sort(sorted)
            val quiet = sorted[sorted.size / 4]
            if (quiet > noiseFloor * 1.5) noiseFloor += (quiet - noiseFloor) * 0.15
        }
        noiseFloor = noiseFloor.coerceIn(0.0, 6000.0)
        rememberedNoise = noiseFloor

        val threshold = max(if (wakeMode) 350.0 else 220.0, noiseFloor * (if (wakeMode) 3.5 else 2.8))

        if (!inSpeech) {
            preRoll.addLast(bytes)
            while (preRoll.size > 15) preRoll.removeFirst() // ~300 ms pre-roll

            if (rms >= threshold) {
                startFrames++
            } else {
                startFrames = 0
                // Track background noise only outside speech.
                noiseFloor = if (rms < noiseFloor) noiseFloor * 0.8 + rms * 0.2 else noiseFloor * 0.97 + rms * 0.03
                noiseFloor = min(noiseFloor, 6000.0)
            }
            idleMs += ms

            if (startFrames >= (if (wakeMode) 4 else 3)) {
                inSpeech = true
                clip = ByteArrayOutputStream()
                for (b in preRoll) clip.write(b)
                preRoll.clear()
                speechMs = startFrames * ms
                voicedMs = speechMs
                silenceMs = 0
                startFrames = 0
                return Event.SpeechStart
            }
            if (!wakeMode && idleMs >= initialSilenceMs) return Event.Timeout
            return diagnostic
        }

        clip.write(bytes)
        speechMs += ms
        // Keep recording during slightly quieter parts of a word.
        if (rms >= threshold * 0.6) {
            silenceMs = 0
            voicedMs += ms
        } else {
            silenceMs += ms
        }

        val maxMs = if (wakeMode) WAKE_MAX_MS else MAX_UTTERANCE_MS
        if (silenceMs >= END_SILENCE_MS || speechMs >= maxMs) {
            if (speechMs >= maxMs && recentLevels.size >= 50) {
                // A recording that never ends is often continuous traffic or fan noise.
                // Learn from its quieter parts for the following listening turn.
                val sorted = recentLevels.toDoubleArray()
                java.util.Arrays.sort(sorted)
                noiseFloor = max(noiseFloor, min(6000.0, sorted[sorted.size / 4]))
                rememberedNoise = noiseFloor
                recentLevels.clear()
            }
            inSpeech = false
            val data = clip.toByteArray()
            clip = ByteArrayOutputStream()
            val enough = voicedMs >= (if (wakeMode) 240L else 160L)
            if (enough) {
                idleMs = 0
                return Event.Utterance(WavEncoder.encode(data))
            }
            idleMs += speechMs
            if (!wakeMode && idleMs >= initialSilenceMs) return Event.Timeout
            return diagnostic
        }
        return diagnostic
    }

    companion object {
        @Volatile private var rememberedNoise = 80.0
        fun resetNoiseFloor() { rememberedNoise = 80.0 }
        const val SAMPLE_RATE = 16000
        const val END_SILENCE_MS = 1200L
        const val MAX_UTTERANCE_MS = 20000L
        const val WAKE_MAX_MS = 8000L
        const val NO_SOUND_MESSAGE = "Phone mic gives no sound. Check Bluetooth, the Microphone access toggle, or other recording apps"

        fun levelOf(rms: Double): Int {
            if (rms <= 0.0) return 0
            val db = 20.0 * log10(rms / 32768.0)
            // -60 dBFS -> 0, -10 dBFS -> 100
            return (((db + 70.0) / 55.0) * 100.0).toInt().coerceIn(0, 100)
        }
    }
}

object WavEncoder {
    fun encode(pcm: ByteArray, sampleRate: Int = AudioVad.SAMPLE_RATE): ByteArray {
        val out = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt(36 + pcm.size)
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(1.toShort()) // PCM
        out.putShort(1.toShort()) // mono
        out.putInt(sampleRate)
        out.putInt(sampleRate * 2)
        out.putShort(2.toShort())
        out.putShort(16.toShort())
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(pcm.size)
        out.put(pcm)
        return out.array()
    }
}

/** Limits how often wake-word audio is uploaded. */
class WakeGate {
    private var nextAllowedMs = 0L
    private val sent = ArrayDeque<Long>()

    fun canSend(nowMs: Long): Boolean {
        while (sent.isNotEmpty() && nowMs - sent.first() >= 60_000L) sent.removeFirst()
        return nowMs >= nextAllowedMs && sent.size < MAX_PER_MINUTE
    }

    fun onSent(nowMs: Long) {
        sent.addLast(nowMs)
        nextAllowedMs = nowMs + COOLDOWN_MS
    }

    fun onFailure(nowMs: Long, failures: Int) {
        val delay = (10_000L shl (failures - 1).coerceIn(0, 4)).coerceAtMost(120_000L)
        nextAllowedMs = nowMs + delay
    }

    fun remainingMs(nowMs: Long): Long {
        while (sent.isNotEmpty() && nowMs - sent.first() >= 60_000L) sent.removeFirst()
        var until = nextAllowedMs
        if (sent.size >= MAX_PER_MINUTE) until = max(until, sent.first() + 60_000L)
        return abs(max(0L, until - nowMs))
    }

    companion object {
        const val COOLDOWN_MS = 3000L
        const val MAX_PER_MINUTE = 8
    }
}

data class AudioReply(val transcript: String, val reply: String)

object AudioPrompt {
    const val FORMAT = """
Return a JSON object with exactly two fields:
"transcript": the exact words Jaya spoke, in the language she used (Hindi in Devanagari or Roman letters, or English). Use an empty string if there is no intelligible speech.
"reply": your spoken reply to her. Use an empty string if there is no intelligible speech.
Understand both Hindi and English, including a mix of the two. Reply briefly.
If she says "play" (or "chalao", "चलाओ", "प्ले करो") to play the current reminder's lecture, transcribe it as "play" and leave reply empty.
If she wants to turn the assistant completely off, such as "Jayvis off", "band karo", "बंद करो" or "stop listening", transcribe those exact words and leave reply empty.
If she says stop, bye, or that's all, transcribe it as "stop" and leave reply empty.
"""

    const val WAKE = """
This audio was captured while waiting for a wake word. Transcribe what was said.
If the speaker did NOT address the assistant named "Jayvis" (also heard as Jarvis, जेविस or जार्विस), return an empty transcript and an empty reply.
If the speaker said only the wake word, return the transcript "Jayvis" and an empty reply.
Exception: if the speaker says "band karo", "बंद करो" or "stop listening", transcribe those exact words, even without the wake word.
"""

    fun parse(raw: String, jsonReader: (String) -> AudioReply?): AudioReply {
        var s = raw.trim()
        if (s.startsWith("\u0060\u0060\u0060")) {
            s = s.substringAfter('\n', s).substringBeforeLast("\u0060\u0060\u0060").trim()
        }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start >= 0 && end > start) {
            jsonReader(s.substring(start, end + 1))?.let {
                return AudioReply(it.transcript.trim(), it.reply.trim())
            }
        }
        if (s.contains("|||")) {
            val you = s.substringBefore("|||").trim().replace(Regex("(?i)^YOU\\s*:\\s*"), "")
            val jay = s.substringAfter("|||").trim().replace(Regex("(?i)^JAYVIS\\s*:\\s*"), "")
            return AudioReply(you, jay)
        }
        return AudioReply("", s)
    }

    fun parseOrNull(raw: String, jsonReader: (String) -> AudioReply?): AudioReply? {
        var recognized = false
        val result = parse(raw) { json ->
            jsonReader(json)?.also { recognized = true }
        }
        return if (recognized || raw.contains("|||")) result else null
    }
}
