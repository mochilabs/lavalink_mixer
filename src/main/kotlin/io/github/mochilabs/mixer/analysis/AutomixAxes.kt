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
    HIGHPASS_IN_LOWPASS_OUT("highpassInLowpassOut");

    /** The incoming track starts high-passed, so its bass only arrives late in the window. */
    val highpassesIncoming: Boolean
        get() = this == HIGHPASS_IN || this == HIGHPASS_IN_HIGHPASS_OUT || this == HIGHPASS_IN_LOWPASS_OUT

    /** The outgoing track is high-passed upward, so its bass leaves early in the window. */
    val highpassesOutgoing: Boolean
        get() = this == HIGHPASS_OUT || this == HIGHPASS_HALF_OUT || this == HIGHPASS_IN_HIGHPASS_OUT
}

enum class EffectMode(val wireName: String) {
    NONE("none"),
    REVERB_OUT_CENTER("reverbOutCenter"),
    REVERB_CUT_END("reverbCutEnd"),
    REVERB_OUT_END("reverbOutEnd"),
    ECHO_HALF_CUT_END("echoHalfCutEnd");

    /** True when the dry signal is cut near the end and only the wet tail remains. */
    val isCutEnd: Boolean get() = this == REVERB_CUT_END || this == ECHO_HALF_CUT_END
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

enum class EffectType { REVERB, ECHO_HALF }

/**
 * Immutable effect settings carried by a recipe. The audio thread configures
 * its preallocated processor from these when the recipe becomes active.
 * [tailMaxSamples] bounds how long the wet tail may ring after the fade ends.
 */
data class EffectParams(
    val type: EffectType,
    val delaySamples: Int,
    val feedback: Float,
    val rt60Sec: Float,
    val tailMaxSamples: Int,
)
