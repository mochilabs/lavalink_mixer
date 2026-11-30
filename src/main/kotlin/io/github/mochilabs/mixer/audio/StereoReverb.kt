package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.pow

/**
 * Freeverb-style stereo reverb at 48 kHz: eight damped feedback combs feeding four
 * all-passes per channel, the right channel's delays offset by [STEREO_SPREAD].
 * Comb feedback is derived from the target RT60 (`g = 10^(-3 d / (rt60 fs))`), so the
 * tail length is a parameter, not a side effect of a fixed gain.
 */
class StereoReverb : TransitionEffectProcessor {
    private val combLenL = COMB_TUNING
    private val combLenR = IntArray(COMB_TUNING.size) { COMB_TUNING[it] + STEREO_SPREAD }
    private val combBufL = Array(COMB_TUNING.size) { FloatArray(combLenL[it]) }
    private val combBufR = Array(COMB_TUNING.size) { FloatArray(combLenR[it]) }
    private val combPosL = IntArray(COMB_TUNING.size)
    private val combPosR = IntArray(COMB_TUNING.size)
    private val combStoreL = FloatArray(COMB_TUNING.size)
    private val combStoreR = FloatArray(COMB_TUNING.size)
    private val combGainL = FloatArray(COMB_TUNING.size)
    private val combGainR = FloatArray(COMB_TUNING.size)

    private val apLenL = ALLPASS_TUNING
    private val apLenR = IntArray(ALLPASS_TUNING.size) { ALLPASS_TUNING[it] + STEREO_SPREAD }
    private val apBufL = Array(ALLPASS_TUNING.size) { FloatArray(apLenL[it]) }
    private val apBufR = Array(ALLPASS_TUNING.size) { FloatArray(apLenR[it]) }
    private val apPosL = IntArray(ALLPASS_TUNING.size)
    private val apPosR = IntArray(ALLPASS_TUNING.size)

    private val tail = TailClock()
    override val tailDone: Boolean get() = tail.done

    init {
        configure(EffectParams(EffectType.REVERB, 0, 0f, DEFAULT_RT60, (2.5 * 48_000).toInt()))
    }

    override fun configure(p: EffectParams) {
        val rt60 = if (p.rt60Sec > 0f) p.rt60Sec else DEFAULT_RT60
        for (i in COMB_TUNING.indices) {
            combGainL[i] = feedbackFor(combLenL[i], rt60)
            combGainR[i] = feedbackFor(combLenR[i], rt60)
        }
        tail.configure(p.tailMaxSamples)
    }

    private fun feedbackFor(delay: Int, rt60: Float): Float =
        10.0.pow(-3.0 * delay / (rt60 * RT60_CALIBRATION * SAMPLE_RATE)).toFloat()

    override fun beginTail() = tail.begin()

    override fun reset() {
        for (b in combBufL) b.fill(0f)
        for (b in combBufR) b.fill(0f)
        for (b in apBufL) b.fill(0f)
        for (b in apBufR) b.fill(0f)
        combPosL.fill(0); combPosR.fill(0); combStoreL.fill(0f); combStoreR.fill(0f)
        apPosL.fill(0); apPosR.fill(0)
        tail.begin()
    }

    override fun processAdd(
        inL: FloatArray, inR: FloatArray, sendFrom: Float, sendTo: Float, len: Int,
        outL: FloatArray, outR: FloatArray,
    ): Float = run(inL, inR, sendFrom, sendTo, len, 1f, 1f, false, outL, outR)

    override fun tailAdd(len: Int, gainFrom: Float, gainTo: Float, outL: FloatArray, outR: FloatArray): Float {
        val peak = run(null, null, 0f, 0f, len, gainFrom, gainTo, true, outL, outR)
        tail.advance(len)
        return peak
    }

    private fun run(
        inL: FloatArray?, inR: FloatArray?, sendFrom: Float, sendTo: Float, len: Int,
        gainFrom: Float, gainTo: Float, isTail: Boolean, outL: FloatArray, outR: FloatArray,
    ): Float {
        var peak = 0f
        val base = tail.position
        for (n in 0 until len) {
            val t = (n + 1).toFloat() / len.toFloat()
            var x = 0f
            if (inL != null && inR != null) {
                val send = sendFrom + (sendTo - sendFrom) * t
                x = (inL[n] + inR[n]) * INPUT_GAIN * send
            }
            var sumL = 0f
            var sumR = 0f
            for (i in COMB_TUNING.indices) {
                sumL += comb(combBufL[i], combPosL, combStoreL, combGainL, i, combLenL[i], x)
                sumR += comb(combBufR[i], combPosR, combStoreR, combGainR, i, combLenR[i], x)
            }
            for (i in ALLPASS_TUNING.indices) {
                sumL = allpass(apBufL[i], apPosL, i, apLenL[i], sumL)
                sumR = allpass(apBufR[i], apPosR, i, apLenR[i], sumR)
            }
            var g = gainFrom + (gainTo - gainFrom) * t
            if (isTail) g *= tail.gainAt(base + n)
            val l = sumL * WET * g
            val r = sumR * WET * g
            outL[n] += l
            outR[n] += r
            val a = abs(l).coerceAtLeast(abs(r))
            if (a > peak) peak = a
        }
        return peak
    }

    private fun comb(buf: FloatArray, pos: IntArray, store: FloatArray, gain: FloatArray, i: Int, size: Int, x: Float): Float {
        val p = pos[i]
        val out = buf[p]
        var s = out * (1f - DAMPING) + store[i] * DAMPING
        if (abs(s) < DENORMAL) s = 0f
        store[i] = s
        var w = x + s * gain[i]
        if (abs(w) < DENORMAL) w = 0f
        buf[p] = w
        pos[i] = if (p + 1 == size) 0 else p + 1
        return out
    }

    private fun allpass(buf: FloatArray, pos: IntArray, i: Int, size: Int, x: Float): Float {
        val p = pos[i]
        val bufOut = buf[p]
        val out = bufOut - x
        var w = x + bufOut * ALLPASS_GAIN
        if (abs(w) < DENORMAL) w = 0f
        buf[p] = w
        pos[i] = if (p + 1 == size) 0 else p + 1
        return out
    }

    companion object {
        private const val SAMPLE_RATE = 48_000.0
        private val COMB_TUNING = intArrayOf(1215, 1293, 1390, 1476, 1548, 1623, 1695, 1760)
        private val ALLPASS_TUNING = intArrayOf(605, 480, 371, 245)
        private const val STEREO_SPREAD = 25
        private const val INPUT_GAIN = 0.015f
        private const val WET = 3.0f
        private const val DAMPING = 0.35f
        private const val ALLPASS_GAIN = 0.5f
        private const val DEFAULT_RT60 = 2.0f
        private const val DENORMAL = 1e-20f

        /** Damping shortens the broadband decay; this stretches the nominal RT60 so the measured one lands on target. */
        private const val RT60_CALIBRATION = 1.28
    }
}
