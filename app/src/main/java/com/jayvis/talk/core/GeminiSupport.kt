package com.jayvis.talk.core

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException

data class GeminiModelInfo(val name: String, val methods: List<String>)
data class GeminiErrorText(val spoken: String, val detail: String)

object GeminiSupport {
    fun cleanKey(raw: String): String =
        raw.filterNot { it.isWhitespace() || it == '\u200B' || it == '\u200C' || it == '\u200D' || it == '\uFEFF' || it == '\u2060' }

    fun redact(text: String, key: String = ""): String {
        var s = text
        if (key.isNotBlank()) s = s.replace(key, "[hidden]")
        s = s.replace(Regex("(?i)([?&]key=)[^&\\s]+"), "$1[hidden]")
        s = s.replace(Regex("AIza[0-9A-Za-z_-]{20,}"), "[hidden]")
        return s
    }

    fun httpError(code: Int, message: String, key: String = ""): GeminiErrorText {
        val clean = redact(message, key).replace(Regex("\\s+"), " ").trim().ifBlank { "No error message returned" }
        val invalidKey = code == 400 && (
            clean.contains("API key not valid", true) ||
            clean.contains("API_KEY_INVALID", true) ||
            clean.contains("API key expired", true)
        )
        val spoken = when {
            invalidKey -> "Jaya, your Gemini key is not valid. Please check it in Settings."
            code == 400 -> "Gemini rejected my request. Please try Test Gemini in Settings."
            code == 401 || code == 403 -> "Gemini refused access. Your key may be invalid, or the Gemini API may not be enabled."
            code == 404 -> "The Gemini model is not available."
            code == 408 -> "Gemini took too long to answer. Please try again."
            code == 413 -> "The recording was too large for Gemini. Please try a shorter sentence."
            code == 429 -> "Your Gemini quota or rate limit has been reached. Please try again later."
            code in 500..599 -> "Gemini's server has a problem right now. Please try again in a moment."
            else -> "Gemini returned an unexpected error, code $code."
        }
        return GeminiErrorText(spoken, "HTTP $code: " + clean.take(120))
    }

    fun exception(e: Throwable, connected: Boolean?, key: String = ""): GeminiErrorText {
        val detail = redact(e.javaClass.simpleName + ": " + (e.message ?: ""), key)
            .replace(Regex("\\s+"), " ").trim().take(120 + 20)
        val spoken = when {
            e is UnknownHostException && connected == false -> "Jaya, your phone has no internet connection."
            e is UnknownHostException && connected == true -> "Your phone is connected, but it could not find Gemini's server address."
            e is UnknownHostException -> "Jaya, your phone could not find Gemini's server. Check your internet connection."
            e is SocketTimeoutException || e is InterruptedIOException -> "Gemini took too long to answer. Please try again."
            e is SSLException -> "I could not make a secure connection to Gemini."
            e is ConnectException -> if (connected == false) "Jaya, your phone has no internet connection."
                else "Your phone could not connect to Gemini's server."
            connected == false -> "Jaya, your phone has no internet connection."
            e is java.io.IOException -> "The connection to Gemini was interrupted. Please try again."
            else -> "Something went wrong in Jayvis while preparing or reading the Gemini reply."
        }
        val label = when {
            e is UnknownHostException && connected == false -> "No network"
            e is UnknownHostException -> "DNS error"
            e is SocketTimeoutException || e is InterruptedIOException -> "Timeout"
            e is SSLException -> "Secure connection error"
            connected == false -> "No network"
            e is java.io.IOException -> "Connection error"
            else -> "App error"
        }
        return GeminiErrorText(spoken, "$label: $detail")
    }

    private fun version(name: String): Double {
        val m = Regex("^gemini-(\\d+(?:\\.\\d+)?)").find(name) ?: return 0.0
        return m.groupValues[1].toDoubleOrNull() ?: 0.0
    }

    fun unstable(name: String): Boolean = name.contains("preview", true) || name.contains("exp", true)

    fun rank(models: List<GeminiModelInfo>): List<String> {
        val excluded = listOf(
            "tts", "image", "live", "embedding", "embed", "robotics", "computer-use",
            "transcribe", "native-audio", "audio", "translate", "learnlm", "deep-research"
        )
        return models.asSequence()
            .filter { "generateContent" in it.methods }
            .map { it.name.removePrefix("models/").trim() }
            .filter { n ->
                n.startsWith("gemini-") && excluded.none { n.contains(it, true) } &&
                    (n.contains("flash") || n.contains("-pro")) &&
                    !n.startsWith("gemini-1.0") && !n.startsWith("gemini-1.5") &&
                    !n.startsWith("gemini-pro") 
            }
            .distinct()
            .sortedWith(
                compareBy<String> { n ->
                    when {
                        !unstable(n) && n.contains("flash") && !n.contains("lite") && n != "gemini-flash-latest" -> 0
                        !unstable(n) && n.contains("flash") && n != "gemini-flash-latest" -> 1
                        n == "gemini-flash-latest" -> 2
                        n.contains("flash") -> 3
                        !unstable(n) -> 4
                        else -> 5
                    }
                }
                    .thenByDescending { version(it) }
                    .thenBy { if (it.contains("lite")) 1 else 0 }
                    .thenBy { it.length }
                    .thenBy { it }
            )
            .toList()
    }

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
}
