package com.jayvis.talk.core

import kotlin.math.max
import kotlin.math.sqrt

/** Pure rules for the small, always-listening keyword decoder. */
object WakeDetection {
    const val REPLY = "Yes ma'am?"
    val directOff = setOf("बंद करो", "बंद कर दो", "सुनना बंद करो", "stop listening")

    fun isDirectOff(text: String): Boolean = text in directOff

    fun accepted(text: String, confidence: Double): Boolean {
        if (text.isBlank() || text.trim().startsWith("[unk]")) return false
        val wake = CommandParser.wake(text)
        if (isDirectOff(text)) return confidence >= 0.65 && !text.contains("[unk]")
        if (!wake.matched) return false
        val clean = CommandParser.clean(text)
        val prefixed = listOf("hey ", "my ", "myjayvis", "get up ", "हे ", "माय ", "माई ", "माइ ", "अरे ", "गेट अप ")
            .any { clean.startsWith(it) }
        val minimum = if (prefixed) 0.60 else 0.65
        return confidence >= minimum
    }

    fun knownCommand(text: String): Boolean {
        if (text.contains("[unk]")) return false
        if (isDirectOff(text)) return true
        val wake = CommandParser.wake(text)
        if (!wake.matched || wake.trailingQuery.isBlank()) return false
        return VoiceRules.isOffCommand(text) || CommandParser.parse(wake.trailingQuery) !is Command.Unknown
    }

    /** Duration of speech without the silence padding added by the recorder. */
    fun speechMs(pcm: ByteArray): Int {
        val frameBytes = 640
        val count = (pcm.size + frameBytes - 1) / frameBytes
        if (count == 0) return 0
        val rms = DoubleArray(count)
        for (f in 0 until count) {
            var sum = 0.0
            var n = 0
            var i = f * frameBytes
            while (i + 1 < minOf(pcm.size, (f + 1) * frameBytes)) {
                val v = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
                sum += v.toDouble() * v
                n++
                i += 2
            }
            rms[f] = sqrt(sum / max(1, n))
        }
        val threshold = max(40.0, (rms.maxOrNull() ?: 0.0) * 0.08)
        val first = rms.indexOfFirst { it >= threshold }
        if (first < 0) return 0
        val last = rms.indexOfLast { it >= threshold }
        return (last - first + 1) * 20
    }

    fun needsCommandPass(text: String, durationMs: Int): Boolean {
        val w = CommandParser.wake(text)
        if (!w.matched) return false
        if (VoiceRules.isOffCommand(text) && !text.contains("[unk]")) return false
        if (w.trailingQuery.isNotBlank()) return true
        val words = text.trim().split(Regex("\\s+")).size
        val expected = when {
            words <= 1 -> 1500
            words == 2 -> 1800
            words == 3 -> 2200
            else -> 2500
        }
        return durationMs > expected
    }

    /** Reject clear false wake-ups only when unrestricted recognition is very confident. */
    fun contradicts(free: String, confidence: Double): Boolean {
        if (confidence < 0.90) return false
        val words = CommandParser.clean(free).split(" ").filter { it.isNotBlank() }
        if (words.size < 2 || CommandParser.wake(free).matched) return false
        return words.first() in setOf(
            "harvest", "travis", "service", "justice", "thank", "thanks",
            "the", "today", "tomorrow", "this", "these", "those", "what",
            "where", "when", "let", "good", "hello", "please",
            "आज", "कल", "नमस्ते", "अच्छा"
        )
    }
}
