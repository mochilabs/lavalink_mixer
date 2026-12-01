package io.github.mochilabs.mixer

/**
 * The four independent axes an automix transition combines. [wireName] is the
 * spelling used in events and state.
 */
enum class VolumeMode(val wireName: String, val cutsOutgoing: Boolean = false) {
    SMOOTH_CROSSFADE("smoothCrossfade"),
    OVERLAP("overlap"),
    FADE_IN_FADE_OUT("fadeInFadeOut"),
    CUT_IN_FADE_OUT("cutInFadeOut"),
    FADE_IN_CUT_OUT("fadeInCutOut", cutsOutgoing = true),
    CENTER_CUT("centerCut", cutsOutgoing = true),
    LINEAR_CROSSFADE("linearCrossfade"),
    FADE_IN_FAST_OUT("fadeInFastOut"),
    FADE_IN_CUT_OUT_BAR_BEFORE("fadeInCutOutBarBefore", cutsOutgoing = true),
    OVERLAP_CUT_OUT_BAR_BEFORE("overlapCutOutBarBefore", cutsOutgoing = true);

    /** Both tracks play at full level for most of the window, so unfiltered bass would pile up. */
    val isOverlapping: Boolean get() = this == OVERLAP || this == OVERLAP_CUT_OUT_BAR_BEFORE
}

enum class EqMode(val wireName: String) {
    CENTER_BASS_SWAP("centerBassSwap"),
    END_BASS_SWAP("endBassSwap"),
    START_BASS_SWAP("startBassSwap"),
    THREE_BAND_FADE("threeBandFade"),
    QUICK_BASS_CUT("quickBassCut"),
    NONE("none"),
    LONG_BASS_CUT("longBassCut"),
    BASS_FADE_OUT("bassFadeOut"),
}

enum class FilterMode(val wireName: String) {
    NONE("none"),
    LOWPASS_OUT("lowpassOut"),
    LOWPASS_IN("lowpassIn"),
    LOWPASS_IN_LOWPASS_OUT("lowpassInLowpassOut"),
    LOWPASS_IN_HIGHPASS_OUT("lowpassInHighpassOut"),
    HIGHPASS_IN("highpassIn"),
    HIGHPASS_OUT("highpassOut"),
    HIGHPASS_HALF_OUT("highpassHalfOut"),
    HIGHPASS_IN_HIGHPASS_OUT("highpassInHighpassOut"),
    HIGHPASS_IN_LOWPASS_OUT("highpassInLowpassOut"),
    NOISE_OUT_END("noiseOutEnd"),
    /** Low-pass sweep on the outgoing track with a resonant peak, so the closing filter is clearly heard. */
    RESONANT_LOWPASS_OUT("resonantLowpassOut"),
    /** The outgoing track recedes: a low-pass sweep plus a short, quiet reverb. Borrows the effect slot like the riser. */
    DISTANCE_OUT("distanceOut");

    /** The mode brings its own effect (noise, reverb) through the recipe's effect slot, so the effect axis must be `none`. */
    val borrowsEffectSlot: Boolean get() = this == NOISE_OUT_END || this == DISTANCE_OUT

    /** The incoming track starts high-passed, so its bass only arrives late in the window. */
    val highpassesIncoming: Boolean
        get() = this == HIGHPASS_IN || this == HIGHPASS_IN_HIGHPASS_OUT || this == HIGHPASS_IN_LOWPASS_OUT

    /** The outgoing track is high-passed upward (the noise riser high-passes it too), so its bass leaves early. */
    val highpassesOutgoing: Boolean
        get() = this == HIGHPASS_OUT || this == HIGHPASS_HALF_OUT || this == HIGHPASS_IN_HIGHPASS_OUT || this == NOISE_OUT_END
}

/** The kind of processor an effect mode runs; the selector avoids two of the same kind in a row. */
enum class EffectFamily { REVERB, ECHO, DELAY, TAPE }

/**
 * [isCutEnd]: the dry signal is cut near the end and only the wet tail remains.
 * [isOutEnd]: the send keeps rising to the end of the window and the tail rings over the incoming track.
 * [beatFraction]: delay time as a fraction of the outgoing beat (echo and delay modes only).
 */
enum class EffectMode(
    val wireName: String,
    val family: EffectFamily? = null,
    val isCutEnd: Boolean = false,
    val isOutEnd: Boolean = false,
    val beatFraction: Double = 0.0,
) {
    NONE("none"),
    REVERB_OUT_CENTER("reverbOutCenter", EffectFamily.REVERB),
    REVERB_CUT_END("reverbCutEnd", EffectFamily.REVERB, isCutEnd = true),
    REVERB_OUT_END("reverbOutEnd", EffectFamily.REVERB, isOutEnd = true),
    ECHO_HALF_CUT_END("echoHalfCutEnd", EffectFamily.ECHO, isCutEnd = true, beatFraction = 0.5),
    ECHO_HALF_OUT_END("echoHalfOutEnd", EffectFamily.ECHO, isOutEnd = true, beatFraction = 0.5),
    ECHO_THREE_QUARTER_CUT_END("echoThreeQuarterCutEnd", EffectFamily.ECHO, isCutEnd = true, beatFraction = 0.75),
    ECHO_THREE_QUARTER_OUT_END("echoThreeQuarterOutEnd", EffectFamily.ECHO, isOutEnd = true, beatFraction = 0.75),
    ECHO_ONE_CUT_END("echoOneCutEnd", EffectFamily.ECHO, isCutEnd = true, beatFraction = 1.0),
    ECHO_ONE_OUT_END("echoOneOutEnd", EffectFamily.ECHO, isOutEnd = true, beatFraction = 1.0),
    DELAY_HALF_CUT_END("delayHalfCutEnd", EffectFamily.DELAY, isCutEnd = true, beatFraction = 0.5),
    DELAY_THREE_QUARTER_CUT_END("delayThreeQuarterCutEnd", EffectFamily.DELAY, isCutEnd = true, beatFraction = 0.75),
    /** The outgoing track slows and stops from the shared cut point to the end of the window; needs no tempo. */
    TAPE_STOP("tapeStop", EffectFamily.TAPE, isCutEnd = true),
    /** A fixed-time echo (about 360 ms, no tempo needed) that rises over the last second or so and rings on. */
    ECHO_FREE_OUT_END("echoFreeOutEnd", EffectFamily.ECHO, isOutEnd = true);

    /** The incoming track enters only near the end of the effect, so the effect is heard on its own first. */
    val entersLate: Boolean get() = this == TAPE_STOP || this == REVERB_OUT_END

    /** Tempo-derived delay line (echo or delay), as opposed to the reverb. */
    val isTempoDelay: Boolean get() = beatFraction > 0.0
}

/** One concrete choice per axis. */
data class ResolvedAxes(
    val volume: VolumeMode,
    val eq: EqMode,
    val filter: FilterMode,
    val effect: EffectMode,
) {
    /** Compact `volume/eq/filter/effect` form for logs. */
    fun describe(): String = "${volume.wireName}/${eq.wireName}/${filter.wireName}/${effect.wireName}"
}

enum class EqBand { LOW, MID, HIGH }

enum class EffectType { REVERB, ECHO, NOISE, TAPE_STOP }

/**
 * Immutable effect settings carried by a recipe. The audio thread configures
 * its preallocated processor from these when the recipe becomes active.
 * [tailMaxSamples] bounds how long the wet tail may ring after the fade ends.
 */
data class EffectParams(
    val type: EffectType,
    /** Delay length for echo; the stop length for the tape stop; unused otherwise. */
    val delaySamples: Int,
    val feedback: Float,
    val rt60Sec: Float,
    val tailMaxSamples: Int,
    /** False drops the 220 Hz / 4.2 kHz filters in the feedback loop, so repeats keep the full band (delay). */
    val loopFilter: Boolean = true,
)
