package io.github.mochilabs.mixer

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Turns a window decision from the adaptive planner (or [TrimTransition]) plus
 * four chosen axes into the automations the automix chain executes.
 *
 * Every number lives in the tables below so tuning by ear touches one file.
 * Positions are fractions of the fade length F; samples are recipe-relative at
 * 48 kHz. The base recipe keeps its strategy, sync, reason, and total length;
 * only the automations and the automix metadata are replaced.
 */
internal object AutomixRecipeBuilder {
    private const val SAMPLE_RATE = 48_000
    private const val CUT_END_REVERB = 0.85
    private const val CUT_END_ECHO = 0.88
    private const val SWAP_MIN_RAMP = 720
    private const val SWAP_MAX_RAMP = 9_600
    private const val SWAP_RAMP_FRACTION = 0.03
    private const val QUICK_CUT_AT = 0.05
    private const val QUICK_CUT_RAMP = 384
    private const val SWAP_LOW = 0.1
    private const val SWAP_HIGH = 0.9
    private const val LOWPASS_FLOOR_HZ = 220f
    private const val BYPASS_HZ = 20_000f
    private const val HIGHPASS_OUT_HZ = 4_500f
    private const val MIN_HZ = 20f
    private const val REVERB_RT60_SEC = 2.0f
    private const val REVERB_TAIL_SEC = 2.5
    private const val ECHO_FEEDBACK = 0.45f
    private const val ECHO_TAIL_CAP_SEC = 4.0
    private const val ECHO_REPEATS = 8.7
    private const val ECHO_MIN_DELAY = 4_800
    private const val ECHO_MAX_DELAY = 31_200
    private const val ECHO_FALLBACK_BEAT = 24_000.0

    /** Default swap point per bass-swap mode, as a fraction of F. */
    private fun defaultSwap(eq: EqMode): Double = when (eq) {
        EqMode.CENTER_BASS_SWAP -> 0.485
        EqMode.END_BASS_SWAP -> 0.80
        EqMode.START_BASS_SWAP -> 0.20
        EqMode.THREE_BAND_FADE, EqMode.QUICK_BASS_CUT -> 0.5
    }

    fun swapRampSamples(fadeSamples: Long): Int =
        (fadeSamples * SWAP_RAMP_FRACTION).roundToInt().coerceIn(SWAP_MIN_RAMP, SWAP_MAX_RAMP)

    /** Sample where the outgoing dry signal is cut for `*CutEnd` effects, else null. */
    fun dryCutSample(fadeSamples: Long, effect: EffectMode): Long? = when (effect) {
        EffectMode.REVERB_CUT_END -> (fadeSamples * CUT_END_REVERB).roundToLong()
        EffectMode.ECHO_HALF_CUT_END -> (fadeSamples * CUT_END_ECHO).roundToLong()
        else -> null
    }

    /**
     * @param swapHint recipe-relative sample of the bass swap the planner chose (phrase or bar line), if any.
     * @param beatPeriodSamples outgoing beat length, used to snap the swap point and to size the echo; null without a grid.
     */
    fun build(
        base: TransitionRecipe,
        fadeSamples: Long,
        axes: ResolvedAxes,
        swapHint: Long?,
        beatPeriodSamples: Double?,
    ): TransitionRecipe {
        val f = fadeSamples.coerceAtLeast(1L)
        val dryCut = dryCutSample(f, axes.effect)
        val swapRamp = swapRampSamples(f)
        val w = swapPoint(f, axes.eq, swapHint, beatPeriodSamples, dryCut, swapRamp)
        val list = ArrayList<ParamAutomation>(32)
        addVolume(list, f, axes, w, dryCut, swapRamp)
        addEq(list, f, axes.eq, w, swapRamp)
        addFilter(list, f, axes.filter)
        val effect = addEffect(list, f, axes.effect, beatPeriodSamples)
        return base.copy(
            automations = list,
            fadeSamples = f,
            axes = axes,
            effect = effect,
        )
    }

    private fun swapPoint(f: Long, eq: EqMode, hint: Long?, beat: Double?, dryCut: Long?, swapRamp: Int): Long {
        val default = (f * defaultSwap(eq)).roundToLong()
        val lo = (f * SWAP_LOW).roundToLong()
        val hi = (f * SWAP_HIGH).roundToLong()
        var w = hint ?: if (beat != null && beat > 0.0) ((default / beat).roundToLong() * beat).roundToLong() else default
        if (w < lo || w > hi) w = default
        if (dryCut != null) w = min(w, dryCut - swapRamp)
        return w.coerceAtLeast(0L)
    }

    private fun addVolume(
        out: MutableList<ParamAutomation>, f: Long, axes: ResolvedAxes, w: Long, dryCut: Long?, swapRamp: Int,
    ) {
        val ob = TrackTarget.OUTGOING
        val ib = TrackTarget.INCOMING
        val s = RampCurve.S_CURVE
        val ep = RampCurve.EQUAL_POWER
        val lin = RampCurve.LINEAR
        val threeBand = axes.eq == EqMode.THREE_BAND_FADE
        when (axes.volume) {
            VolumeMode.SMOOTH_CROSSFADE -> if (threeBand) {
                // The bands carry most of the exchange; the faders only move in the outer thirds.
                out += ParamAutomation.VolumeRamp(ob, 0L, 2 * f / 3, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ob, 2 * f / 3, f, 1f, 0f, ep)
                out += ParamAutomation.VolumeRamp(ib, 0L, f / 3, 0f, 1f, ep)
                out += ParamAutomation.VolumeRamp(ib, f / 3, f, 1f, 1f, lin)
            } else {
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 0f, s)
                out += ParamAutomation.VolumeRamp(ib, 0L, f, 0f, 1f, s)
            }
            VolumeMode.OVERLAP -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f * 3 / 4, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ob, f * 3 / 4, f, 1f, 0f, s)
                out += ParamAutomation.VolumeRamp(ib, 0L, f / 4, 0f, 1f, s)
                out += ParamAutomation.VolumeRamp(ib, f / 4, f, 1f, 1f, lin)
            }
            VolumeMode.FADE_IN_FADE_OUT -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f / 2, 1f, 0f, ep)
                out += ParamAutomation.VolumeRamp(ib, 0L, f / 2, 0f, 0f, lin)
                out += ParamAutomation.VolumeRamp(ib, f / 2, f, 0f, 1f, ep)
            }
            VolumeMode.CUT_IN_FADE_OUT -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 0f, s)
                out += ParamAutomation.VolumeRamp(ib, 0L, f, 1f, 1f, lin)
                // The cut-in lines up with the bass swap (or the effect cut) so unsynced tracks do not
                // sit on top of each other for the whole window.
                var c = if (axes.eq == EqMode.QUICK_BASS_CUT || threeBand) f / 2 else w
                if (dryCut != null) c = min(c, dryCut - swapRamp)
                out += ParamAutomation.CutIn(ib, c.coerceAtLeast(0L))
            }
            VolumeMode.FADE_IN_CUT_OUT -> {
                val k = (dryCut ?: (f - CUT_RAMP_SAMPLES)).coerceAtLeast(1L)
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ib, 0L, k, 0f, 1f, s)
                out += ParamAutomation.VolumeRamp(ib, k, f, 1f, 1f, lin)
            }
        }
        // One outgoing cut: at the effect's dry-cut point for *CutEnd effects (fadeInCutOut's k is the same
        // point), otherwise only fadeInCutOut cuts, just before the window ends.
        if (dryCut != null) {
            out += ParamAutomation.DryCut(dryCut)
        } else if (axes.volume == VolumeMode.FADE_IN_CUT_OUT) {
            out += ParamAutomation.DryCut((f - CUT_RAMP_SAMPLES).coerceAtLeast(1L))
        }
    }

    private fun addEq(out: MutableList<ParamAutomation>, f: Long, eq: EqMode, w: Long, swapRamp: Int) {
        val ob = TrackTarget.OUTGOING
        val ib = TrackTarget.INCOMING
        val ep = RampCurve.EQUAL_POWER
        when (eq) {
            EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.START_BASS_SWAP -> {
                val end = min(w + swapRamp, f)
                out += ParamAutomation.EqBandRamp(ob, EqBand.LOW, w, end, 1f, 0f, ep)
                out += ParamAutomation.EqBandRamp(ib, EqBand.LOW, 0L, w, 0f, 0f, RampCurve.LINEAR)
                out += ParamAutomation.EqBandRamp(ib, EqBand.LOW, w, end, 0f, 1f, ep)
            }
            EqMode.THREE_BAND_FADE -> {
                fun frac(x: Double) = (f * x).roundToLong()
                fun outBand(b: EqBand, a: Double, z: Double) {
                    out += ParamAutomation.EqBandRamp(ob, b, frac(a), frac(z), 1f, 0f, ep)
                }
                fun inBand(b: EqBand, a: Double, z: Double) {
                    if (a > 0.0) out += ParamAutomation.EqBandRamp(ib, b, 0L, frac(a), 0f, 0f, RampCurve.LINEAR)
                    out += ParamAutomation.EqBandRamp(ib, b, frac(a), frac(z), 0f, 1f, ep)
                }
                outBand(EqBand.HIGH, 0.0, 0.65); outBand(EqBand.MID, 0.2, 0.85); outBand(EqBand.LOW, 0.35, 0.7)
                inBand(EqBand.HIGH, 0.0, 0.5); inBand(EqBand.MID, 0.15, 0.75); inBand(EqBand.LOW, 0.35, 0.85)
            }
            EqMode.QUICK_BASS_CUT -> {
                val at = (f * QUICK_CUT_AT).roundToLong()
                out += ParamAutomation.EqBandRamp(ob, EqBand.LOW, at, min(at + QUICK_CUT_RAMP, f), 1f, 0f, ep)
            }
        }
    }

    private fun sweep(
        out: MutableList<ParamAutomation>, target: TrackTarget, type: FilterType, f: Long, from: Float, to: Float,
    ) {
        out += ParamAutomation.FilterCutoff(
            target, type, 0L, f,
            from.coerceIn(MIN_HZ, BYPASS_HZ), to.coerceIn(MIN_HZ, BYPASS_HZ),
            logarithmic = true, holdEnd = true,
        )
    }

    private fun addFilter(out: MutableList<ParamAutomation>, f: Long, filter: FilterMode) {
        val ob = TrackTarget.OUTGOING
        val ib = TrackTarget.INCOMING
        when (filter) {
            FilterMode.NONE -> Unit
            FilterMode.LOWPASS_OUT -> sweep(out, ob, FilterType.LOW_PASS, f, BYPASS_HZ, LOWPASS_FLOOR_HZ)
            FilterMode.LOWPASS_IN -> sweep(out, ib, FilterType.LOW_PASS, f, LOWPASS_FLOOR_HZ, BYPASS_HZ)
            FilterMode.LOWPASS_IN_LOWPASS_OUT -> {
                sweep(out, ob, FilterType.LOW_PASS, f, BYPASS_HZ, LOWPASS_FLOOR_HZ)
                sweep(out, ib, FilterType.LOW_PASS, f, LOWPASS_FLOOR_HZ, BYPASS_HZ)
            }
            FilterMode.LOWPASS_IN_HIGHPASS_OUT -> {
                sweep(out, ob, FilterType.HIGH_PASS, f, MIN_HZ, HIGHPASS_OUT_HZ)
                sweep(out, ib, FilterType.LOW_PASS, f, LOWPASS_FLOOR_HZ, BYPASS_HZ)
            }
        }
    }

    private fun send(out: MutableList<ParamAutomation>, f: Long, a: Double, z: Double, from: Float, to: Float) {
        out += ParamAutomation.EffectSend((f * a).roundToLong(), (f * z).roundToLong(), from, to, RampCurve.LINEAR)
    }

    private fun addEffect(out: MutableList<ParamAutomation>, f: Long, effect: EffectMode, beat: Double?): EffectParams? {
        val reverbTail = (REVERB_TAIL_SEC * SAMPLE_RATE).toInt()
        return when (effect) {
            EffectMode.NONE -> null
            EffectMode.REVERB_OUT_CENTER -> {
                send(out, f, 0.3, 0.5, 0f, 0.7f)
                send(out, f, 0.5, 0.7, 0.7f, 0f)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.REVERB_CUT_END -> {
                send(out, f, 0.55, 0.85, 0f, 0.85f)
                send(out, f, 0.85, 0.87, 0.85f, 0f)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.REVERB_OUT_END -> {
                send(out, f, 0.3, 1.0, 0f, 0.75f)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.ECHO_HALF_CUT_END -> {
                val beatSamples = beat?.takeIf { it > 0.0 } ?: ECHO_FALLBACK_BEAT
                val delay = (beatSamples / 2.0).roundToInt().coerceIn(ECHO_MIN_DELAY, ECHO_MAX_DELAY)
                val start = (1.0 - 2.0 * beatSamples / f.toDouble()).coerceIn(0.0, 0.86)
                send(out, f, start, 0.88, 0f, 0.85f)
                send(out, f, 0.88, 0.9, 0.85f, 0f)
                val tail = min(ECHO_REPEATS * delay, ECHO_TAIL_CAP_SEC * SAMPLE_RATE).toInt()
                EffectParams(EffectType.ECHO_HALF, delay, ECHO_FEEDBACK, 0f, max(tail, delay))
            }
        }
    }
}
