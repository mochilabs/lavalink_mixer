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
    private const val CENTER_CUT_AT = 0.5
    private const val CENTER_CUT_MIN = 0.35
    private const val CENTER_CUT_MAX = 0.65
    private const val FAST_OUT_END = 0.25
    private const val LONG_CUT_AT = 0.05
    private const val LONG_CUT_END = 0.25
    private const val BEATS_PER_BAR = 4
    private const val LOWPASS_FLOOR_HZ = 220f
    private const val BYPASS_HZ = 20_000f
    private const val HIGHPASS_OUT_HZ = 4_500f
    private const val HIGHPASS_HALF_HZ = 1_000f
    private const val MIN_HZ = 20f
    private const val REVERB_RT60_SEC = 1.0f
    private const val REVERB_TAIL_SEC = 1.2
    private const val ECHO_FEEDBACK = 0.45f
    private const val ECHO_TAIL_CAP_SEC = 4.0
    private const val ECHO_REPEATS = 8.7
    private const val DELAY_FEEDBACK = 0.3f
    private const val DELAY_REPEATS = 5.8
    private const val OUT_END_SEND = 0.75f
    private const val REVERB_OUT_END_START = 0.1
    private const val REVERB_OUT_END_PEAK = 0.45f
    private const val NOISE_PEAK = 0.7f
    private const val NOISE_BARS = 2
    private const val NOISE_MIN_START = 0.4
    private const val NOISE_FALLBACK_LENGTH = 0.6
    private const val NOISE_CUT_SAMPLES = 480
    private const val TAPE_STOP_SAMPLES = 48_000
    private const val RESONANT_Q = 3.0f
    private const val DISTANCE_FLOOR_HZ = 1_500f
    private const val DISTANCE_RT60_SEC = 0.6f
    private const val DISTANCE_TAIL_SEC = 0.8
    private const val DISTANCE_START = 0.1
    private const val DISTANCE_SEND = 0.35f
    private const val ECHO_FREE_DELAY = 17_280 // 360 ms
    private const val ECHO_FREE_FEEDBACK = 0.4f
    private const val ECHO_FREE_REPEATS = 4.0
    private const val ECHO_FREE_LEAD_SAMPLES = 57_600
    private const val TAPE_STOP_MAX_FRACTION = 0.4
    private const val TAPE_STOP_MAX_SAMPLES = 72_000L
    /** The incoming track drops in this far through the stop (the tape is then at a quarter of its speed). */
    private const val TAPE_STOP_ENTRY = 0.75
    private const val REVERB_OUT_END_ENTRY = 0.8
    private const val REVERB_ENTRY_RAMP = 2_400
    private const val ECHO_MIN_DELAY = 4_800
    private const val ECHO_MAX_DELAY = 31_200
    private const val ECHO_FALLBACK_BEAT = 24_000.0

    /** Default swap point per bass-swap mode, as a fraction of F. */
    private fun defaultSwap(eq: EqMode): Double = when (eq) {
        EqMode.CENTER_BASS_SWAP -> 0.485
        EqMode.END_BASS_SWAP -> 0.80
        EqMode.START_BASS_SWAP -> 0.20
        else -> 0.5
    }

    /** True for the modes that pick a bass swap point; the others have no swap, so mid-window stands in for it. */
    private fun hasSwap(eq: EqMode): Boolean =
        eq == EqMode.CENTER_BASS_SWAP || eq == EqMode.END_BASS_SWAP || eq == EqMode.START_BASS_SWAP

    fun swapRampSamples(fadeSamples: Long): Int =
        (fadeSamples * SWAP_RAMP_FRACTION).roundToInt().coerceIn(SWAP_MIN_RAMP, SWAP_MAX_RAMP)

    /** Stop length of the tape stop: one second, or 40% of a short window. */
    private fun tapeStopSamples(f: Long): Long = min(TAPE_STOP_SAMPLES.toLong(), (f * TAPE_STOP_MAX_FRACTION).roundToLong()).coerceAtLeast(1L)

    private fun effectCutSample(fadeSamples: Long, effect: EffectMode): Long? = when (effect) {
        EffectMode.REVERB_CUT_END -> (fadeSamples * CUT_END_REVERB).roundToLong()
        EffectMode.TAPE_STOP -> fadeSamples - tapeStopSamples(fadeSamples)
        else -> if (effect.isTempoDelay && effect.isCutEnd) (fadeSamples * CUT_END_ECHO).roundToLong() else null
    }

    private fun centerCutSample(f: Long, bar: Double?): Long {
        val default = (f * CENTER_CUT_AT).roundToLong()
        if (bar == null || bar <= 0.0) return default
        val snapped = ((default / bar).roundToLong() * bar).roundToLong()
        return if (snapped < (f * CENTER_CUT_MIN).roundToLong() || snapped > (f * CENTER_CUT_MAX).roundToLong()) default else snapped
    }

    /**
     * The one sample where the outgoing dry signal is cut, or null when it plays to the end of the window.
     * A volume cut and a cut-end effect may both ask for one; the earlier wins, and the bass swap,
     * the cut-in, and the effect send all follow it.
     */
    fun outgoingCutSample(fadeSamples: Long, axes: ResolvedAxes, beatPeriodSamples: Double?): Long? {
        val f = fadeSamples
        val bar = (beatPeriodSamples?.takeIf { it > 0.0 } ?: ECHO_FALLBACK_BEAT) * BEATS_PER_BAR
        val last = (f - CUT_RAMP_SAMPLES).coerceAtLeast(1L)
        val volumeCut = when (axes.volume) {
            VolumeMode.FADE_IN_CUT_OUT -> last
            VolumeMode.CENTER_CUT -> centerCutSample(f, beatPeriodSamples?.takeIf { it > 0.0 }?.times(BEATS_PER_BAR))
            VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE ->
                // min first: on a window shorter than two cut ramps, last < f/2 and coerceIn would throw.
                max(min(f - bar.roundToLong(), last), min(f / 2, last))
            else -> null
        }
        val effectCut = effectCutSample(f, axes.effect)
        return if (volumeCut != null && effectCut != null) min(volumeCut, effectCut) else volumeCut ?: effectCut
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
        val preLead = base.preLeadSamples.coerceAtLeast(0L)
        val dryCut = outgoingCutSample(f, axes, beatPeriodSamples)
        val swapRamp = swapRampSamples(f)
        val localSwapHint = swapHint?.let { (it - preLead).coerceAtLeast(0L) }
        val w = swapPoint(f, axes, localSwapHint, beatPeriodSamples, dryCut, swapRamp)
        val list = ArrayList<ParamAutomation>(32)
        addVolume(list, f, axes, w, dryCut, swapRamp)
        addEq(list, f, axes.eq, w, swapRamp)
        addFilter(list, f, axes.filter)
        val effect = addEffect(list, f, axes.effect, beatPeriodSamples, dryCut)
            ?: addNoise(list, f, axes.filter, beatPeriodSamples)
            ?: addDistance(list, f, axes.filter)
        addLateEntry(list, f, axes.effect, dryCut)
        val shifted = if (preLead > 0L) shiftAutomations(list, preLead) else list
        val subDequeueOffset = computeSubDequeueOffset(shifted, preLead, f, axes)
        return base.copy(
            automations = shifted,
            fadeSamples = f,
            preLeadSamples = preLead,
            subDequeueOffsetSamples = subDequeueOffset,
            axes = axes,
            effect = effect,
        )
    }

    private fun shiftAutomations(list: List<ParamAutomation>, offset: Long): List<ParamAutomation> = list.map { a ->
        when (a) {
            is ParamAutomation.VolumeRamp -> a.copy(startSample = a.startSample + offset, endSample = a.endSample + offset)
            is ParamAutomation.FilterCutoff -> a.copy(startSample = a.startSample + offset, endSample = a.endSample + offset)
            is ParamAutomation.EqBandRamp -> a.copy(startSample = a.startSample + offset, endSample = a.endSample + offset)
            is ParamAutomation.EffectSend -> a.copy(startSample = a.startSample + offset, endSample = a.endSample + offset)
            is ParamAutomation.DryCut -> a.copy(atSample = a.atSample + offset)
            is ParamAutomation.CutIn -> a.copy(atSample = a.atSample + offset)
            is ParamAutomation.BassCut -> a.copy(atSample = a.atSample + offset)
        }
    }

    /**
     * Single source of truth for when Deck B PCM begins dequeuing from [SiphonQueue]:
     * the latest incoming [ParamAutomation.CutIn] (e.g. `CENTER_CUT`, `TAPE_STOP`, `REVERB_OUT_END`,
     * `CUT_IN_FADE_OUT`), or `preLead + f / 2` for `FADE_IN_FADE_OUT`, otherwise [preLead].
     */
    private fun computeSubDequeueOffset(
        automations: List<ParamAutomation>,
        preLead: Long,
        f: Long,
        axes: ResolvedAxes,
    ): Long {
        var entry = preLead
        if (axes.volume == VolumeMode.FADE_IN_FADE_OUT) {
            entry = max(entry, preLead + f / 2)
        }
        for (a in automations) {
            if (a is ParamAutomation.CutIn && a.target == TrackTarget.INCOMING && a.atSample > entry) {
                entry = a.atSample
            }
        }
        return entry.coerceIn(preLead, preLead + f)
    }

    /**
     * The effects that end the outgoing track (the tape stop, the reverb that grows to the end of the window) leave
     * the incoming track out until the effect is nearly over, so the effect is heard on its own and the new track
     * then drops in. The incoming track keeps playing silently until then (as with any cut-in), and it takes the
     * level its volume mode has reached by that point. Where several cut-ins exist the latest one wins.
     */
    private fun addLateEntry(out: MutableList<ParamAutomation>, f: Long, effect: EffectMode, dryCut: Long?) {
        val (at, ramp) = when (effect) {
            EffectMode.TAPE_STOP -> {
                val start = (dryCut ?: (f - tapeStopSamples(f))).coerceIn(0L, f - 1)
                val length = min(f - start, TAPE_STOP_MAX_SAMPLES)
                (start + (length * TAPE_STOP_ENTRY).roundToLong()) to CUT_RAMP_SAMPLES
            }
            EffectMode.REVERB_OUT_END -> (f * REVERB_OUT_END_ENTRY).roundToLong() to REVERB_ENTRY_RAMP
            else -> return
        }
        out += ParamAutomation.CutIn(TrackTarget.INCOMING, at.coerceIn(0L, f - 1), ramp.coerceAtMost((f - at).toInt().coerceAtLeast(1)))
    }

    private fun swapPoint(f: Long, axes: ResolvedAxes, hint: Long?, beat: Double?, dryCut: Long?, swapRamp: Int): Long {
        val eq = axes.eq
        val default = (f * defaultSwap(eq)).roundToLong()
        val lo = (f * SWAP_LOW).roundToLong()
        val hi = (f * SWAP_HIGH).roundToLong()
        var w = hint ?: if (beat != null && beat > 0.0) ((default / beat).roundToLong() * beat).roundToLong() else default
        if (w < lo || w > hi) w = default
        if (dryCut != null) w = min(w, dryCut - swapRamp)
        // The outgoing track is gone by FAST_OUT_END, so the incoming bass has to be in by then.
        if (axes.volume == VolumeMode.FADE_IN_FAST_OUT) w = min(w, (f * FAST_OUT_END).roundToLong() - swapRamp)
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
                var c = if (hasSwap(axes.eq)) w else f / 2
                if (dryCut != null) c = min(c, dryCut - swapRamp)
                out += ParamAutomation.CutIn(ib, c.coerceAtLeast(0L))
            }
            VolumeMode.FADE_IN_CUT_OUT, VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE -> {
                val k = (dryCut ?: (f - CUT_RAMP_SAMPLES)).coerceAtLeast(1L)
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ib, 0L, k, 0f, 1f, s)
                out += ParamAutomation.VolumeRamp(ib, k, f, 1f, 1f, lin)
            }
            VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ib, 0L, f / 4, 0f, 1f, s)
                out += ParamAutomation.VolumeRamp(ib, f / 4, f, 1f, 1f, lin)
            }
            VolumeMode.CENTER_CUT -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 1f, lin)
                out += ParamAutomation.VolumeRamp(ib, 0L, f, 1f, 1f, lin)
                out += ParamAutomation.CutIn(ib, (dryCut ?: (f / 2)).coerceAtLeast(0L))
            }
            VolumeMode.LINEAR_CROSSFADE -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f, 1f, 0f, lin)
                out += ParamAutomation.VolumeRamp(ib, 0L, f, 0f, 1f, lin)
            }
            VolumeMode.FADE_IN_FAST_OUT -> {
                out += ParamAutomation.VolumeRamp(ob, 0L, f / 4, 1f, 0f, ep)
                out += ParamAutomation.VolumeRamp(ib, 0L, f, 0f, 1f, s)
            }
        }
        // One outgoing cut, at the earlier of the volume mode's and the effect's cut point.
        if (dryCut != null) out += ParamAutomation.DryCut(dryCut)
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
            EqMode.NONE -> Unit
            EqMode.LONG_BASS_CUT ->
                out += ParamAutomation.EqBandRamp(
                    ob, EqBand.LOW, (f * LONG_CUT_AT).roundToLong(), (f * LONG_CUT_END).roundToLong(), 1f, 0f, ep,
                )
            EqMode.BASS_FADE_OUT -> out += ParamAutomation.EqBandRamp(ob, EqBand.LOW, 0L, f, 1f, 0f, ep)
        }
    }

    private fun sweep(
        out: MutableList<ParamAutomation>, target: TrackTarget, type: FilterType, f: Long, from: Float, to: Float,
        q: Float = PcmBiquadFilter.BUTTERWORTH_Q.toFloat(),
    ) {
        out += ParamAutomation.FilterCutoff(
            target, type, 0L, f,
            from.coerceIn(MIN_HZ, BYPASS_HZ), to.coerceIn(MIN_HZ, BYPASS_HZ),
            logarithmic = true, q = q, holdEnd = true,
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
            FilterMode.HIGHPASS_IN -> sweep(out, ib, FilterType.HIGH_PASS, f, HIGHPASS_OUT_HZ, MIN_HZ)
            FilterMode.HIGHPASS_OUT -> sweep(out, ob, FilterType.HIGH_PASS, f, MIN_HZ, HIGHPASS_OUT_HZ)
            FilterMode.HIGHPASS_HALF_OUT -> sweep(out, ob, FilterType.HIGH_PASS, f, MIN_HZ, HIGHPASS_HALF_HZ)
            FilterMode.HIGHPASS_IN_HIGHPASS_OUT -> {
                sweep(out, ob, FilterType.HIGH_PASS, f, MIN_HZ, HIGHPASS_OUT_HZ)
                sweep(out, ib, FilterType.HIGH_PASS, f, HIGHPASS_OUT_HZ, MIN_HZ)
            }
            FilterMode.NOISE_OUT_END -> sweep(out, ob, FilterType.HIGH_PASS, f, MIN_HZ, HIGHPASS_HALF_HZ)
            FilterMode.RESONANT_LOWPASS_OUT -> sweep(out, ob, FilterType.LOW_PASS, f, BYPASS_HZ, LOWPASS_FLOOR_HZ, RESONANT_Q)
            FilterMode.DISTANCE_OUT -> sweep(out, ob, FilterType.LOW_PASS, f, BYPASS_HZ, DISTANCE_FLOOR_HZ)
            FilterMode.HIGHPASS_IN_LOWPASS_OUT -> {
                sweep(out, ob, FilterType.LOW_PASS, f, BYPASS_HZ, LOWPASS_FLOOR_HZ)
                sweep(out, ib, FilterType.HIGH_PASS, f, HIGHPASS_OUT_HZ, MIN_HZ)
            }
        }
    }

    private fun send(
        out: MutableList<ParamAutomation>, f: Long, a: Double, z: Double, from: Float, to: Float,
        curve: RampCurve = RampCurve.LINEAR,
    ) {
        out += ParamAutomation.EffectSend((f * a).roundToLong(), (f * z).roundToLong(), from, to, curve)
    }

    /** Where a cut-end effect's send peaks: its own point, or earlier when the volume mode cuts first. */
    private fun sendEnd(f: Long, dryCut: Long?, own: Double): Double =
        if (dryCut == null) own else min(own, dryCut.toDouble() / f.toDouble())

    private fun addEffect(
        out: MutableList<ParamAutomation>, f: Long, effect: EffectMode, beat: Double?, dryCut: Long?,
    ): EffectParams? {
        val reverbTail = (REVERB_TAIL_SEC * SAMPLE_RATE).toInt()
        return when (effect) {
            EffectMode.NONE -> null
            EffectMode.REVERB_OUT_CENTER -> {
                send(out, f, 0.3, 0.5, 0f, 0.7f)
                send(out, f, 0.5, 0.7, 0.7f, 0f)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.REVERB_CUT_END -> {
                val end = sendEnd(f, dryCut, CUT_END_REVERB)
                send(out, f, end * 0.55 / CUT_END_REVERB, end, 0f, 0.85f)
                send(out, f, end, min(end + 0.02, 1.0), 0.85f, 0f)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.REVERB_OUT_END -> {
                // The send is taken before the fader and the reverb gain is high, so a late linear ramp to 0.75 was
                // heard only after the outgoing track had faded, as a loud wash over the incoming one. Start early and
                // front-load the rise so the reverb builds while the outgoing track is still audible, and peak lower.
                send(out, f, REVERB_OUT_END_START, 1.0, 0f, REVERB_OUT_END_PEAK, RampCurve.EQUAL_POWER)
                EffectParams(EffectType.REVERB, 0, 0f, REVERB_RT60_SEC, reverbTail)
            }
            EffectMode.TAPE_STOP -> tapeStop(out, f, dryCut)
            EffectMode.ECHO_FREE_OUT_END -> freeEcho(out, f)
            else -> tempoDelay(out, f, effect, beat, dryCut)
        }
    }

    /**
     * The stop starts where the outgoing dry signal is cut: the send crosses from 0 to 1 inside the cut ramp, so the
     * dry fade-out and the stop's fade-in meet, and the stop then runs to the end of the window (at most 1.5 s).
     */
    private fun tapeStop(out: MutableList<ParamAutomation>, f: Long, dryCut: Long?): EffectParams {
        val start = (dryCut ?: (f - tapeStopSamples(f))).coerceIn(0L, f - 1)
        val length = min(f - start, TAPE_STOP_MAX_SAMPLES).coerceAtLeast(1L)
        out += ParamAutomation.EffectSend(start, min(start + CUT_RAMP_SAMPLES, f), 0f, 1f, RampCurve.LINEAR)
        return EffectParams(EffectType.TAPE_STOP, length.toInt(), 0f, 0f, TapeStop.FADE_SAMPLES)
    }

    /**
     * The noise riser of `noiseOutEnd`: it grows over the last two bars (one bar, or the last 60% of the
     * window, when two do not fit) and drops to zero over 10 ms at the end of the window. It borrows the
     * recipe's effect slot, which the selector keeps free of other effects in this mode.
     */
    private fun addNoise(out: MutableList<ParamAutomation>, f: Long, filter: FilterMode, beat: Double?): EffectParams? {
        if (filter != FilterMode.NOISE_OUT_END) return null
        val bar = (beat?.takeIf { it > 0.0 } ?: ECHO_FALLBACK_BEAT) * BEATS_PER_BAR
        var length = NOISE_BARS * bar
        if (f - length < f * NOISE_MIN_START) length = bar
        if (f - length < f * NOISE_MIN_START) length = f * NOISE_FALLBACK_LENGTH
        val start = (f - length.roundToLong()).coerceIn(0L, (f - NOISE_CUT_SAMPLES - 1).coerceAtLeast(0L))
        val peak = (f - NOISE_CUT_SAMPLES).coerceIn(start, f)
        out += ParamAutomation.EffectSend(start, peak, 0f, NOISE_PEAK, RampCurve.LINEAR)
        out += ParamAutomation.EffectSend(peak, f, NOISE_PEAK, 0f, RampCurve.LINEAR)
        return EffectParams(EffectType.NOISE, 0, 0f, 0f, NoiseSweep.FADE_SAMPLES)
    }

    /** A fixed 360 ms echo that rises over the last 1.2 s; it needs no beat grid and rings on after the window. */
    private fun freeEcho(out: MutableList<ParamAutomation>, f: Long): EffectParams {
        val start = (1.0 - ECHO_FREE_LEAD_SAMPLES.toDouble() / f.toDouble()).coerceIn(0.3, 0.9)
        send(out, f, start, 1.0, 0f, OUT_END_SEND)
        val tail = min(ECHO_FREE_REPEATS * ECHO_FREE_DELAY, ECHO_TAIL_CAP_SEC * SAMPLE_RATE).toInt()
        return EffectParams(EffectType.ECHO, ECHO_FREE_DELAY, ECHO_FREE_FEEDBACK, 0f, tail)
    }

    /**
     * The reverb half of `distanceOut`: a short, quiet reverb on the low-passed outgoing track, so it sounds like
     * moving away rather than like a hall. It borrows the recipe's effect slot, which the selector keeps free here.
     */
    private fun addDistance(out: MutableList<ParamAutomation>, f: Long, filter: FilterMode): EffectParams? {
        if (filter != FilterMode.DISTANCE_OUT) return null
        send(out, f, DISTANCE_START, 1.0, 0f, DISTANCE_SEND)
        return EffectParams(EffectType.REVERB, 0, 0f, DISTANCE_RT60_SEC, (DISTANCE_TAIL_SEC * SAMPLE_RATE).toInt())
    }

    /** Echo (feedback 0.45, filtered loop) or delay (feedback 0.3, open loop) at a fraction of the beat. */
    private fun tempoDelay(
        out: MutableList<ParamAutomation>, f: Long, effect: EffectMode, beat: Double?, dryCut: Long?,
    ): EffectParams {
        val beatSamples = beat?.takeIf { it > 0.0 } ?: ECHO_FALLBACK_BEAT
        val delay = (beatSamples * effect.beatFraction).roundToInt().coerceIn(ECHO_MIN_DELAY, ECHO_MAX_DELAY)
        if (effect.isCutEnd) {
            val end = sendEnd(f, dryCut, CUT_END_ECHO)
            val start = (1.0 - 2.0 * beatSamples / f.toDouble()).coerceIn(0.0, max(end - 0.02, 0.0))
            send(out, f, start, end, 0f, 0.85f)
            send(out, f, end, min(end + 0.02, 1.0), 0.85f, 0f)
        } else {
            // The dry signal fades with the volume mode; the send rises over the last three beats and the tail rings on.
            val start = (1.0 - 3.0 * beatSamples / f.toDouble()).coerceIn(0.0, 0.9)
            send(out, f, start, 1.0, 0f, OUT_END_SEND)
        }
        val delayMode = effect.family == EffectFamily.DELAY
        val feedback = if (delayMode) DELAY_FEEDBACK else ECHO_FEEDBACK
        val repeats = if (delayMode) DELAY_REPEATS else ECHO_REPEATS
        val tail = min(repeats * delay, ECHO_TAIL_CAP_SEC * SAMPLE_RATE).toInt()
        return EffectParams(EffectType.ECHO, delay, feedback, 0f, max(tail, delay), loopFilter = !delayMode)
    }
}
