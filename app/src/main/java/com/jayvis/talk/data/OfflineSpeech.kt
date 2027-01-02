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
                ModelUnpacker.unpack(context.assets.open("$name.xz"), name, staging)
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

    private fun decode(model: Model, pcm: ByteArray, grammar: String?, cancelled: () -> Boolean): CandidateData {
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
        (if (grammar == null) Recognizer(model, 16000f) else Recognizer(model, 16000f, grammar)).use { recognizer ->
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
        if (mode == Mode.WAKE) {
            return recognizeWake(app, pcm, preferredLanguage, cancelled)
        }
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

    private fun recognizeWake(
        app: Context,
        pcm: ByteArray,
        preferredLanguage: String,
        cancelled: () -> Boolean
    ): Candidate {
        val order = if (preferredLanguage == "hi-IN") listOf("hi", "en") else listOf("en", "hi")
        val duration = com.jayvis.talk.core.WakeDetection.speechMs(pcm.copyOf((pcm.size - 16000).coerceAtLeast(0)))
        val candidates = mutableListOf<Candidate>()
        var firstError: Throwable? = null
        for (language in order) {
            try {
                val m = model(app, language)
                val name = "$language-keyword"
                val keywordGrammar = grammars.getOrPut(name) {
                    app.assets.open("grammar/$name.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                val first = decode(m, pcm, keywordGrammar, cancelled)
                var c = Candidate("", first.confidence, language)
                if (com.jayvis.talk.core.WakeDetection.accepted(first.text, first.confidence)) {
                    c = Candidate(first.text, first.confidence, language)
                    val w = CommandParser.wake(first.text)
                    if (com.jayvis.talk.core.WakeDetection.needsCommandPass(first.text, duration)) {
                        val detail = decode(m, pcm, grammar(app, language, Mode.WAKE), cancelled)
                        val dw = CommandParser.wake(detail.text)
                        if (com.jayvis.talk.core.WakeDetection.knownCommand(detail.text) && detail.confidence >= 0.55) {
                            c = Candidate(detail.text, detail.confidence, language)
                        } else if (dw.matched && dw.trailingQuery.isNotBlank() && detail.confidence >= 0.55) {
                            c = Candidate(detail.text, detail.confidence, language)
                        } else if (w.trailingQuery.isBlank() && dw.matched && dw.trailingQuery.isBlank()) {
                            c = Candidate(first.text, first.confidence, language)
                        }

                        // A restricted grammar can force unrelated words into a wake phrase.
                        // Check ambiguous, unrecognized commands against unrestricted local recognition.
                        if (!com.jayvis.talk.core.WakeDetection.knownCommand(c.text) &&
                            CommandParser.wake(c.text).trailingQuery.isNotBlank()) {
                            val free = decode(m, pcm, null, cancelled)
                            if (com.jayvis.talk.core.WakeDetection.contradicts(free.text, free.confidence)) {
                                c = Candidate("", first.confidence, language)
                            }
                        }
                    }
                }
                candidates.add(c)
                if (c.text.isNotBlank() && score(c, Mode.WAKE) >= 2 && c.confidence >= 0.80) return c
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (firstError == null) firstError = e
            } catch (e: LinkageError) {
                if (firstError == null) firstError = e
            }
        }
        if (candidates.isEmpty()) throw IllegalStateException("Offline speech recognition could not start", firstError)
        return candidates.maxWithOrNull(
            compareBy<Candidate> { score(it, Mode.WAKE) }.thenBy { it.confidence }
        ) ?: Candidate("", 0.0, order.first())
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
                    com.jayvis.talk.core.WakeDetection.isDirectOff(c.text) -> 2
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

    /** Separate small grammar so any sequence of spoken digits can be used to dial. */
    @Synchronized
    fun recognizeDial(context: Context, wav: ByteArray, preferredLanguage: String, cancelled: () -> Boolean): Candidate? {
        val app = context.applicationContext
        val pcm = WavAudio.pcm(WavAudio.normalizeWav(wav)) + ByteArray(16000)
        val order = if (preferredLanguage == "hi-IN") listOf("hi", "en") else listOf("en", "hi")
        for (language in order) {
            try {
                val g = if (language == "hi") DIAL_HI else DIAL_EN
                val r = decode(model(app, language), pcm, g, cancelled)
                val c = CommandParser.parse(r.text)
                if (r.confidence >= 0.80 && (c is Command.Dial || (c is Command.Prompt && c.message == CommandParser.DIAL_PROMPT))) {
                    return Candidate(r.text, r.confidence, language)
                }
            } catch (e: InterruptedException) { throw e }
            catch (_: Throwable) { if (cancelled()) throw InterruptedException() }
        }
        return null
    }

    @Synchronized
    fun transcribeFree(context: Context, wav: ByteArray, preferredLanguage: String, requireWake: Boolean, cancelled: () -> Boolean): Candidate? {
        val app = context.applicationContext
        val pcm = WavAudio.pcm(WavAudio.normalizeWav(wav)) + ByteArray(16000)
        val order = if (preferredLanguage == "hi-IN") listOf("hi", "en") else listOf("en", "hi")
        val found = mutableListOf<Candidate>()
        for (language in order) {
            try {
                val r = decode(model(app, language), pcm, null, cancelled)
                val text = r.text.trim()
                if (text.isNotEmpty() && r.confidence >= 0.35 &&
                    (!requireWake || CommandParser.wake(text).matched)) {
                    val c = Candidate(text, r.confidence, language)
                    found.add(c)
                    if (c.confidence >= 0.75) break
                }
            } catch (e: InterruptedException) { throw e }
            catch (_: Throwable) { if (cancelled()) throw InterruptedException() }
        }
        return found.maxByOrNull { it.confidence }
    }

    private fun json(words: List<String>): String = org.json.JSONArray(words).toString()
    private val DIAL_EN = json(listOf(
        "dial","call","number","phone","the","please","jarvis","jay vis",
        "zero","one","two","three","four","five","six","seven","eight","nine",
        "double","triple","plus","[unk]"
    ))
    private val DIAL_HI = json(listOf(
        "डायल","कॉल","नंबर","को","करो","फ़ोन","फोन","लगाओ","मिलाओ","पर","जार्विस",
        "शून्य","एक","दो","तीन","चार","पाँच","छह","सात","आठ","नौ",
        "डबल","ट्रिपल","[unk]"
    ))

    @Synchronized
    fun release() {
        models.values.forEach { try { it.close() } catch (_: Exception) {} }
        models.clear()
    }
}
