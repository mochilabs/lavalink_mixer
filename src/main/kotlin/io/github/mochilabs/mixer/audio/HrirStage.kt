package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Spatial stage that renders through measured impulse responses. A surround set gets the music through
 * [SurroundUpmixer]; a measured stereo device gets left and right as they are.
 *
 * Unlike [SpatialRenderer] it replaces the direct signal, and it lags the input by one block (10.7 ms),
 * or two (21 ms) with the upmixer. The lag stays constant through handoffs, so transitions keep their timing.
 */
internal class HrirStage(private val set: HrirSet) : SpatialStage {
    private val convolver = PartitionedConvolver(set)
    private val upmixer = if (set.speakers == SurroundUpmixer.SPEAKERS) SurroundUpmixer() else null
    private val input = Array(2) { FloatArray(BLOCK) }
    private val output = Array(2) { FloatArray(BLOCK) }
    private var fill = 0

    override val primeSamples: Int = BLOCK * (3 + (if (upmixer != null) SurroundUpmixer.LATENCY_BLOCKS else 0))

    override fun reset() {
        for (b in input) b.fill(0f)
        for (b in output) b.fill(0f)
        convolver.reset()
        upmixer?.reset()
        fill = 0
    }

    override fun process(left: FloatArray, right: FloatArray, off: Int, n: Int, from: Float, to: Float) {
        for (i in 0 until n) {
            val level = from + (to - from) * (i + 1) / n
            // Mixing with the undelayed input only happens while fading in or out; it would comb-filter.
            val blend = min(1f, level * FULL_BLEND)
            val l = left[off + i]
            val r = right[off + i]
            left[off + i] = l + (output[0][fill] - l) * blend
            right[off + i] = r + (output[1][fill] - r) * blend
            input[0][fill] = l
            input[1][fill] = r
            if (++fill == BLOCK) {
                fill = 0
                render(input, level, set.gain)
            }
        }
    }

    private fun render(block: Array<FloatArray>, intensity: Float, gain: Float) {
        convolver.process(upmixer?.process(block, intensity) ?: block, output[0], output[1])
        for (c in 0..1) for (i in 0 until BLOCK) output[c][i] = output[c][i] * gain + (upmixer?.bass?.get(c)?.get(i) ?: 0f)
    }

    companion object {
        private const val BLOCK = PartitionedConvolver.BLOCK
        private const val FULL_BLEND = 4f

        /** Input-to-output level ratio on music-like noise. */
        fun measureGain(set: HrirSet): Float {
            var inPower = 0.0
            var outPower = 0.0
            probe(set) { input, output ->
                for (c in 0..1) for (i in 0 until BLOCK) {
                    inPower += input[c][i].toDouble() * input[c][i]
                    outPower += output[c][i].toDouble() * output[c][i]
                }
            }
            require(outPower > 0.0) { "the impulse responses are silent" }
            return sqrt(inPower / outPower).toFloat()
        }

        /**
         * Renders partly correlated pink noise, the closest stand-in for music, and hands each block of what
         * went into the speakers and what the ears got to [each]. Bass that skips the speakers is left out of both.
         */
        fun probe(set: HrirSet, each: (input: Array<FloatArray>, output: Array<FloatArray>) -> Unit) {
            val stage = HrirStage(set)
            val rnd = java.util.Random(1L)
            val state = Array(3) { DoubleArray(3) }
            fun pink(s: DoubleArray): Double {
                val w = rnd.nextGaussian()
                s[0] = 0.99765 * s[0] + w * 0.0990460
                s[1] = 0.96300 * s[1] + w * 0.2965164
                s[2] = 0.57000 * s[2] + w * 1.0526913
                return s[0] + s[1] + s[2] + w * 0.1848
            }
            val block = Array(2) { FloatArray(BLOCK) }
            val high = Array(2) { FloatArray(BLOCK) }
            val delayed = Array(SurroundUpmixer.LATENCY_BLOCKS) { Array(2) { FloatArray(BLOCK) } }
            val warmup = set.partitions + 8
            for (b in 0 until warmup + 180) {
                for (i in 0 until BLOCK) {
                    val shared = pink(state[0])
                    for (c in 0..1) block[c][i] = (0.1 * (shared + 0.45 * pink(state[c + 1]))).toFloat()
                }
                stage.render(block, 0.7f, 1f)
                val bass = stage.upmixer?.bass
                for (c in 0..1) for (i in 0 until BLOCK) {
                    // The upmixer answers late, so its bass belongs to an earlier input block.
                    val earlier = delayed[b % delayed.size][c]
                    high[c][i] = if (bass == null) block[c][i] else earlier[i] - bass[c][i]
                    if (bass != null) stage.output[c][i] -= bass[c][i]
                    earlier[i] = block[c][i]
                }
                if (b >= warmup) each(high, stage.output)
            }
        }
    }
}

/**
 * Stereo to 5.0 upmix. In every frequency bin it looks at the last ~50 ms of both channels and splits them:
 *
 * - the dominant source keeps its place in the stereo image, carried by the front three speakers;
 * - the rest (reverb, wide pads) moves to the surrounds. Attacks stay in front, so drums keep punch.
 *
 * Nothing is added or lost: FL + SL + FC/√2 is the left input above the crossover, and the same on the right.
 * A set can therefore blend in the untouched original through its responses.
 *
 * Sound below about 140 Hz skips the speakers ([bass]): several of them would add up at the ears and boom,
 * and it carries no direction anyway. Output lags by [LATENCY_BLOCKS] blocks.
 */
internal class SurroundUpmixer {
    private val fft = PairFft(SIZE)
    private val window = FloatArray(SIZE) { sin(PI * (it + 0.5) / SIZE).toFloat() }
    private val history = Array(2) { FloatArray(SIZE) }
    private val scratch = Array(2) { FloatArray(SIZE) }
    private val powerL = FloatArray(BINS)
    private val powerR = FloatArray(BINS)
    private val cross = FloatArray(BINS)
    /** FL, FR, FC, SL, SR, one silent partner, then left and right bass. */
    private val specRe = Array(8) { FloatArray(BINS) }
    private val specIm = Array(8) { FloatArray(BINS) }
    private val overlap = Array(8) { FloatArray(SIZE) }
    private val feeds = Array(SPEAKERS) { FloatArray(HOP) }

    /** Left and right low end of the last [process] call, in time with the returned feeds. */
    val bass = Array(2) { FloatArray(HOP) }

    fun reset() {
        for (g in arrayOf(history, overlap)) for (f in g) f.fill(0f)
        for (f in arrayOf(powerL, powerR, cross)) f.fill(0f)
    }

    /** Takes one [HOP] of stereo and returns one per speaker: FL, FR, FC, SL, SR. Valid until the next call. */
    fun process(stereo: Array<FloatArray>, intensity: Float): Array<FloatArray> {
        for (c in 0..1) {
            history[c].copyInto(history[c], 0, HOP, SIZE)
            stereo[c].copyInto(history[c], SIZE - HOP, 0, HOP)
            for (i in 0 until SIZE) scratch[c][i] = history[c][i] * window[i]
        }
        fft.forward(scratch[0], scratch[1])
        split(intensity)
        for (pair in 0 until 8 step 2) {
            specRe[pair].copyInto(fft.aRe); specIm[pair].copyInto(fft.aIm)
            specRe[pair + 1].copyInto(fft.bRe); specIm[pair + 1].copyInto(fft.bIm)
            fft.inverse(scratch[0], scratch[1])
            for (c in 0..1) {
                val sum = overlap[pair + c]
                sum.copyInto(sum, 0, HOP, SIZE)
                sum.fill(0f, SIZE - HOP, SIZE)
                // The squared sine windows of two half-overlapped blocks add up to 1.
                for (i in 0 until SIZE) sum[i] += scratch[c][i] * window[i]
                if (pair + c < SPEAKERS) sum.copyInto(feeds[pair + c], 0, 0, HOP) else if (pair == 6) sum.copyInto(bass[c], 0, 0, HOP)
            }
        }
        return feeds
    }

    private fun split(intensity: Float) {
        for (k in 0 until BINS) {
            val low = ((CROSSOVER_END - k) / CROSSOVER_WIDTH).coerceIn(0f, 1f)
            specRe[6][k] = fft.aRe[k] * low; specIm[6][k] = fft.aIm[k] * low
            specRe[7][k] = fft.bRe[k] * low; specIm[7][k] = fft.bIm[k] * low
            val lr = fft.aRe[k] * (1f - low); val li = fft.aIm[k] * (1f - low)
            val rr = fft.bRe[k] * (1f - low); val ri = fft.bIm[k] * (1f - low)

            val now = lr * lr + li * li + rr * rr + ri * ri
            val before = powerL[k] + powerR[k]
            // 0 for a steady sound, 1 for an attack: the bin is suddenly far louder than it was.
            val attack = ((now / (before + 1e-12f) - 2f) * 0.25f).coerceIn(0f, 1f)
            powerL[k] += (lr * lr + li * li - powerL[k]) * SMOOTH
            powerR[k] += (rr * rr + ri * ri - powerR[k]) * SMOOTH
            cross[k] += (lr * rr + li * ri - cross[k]) * SMOOTH

            // Principal axis of the two channels: its angle is the pan position (0 left, 45 center, 90 degrees right).
            val diff = powerL[k] - powerR[k]
            val sum = powerL[k] + powerR[k] + 1e-12f
            val length = sqrt(diff * diff + 4f * cross[k] * cross[k])
            // Out-of-phase content has no position between the speakers; treat it as ambience.
            val clarity = if (cross[k] < 0f) max(0f, length + 4f * cross[k]) / sum else length / sum
            val angle = 0.5f * atan2(2f * cross[k], diff)
            val ul = cos(angle)
            val ur = sin(angle)
            val share = min(1f, clarity * 1.15f)
            val srcRe = (lr * ul + rr * ur) * share
            val srcIm = (li * ul + ri * ur) * share
            // What both channels of the source have in common goes to the center.
            val shared = max(0f, min(ul, ur))

            val restLr = lr - srcRe * ul; val restLi = li - srcIm * ul
            val restRr = rr - srcRe * ur; val restRi = ri - srcIm * ur
            val ambience = min(0.95f, AMBIENCE * intensity) * (1f - 0.7f * attack)
            val stay = 1f - ambience
            specRe[0][k] = srcRe * (ul - shared) + restLr * stay
            specIm[0][k] = srcIm * (ul - shared) + restLi * stay
            specRe[1][k] = srcRe * (ur - shared) + restRr * stay
            specIm[1][k] = srcIm * (ur - shared) + restRi * stay
            specRe[2][k] = srcRe * shared * SQRT2
            specIm[2][k] = srcIm * shared * SQRT2
            specRe[3][k] = restLr * ambience
            specIm[3][k] = restLi * ambience
            specRe[4][k] = restRr * ambience
            specIm[4][k] = restRi * ambience
        }
    }

    companion object {
        const val SPEAKERS = 5
        private const val HOP = PartitionedConvolver.BLOCK
        private const val SIZE = HOP * 2
        private const val BINS = SIZE / 2 + 1

        /** Blocks between a sound going in and coming out. */
        const val LATENCY_BLOCKS = SIZE / HOP - 1
        private const val SQRT2 = 1.4142135f
        private const val SMOOTH = 0.2f
        private const val AMBIENCE = 1.2f
        private const val CROSSOVER_END = 4f // 188 Hz
        private const val CROSSOVER_WIDTH = 2f // 94 Hz
    }
}
