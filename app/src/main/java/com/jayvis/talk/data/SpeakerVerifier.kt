package com.jayvis.talk.data

import android.content.Context
import android.util.AtomicFile
import com.jayvis.talk.core.SpeakerFeatures
import org.tensorflow.lite.Interpreter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** All voice profiles and inference stay in this app's private storage on the phone. */
object SpeakerVerifier {
    private var interpreter: Interpreter? = null
    private fun settings(c: Context) =
        c.applicationContext.getSharedPreferences("jayvis_voice_settings", Context.MODE_PRIVATE)

    private fun file(c: Context) = AtomicFile(File(c.applicationContext.noBackupFilesDir, "voice-profile-v1.bin"))

    fun enrolled(c: Context): Boolean = file(c).baseFile.exists()

    fun enabled(c: Context): Boolean =
        enrolled(c) && settings(c).getBoolean("ignore_others", true)

    fun ignoreOthers(c: Context): Boolean = settings(c).getBoolean("ignore_others", true)

    fun setIgnoreOthers(c: Context, ignore: Boolean) {
        settings(c).edit().putBoolean("ignore_others", ignore).apply()
    }

    fun strictness(c: Context): Int = settings(c).getInt("strictness", 50).coerceIn(0, 100)

    fun setStrictness(c: Context, value: Int) {
        settings(c).edit().putInt("strictness", value.coerceIn(0, 100)).apply()
    }

    @Synchronized
    fun embed(c: Context, wav: ByteArray): FloatArray {
        val samples = SpeakerFeatures.trimSilence(SpeakerFeatures.pcm(wav))
        require(samples.size >= 4000) { "Please say a slightly longer sentence." }
        val features = SpeakerFeatures.extract(samples)
        val engine = interpreter ?: run {
            val model = c.applicationContext.assets.openFd("speaker.tflite").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).channel.use { channel ->
                    channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            Interpreter(model, Interpreter.Options().setNumThreads(2)).also { interpreter = it }
        }
        val input = ByteBuffer.allocateDirect(features.size * 4).order(ByteOrder.nativeOrder())
        input.asFloatBuffer().put(features)
        input.rewind()
        val output = Array(1) { FloatArray(256) }
        engine.run(input, output)
        return SpeakerFeatures.normalize(output[0])
    }

    @Synchronized
    fun save(c: Context, embeddings: List<FloatArray>) {
        require(embeddings.size == 3)
        val profile = SpeakerFeatures.average(embeddings)
        val target = file(c)
        val stream = target.startWrite()
        try {
            val out = DataOutputStream(stream)
            out.writeInt(1)
            out.writeInt(profile.size)
            for (v in profile) out.writeFloat(v)
            out.flush()
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        settings(c).edit().putBoolean("ignore_others", true).apply()
    }

    @Synchronized
    fun load(c: Context): FloatArray {
        DataInputStream(file(c).openRead()).use { input ->
            require(input.readInt() == 1) { "Unknown voice profile" }
            val size = input.readInt()
            require(size == 256) { "Invalid voice profile" }
            return FloatArray(size) { input.readFloat() }
        }
    }

    @Synchronized
    fun score(c: Context, wav: ByteArray): Double =
        SpeakerFeatures.cosine(load(c), embed(c, wav))

    @Synchronized
    fun delete(c: Context) {
        file(c).delete()
        settings(c).edit().remove("ignore_others").apply()
    }

    @Synchronized
    fun release() {
        try { interpreter?.close() } catch (_: Throwable) {}
        interpreter = null
    }
}
