package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The presets rendered by [FocusStage]. They keep the original in place and spread what lies around its center.
 * The figures were chosen by ear at intensity [FocusStage.REFERENCE].
 */
enum class FocusPreset(
    /** How far panned sounds move outwards: 1 leaves them where they are. */
    internal val push: Float,
    /** Share of the ambience that moves to the sides, and its level there. */
    internal val ambience: Float,
    internal val ambienceGain: Float,
    /** Level of what differs between left and right. */
    internal val sideGain: Float,
    /** Level of [SpatialRenderer]'s surrounds and reflections, added on top. */
    internal val roomGain: Float,
    /** Extra level for the center above 180 Hz, where vocals sit. */
    internal val centerGain: Float,
    /** Compression ratio of the tone stage, and how much louder it makes the music. */
    internal val ratio: Float,
    internal val liftDb: Float,
    /** Tone curve in dB at a frequency in Hz. */
    internal val curve: (Double) -> Double,
) : SpatialEngine {
    FOCUS(2.8f, 0.6f, 2.0f, 1.4f, 0.20f, 0f, 2f, 3.5f, ::lively),
    VOCAL(2.8f, 0.6f, 1.8f, 1.26f, 0.08f, 0.5f, 1.8f, 3f, { hz ->
        1.5 * lowShelf(hz, 110.0) - 1.5 * bell(hz, 330.0, 0.8) + 2.2 * bell(hz, 2500.0, 0.9) + 2.5 * highShelf(hz, 8000.0)
    }),
    WIDE(2.8f, 0.8f, 3.0f, 1.8f, 0.35f, 0f, 2f, 3f, ::lively);

    internal val wireName = name.lowercase()
}

private fun lively(hz: Double) =
    4.5 * lowShelf(hz, 110.0) - 1.8 * bell(hz, 380.0, 0.8) + 1.5 * bell(hz, 2800.0, 0.8) + 4.5 * highShelf(hz, 6500.0)

private fun bell(hz: Double, center: Double, octaves: Double) = exp(-0.5 * (log2((hz + 1e-3) / center) / octaves).pow(2))
private fun lowShelf(hz: Double, at: Double) = 1 / (1 + (hz / at).pow(3))
private fun highShelf(hz: Double, at: Double) = 1 / (1 + (at / (hz + 1e-3)).pow(2.5))

/**
 * Pulls instruments apart around an untouched center. In each of [BANDS] perceptual bands it tracks where the
 * dominant sound sits between left and right, then
 *
 * - leaves sounds near the center where they are, and moves panned ones further out;
 * - moves part of the rest (reverb, wide pads) to the sides, through the measured path from ±110° to both ears.
 *
 * Tracking follows sudden changes quickly and steady sounds slowly. The idea of cancelling the dominant sound from
 * the surrounds, with independent and variable steering speed, follows Dolby's public description of Pro Logic II;
 * the method and figures here are our own. Sounds mixed to the same spot stay together.
 *
 * With [tone] on, the same transform also applies three-band compression, a tone curve and a louder level, held
 * below the limit by a look-ahead limiter. Output lags the input by [LATENCY] samples. No allocation in [process].
 */
internal class FocusStage(private val preset: FocusPreset, private val tone: Boolean, private val makeup: Float) : SpatialStage {
    constructor(preset: FocusPreset, tone: Boolean) : this(preset, tone, makeupFor(preset, tone))

    private val fft = PairFft(SIZE)
    private val history = Array(2) { FloatArray(SIZE) }
    private val scratch = Array(2) { FloatArray(SIZE) }
    /** Direct sound, ambience, and the leveled input for the room, as left/right pairs. */
    private val specRe = Array(6) { FloatArray(BINS) }
    private val specIm = Array(6) { FloatArray(BINS) }
    private val overlap = Array(6) { FloatArray(SIZE) }
    private val blocks = Array(6) { FloatArray(BLOCK) }
    private val sides = PartitionedConvolver(SIDES)
    private val sideFeeds = arrayOf(blocks[2], blocks[3])
    private val sideOut = Array(2) { FloatArray(BLOCK) }
    private val room = SpatialRenderer()

    private val bandL = FloatArray(BANDS)
    private val bandR = FloatArray(BANDS)
    private val bandX = FloatArray(BANDS)
    private val powerL = FloatArray(BANDS)
    private val powerR = FloatArray(BANDS)
    private val cross = FloatArray(BANDS)
    /** Per band: what each input channel (second letter) contributes to each output channel (first letter). */
    private val direct = Array(4) { FloatArray(BANDS) }
    private val ambient = Array(4) { FloatArray(BANDS) }
    private val middle = Array(2) { FloatArray(BANDS) }

    private val levels = Array(3) { BandLeveler() }
    private val curve = FloatArray(BINS)
    private var curveStrength = Float.NaN
    private val limiter = LookAheadLimiter()
    private val heardIn = RunningLoudness()
    private val heardOut = RunningLoudness()
    /** Brings the output to the loudness of the input. Starts from a measured guess and follows the song slowly. */
    private var balance = makeup

    private val input = Array(2) { FloatArray(BLOCK) }
    private val output = Array(2) { FloatArray(BLOCK) }
    private var fill = 0

    override val primeSamples = LATENCY + BLOCK

    override fun reset() {
        for (group in arrayOf(history, overlap, input, output)) for (f in group) f.fill(0f)
        for (f in arrayOf(powerL, powerR, cross)) f.fill(0f)
        for (l in levels) l.reset()
        sides.reset()
        room.reset()
        limiter.reset()
        heardIn.reset()
        heardOut.reset()
        balance = makeup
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
                render(level / REFERENCE)
            }
        }
    }

    /** Turns [input] into the next [output]; [strength] 1 is the preset as designed. */
    private fun render(strength: Float) {
        for (c in 0..1) {
            history[c].copyInto(history[c], 0, BLOCK, SIZE)
            input[c].copyInto(history[c], SIZE - BLOCK, 0, BLOCK)
            for (i in 0 until SIZE) scratch[c][i] = history[c][i] * WINDOW[i]
        }
        fft.forward(scratch[0], scratch[1])
        if (tone) shape(strength)
        steer(strength)
        mix(strength)
        for (pair in 0 until 6 step 2) {
            specRe[pair].copyInto(fft.aRe); specIm[pair].copyInto(fft.aIm)
            specRe[pair + 1].copyInto(fft.bRe); specIm[pair + 1].copyInto(fft.bIm)
            fft.inverse(scratch[0], scratch[1])
            for (c in 0..1) {
                val sum = overlap[pair + c]
                sum.copyInto(sum, 0, BLOCK, SIZE)
                sum.fill(0f, SIZE - BLOCK, SIZE)
                for (i in 0 until SIZE) sum[i] += scratch[c][i] * WINDOW[i]
                sum.copyInto(blocks[pair + c], 0, 0, BLOCK)
            }
        }
        sides.process(sideFeeds, sideOut[0], sideOut[1])
        room.renderWet(blocks[4], blocks[5], 0, BLOCK)
        val ambience = preset.ambienceGain
        val roomGain = preset.roomGain * strength
        for (c in 0..1) for (i in 0 until BLOCK) {
            output[c][i] = blocks[c][i] + sideOut[c][i] * ambience + room.wet[c][i] * roomGain
        }
        val before = heardIn.next(input)
        val after = heardOut.next(output)
        if (before > SILENCE && after > SILENCE) {
            val wanted = sqrt(before / after).coerceIn(makeup * 0.5f, makeup * 2f)
            balance += (wanted - balance) * 0.01f
        }
        val gain = if (tone) balance * 10f.pow(preset.liftDb * min(1f, strength) / 20f) else balance
        for (c in 0..1) for (i in 0 until BLOCK) output[c][i] *= gain
        limiter.process(output[0], output[1])
    }

    /** Compression and tone curve, applied to the spectrum before anything is moved. */
    private fun shape(strength: Float) {
        if (abs(strength - curveStrength) > 0.01f || curveStrength.isNaN()) {
            curveStrength = strength
            for (k in 0 until BINS) curve[k] = 10.0.pow(preset.curve(k * HZ_PER_BIN) * strength / 20).toFloat()
        }
        var low = 0f; var mid = 0f; var high = 0f
        for (k in 1 until BINS) {
            val p = fft.aRe[k] * fft.aRe[k] + fft.aIm[k] * fft.aIm[k] + fft.bRe[k] * fft.bRe[k] + fft.bIm[k] * fft.bIm[k]
            low += p * LOW[k] * LOW[k]; mid += p * MID[k] * MID[k]; high += p * HIGH[k] * HIGH[k]
        }
        val amount = (1f - 1f / preset.ratio) * min(1f, strength)
        val gl = levels[0].next(low, amount); val gm = levels[1].next(mid, amount); val gh = levels[2].next(high, amount)
        for (k in 0 until BINS) {
            val g = (gl * LOW[k] + gm * MID[k] + gh * HIGH[k]) * curve[k]
            fft.aRe[k] *= g; fft.aIm[k] *= g; fft.bRe[k] *= g; fft.bIm[k] *= g
        }
    }

    /** Finds the dominant sound of every band and works out the matrices for [mix]. */
    private fun steer(strength: Float) {
        bandL.fill(0f); bandR.fill(0f); bandX.fill(0f)
        for (k in 1 until BINS) {
            val b = BAND[k]
            val hi = BAND_SHARE[k]
            val l = fft.aRe[k] * fft.aRe[k] + fft.aIm[k] * fft.aIm[k]
            val r = fft.bRe[k] * fft.bRe[k] + fft.bIm[k] * fft.bIm[k]
            val x = fft.aRe[k] * fft.bRe[k] + fft.aIm[k] * fft.bIm[k]
            bandL[b] += l * (1f - hi); bandR[b] += r * (1f - hi); bandX[b] += x * (1f - hi)
            bandL[b + 1] += l * hi; bandR[b + 1] += r * hi; bandX[b + 1] += x * hi
        }
        val push = (preset.push - 1f) * strength
        val move = min(0.95f, preset.ambience * strength)
        for (b in 0 until BANDS) {
            val now = bandL[b] + bandR[b]
            val before = powerL[b] + powerR[b] + 1e-12f
            val rise = now / before
            val change = abs(bandL[b] - bandR[b] - (powerL[b] - powerR[b]) * rise) / (now + 1e-12f)
            val speed = (0.10f + 0.5f * change * min(1f, rise)).coerceIn(0.08f, 0.6f)
            powerL[b] += (bandL[b] - powerL[b]) * speed
            powerR[b] += (bandR[b] - powerR[b]) * speed
            cross[b] += (bandX[b] - cross[b]) * speed

            val diff = powerL[b] - powerR[b]
            val sum = powerL[b] + powerR[b] + 1e-12f
            val length = sqrt(diff * diff + 4f * cross[b] * cross[b])
            // Out-of-phase content has no position between the speakers; treat it as ambience.
            val clarity = min(1f, (if (cross[b] < 0f) max(0f, length + 4f * cross[b]) else length) / sum * 1.15f)
            val angle = 0.5f * atan2(2f * cross[b], diff)
            val ul = cos(angle)
            val ur = sin(angle)
            // -1 left, 0 center, 1 right; around the center nothing moves, so vocals hold still.
            val pan = angle * (4f / PI.toFloat()) - 1f
            val outer = sign(pan) * max(0f, abs(pan) - 0.1f) / 0.9f
            val target = (PI.toFloat() / 4f) * (1f + (pan + push * outer).coerceIn(-1.3f, 1.3f))
            val vl = cos(target) * clarity
            val vr = sin(target) * clarity
            val attack = ((rise - 2f) * 0.25f).coerceIn(0f, 1f)
            val away = move * (1f - 0.7f * attack)
            val rll = 1f - ul * ul * clarity; val rlr = -ul * ur * clarity; val rrr = 1f - ur * ur * clarity
            direct[0][b] = vl * ul + rll * (1f - away); direct[1][b] = vl * ur + rlr * (1f - away)
            direct[2][b] = vr * ul + rlr * (1f - away); direct[3][b] = vr * ur + rrr * (1f - away)
            ambient[0][b] = rll * away; ambient[1][b] = rlr * away
            ambient[2][b] = rlr * away; ambient[3][b] = rrr * away
            val shared = max(0f, min(ul, ur)) * clarity
            middle[0][b] = shared * ul; middle[1][b] = shared * ur
        }
    }

    private fun mix(strength: Float) {
        val side = 1f + (preset.sideGain - 1f) * strength
        val center = preset.centerGain * strength
        for (k in 0 until BINS) {
            val lr = fft.aRe[k]; val li = fft.aIm[k]; val rr = fft.bRe[k]; val ri = fft.bIm[k]
            specRe[4][k] = lr; specIm[4][k] = li; specRe[5][k] = rr; specIm[5][k] = ri
            if (k < FIRST_MOVED) { // bass carries no direction and stays as it is
                specRe[0][k] = lr; specIm[0][k] = li; specRe[1][k] = rr; specIm[1][k] = ri
                for (c in 2..3) { specRe[c][k] = 0f; specIm[c][k] = 0f }
                continue
            }
            val b = BAND[k]
            val hi = BAND_SHARE[k]
            fun at(m: FloatArray) = m[b] + (m[b + 1] - m[b]) * hi
            val dll = at(direct[0]); val dlr = at(direct[1]); val drl = at(direct[2]); val drr = at(direct[3])
            val outLr = dll * lr + dlr * rr; val outLi = dll * li + dlr * ri
            val outRr = drl * lr + drr * rr; val outRi = drl * li + drr * ri
            val s = 1f + (side - 1f) * SIDE_PASS[k]
            var midRe = (outLr + outRr) * 0.5f; var midIm = (outLi + outRi) * 0.5f
            val difRe = (outLr - outRr) * 0.5f * s; val difIm = (outLi - outRi) * 0.5f * s
            if (center > 0f) {
                val ml = at(middle[0]) * center * VOICE_PASS[k]; val mr = at(middle[1]) * center * VOICE_PASS[k]
                midRe += ml * lr + mr * rr; midIm += ml * li + mr * ri
            }
            specRe[0][k] = midRe + difRe; specIm[0][k] = midIm + difIm
            specRe[1][k] = midRe - difRe; specIm[1][k] = midIm - difIm
            val all = at(ambient[0]); val alr = at(ambient[1]); val arl = at(ambient[2]); val arr = at(ambient[3])
            specRe[2][k] = all * lr + alr * rr; specIm[2][k] = all * li + alr * ri
            specRe[3][k] = arl * lr + arr * rr; specIm[3][k] = arl * li + arr * ri
        }
    }

    companion object {
        /** Intensity at which a preset sounds as designed. */
        const val REFERENCE = 0.7f
        private const val FULL_BLEND = 4f
        private const val BLOCK = PartitionedConvolver.BLOCK
        private const val SIZE = BLOCK * 2
        private const val BINS = BLOCK + 1
        private const val BANDS = 24
        private const val HZ_PER_BIN = 48_000.0 / SIZE
        private const val FIRST_MOVED = 4 // 188 Hz
        private const val SILENCE = 1e-7f // mean square, about -70 dBFS

        /** Input-to-output delay: one block to collect, one of overlap, and the limiter's look-ahead. */
        const val LATENCY = SIZE + LookAheadLimiter.DELAY

        private val WINDOW = FloatArray(SIZE) { sin(PI * (it + 0.5) / SIZE).toFloat() }
        private val LOW = FloatArray(BINS) { (1 / (1 + (it * HZ_PER_BIN / 160).pow(6))).toFloat() }
        private val HIGH = FloatArray(BINS) { (1 / (1 + (3000 / (it * HZ_PER_BIN + 1e-3)).pow(6))).toFloat() }
        private val MID = FloatArray(BINS) { 1f - LOW[it] - HIGH[it] }
        private val SIDE_PASS = FloatArray(BINS) { (1 - 1 / (1 + (it * HZ_PER_BIN / 140).pow(4))).toFloat() }
        private val VOICE_PASS = FloatArray(BINS) {
            val hz = it * HZ_PER_BIN + 1e-3
            (1 / (1 + (180 / hz).pow(4)) / (1 + (hz / 9000).pow(4))).toFloat()
        }

        /** Every bin lies between band BAND[k] and the next; BAND_SHARE[k] is how close it is to the next. */
        private val BAND = IntArray(BINS)
        private val BAND_SHARE = FloatArray(BINS)

        init {
            fun erb(hz: Double) = 21.4 * log10(1 + 0.00437 * hz)
            val first = erb(2 * HZ_PER_BIN)
            val step = (erb(24_000.0) - first) / (BANDS - 1)
            for (k in 0 until BINS) {
                val at = ((erb(k * HZ_PER_BIN) - first) / step).coerceIn(0.0, BANDS - 1.0)
                BAND[k] = min(at.toInt(), BANDS - 2)
                BAND_SHARE[k] = (at - BAND[k]).toFloat()
            }
        }

        /** From ±110° to both ears, with the tone of the direction evened out. */
        internal val SIDES: HrirSet by lazy {
            HrirSet.raw(checkNotNull(FocusStage::class.java.getResourceAsStream("/mixer-hrtf/sides.wav")) { "missing resource" }.use { it.readBytes() })
        }

        private val makeups = java.util.concurrent.ConcurrentHashMap<Pair<FocusPreset, Boolean>, Float>()

        /** Gain that brings a preset's output to the loudness of its input. Measured once, off the audio thread. */
        internal fun makeupFor(preset: FocusPreset, tone: Boolean): Float = makeups.computeIfAbsent(preset to tone) {
            // A quiet probe, so the limiter stays out of the measurement; the lift is taken back out.
            val stage = FocusStage(preset, tone, 1f)
            val rnd = java.util.Random(1L)
            val state = Array(3) { DoubleArray(3) }
            fun pink(s: DoubleArray): Double {
                val w = rnd.nextGaussian()
                s[0] = 0.99765 * s[0] + w * 0.0990460
                s[1] = 0.96300 * s[1] + w * 0.2965164
                s[2] = 0.57000 * s[2] + w * 1.0526913
                return s[0] + s[1] + s[2] + w * 0.1848
            }
            var before = 0f
            var after = 0f
            val meters = Array(2) { RunningLoudness() }
            for (b in 0 until 400) {
                for (i in 0 until BLOCK) {
                    val shared = pink(state[0])
                    for (c in 0..1) stage.input[c][i] = (0.005 * (shared + 0.45 * pink(state[c + 1]))).toFloat()
                }
                before = meters[0].next(stage.input)
                stage.balance = 1f
                stage.render(1f)
                after = meters[1].next(stage.output)
            }
            val lift = if (tone) 10.0.pow(preset.liftDb / 20.0) else 1.0
            (sqrt(before / after) * lift).toFloat()
        }
    }
}

/** Running loudness of a stereo signal over a few seconds, as mean square. */
private class RunningLoudness {
    private val bass = FloatArray(2)
    private var level = 0f
    private var blocks = 0

    fun reset() {
        bass.fill(0f)
        level = 0f
        blocks = 0
    }

    fun next(signal: Array<FloatArray>): Float {
        var sum = 0f
        for (c in 0..1) {
            var b = bass[c]
            for (x in signal[c]) {
                // A gentle high-pass stands in for the ear's lower sensitivity to bass.
                b += (x - b) * 0.02f
                sum += (x - b) * (x - b)
            }
            bass[c] = b
        }
        blocks++
        level += (sum / (2 * signal[0].size) - level) * max(0.004f, 1f / blocks)
        return level
    }
}

/**
 * Evens out one band: compares it with its own recent loud level, so it works at any volume. Quiet moments come up
 * by at most [MAX_LIFT_DB], loud ones go down.
 */
private class BandLeveler {
    private var reference = Float.NaN
    private var gainDb = 0f
    private var heard = 0

    fun reset() {
        reference = Float.NaN
        gainDb = 0f
        heard = 0
    }

    fun next(power: Float, amount: Float): Float {
        val db = 10f * log10(power + 1e-12f)
        if (db > SILENCE_DB) {
            if (reference.isNaN()) reference = db
            // Settles where the band is louder a quarter of the time. Finds the level fast, then holds it.
            val step = if (heard < 300) { heard++; 0.4f } else 0.06f
            reference += if (db > reference) step * 0.75f else -step * 0.25f
            val target = ((reference - db) * amount).coerceIn(-8f, MAX_LIFT_DB)
            gainDb += (target - gainDb) * if (target < gainDb) 0.35f else 0.06f
        }
        return 10f.pow(gainDb / 20f)
    }

    private companion object {
        const val MAX_LIFT_DB = 5f
        const val SILENCE_DB = -20f // spectral power; about -70 dBFS
    }
}

/**
 * Keeps peaks below [CEILING] by turning down shortly before they arrive. If a loud master would keep it busy all
 * the time, it lowers the overall level instead, which sounds cleaner than constant limiting.
 */
internal class LookAheadLimiter {
    private val delay = Array(2) { FloatArray(DELAY) }
    private val need = FloatArray(PARTS)
    private val lowest = FloatArray(PARTS)
    private var part = 0
    private var release = 1f
    private var gain = 1f
    private var riderDb = 0f
    private var reductionDb = 0f

    fun reset() {
        for (d in delay) d.fill(0f)
        need.fill(1f)
        lowest.fill(1f)
        part = 0
        release = 1f
        gain = 1f
        riderDb = 0f
        reductionDb = 0f
    }

    init { reset() }

    /** Limits a block in place; its length must be a multiple of [PART]. */
    fun process(left: FloatArray, right: FloatArray) {
        val rider = 10f.pow(riderDb / 20f)
        for (at in left.indices step PART) {
            var peak = 0f
            for (i in at until at + PART) {
                left[i] = soften(left[i] * rider)
                right[i] = soften(right[i] * rider)
                peak = max(peak, max(abs(left[i]), abs(right[i])))
            }
            need[part] = if (peak > CEILING) CEILING / peak else 1f
            // The minimum over the window, then its average: the gain glides down and arrives with the peak.
            release = min(need.min(), release + (need.min() - release) * 0.01f)
            lowest[part] = release
            val target = lowest.sum() / PARTS
            val slot = part * PART
            for (j in 0 until PART) {
                val g = gain + (target - gain) * (j + 1) / PART
                val l = delay[0][slot + j]
                val r = delay[1][slot + j]
                delay[0][slot + j] = left[at + j]
                delay[1][slot + j] = right[at + j]
                left[at + j] = l * g
                right[at + j] = r * g
            }
            gain = target
            part = (part + 1) % PARTS
        }
        reductionDb += (20f * log10(gain) - reductionDb) * 0.005f
        if (reductionDb < -1.5f) riderDb = max(-9f, riderDb - 0.02f) else if (reductionDb > -0.7f) riderDb = min(0f, riderDb + 0.002f)
    }

    private fun soften(x: Float): Float {
        val a = abs(x)
        if (a <= KNEE) return x
        return sign(x) * (KNEE + (a - KNEE) / (1f + (a - KNEE) * 0.9f))
    }

    companion object {
        private const val PART = 32
        private const val PARTS = 8
        const val DELAY = PART * PARTS

        /** Where [softLimitSample] starts to bend, so it leaves the result alone. */
        const val CEILING = 0.9f
        private const val KNEE = 0.8f
    }
}
