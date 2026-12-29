package com.jayvis.talk.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Kaldi-compatible 80-bin log-mel features for the bundled WeSpeaker model. */
object SpeakerFeatures {
    const val FRAMES = 500
    const val BINS = 80
    private const val FRAME = 400
    private const val SHIFT = 160
    private const val FFT = 512
    const val SAMPLES = FRAME + (FRAMES - 1) * SHIFT

    private val window = DoubleArray(FRAME) { 0.54 - 0.46 * cos(2.0 * PI * it / (FRAME - 1)) }

    private class Band(val start: Int, val weights: DoubleArray)
    private val bands: Array<Band> = buildBands()

    private fun mel(f: Double) = 1127.0 * ln(1.0 + f / 700.0)

    private fun buildBands(): Array<Band> {
        val lo = mel(20.0)
        val hi = mel(8000.0)
        val centers = DoubleArray(82) { lo + (hi - lo) * it / 81.0 }
        return Array(BINS) { i ->
            val all = DoubleArray(FFT / 2)
            var start = -1
            var end = -1
            for (k in 0 until FFT / 2) {
                val m = mel(k * 16000.0 / FFT)
                if (m > centers[i] && m < centers[i + 2]) {
                    all[k] = if (m <= centers[i + 1])
                        (m - centers[i]) / (centers[i + 1] - centers[i])
                    else
                        (centers[i + 2] - m) / (centers[i + 2] - centers[i + 1])
                    if (start < 0) start = k
                    end = k
                }
            }
            if (start < 0) Band(0, DoubleArray(0)) else Band(start, all.copyOfRange(start, end + 1))
        }
    }

    fun pcm(wav: ByteArray): ShortArray {
        val w = GeminiSupport.normalizeWav(wav)
        // Normalized clips are produced by WavEncoder with the standard 44-byte header.
        val data = String(w, 36, 4, Charsets.US_ASCII)
        val offset = if (data == "data") 44 else findData(w)
        val b = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN)
        val size = b.getInt(offset - 4)
        return ShortArray(size / 2) { b.getShort(offset + it * 2) }
    }

    private fun findData(w: ByteArray): Int {
        val b = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        while (p + 8 <= w.size) {
            val size = b.getInt(p + 4)
            if (String(w, p, 4, Charsets.US_ASCII) == "data") return p + 8
            p += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("Missing WAV data")
    }

    /** Remove leading/trailing quiet audio, keeping the spoken part. */
    fun trimSilence(samples: ShortArray): ShortArray {
        if (samples.isEmpty()) return samples
        val frame = 320
        val count = (samples.size + frame - 1) / frame
        val rms = DoubleArray(count) { i ->
            val end = min(samples.size, (i + 1) * frame)
            var sum = 0.0
            for (j in i * frame until end) sum += samples[j].toDouble() * samples[j]
            sqrt(sum / max(1, end - i * frame))
        }
        val threshold = max(50.0, (rms.maxOrNull() ?: 0.0) * 0.08)
        val first = rms.indexOfFirst { it >= threshold }
        val last = rms.indexOfLast { it >= threshold }
        if (first < 0 || last < first) return samples
        return samples.copyOfRange(first * frame, min(samples.size, (last + 1) * frame))
    }

    fun extract(input: ShortArray): FloatArray {
        require(input.isNotEmpty()) { "Empty audio" }
        val x = FloatArray(SAMPLES)
        if (input.size <= SAMPLES) {
            // Tile shorter clips, as in the model's reference preprocessing.
            for (i in 0 until SAMPLES) x[i] = input[i % input.size].toFloat()
        } else {
            val start = (input.size - SAMPLES) / 2
            for (i in 0 until SAMPLES) x[i] = input[start + i].toFloat()
        }

        val out = FloatArray(FRAMES * BINS)
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        val power = DoubleArray(FFT / 2)
        val sums = DoubleArray(BINS)
        for (t in 0 until FRAMES) {
            val off = t * SHIFT
            var mean = 0.0
            for (i in 0 until FRAME) mean += x[off + i]
            mean /= FRAME
            var prev = x[off] - mean
            for (i in 0 until FRAME) {
                val cur = x[off + i] - mean
                re[i] = (if (i == 0) cur - 0.97 * cur else cur - 0.97 * prev) * window[i]
                im[i] = 0.0
                prev = cur
            }
            for (i in FRAME until FFT) {
                re[i] = 0.0
                im[i] = 0.0
            }
            fft(re, im)
            for (k in 0 until FFT / 2) power[k] = re[k] * re[k] + im[k] * im[k]
            for (b in 0 until BINS) {
                val band = bands[b]
                var e = 0.0
                for (k in band.weights.indices) e += band.weights[k] * power[band.start + k]
                val v = ln(max(e, 1.1920928955078125e-7))
                out[t * BINS + b] = v.toFloat()
                sums[b] += v
            }
        }
        for (t in 0 until FRAMES) {
            for (b in 0 until BINS) {
                out[t * BINS + b] = (out[t * BINS + b] - sums[b] / FRAMES).toFloat()
            }
        }
        return out
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val a = re[i]; re[i] = re[j]; re[j] = a
                val b = im[i]; im[i] = im[j]; im[j] = b
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val p = i + k
                    val q = p + len / 2
                    val tr = cr * re[q] - ci * im[q]
                    val ti = cr * im[q] + ci * re[q]
                    re[q] = re[p] - tr
                    im[q] = im[p] - ti
                    re[p] += tr
                    im[p] += ti
                    val next = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = next
                }
                i += len
            }
            len = len shl 1
        }
    }

    fun normalize(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        val n = sqrt(s)
        if (n <= 1e-9) throw IllegalArgumentException("Empty voice profile")
        return FloatArray(v.size) { (v[it] / n).toFloat() }
    }

    fun average(vectors: List<FloatArray>): FloatArray {
        require(vectors.isNotEmpty())
        val sum = FloatArray(vectors[0].size)
        for (v in vectors) {
            val n = normalize(v)
            require(n.size == sum.size)
            for (i in sum.indices) sum[i] += n[i]
        }
        return normalize(sum)
    }

    fun cosine(a: FloatArray, b: FloatArray): Double {
        if (a.size != b.size || a.isEmpty()) return -1.0
        var dot = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            aa += a[i].toDouble() * a[i]
            bb += b[i].toDouble() * b[i]
        }
        if (aa <= 0.0 || bb <= 0.0) return -1.0
        return dot / sqrt(aa * bb)
    }

    /** Slider: 0 = relaxed, 50 = balanced, 100 = strict. */
    fun threshold(strictness: Int): Double = 0.25 + strictness.coerceIn(0, 100) / 100.0 * 0.45
}
