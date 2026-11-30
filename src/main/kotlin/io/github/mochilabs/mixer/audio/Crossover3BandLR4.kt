package io.github.mochilabs.mixer

/**
 * Mono three-band Linkwitz-Riley splitter (one instance per channel) for the
 * automix three-band fade. A 250 Hz LR4 split feeds a 2.5 kHz LR4 split of the
 * upper part:
 *
 *   low  = LP250(x), then an all-pass at 2.5 kHz
 *   mid  = LP2500(HP250(x))
 *   high = HP2500(HP250(x))
 *
 * An LR4 low+high sum equals a second-order Butterworth all-pass, so the
 * all-pass on the low band gives every band the same phase response at the
 * 2.5 kHz corner. The three bands add back to the input magnitude exactly
 * (the sum is AP250 x AP2500 applied to the input).
 *
 * All buffers are allocated here; [process] and [preRoll] never allocate.
 */
class Crossover3BandLR4(
    val sampleRate: Int = 48000,
    lowHz: Float = 250f,
    highHz: Float = 2500f,
) {
    private val lpLo1 = PcmBiquadFilter().apply { setLowPass(sampleRate, lowHz) }
    private val lpLo2 = PcmBiquadFilter().apply { setLowPass(sampleRate, lowHz) }
    private val hpLo1 = PcmBiquadFilter().apply { setHighPass(sampleRate, lowHz) }
    private val hpLo2 = PcmBiquadFilter().apply { setHighPass(sampleRate, lowHz) }
    private val lpHi1 = PcmBiquadFilter().apply { setLowPass(sampleRate, highHz) }
    private val lpHi2 = PcmBiquadFilter().apply { setLowPass(sampleRate, highHz) }
    private val hpHi1 = PcmBiquadFilter().apply { setHighPass(sampleRate, highHz) }
    private val hpHi2 = PcmBiquadFilter().apply { setHighPass(sampleRate, highHz) }
    private val apLow = PcmBiquadFilter().apply { setAllPass(sampleRate, highHz) }

    private val tmpA = FloatArray(BLOCK)
    private val tmpB = FloatArray(BLOCK)
    private val sinkLow = FloatArray(BLOCK)
    private val sinkMid = FloatArray(BLOCK)
    private val sinkHigh = FloatArray(BLOCK)

    fun reset() {
        lpLo1.reset(); lpLo2.reset(); hpLo1.reset(); hpLo2.reset()
        lpHi1.reset(); lpHi2.reset(); hpHi1.reset(); hpHi2.reset()
        apLow.reset()
    }

    /**
     * Splits `src[off until off+len]` into [low], [mid], [high], each written from index 0.
     * The output arrays must hold at least [len] samples.
     */
    fun process(src: FloatArray, off: Int, len: Int, low: FloatArray, mid: FloatArray, high: FloatArray) {
        var done = 0
        while (done < len) {
            val n = minOf(BLOCK, len - done)
            val inOff = off + done
            lpLo1.process(src, tmpA, inOff, 0, n)
            lpLo2.process(tmpA, tmpA, 0, 0, n)
            apLow.process(tmpA, low, 0, done, n)
            hpLo1.process(src, tmpB, inOff, 0, n)
            hpLo2.process(tmpB, tmpB, 0, 0, n)
            lpHi1.process(tmpB, mid, 0, done, n)
            lpHi2.process(mid, mid, done, done, n)
            hpHi1.process(tmpB, high, 0, done, n)
            hpHi2.process(high, high, done, done, n)
            done += n
        }
    }

    /** Runs recent history through the filters so their state is continuous when a recipe starts. */
    fun preRoll(history: FloatArray, len: Int) {
        var done = 0
        while (done < len) {
            val n = minOf(BLOCK, len - done)
            process(history, done, n, sinkLow, sinkMid, sinkHigh)
            done += n
        }
    }

    private companion object {
        const val BLOCK = 2048
    }
}
