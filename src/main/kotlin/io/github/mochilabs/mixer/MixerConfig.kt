package io.github.mochilabs.mixer

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/** Defaults (overridable per guild via REST). Also bindable from application.yml under `mixer:`. */
@Component
@ConfigurationProperties(prefix = "mixer")
class MixerConfig {
    var crossfadeEnabled: Boolean = true
    var crossfadeMs: Long = 5000
    /** Fade shape: EQUAL_POWER (default), LINEAR, or S_CURVE. Spring also accepts `equal-power` and `s-curve`. */
    var crossfadeCurve: RampCurve = RampCurve.EQUAL_POWER
    var fadeInMs: Long = 300
    var duckLevel: Float = 0.2f
    var duckFadeMs: Long = 300
    var maskMs: Long = 80
    /**
     * Target buffered outgoing audio covering a remote incoming clone's open
     * and seek latency across a crossfade handoff. With decode-side handoff,
     * buffered crossfade frames count toward this target, and extra post-fade
     * headroom is reserved only when `crossfadeMs < handoffBridgeMs`. `0`
     * disables both the early handoff and the post-fade headroom.
     */
    var handoffBridgeMs: Long = 3500

    // Volume normalization is opt-in: every preloaded track is decoded once
    // more for loudness analysis, which costs CPU/bandwidth.
    var normalizationEnabled: Boolean = false
    /** Target loudness in LUFS for EBU R128 normalization (default -14.0 LUFS, YouTube/Spotify standard). */
    var targetLufs: Float = -14.0f

    /** Binaural spatial audio for headphones (virtual surround, height, and room). Costs voice-path CPU, no extra decode. */
    var spatialEnabled: Boolean = false
    /** Strength of the spatial image, 0..1. */
    var spatialIntensity: Float = 0.7f
    /** Lets `focus`, `vocal`, and `wide` shape tone and loudness; off leaves only their spatial effect. */
    var spatialTone: Boolean = true
    /** Preset guilds start with: `aura`, `focus`, `vocal`, `wide`, or a file name from [spatialHrtfDir]. */
    var spatialHrtf: String = HrtfLibrary.MODEL
    /** Folder with extra HRTF WAV files, relative to Lavalink's working directory. It may be missing. */
    var spatialHrtfDir: String = "hrtf"

    private val hrtfLibrary by lazy { HrtfLibrary(java.io.File(spatialHrtfDir)) }
    private val hrtfDefault by lazy { hrtfLibrary.selectOrModel(spatialHrtf) }

    // Functions, because Spring would try to bind properties. Both values are shared by all guilds.
    internal fun hrtfs(): HrtfLibrary = hrtfLibrary
    internal fun defaultHrtf(): HrtfLibrary.Selection = hrtfDefault

    // Silence skipping is opt-in: every preloaded track is decoded once more
    // for analysis, which costs CPU/bandwidth.
    var silenceSkipEnabled: Boolean = false
    var silenceThresholdDb: Float = -60f
    var silenceMinSoundMs: Long = 120
    var silenceHeadScanMs: Long = 15000
    var silenceTailScanMs: Long = 15000
    /** Sustained realtime silence before an early cut (streams demand max(this, 3000)). */
    var tailConfirmMs: Long = 1000

    /**
     * `simple` fades with the configured curve. `automix` also analyzes tempo, key, and energy of each
     * track (one extra decode per preloaded track) and shapes every transition from them.
     */
    var crossfadeMode: CrossfadeMode = CrossfadeMode.SIMPLE
    /**
     * How long before the crossfade window automix requests the next track.
     * Single-pass analysis decodes faster than realtime, so this replaces the
     * old `2 * bpmScanMs + 7s` formula (which fired ~72s before track end).
     */
    var automixPrefetchLeadMs: Long = 20_000L
    /** Head window (ms) decoded for tempo analysis; 30s spans ~15-60 beats across 60-200 BPM. */
    var bpmScanMs: Long = 30000

    /** Independent, opt-in major/minor key estimation from a bounded head window. */
    var keyDetectionEnabled: Boolean = false
    var keyScanMs: Long = 30000

    // Beat matching inside automix (aligns beat grids of outgoing and incoming tracks)
    var maxTempoChange: Float = 0.08f
    var beatmatchMinConfidence: Float = 0.30f

    /** Parallel silence analyses (per-guild decoders are independent). Read at startup. */
    var analysisThreads: Int = 2

    /** Upper bound on simultaneous parallel (`mode=parallel`) TTS overlays per guild. */
    var maxParallelOverlays: Int = 4

    /** Master switch for loading the optional Rust `mixer_native` library at startup. */
    var nativeEnabled: Boolean = true
    /** Per-module switches; a module that is off uses its Kotlin/lavadsp implementation. */
    var nativeSpatialEnabled: Boolean = true
    var nativeAnalysisEnabled: Boolean = true
    var nativeTimescaleEnabled: Boolean = true
}
