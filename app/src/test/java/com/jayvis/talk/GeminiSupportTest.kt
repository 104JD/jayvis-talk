package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GeminiSupportTest {
    private fun m(name: String, method: String = "generateContent") =
        GeminiModelInfo("models/" + name, listOf(method))

    private fun wav(rate: Int): ByteArray {
        val b = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate) { b.putShort(1000.toShort()) }
        return WavEncoder.encode(b.array(), rate)
    }

    @Test fun choosesNewestStableAudioFlashModel() {
        val ranked = GeminiSupport.rank(listOf(
            m("gemini-3.6-flash"),
            m("gemini-4-flash-preview"),
            m("gemini-3.8-flash"),
            m("gemini-5-flash-exp"),
            m("gemini-9-flash-tts"),
            m("gemini-9-flash-image"),
            m("gemini-9-flash-live"),
            m("gemini-8-flash", "embedContent"),
            m("gemini-4-flash-lite"),
            m("gemma-3")
        ))
        assertEquals("gemini-3.8-flash", ranked.first())
        assertEquals(listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-4-flash-lite", "gemini-5-flash-exp", "gemini-4-flash-preview"), ranked)
    }

    @Test fun allowsPreviewOnlyWhenNoStableModelExists() {
        assertEquals(listOf("gemini-4-flash-preview"), GeminiSupport.rank(listOf(m("gemini-4-flash-preview"))))
    }

    @Test fun convertsHigherSampleRatesToValid16kMonoWav() {
        for (rate in listOf(16000, 48000, 44100)) {
            val out = GeminiSupport.normalizeWav(wav(rate))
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
        GeminiSupport.normalizeWav(w)
    }

    @Test fun distinguishesHttpErrorsAndLimitsDetails() {
        val messages = listOf(400, 401, 404, 429, 500, 503).map { GeminiSupport.httpError(it, "problem").spoken }
        assertEquals("Gemini rejected my request. Please try Test Gemini in Settings.", messages[0])
        assertTrue(messages[1].contains("refused access"))
        assertEquals(GeminiSupport.httpError(401, "x").spoken, GeminiSupport.httpError(403, "x").spoken)
        assertTrue(messages[2].contains("model"))
        assertTrue(messages[3].contains("quota"))
        assertTrue(messages[4].contains("server"))
        val e = GeminiSupport.httpError(400, "x".repeat(300))
        assertEquals("HTTP 400: " + "x".repeat(120), e.detail)
        assertTrue(GeminiSupport.httpError(400, "API key not valid.").spoken.contains("key is not valid"))
    }

    @Test fun distinguishesNetworkTimeoutAndAppErrors() {
        assertTrue(GeminiSupport.exception(UnknownHostException("host"), false).spoken.contains("no internet"))
        assertFalse(GeminiSupport.exception(UnknownHostException("host"), true).spoken.contains("no internet"))
        assertTrue(GeminiSupport.exception(SocketTimeoutException(), true).spoken.contains("too long"))
        assertFalse(GeminiSupport.exception(IllegalStateException("bad"), true).spoken.contains("internet"))
    }

    @Test fun cleansAndRedactsKeys() {
        assertEquals("secret123", GeminiSupport.cleanKey(" \nsecret\u200B 123\t"))
        val e = GeminiSupport.exception(java.io.IOException("https://example.com/?key=secret123&x=1 secret123"), true, "secret123")
        assertFalse(e.detail.contains("secret123"))
    }
}
