package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Removes the overall coloration of a surround set, so music keeps its tone when it is spatialized. Dummy
 * heads and rooms typically add low mids and lose presence around 4 kHz, which sounds muffled.
 *
 * One minimum-phase filter goes onto every response. Because it is the same for all speakers and both ears,
 * the differences between them, which are what the ear reads as direction, do not change.
 */
internal object ToneMatch {
    private const val BLOCK = PartitionedConvolver.BLOCK
    private const val BINS = PartitionedConvolver.BINS
    private const val SIZE = PartitionedConvolver.SIZE
    private const val TAPS = 384
    private const val FIRST_BIN = 5 // the speakers fade in around 140 Hz; below this there is little to measure
    private const val LAST_BIN = 341 // 16 kHz
    private const val MAX_DB = 10.0
    /** Smoothing width: half an octave to each side at most. */
    private const val SPREAD = 1.25

    fun apply(set: HrirSet, voicing: ((Double) -> Double)?): Array<FloatArray> {
        val gain = correction(set)
        if (voicing != null) for (k in gain.indices) gain[k] *= 10.0.pow(voicing(k * 48_000.0 / SIZE) / 20)
        val filter = minimumPhase(gain)
        return Array(set.responses.size) { convolve(set.responses[it], filter) }
    }

    /** Gain per bin that brings the average sound at the ears back to the input's spectrum. */
    private fun correction(set: HrirSet): DoubleArray {
        val fft = PairFft(SIZE)
        val window = FloatArray(SIZE) { (0.5 - 0.5 * cos(2 * PI * it / SIZE)).toFloat() }
        val frames = Array(4) { FloatArray(SIZE) } // input L/R, output L/R
        val scratch = Array(2) { FloatArray(SIZE) }
        val power = Array(2) { DoubleArray(BINS) }
        HrirStage.probe(set) { input, output ->
            for ((g, signal) in arrayOf(input, output).withIndex()) {
                for (c in 0..1) {
                    val f = frames[g * 2 + c]
                    f.copyInto(f, 0, BLOCK, SIZE)
                    signal[c].copyInto(f, BLOCK)
                    for (i in 0 until SIZE) scratch[c][i] = f[i] * window[i]
                }
                fft.forward(scratch[0], scratch[1])
                for (k in 0 until BINS) {
                    power[g][k] += (fft.aRe[k] * fft.aRe[k] + fft.aIm[k] * fft.aIm[k] +
                        fft.bRe[k] * fft.bRe[k] + fft.bIm[k] * fft.bIm[k]).toDouble()
                }
            }
        }
        val db = DoubleArray(BINS) { bin ->
            val k = bin.coerceIn(FIRST_BIN, LAST_BIN)
            var a = 0.0
            var b = 0.0
            for (i in max(FIRST_BIN, (k / SPREAD).toInt())..min(LAST_BIN, (k * SPREAD).toInt())) {
                a += power[0][i] / (power[0][k] + 1e-30)
                b += power[1][i] / (power[0][k] + 1e-30)
            }
            10 * ln((a + 1e-12) / (b + 1e-12)) / ln(10.0)
        }
        var mean = 0.0
        var weight = 0.0
        for (k in FIRST_BIN..LAST_BIN) { mean += db[k] / k; weight += 1.0 / k }
        mean /= weight
        return DoubleArray(BINS) { 10.0.pow((db[it] - mean).coerceIn(-MAX_DB, MAX_DB) / 20) }
    }

    /** Folds the cepstrum of [gain] to get the shortest filter with that magnitude: no added delay or pre-echo. */
    private fun minimumPhase(gain: DoubleArray): FloatArray {
        val n = SIZE * 4
        val fft = RealFft(n)
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (i in 0 until n) {
            val at = min(i, n - i) / 4.0
            val k = min(at.toInt(), BINS - 2)
            re[i] = ln(gain[k] + (gain[k + 1] - gain[k]) * (at - k)).toFloat()
        }
        fft.transform(re, im)
        for (i in 0 until n) {
            val fold = if (i == 0 || i == n / 2) 1f else if (i < n / 2) 2f else 0f
            re[i] = re[i] / n * fold
            im[i] = 0f
        }
        fft.transform(re, im)
        for (i in 0 until n) {
            val m = exp(re[i].toDouble())
            val p = im[i].toDouble()
            re[i] = (m * cos(p)).toFloat()
            im[i] = (m * kotlin.math.sin(p)).toFloat()
        }
        // Inverse transform of a real result: conjugate the input.
        for (i in 0 until n) im[i] = -im[i]
        fft.transform(re, im)
        return FloatArray(TAPS) { i ->
            val fade = if (i < TAPS / 2) 1.0 else 0.5 + 0.5 * cos(PI * (i - TAPS / 2) / (TAPS / 2))
            (re[i] / n * fade).toFloat()
        }
    }

    private fun convolve(x: FloatArray, h: FloatArray): FloatArray {
        val out = FloatArray(x.size + h.size - 1)
        for (i in x.indices) {
            val v = x[i]
            if (v != 0f) for (k in h.indices) out[i + k] += v * h[k]
        }
        return out
    }
}
