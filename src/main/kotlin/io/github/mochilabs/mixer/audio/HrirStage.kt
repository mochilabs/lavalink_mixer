package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Spatial stage that renders through measured impulse responses. A 7.1 set gets the music through
 * [SurroundUpmixer]; a measured stereo device gets left and right as they are.
 *
 * Unlike [SpatialRenderer] it replaces the direct signal, and it lags the input by one block (10.7 ms),
 * or four (43 ms) with the upmixer. The lag stays constant through handoffs, so transitions keep their timing.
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
 * Stereo to 7.1 (without LFE) upmix that pulls instruments apart. In every frequency bin it looks at the last
 * ~50 ms of both channels and splits them in two:
 *
 * - the dominant source, which sits at one pan position. It becomes a single point between two speakers, on an
 *   arc from the center out to the sides, much wider than the ±30° of the original pair;
 * - the rest (reverb, wide pads), which goes to the sides and back. Attacks stay in front, so drums keep punch.
 *
 * It separates by position and pitch, not by instrument: sources mixed to the same spot stay together.
 *
 * Sound below about 140 Hz skips the speakers ([bass]): seven of them would add up at the ears and boom,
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
    private val back = arrayOf(DecorrelatingDelay(503, 149), DecorrelatingDelay(631, 211))
    private val feeds = Array(SPEAKERS) { FloatArray(HOP) }

    /** Left and right low end of the last [process] call, in time with the returned feeds. */
    val bass = Array(2) { FloatArray(HOP) }

    fun reset() {
        for (g in arrayOf(history, overlap)) for (f in g) f.fill(0f)
        for (f in arrayOf(powerL, powerR, cross)) f.fill(0f)
        for (d in back) d.reset()
    }

    /** Takes one [HOP] of stereo and returns one per speaker: FL, FR, FC, SL, SR, BL, BR. Valid until the next call. */
    fun process(stereo: Array<FloatArray>, intensity: Float): Array<FloatArray> {
        for (c in 0..1) {
            history[c].copyInto(history[c], 0, HOP, SIZE)
            stereo[c].copyInto(history[c], SIZE - HOP, 0, HOP)
            for (i in 0 until SIZE) scratch[c][i] = history[c][i] * window[i]
        }
        fft.forward(scratch[0], scratch[1])
        steer(intensity)
        for (pair in 0 until 8 step 2) {
            specRe[pair].copyInto(fft.aRe); specIm[pair].copyInto(fft.aIm)
            specRe[pair + 1].copyInto(fft.bRe); specIm[pair + 1].copyInto(fft.bIm)
            fft.inverse(scratch[0], scratch[1])
            for (c in 0..1) {
                val sum = overlap[pair + c]
                sum.copyInto(sum, 0, HOP, SIZE)
                sum.fill(0f, SIZE - HOP, SIZE)
                for (i in 0 until SIZE) sum[i] += scratch[c][i] * window[i] * OVERLAP_SCALE
                if (pair + c < 5) sum.copyInto(feeds[pair + c], 0, 0, HOP) else if (pair == 6) sum.copyInto(bass[c], 0, 0, HOP)
            }
        }
        for (c in 0..1) for (i in 0 until HOP) feeds[5 + c][i] = back[c].next(feeds[3 + c][i]) * BACK_LEVEL
        return feeds
    }

    private fun steer(intensity: Float) {
        val spread = 0.4f + 0.85f * intensity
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

            val pan = (angle * (4f / PI.toFloat()) - 1f).coerceIn(-1f, 1f) // -1 left, 1 right
            val place = min(1f, abs(pan).pow(0.75f) * spread) // 0 center, FRONT_AT front speaker, 1 side speaker
            val inner = place < FRONT_AT
            val t = (if (inner) place / FRONT_AT else (place - FRONT_AT) / (1f - FRONT_AT)) * (PI.toFloat() / 2f)
            val near = cos(t)
            val far = sin(t)
            val center = if (inner) near else 0f
            val front = if (inner) far else near
            val side = if (inner) 0f else far

            val restLr = lr - srcRe * ul; val restLi = li - srcIm * ul
            val restRr = rr - srcRe * ur; val restRi = ri - srcIm * ur
            val ambience = min(0.95f, AMBIENCE * intensity) * (1f - 0.7f * attack)
            val direct = sqrt(1f - ambience * ambience)
            val onLeft = if (pan < 0f) 1f else 0f
            val onRight = 1f - onLeft
            specRe[0][k] = restLr * direct + srcRe * front * onLeft
            specIm[0][k] = restLi * direct + srcIm * front * onLeft
            specRe[1][k] = restRr * direct + srcRe * front * onRight
            specIm[1][k] = restRi * direct + srcIm * front * onRight
            specRe[2][k] = srcRe * center
            specIm[2][k] = srcIm * center
            specRe[3][k] = restLr * ambience + srcRe * side * onLeft
            specIm[3][k] = restLi * ambience + srcIm * side * onLeft
            specRe[4][k] = restRr * ambience + srcRe * side * onRight
            specIm[4][k] = restRi * ambience + srcIm * side * onRight
        }
    }

    companion object {
        const val SPEAKERS = 7
        private const val HOP = PartitionedConvolver.BLOCK
        private const val SIZE = HOP * 4
        private const val BINS = SIZE / 2 + 1

        /** Blocks between a sound going in and coming out. */
        const val LATENCY_BLOCKS = SIZE / HOP - 1
        private const val OVERLAP_SCALE = 2f * HOP / SIZE
        private const val SMOOTH = 0.2f
        private const val AMBIENCE = 1.2f
        private const val BACK_LEVEL = 0.6f
        private const val FRONT_AT = 0.4f
        private const val CROSSOVER_END = 8f // 188 Hz
        private const val CROSSOVER_WIDTH = 4f // 94 Hz
    }
}

/** A delay followed by a Schroeder all-pass, so the back speakers do not fuse with the sides. */
private class DecorrelatingDelay(delay: Int, allPass: Int) {
    private val line = FloatArray(delay)
    private var at = 0
    private val scramble = AllPass(allPass)

    fun reset() {
        line.fill(0f)
        scramble.reset()
    }

    fun next(x: Float): Float {
        val out = line[at]
        line[at] = x
        at = if (at + 1 == line.size) 0 else at + 1
        return scramble.next(out)
    }
}
