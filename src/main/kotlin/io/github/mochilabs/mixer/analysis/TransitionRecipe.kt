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
    ) : ParamAutomation

    data class BassCut(
        val target: TrackTarget,
        val atSample: Long,
        val muteLow: Boolean,
        val rampSamples: Int = 720, // 15ms @ 48kHz
    ) : ParamAutomation
}

data class BeatSyncConfig(
    val enabled: Boolean,
    val targetBpm: Float,
    val rateRatio: Float = 1.0f,
    val startSample: Long = 0L,
    val handoffSample: Long = 0L,
    val incomingStartSample: Long = 0L,
    val recoverySamples: Long = 0L,
)

data class TransitionRecipe(
    val strategy: TransitionStrategy,
    val totalSamples: Long,
    val sync: BeatSyncConfig,
    val automations: List<ParamAutomation> = emptyList(),
    val reason: String = strategy.name.lowercase(),
) {
    val volumeRamps: List<ParamAutomation.VolumeRamp> = automations.filterIsInstance<ParamAutomation.VolumeRamp>()
    val bassCuts: List<ParamAutomation.BassCut> = automations.filterIsInstance<ParamAutomation.BassCut>()
    val filterSweeps: List<ParamAutomation.FilterCutoff> = automations.filterIsInstance<ParamAutomation.FilterCutoff>()
    val hasBassCuts: Boolean get() = bassCuts.isNotEmpty()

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
        val cut = activeCut ?: return 1.0f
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
}
