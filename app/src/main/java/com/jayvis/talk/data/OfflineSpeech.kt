package com.jayvis.talk.data

import android.content.Context
import com.jayvis.talk.core.Command
import com.jayvis.talk.core.CommandParser
import com.jayvis.talk.core.Consent
import com.jayvis.talk.core.VoiceRules
import com.jayvis.talk.core.WavAudio
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.zip.ZipInputStream

/** All recognition is local. Call from a background thread. */
object OfflineSpeech {
    enum class Mode { WAKE, COMMAND, CONSENT }
    data class Candidate(val text: String, val confidence: Double, val language: String)

    private val models = mutableMapOf<String, Model>()
    private val grammars = mutableMapOf<String, String>()

    private const val EN = "vosk-model-small-en-in-0.4"
    private const val HI = "vosk-model-small-hi-0.22"

    @Synchronized
    fun prepare(context: Context) {
        model(context.applicationContext, "en")
    }

    private fun model(context: Context, language: String): Model {
        models[language]?.let { return it }
        LibVosk.setLogLevel(org.vosk.LogLevel.WARNINGS)
        val name = if (language == "hi") HI else EN
        val base = File(context.noBackupFilesDir, "vosk")
        val target = File(base, name)
        val marker = File(target, ".complete")
        if (!marker.isFile) {
            base.mkdirs()
            val staging = File(base, "$name-installing")
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                ZipInputStream(context.assets.open("$name.zip").buffered()).use { zip ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val relative = entry.name.removePrefix("$name/")
                        if (relative.isNotEmpty()) {
                            val file = File(staging, relative)
                            if (!file.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                                throw IllegalStateException("Invalid speech model file")
                            }
                            if (entry.isDirectory) file.mkdirs()
                            else {
                                file.parentFile?.mkdirs()
                                file.outputStream().use { output ->
                                    while (true) {
                                        val n = zip.read(buffer)
                                        if (n < 0) break
                                        output.write(buffer, 0, n)
                                    }
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }
                File(staging, ".complete").writeText(name)
                target.deleteRecursively()
                if (!staging.renameTo(target)) throw IllegalStateException("Could not install speech model")
            } catch (e: Exception) {
                staging.deleteRecursively()
                throw e
            }
        }
        return Model(target.absolutePath).also { models[language] = it }
    }

    private fun grammar(context: Context, language: String, mode: Mode): String {
        val suffix = when (mode) {
            Mode.WAKE -> "wake"
            Mode.COMMAND -> "commands"
            Mode.CONSENT -> "consent"
        }
        val name = "$language-$suffix"
        return grammars.getOrPut(name) {
            context.assets.open("grammar/$name.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    }

    private fun decode(model: Model, pcm: ByteArray, grammar: String, cancelled: () -> Boolean): CandidateData {
        val parts = mutableListOf<String>()
        var confidenceSum = 0.0
        var confidenceCount = 0
        fun collect(raw: String) {
            val o = JSONObject(raw)
            val text = o.optString("text").trim()
            if (text.isNotEmpty()) parts.add(text)
            val words = o.optJSONArray("result")
            if (words != null) for (i in 0 until words.length()) {
                val w = words.getJSONObject(i)
                if (w.optString("word") != "[unk]") {
                    confidenceSum += w.optDouble("conf", 0.0)
                    confidenceCount++
                }
            }
        }
        Recognizer(model, 16000f, grammar).use { recognizer ->
            recognizer.setWords(true)
            var offset = 0
            while (offset < pcm.size) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                val n = minOf(8000, pcm.size - offset)
                if (recognizer.acceptWaveForm(pcm.copyOfRange(offset, offset + n), n)) {
                    collect(recognizer.result)
                }
                offset += n
            }
            collect(recognizer.finalResult)
        }
        val confidence = if (confidenceCount == 0) 0.0 else confidenceSum / confidenceCount
        return CandidateData(parts.joinToString(" "), confidence)
    }

    private data class CandidateData(val text: String, val confidence: Double)

    @Synchronized
    fun recognize(
        context: Context,
        wav: ByteArray,
        mode: Mode,
        preferredLanguage: String,
        cancelled: () -> Boolean = { false }
    ): Candidate {
        val app = context.applicationContext
        val normal = WavAudio.normalizeWav(wav)
        val pcm = WavAudio.pcm(normal) + ByteArray(16000)
        val order = if (preferredLanguage == "hi-IN") listOf("hi", "en") else listOf("en", "hi")
        val candidates = mutableListOf<Candidate>()
        var firstError: Throwable? = null

        for (language in order) {
            try {
                val result = decode(model(app, language), pcm, grammar(app, language, mode), cancelled)
                val c = Candidate(result.text, result.confidence, language)
                candidates.add(c)
                // A confident result in the preferred language avoids loading or running both models.
                if (c.confidence >= 0.80 && score(c, mode) >= 2) return c
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (firstError == null) firstError = e
            } catch (e: LinkageError) {
                if (firstError == null) firstError = e
            }
        }
        if (candidates.isEmpty()) {
            throw IllegalStateException("Offline speech recognition could not start", firstError)
        }

        if (mode == Mode.CONSENT) {
            // If both languages produced conflicting answers, do not disclose the reminder.
            val decisions = candidates.filter { it.confidence >= 0.55 }
                .map { VoiceRules.consent(it.text) }.filter { it != Consent.UNKNOWN }.toSet()
            if (decisions.size > 1) {
                return candidates.firstOrNull { VoiceRules.consent(it.text) == Consent.NO }
                    ?: Candidate("", 0.0, order.first())
            }
        }
        val best = candidates.maxWithOrNull(
            compareBy<Candidate> { score(it, mode) }.thenBy { it.confidence }
        ) ?: Candidate("", 0.0, order.first())

        // Require a minimum confidence before acting on a restricted-grammar match.
        if (mode != Mode.COMMAND && score(best, mode) > 0 && best.confidence < 0.55) {
            return Candidate("", best.confidence, best.language)
        }
        if (mode == Mode.COMMAND && score(best, mode) >= 2 && best.confidence < 0.40) {
            return Candidate("[unk]", best.confidence, best.language)
        }
        return best
    }

    private fun score(c: Candidate, mode: Mode): Int {
        if (c.text.isBlank()) return 0
        return when (mode) {
            Mode.CONSENT -> if (VoiceRules.consent(c.text) != Consent.UNKNOWN || VoiceRules.isOffCommand(c.text)) 2 else 0
            Mode.WAKE -> {
                val w = CommandParser.wake(c.text)
                when {
                    VoiceRules.isOffCommand(c.text) && w.matched -> 2
                    w.matched && (w.trailingQuery.isBlank() || CommandParser.parse(w.trailingQuery) !is Command.Unknown) -> 2
                    w.matched -> 1
                    c.text in setOf("बंद करो", "सुनना बंद करो") -> 2
                    else -> 0
                }
            }
            Mode.COMMAND -> when (CommandParser.parse(c.text)) {
                is Command.Unknown -> 1
                is Command.Prompt -> 1
                else -> 2
            }
        }
    }

    @Synchronized
    fun release() {
        models.values.forEach { try { it.close() } catch (_: Exception) {} }
        models.clear()
    }
}
