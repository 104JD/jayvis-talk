package com.jayvis.talk.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavAudio {
    /** Validate a WAV and normalize it to 16 kHz, mono, 16-bit PCM. */
    fun normalizeWav(wav: ByteArray): ByteArray {
        require(wav.size >= 44) { "Recorded audio is too short" }
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(wav, at, 4, Charsets.US_ASCII)
        require(tag(0) == "RIFF" && tag(8) == "WAVE") { "Recorded audio is not WAV" }
        require(b.getInt(4) == wav.size - 8) { "Invalid WAV size" }

        var pos = 12
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var dataStart = -1
        var dataSize = 0
        while (pos + 8 <= wav.size) {
            val id = tag(pos)
            val size = b.getInt(pos + 4)
            require(size >= 0 && size <= wav.size - pos - 8) { "Invalid WAV chunk" }
            if (id == "fmt ") {
                require(size >= 16) { "Invalid WAV format" }
                format = b.getShort(pos + 8).toInt()
                channels = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
                bits = b.getShort(pos + 22).toInt()
                require(b.getInt(pos + 16) == rate * channels * bits / 8) { "Invalid WAV byte rate" }
                require(b.getShort(pos + 20).toInt() == channels * bits / 8) { "Invalid WAV block alignment" }
            } else if (id == "data") {
                dataStart = pos + 8
                dataSize = size
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(format == 1 && bits == 16 && channels in 1..2 && rate in 8000..192000) {
            "Unsupported recorded audio format"
        }
        require(dataStart >= 0 && dataSize > 0 && dataSize % (2 * channels) == 0) { "Invalid WAV audio data" }
        if (rate == 16000 && channels == 1) return wav

        val frames = dataSize / (2 * channels)
        val mono = ShortArray(frames) { i ->
            var sum = 0
            for (c in 0 until channels) sum += b.getShort(dataStart + (i * channels + c) * 2).toInt()
            (sum / channels).toShort()
        }
        val samples = if (rate == 16000) mono else if (rate > 16000) {
            AudioResampler(rate).convert(mono)
        } else {
            ShortArray((frames.toLong() * 16000 / rate).toInt()) { i ->
                val p = i.toDouble() * rate / 16000.0
                val j = p.toInt().coerceAtMost(frames - 1)
                val k = (j + 1).coerceAtMost(frames - 1)
                (mono[j] + (mono[k] - mono[j]) * (p - j)).toInt().toShort()
            }
        }
        val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) pcm.putShort(s)
        return WavEncoder.encode(pcm.array(), 16000)
    }

    fun pcm(normalized: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(normalized).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= normalized.size) {
            val size = b.getInt(pos + 4)
            if (String(normalized, pos, 4, Charsets.US_ASCII) == "data") {
                return normalized.copyOfRange(pos + 8, pos + 8 + size)
            }
            pos += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("Recorded audio has no data")
    }
}
