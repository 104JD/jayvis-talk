package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavAudioTest {
    private fun wav(rate: Int): ByteArray {
        val b = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate) { b.putShort(1000.toShort()) }
        return WavEncoder.encode(b.array(), rate)
    }
    @Test fun convertsHigherSampleRatesToValid16kMonoWav() {
        for (rate in listOf(16000, 48000, 44100)) {
            val out = WavAudio.normalizeWav(wav(rate))
            val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(out, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(out, 8, 4, Charsets.US_ASCII))
            assertEquals(1, b.getShort(20).toInt())
            assertEquals(1, b.getShort(22).toInt())
            assertEquals(16000, b.getInt(24))
            assertEquals(32000, b.getInt(28))
            assertEquals(16, b.getShort(34).toInt())
            assertEquals(out.size - 44, b.getInt(40))
            assertEquals(out.size - 8, b.getInt(4))
            assertEquals(32044.0, out.size.toDouble(), 4.0)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCorruptWav() {
        val w = wav(16000)
        w[4] = 0
        WavAudio.normalizeWav(w)
    }
}
