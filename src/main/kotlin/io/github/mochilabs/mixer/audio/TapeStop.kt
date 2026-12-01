package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A tape stop for the `tapeStop` effect mode: the outgoing track slows down, drops in pitch, and stops.
 *
 * The processor listens to the send point all the time and keeps the last [RING] samples. The recipe's send
 * rises from zero at the moment the stop must begin; from there the processor plays that signal back from the
 * ring at a rate that falls linearly from 1 to 0 over [EffectParams.delaySamples] (the stop length), so the
 * read position falls behind the live signal by half the stop length at most. The send is also the level of the
 * wet output, so the dry cut and the stop cross over inside the cut ramp. The level follows the square root of
 * the rate, which brings the output to silence as the tape halts instead of holding one sample as a DC offset.
 *
 * Everything is preallocated and runs without locks, boxing, or allocation.
 */
class TapeStop : TransitionEffectProcessor {
    private val ringL = FloatArray(RING)
    private val ringR = FloatArray(RING)
    private var write = 0L
    private var stopSamples = DEFAULT_STOP
    private var started = false
    private var elapsed = 0
    private var readPos = 0.0
    private var lastSend = 0f
    private var tailPos = 0
    private val tail = TailClock()
    override val tailDone: Boolean get() = tail.done

    init {
        tail.configure(FADE_SAMPLES)
    }

    /** [EffectParams.delaySamples] is the stop length; the tail is only the 30 ms stop fade. */
    override fun configure(p: EffectParams) {
        stopSamples = p.delaySamples.coerceIn(MIN_STOP, MAX_STOP)
        tail.configure(FADE_SAMPLES)
    }

    override fun beginTail() {
        tail.begin()
        tailPos = 0
    }

    override fun reset() {
        ringL.fill(0f)
        ringR.fill(0f)
        write = 0L
        started = false
        elapsed = 0
        readPos = 0.0
        lastSend = 0f
        tailPos = 0
        tail.begin()
    }

    override fun processAdd(
        inL: FloatArray, inR: FloatArray, sendFrom: Float, sendTo: Float, len: Int,
        outL: FloatArray, outR: FloatArray,
    ): Float {
        val blockStart = write
        for (i in 0 until len) {
            val at = ((blockStart + i) and MASK).toInt()
            ringL[at] = inL[i]
            ringR[at] = inR[i]
        }
        write = blockStart + len
        if (!started) {
            if (sendTo <= 0f) return 0f
            started = true
            elapsed = 0
            readPos = blockStart.toDouble()
        }
        var peak = 0f
        val span = len.toFloat()
        for (i in 0 until len) {
            if (elapsed >= stopSamples) break
            val rate = 1f - elapsed.toFloat() / stopSamples.toFloat()
            val amp = sqrt(rate)
            val send = sendFrom + (sendTo - sendFrom) * ((i + 1).toFloat() / span)
            val g = amp * send
            val l = read(ringL) * g
            val r = read(ringR) * g
            outL[i] += l
            outR[i] += r
            val a = maxOf(abs(l), abs(r))
            if (a > peak) peak = a
            readPos += rate
            elapsed++
        }
        lastSend = sendTo
        return peak
    }

    /** Linear interpolation between the two ring samples around [readPos]. */
    private fun read(ring: FloatArray): Float {
        val base = readPos.toLong()
        val frac = (readPos - base).toFloat()
        val a = ring[(base and MASK).toInt()]
        val b = ring[((base + 1) and MASK).toInt()]
        return a + (b - a) * frac
    }

    /**
     * When the window ends the stop has normally finished already, so this adds nothing. After an early stop
     * (skip, abort) it fades what was playing out over [FADE_SAMPLES], so the output never steps to zero.
     */
    override fun tailAdd(len: Int, gainFrom: Float, gainTo: Float, outL: FloatArray, outR: FloatArray): Float {
        var peak = 0f
        if (started && elapsed < stopSamples && tailPos < FADE_SAMPLES) {
            val span = len.toFloat()
            for (i in 0 until len) {
                val t = tailPos + i
                if (t >= FADE_SAMPLES || elapsed >= stopSamples) break
                val rate = 1f - elapsed.toFloat() / stopSamples.toFloat()
                val ramp = gainFrom + (gainTo - gainFrom) * ((i + 1).toFloat() / span)
                val g = sqrt(rate) * (1f - t.toFloat() / FADE_SAMPLES.toFloat()) * ramp * lastSend
                val l = read(ringL) * g
                val r = read(ringR) * g
                outL[i] += l
                outR[i] += r
                val a = maxOf(abs(l), abs(r))
                if (a > peak) peak = a
                readPos += rate
                elapsed++
            }
        }
        tailPos = (tailPos.toLong() + len).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        tail.advance(len)
        return peak
    }

    companion object {
        /** Ring length in samples (a power of two). The read position lags by at most half of [MAX_STOP]. */
        private const val RING = 65_536
        private const val MASK = (RING - 1).toLong()
        const val MIN_STOP = 2_400
        const val MAX_STOP = 72_000
        private const val DEFAULT_STOP = 48_000
        /** Stop fade length (30 ms), which is also the whole tail. */
        const val FADE_SAMPLES = 1_440
    }
}
