package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class TrackTarget {
    OUTGOING,
    INCOMING,
}

/** Shape of a volume ramp. [wireName] is the REST spelling. */
enum class RampCurve(val wireName: String) {
    /** Gain changes at a constant rate; the summed level dips about 3 dB mid-fade. */
    LINEAR("linear"),
    /** Constant total power: both tracks stay loud for most of the fade. */
    EQUAL_POWER("equalPower"),
    /** Smoothstep: each track stays near its start level longer, so the loud overlap is shortest. */
    S_CURVE("sCurve");

    /** Gain at [progress] (0..1) of a ramp from [from] to [to]. */
    fun gain(from: Float, to: Float, progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return when (this) {
            LINEAR -> from + (to - from) * p
            EQUAL_POWER -> if (from > to) {
                to + (from - to) * cos(p * PI.toFloat() * 0.5f)
            } else {
                from + (to - from) * sin(p * PI.toFloat() * 0.5f)
            }
            S_CURVE -> from + (to - from) * (p * p * (3f - 2f * p))
        }
    }

    companion object {
        /** Accepts any case and ignores separators, so `equalPower`, `equal-power`, and `EQUAL_POWER` all match. */
        fun fromWire(raw: String): RampCurve? {
            val key = raw.filter { it.isLetterOrDigit() }.lowercase()
            return entries.firstOrNull { it.name.filter { c -> c.isLetterOrDigit() }.lowercase() == key }
        }
    }
}

enum class FilterType {
    HIGH_PASS,
    LOW_PASS,
}

enum class TransitionStrategy {
    PHRASE_MATCHED_BASS_SWAP,
    SHORT_BASS_SWAP,
    BEATMATCHED_BLEND,
    DOWNBEAT_CUT,
    DEGRADED_FILTER_SWEEP,
    ABSOLUTE_FALLBACK,
}

sealed interface ParamAutomation {
    data class VolumeRamp(
        val target: TrackTarget,
        val startSample: Long,
        val endSample: Long,
        val fromGain: Float,
        val toGain: Float,
        val curve: RampCurve = RampCurve.EQUAL_POWER,
    ) : ParamAutomation

    data class FilterCutoff(
        val target: TrackTarget,
        val type: FilterType,
        val startSample: Long,
        val endSample: Long,
        val startHz: Float,
        val endHz: Float,
        /** Interpolate in log-frequency, which sweeps evenly to the ear. */
        val logarithmic: Boolean = false,
        val q: Float = 0.70710677f,
        /** Keep [endHz] after [endSample] instead of dropping the filter. */
        val holdEnd: Boolean = false,
    ) : ParamAutomation

    /** Gain ramp of one EQ band of [target]; 1 before the first ramp. */
    data class EqBandRamp(
        val target: TrackTarget,
        val band: EqBand,
        val startSample: Long,
        val endSample: Long,
        val fromGain: Float,
        val toGain: Float,
        val curve: RampCurve = RampCurve.EQUAL_POWER,
    ) : ParamAutomation

    /** Send level of the outgoing (pre-fader) signal into the effect bus. */
    data class EffectSend(
        val startSample: Long,
        val endSample: Long,
        val fromGain: Float,
        val toGain: Float,
        val curve: RampCurve = RampCurve.LINEAR,
    ) : ParamAutomation

    /** Cuts the outgoing dry signal to silence at [atSample]; the wet tail keeps ringing. */
    data class DryCut(
        val atSample: Long,
        val rampSamples: Int = CUT_RAMP_SAMPLES,
    ) : ParamAutomation

    /** Opens [target] from silence at [atSample] with a short linear ramp. */
    data class CutIn(
        val target: TrackTarget,
        val atSample: Long,
        val rampSamples: Int = CUT_RAMP_SAMPLES,
    ) : ParamAutomation

    data class BassCut(
        val target: TrackTarget,
        val atSample: Long,
        val muteLow: Boolean,
        val rampSamples: Int = 720, // 15ms @ 48kHz
        /** The low band is already muted before [atSample] (the target enters with its bass held back). */
        val initiallyMuted: Boolean = false,
    ) : ParamAutomation
}

/** 10 ms at 48 kHz: long enough to avoid a click, short enough to read as a cut. */
const val CUT_RAMP_SAMPLES: Int = 480

data class BeatSyncConfig(
    val enabled: Boolean,
    val targetBpm: Float,
    val rateRatio: Float = 1.0f,
    /** Start of Zone 1 (Mix Window open) in main-track sample coordinates. */
    val startSample: Long = 0L,
    /** End of Zone 3 (mainPlayer handoff) in main-track sample coordinates. */
    val handoffSample: Long = 0L,
    val incomingStartSample: Long = 0L,
    val recoverySamples: Long = 0L,
    /** Start of Zone 2 (Deck B dequeue & beat-snap anchor) in main-track sample coordinates. */
    val bStartSample: Long = startSample,
    /** End of Zone 2 (Deck A dry gain reaches 0) in main-track sample coordinates. */
    val aEndSample: Long = (handoffSample - recoverySamples).coerceAtLeast(bStartSample),
) {
    val preLeadSamples: Long get() = (bStartSample - startSample).coerceAtLeast(0L)
    val overlapSamples: Long get() = (aEndSample - bStartSample).coerceAtLeast(0L)
    val postTailSamples: Long get() = (handoffSample - aEndSample).coerceAtLeast(0L)
}

data class TransitionRecipe(
    val strategy: TransitionStrategy,
    val totalSamples: Long,
    val sync: BeatSyncConfig,
    val automations: List<ParamAutomation> = emptyList(),
    val reason: String = strategy.name.lowercase(),
    /** Length of the two-track overlap (Zone 2); equals [totalSamples] unless set. */
    val fadeSamples: Long = totalSamples,
    /** Length of Zone 1 (Pre-Lead before Deck B dequeue); recipe-relative start of Zone 2. */
    val preLeadSamples: Long = 0L,
    /**
     * Recipe-relative sample where [CrossfadeEngine.takeSub] begins dequeuing Deck B from [SiphonQueue].
     * Equals [preLeadSamples] for normal overlaps, or the incoming entry point for delayed-entry modes
     * (e.g. `CENTER_CUT`, `FADE_IN_FADE_OUT`, `TAPE_STOP`, `REVERB_OUT_END`) so Deck B's opening is never discarded.
     */
    val subDequeueOffsetSamples: Long = preLeadSamples,
    /** Non-null selects the automix chain processor; null keeps the simple mix path untouched. */
    val axes: ResolvedAxes? = null,
    /** Axes shown to clients when they differ from what [axes] executes (downbeat cut). */
    val reportedAxes: ResolvedAxes? = null,
    val effect: EffectParams? = null,
) {
    /** Recipe-relative sample where Zone 2 ends and Deck A dry reaches 0. */
    val aEndRecipeSample: Long get() = preLeadSamples + fadeSamples
    val volumeRamps: List<ParamAutomation.VolumeRamp> = automations.filterIsInstance<ParamAutomation.VolumeRamp>()
    val bassCuts: List<ParamAutomation.BassCut> = automations.filterIsInstance<ParamAutomation.BassCut>()
    val filterSweeps: List<ParamAutomation.FilterCutoff> = automations.filterIsInstance<ParamAutomation.FilterCutoff>()
    val hasBassCuts: Boolean get() = bassCuts.isNotEmpty()

    // Typed copies so the audio thread never iterates or boxes while looking up.
    private val eqRamps: List<ParamAutomation.EqBandRamp> = automations.filterIsInstance<ParamAutomation.EqBandRamp>()
    private val effectSends: List<ParamAutomation.EffectSend> = automations.filterIsInstance<ParamAutomation.EffectSend>()
    private val dryCuts: List<ParamAutomation.DryCut> = automations.filterIsInstance<ParamAutomation.DryCut>()
    private val cutIns: List<ParamAutomation.CutIn> = automations.filterIsInstance<ParamAutomation.CutIn>()

    /** Replaces the curve of the equal-power fade ramps; the filter-sweep fallback keeps its linear ramps. */
    fun withFadeCurve(curve: RampCurve): TransitionRecipe {
        if (curve == RampCurve.EQUAL_POWER) return this
        return copy(automations = automations.map {
            if (it is ParamAutomation.VolumeRamp && it.curve == RampCurve.EQUAL_POWER) it.copy(curve = curve) else it
        })
    }

    fun gainAt(target: TrackTarget, currentSample: Long, defaultGain: Float): Float {
        var activeRamp: ParamAutomation.VolumeRamp? = null
        var pastRamp: ParamAutomation.VolumeRamp? = null
        for (i in volumeRamps.indices) {
            val r = volumeRamps[i]
            if (r.target == target) {
                if (currentSample in r.startSample..r.endSample) {
                    activeRamp = r
                } else if (currentSample > r.endSample) {
                    pastRamp = r
                }
            }
        }
        if (activeRamp != null) {
            val span = (activeRamp.endSample - activeRamp.startSample).coerceAtLeast(1L)
            val progress = ((currentSample - activeRamp.startSample).toDouble() / span.toDouble()).coerceIn(0.0, 1.0).toFloat()
            return activeRamp.curve.gain(activeRamp.fromGain, activeRamp.toGain, progress)
        }
        return pastRamp?.toGain ?: defaultGain
    }

    fun bassGainAt(target: TrackTarget, currentSample: Long): Float {
        var activeCut: ParamAutomation.BassCut? = null
        for (i in bassCuts.indices) {
            val c = bassCuts[i]
            if (c.target == target && currentSample >= c.atSample) {
                if (activeCut == null || c.atSample >= activeCut.atSample) {
                    activeCut = c
                }
            }
        }
        val cut = activeCut ?: run {
            for (i in bassCuts.indices) {
                val c = bassCuts[i]
                if (c.target == target && c.initiallyMuted && currentSample < c.atSample) return 0.0f
            }
            return 1.0f
        }
        val elapsed = currentSample - cut.atSample
        val ramp = cut.rampSamples.coerceAtLeast(1)
        if (elapsed >= ramp) {
            return if (cut.muteLow) 0.0f else 1.0f
        }
        val progress = (elapsed.toDouble() / ramp.toDouble()).coerceIn(0.0, 1.0).toFloat()
        return if (cut.muteLow) {
            cos(progress * Math.PI.toFloat() * 0.5f)
        } else {
            sin(progress * Math.PI.toFloat() * 0.5f)
        }
    }

    fun isBassMutedAt(target: TrackTarget, currentSample: Long): Boolean {
        return bassGainAt(target, currentSample) < 0.5f
    }

    fun filterCutoffAt(target: TrackTarget, currentSample: Long): Float? {
        var activeSweep: ParamAutomation.FilterCutoff? = null
        for (i in filterSweeps.indices) {
            val s = filterSweeps[i]
            if (s.target == target && currentSample in s.startSample..s.endSample) {
                activeSweep = s
            }
        }
        val sweep = activeSweep ?: return null
        val span = (sweep.endSample - sweep.startSample).coerceAtLeast(1L)
        val progress = ((currentSample - sweep.startSample).toDouble() / span.toDouble()).coerceIn(0.0, 1.0).toFloat()
        return sweep.startHz + (sweep.endHz - sweep.startHz) * progress
    }
    /**
     * Cutoff in Hz of the sweep active at [currentSample], or NaN when none applies. Allocation free,
     * unlike [filterCutoffAt]; sweeps with `holdEnd` stay active after their end.
     */
    fun filterCutoffHz(target: TrackTarget, currentSample: Long): Float {
        var best: ParamAutomation.FilterCutoff? = null
        for (i in filterSweeps.indices) {
            val s = filterSweeps[i]
            if (s.target != target || currentSample < s.startSample) continue
            if (currentSample <= s.endSample || s.holdEnd) best = s
        }
        val sweep = best ?: return Float.NaN
        if (currentSample >= sweep.endSample) return sweep.endHz
        val span = (sweep.endSample - sweep.startSample).coerceAtLeast(1L)
        val p = ((currentSample - sweep.startSample).toDouble() / span.toDouble()).coerceIn(0.0, 1.0)
        return if (sweep.logarithmic && sweep.startHz > 0f && sweep.endHz > 0f) {
            Math.exp(Math.log(sweep.startHz.toDouble()) + (Math.log(sweep.endHz.toDouble()) - Math.log(sweep.startHz.toDouble())) * p).toFloat()
        } else {
            (sweep.startHz + (sweep.endHz - sweep.startHz) * p).toFloat()
        }
    }

    /** Filter type of the sweep on [target]; recipes carry at most one per target. */
    fun filterTypeOf(target: TrackTarget): FilterType? {
        for (i in filterSweeps.indices) if (filterSweeps[i].target == target) return filterSweeps[i].type
        return null
    }

    /** Q of the sweep on [target]; Butterworth when there is none. */
    fun filterQOf(target: TrackTarget): Float {
        for (i in filterSweeps.indices) if (filterSweeps[i].target == target) return filterSweeps[i].q
        return 0.70710677f
    }

    /** Gain of one EQ band of [target]; 1 before its first ramp, the last ramp's end value afterwards. */
    fun eqBandGainAt(target: TrackTarget, band: EqBand, currentSample: Long): Float {
        var active: ParamAutomation.EqBandRamp? = null
        var past: ParamAutomation.EqBandRamp? = null
        for (i in eqRamps.indices) {
            val r = eqRamps[i]
            if (r.target != target || r.band != band) continue
            if (currentSample in r.startSample..r.endSample) active = r
            else if (currentSample > r.endSample && (past == null || r.endSample >= past.endSample)) past = r
        }
        if (active != null) {
            val span = (active.endSample - active.startSample).coerceAtLeast(1L)
            val p = ((currentSample - active.startSample).toDouble() / span.toDouble()).coerceIn(0.0, 1.0).toFloat()
            return active.curve.gain(active.fromGain, active.toGain, p)
        }
        return past?.toGain ?: 1f
    }

    /** Level of the effect send; always 0 at or after [aEndRecipeSample] so the tail decays on its own. */
    fun effectSendAt(currentSample: Long): Float {
        if (currentSample >= aEndRecipeSample) return 0f
        var active: ParamAutomation.EffectSend? = null
        var past: ParamAutomation.EffectSend? = null
        for (i in effectSends.indices) {
            val r = effectSends[i]
            if (currentSample in r.startSample..r.endSample) active = r
            else if (currentSample > r.endSample && (past == null || r.endSample >= past.endSample)) past = r
        }
        if (active != null) {
            val span = (active.endSample - active.startSample).coerceAtLeast(1L)
            val p = ((currentSample - active.startSample).toDouble() / span.toDouble()).coerceIn(0.0, 1.0).toFloat()
            return active.curve.gain(active.fromGain, active.toGain, p)
        }
        return past?.toGain ?: 0f
    }

    /** Outgoing dry level: 1 until a [ParamAutomation.DryCut], a linear ramp to 0 after it, and 0 from [aEndRecipeSample]. */
    fun dryGainAt(currentSample: Long): Float {
        if (currentSample >= aEndRecipeSample) return 0f
        var gain = 1f
        for (i in dryCuts.indices) {
            val c = dryCuts[i]
            if (currentSample < c.atSample) continue
            val ramp = c.rampSamples.coerceAtLeast(1)
            val g = 1f - ((currentSample - c.atSample).toFloat() / ramp.toFloat()).coerceIn(0f, 1f)
            if (g < gain) gain = g
        }
        return gain
    }

    /** Gate of [target] from a [ParamAutomation.CutIn]: 0 before it, a linear ramp to 1, 1 afterwards or without one. */
    fun cutGainAt(target: TrackTarget, currentSample: Long): Float {
        var gain = 1f
        for (i in cutIns.indices) {
            val c = cutIns[i]
            if (c.target != target) continue
            val ramp = c.rampSamples.coerceAtLeast(1)
            val g = ((currentSample - c.atSample).toFloat() / ramp.toFloat()).coerceIn(0f, 1f)
            if (g < gain) gain = g
        }
        return gain
    }
}
