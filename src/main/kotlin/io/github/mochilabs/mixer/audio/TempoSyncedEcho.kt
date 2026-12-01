package io.github.mochilabs.mixer

import kotlin.math.abs

/**
 * Feedback echo whose delay is a tempo-derived sample count. The repeats pass through a
 * 220 Hz high-pass and a 4.2 kHz low-pass inside the loop, so they thin out as they fade.
 * A delay recipe turns [EffectParams.loopFilter] off and uses less feedback, so a few clean repeats remain.
 *
 * The loop works in blocks no longer than the delay, so a block's read region never
 * overlaps its write region and the biquads can run on whole arrays.
 */
class TempoSyncedEcho : TransitionEffectProcessor {
    private val bufL = FloatArray(BUFFER)
    private val bufR = FloatArray(BUFFER)
    private val readL = FloatArray(BLOCK)
    private val readR = FloatArray(BLOCK)
    private val hpL = PcmBiquadFilter().apply { setHighPass(48_000, 220f) }
    private val hpR = PcmBiquadFilter().apply { setHighPass(48_000, 220f) }
    private val lpL = PcmBiquadFilter().apply { setLowPass(48_000, 4_200f) }
    private val lpR = PcmBiquadFilter().apply { setLowPass(48_000, 4_200f) }
    private var write = 0
    private var delay = 12_000
    private var feedback = 0.45f
    private var loopFilter = true
    private val tail = TailClock()
    override val tailDone: Boolean get() = tail.done

    init {
        tail.configure(4 * 48_000)
    }

    override fun configure(p: EffectParams) {
        delay = p.delaySamples.coerceIn(MIN_DELAY, BUFFER - 1)
        feedback = p.feedback.coerceIn(0f, 0.9f)
        loopFilter = p.loopFilter
        tail.configure(p.tailMaxSamples)
    }

    override fun beginTail() = tail.begin()

    override fun reset() {
        bufL.fill(0f); bufR.fill(0f)
        hpL.reset(); hpR.reset(); lpL.reset(); lpR.reset()
        write = 0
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
        var done = 0
        val tailBase = tail.position
        while (done < len) {
            val n = minOf(BLOCK, delay, len - done)
            val readStart = Math.floorMod(write - delay, BUFFER)
            for (i in 0 until n) {
                val idx = (readStart + i) % BUFFER
                readL[i] = bufL[idx]
                readR[i] = bufR[idx]
            }
            // Wet output is the raw delayed signal; the loop filters only shape what is fed back.
            for (i in 0 until n) {
                val at = done + i
                val t = (at + 1).toFloat() / len.toFloat()
                var g = gainFrom + (gainTo - gainFrom) * t
                if (isTail) g *= tail.gainAt(tailBase + at)
                val l = readL[i] * g
                val r = readR[i] * g
                outL[at] += l
                outR[at] += r
                val a = abs(l).coerceAtLeast(abs(r))
                if (a > peak) peak = a
            }
            if (loopFilter) {
                hpL.process(readL, readL, 0, 0, n); lpL.process(readL, readL, 0, 0, n)
                hpR.process(readR, readR, 0, 0, n); lpR.process(readR, readR, 0, 0, n)
            }
            for (i in 0 until n) {
                val at = done + i
                var xl = 0f
                var xr = 0f
                if (inL != null && inR != null) {
                    val send = sendFrom + (sendTo - sendFrom) * ((at + 1).toFloat() / len.toFloat())
                    xl = inL[at] * send
                    xr = inR[at] * send
                }
                var wl = xl + readL[i] * feedback
                var wr = xr + readR[i] * feedback
                if (abs(wl) < DENORMAL) wl = 0f
                if (abs(wr) < DENORMAL) wr = 0f
                val idx = (write + i) % BUFFER
                bufL[idx] = wl
                bufR[idx] = wr
            }
            write = (write + n) % BUFFER
            done += n
        }
        return peak
    }

    private companion object {
        const val BUFFER = 48_000
        const val BLOCK = 1024
        const val MIN_DELAY = 64
        const val DENORMAL = 1e-20f
    }
}
