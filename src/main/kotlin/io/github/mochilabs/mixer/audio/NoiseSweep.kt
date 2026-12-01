package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.pow

/**
 * A noise riser for the `noiseOutEnd` filter mode. It ignores the signal fed to it: the recipe's send
 * level is the noise level, and the same level steers a band-pass that sweeps up from [LOW_HZ] to
 * [HIGH_HZ] as the send rises, so the noise gets brighter as it gets louder. The send drops to zero
 * over a few milliseconds at the end of the window, which cuts the riser off on the beat.
 *
 * Everything is preallocated; the generator is a field-based xorshift, so the audio thread neither
 * allocates nor touches shared random state.
 */
class NoiseSweep : TransitionEffectProcessor {
    private val bandL = PcmBiquadFilter()
    private val bandR = PcmBiquadFilter()
    private val scratchL = FloatArray(BLOCK)
    private val scratchR = FloatArray(BLOCK)
    private var stateL = SEED_L
    private var stateR = SEED_R
    private var lastLevel = 0f
    private var tailPos = 0
    private val tail = TailClock()
    override val tailDone: Boolean get() = tail.done

    init {
        tail.configure(FADE_SAMPLES)
        setBand(0f)
    }

    /** The tail is the 30 ms stop fade, whatever the recipe asks; the bus must not reset before it ends. */
    override fun configure(p: EffectParams) {
        tail.configure(FADE_SAMPLES)
    }

    override fun beginTail() {
        tail.begin()
        tailPos = 0
    }

    override fun reset() {
        bandL.reset(); bandR.reset()
        stateL = SEED_L; stateR = SEED_R
        lastLevel = 0f
        tailPos = 0
        tail.begin()
        setBand(0f)
    }

    override fun processAdd(
        inL: FloatArray, inR: FloatArray, sendFrom: Float, sendTo: Float, len: Int,
        outL: FloatArray, outR: FloatArray,
    ): Float {
        var peak = 0f
        var done = 0
        while (done < len) {
            val n = minOf(BLOCK, len - done)
            val u = (done + n).toFloat() / len.toFloat()
            val level = sendFrom + (sendTo - sendFrom) * u
            setBand(level)
            for (i in 0 until n) {
                scratchL[i] = nextL()
                scratchR[i] = nextR()
            }
            bandL.process(scratchL, scratchL, 0, 0, n)
            bandR.process(scratchR, scratchR, 0, 0, n)
            val from = sendFrom + (sendTo - sendFrom) * (done.toFloat() / len.toFloat())
            for (i in 0 until n) {
                val g = (from + (level - from) * ((i + 1).toFloat() / n.toFloat())) * GAIN
                val l = scratchL[i] * g
                val r = scratchR[i] * g
                outL[done + i] += l
                outR[done + i] += r
                val a = maxOf(abs(l), abs(r))
                if (a > peak) peak = a
            }
            lastLevel = level
            done += n
        }
        return peak
    }

    /**
     * The riser has no ringing tail. This only fades out what was playing when the effect was released
     * or the recipe ended early, over [FADE_SAMPLES], so a stop never leaves a step in the output.
     */
    override fun tailAdd(len: Int, gainFrom: Float, gainTo: Float, outL: FloatArray, outR: FloatArray): Float {
        var peak = 0f
        var done = 0
        while (done < len) {
            val n = minOf(BLOCK, len - done)
            if (lastLevel != 0f && tailPos + done < FADE_SAMPLES) {
                for (i in 0 until n) {
                    scratchL[i] = nextL()
                    scratchR[i] = nextR()
                }
                bandL.process(scratchL, scratchL, 0, 0, n)
                bandR.process(scratchR, scratchR, 0, 0, n)
                for (i in 0 until n) {
                    val t = tailPos + done + i
                    val fade = if (t >= FADE_SAMPLES) 0f else 1f - t.toFloat() / FADE_SAMPLES.toFloat()
                    val ramp = gainFrom + (gainTo - gainFrom) * ((done + i + 1).toFloat() / len.toFloat())
                    val g = ramp * fade * lastLevel * GAIN
                    val l = scratchL[i] * g
                    val r = scratchR[i] * g
                    outL[done + i] += l
                    outR[done + i] += r
                    val a = maxOf(abs(l), abs(r))
                    if (a > peak) peak = a
                }
            }
            done += n
        }
        tailPos = (tailPos.toLong() + len).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (tailPos >= FADE_SAMPLES) lastLevel = 0f
        tail.advance(len)
        return peak
    }

    /** Moves the band-pass centre up the log scale with the noise level. */
    private fun setBand(level: Float) {
        val x = (level / PEAK_LEVEL).coerceIn(0f, 1f)
        val hz = LOW_HZ * (HIGH_HZ / LOW_HZ).pow(x)
        bandL.setBandPass(SAMPLE_RATE, hz, Q)
        bandR.setBandPass(SAMPLE_RATE, hz, Q)
    }

    private fun nextL(): Float {
        var x = stateL
        x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
        stateL = x
        return x * INT_TO_UNIT
    }

    private fun nextR(): Float {
        var x = stateR
        x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
        stateR = x
        return x * INT_TO_UNIT
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val BLOCK = 256
        private const val LOW_HZ = 400f
        private const val HIGH_HZ = 8_000f
        private const val Q = 1.0
        /** Send level at which the band-pass reaches [HIGH_HZ]; the recipe's noise peak. */
        const val PEAK_LEVEL = 0.7f
        private const val GAIN = 0.6f
        /** Stop fade length (30 ms), which is also the whole tail. */
        const val FADE_SAMPLES = 1_440
        private const val SEED_L = 0x1F123BB5
        private const val SEED_R = 0x2545F491
        private const val INT_TO_UNIT = 1f / 2_147_483_648f
    }
}
