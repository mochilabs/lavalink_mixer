package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import org.slf4j.LoggerFactory

/**
 * Adaptive transition planner. Analyzes the outgoing and incoming track
 * boundaries and emits a declarative [TransitionRecipe]. The recipe is the
 * single source of truth for a transition; the crossfade window (phase-snapped
 * start/handoff/incoming start) is derived from it via [toCrossfadePlan].
 */
object AdaptiveTransitionPlanner {
    private val log = LoggerFactory.getLogger(AdaptiveTransitionPlanner::class.java)
    private const val SAMPLE_RATE = 48000

    // Strategy gates. Uncalibrated heuristics (see docs/adaptive-calibration.md),
    // tuned toward choosing beat-matched and bass-swap transitions more often.
    /** Minimum downbeat confidence on both grids for bass-swap strategies. */
    internal const val DOWNBEAT_GATE = 0.40f
    /** Minimum phrase confidence on both grids for the phrase-matched bass swap. */
    internal const val PHRASE_GATE = 0.40f
    /** Minimum downbeat confidence on both grids for a downbeat cut. */
    internal const val DOWNBEAT_CUT_GATE = 0.50f
    /** Minimum RMS on both sides for a downbeat cut. */
    internal const val DOWNBEAT_CUT_MIN_RMS = 0.08f
    /** Largest energy ratio (about 12 dB) still accepted inside the tempo deadband. */
    internal const val DEADBAND_MAX_ENERGY_RATIO = 3.98f
    /** Minimum rhythmic stability on both sides inside the tempo deadband. */
    internal const val DEADBAND_MIN_RHYTHM = 0.35f
    /**
     * Minimum rhythmic stability on both sides before any tempo-shifting sync.
     * Below this the beat grid is usually fitted to a soft intro or rubato, and
     * stretching to it drags the incoming track without locking its beats.
     */
    internal const val SYNC_MIN_RHYTHM = 0.35f
    /** Shortest tempo recovery after the fade, in outgoing beats. */
    internal const val MIN_RECOVERY_BEATS = 4
    /** Recovery time per unit of tempo change: 1% takes 300 ms. */
    internal const val RECOVERY_MS_PER_TEMPO_CHANGE = 30_000.0
    /** Shortest allowed recovery per unit of tempo change when the window is tight. */
    internal const val MIN_RECOVERY_MS_PER_TEMPO_CHANGE = 20_000.0
    /** Extra tail past [TransitionFeatures.outroStartMs] before Deck A dry reaches 0. */
    internal const val OUTRO_ALLOWANCE_MS = 2_500L
    /** Max overlap length (ms) for async cue-aligned transitions to prevent beat clashing. */
    internal const val ASYNC_CUE_MAX_OVERLAP_MS = 3_500L

    fun plan(
        outgoingGridTail: ExtendedBeatGrid?,
        incomingGridHead: ExtendedBeatGrid?,
        outgoingFeaturesTail: TransitionFeatures?,
        incomingFeaturesHead: TransitionFeatures?,
        requestedCrossfadeMs: Long,
        contentEndMs: Long,
        incomingLeadMs: Long = 0L,
        incomingDurationMs: Long = -1L,
        maxTempoChange: Float = 0.08f,
        minConfidence: Float = 0.30f,
        preserveContext: Boolean = false,
        guildId: Long? = null,
        memory: TransitionMemory? = null,
        trackPairSeed: Int = 0,
    ): TransitionRecipe {
        if (preserveContext) {
            return TransitionRecipe(
                strategy = TransitionStrategy.ABSOLUTE_FALLBACK,
                totalSamples = 0L,
                sync = BeatSyncConfig(enabled = false, targetBpm = 0f),
                reason = "preserve_context",
            )
        }

        if (requestedCrossfadeMs <= 0L || contentEndMs <= 0L) {
            return TransitionRecipe(
                strategy = TransitionStrategy.ABSOLUTE_FALLBACK,
                totalSamples = 0L,
                sync = BeatSyncConfig(enabled = false, targetBpm = 0f),
                reason = "crossfade_unavailable",
            )
        }

        val outGrid = outgoingGridTail?.takeIf { it.bpmConfidence >= minConfidence && it.bpm.isFinite() && it.bpm > 0f }
        val inGrid = incomingGridHead?.takeIf { it.bpmConfidence >= minConfidence && it.bpm.isFinite() && it.bpm > 0f }

        // Level 0: Outgoing grid is valid
        if (outGrid != null) {
            if (inGrid != null) {
                // 1. Symmetrical octave-normalized log2 tempo comparison (1.0 -> 0.5 -> 2.0)
                val multipliers = listOf(1.0, 0.5, 2.0)
                val octaveMultiplier = multipliers.minByOrNull { m -> abs(log2((outGrid.bpm * m) / inGrid.bpm)) } ?: 1.0
                val deltaLog = abs(log2((outGrid.bpm * octaveMultiplier) / inGrid.bpm))
                // 2. Dynamic uncertainty deadband, threshold from the configured tempo-change bound.
                val baseThreshold = log2(1.0 + maxTempoChange.coerceIn(0f, 0.12f))
                val minBpmConf = min(outGrid.bpmConfidence, inGrid.bpmConfidence)
                val margin = max(0.003, 0.015 * (1.0 - minBpmConf))
                val thresholdLow = baseThreshold - margin
                val thresholdHigh = baseThreshold + margin

                val minRhythm = min(outgoingFeaturesTail?.rhythmicStability ?: 1f, incomingFeaturesHead?.rhythmicStability ?: 1f)
                val isSync = if (deltaLog <= thresholdLow) {
                    true
                } else if (deltaLog > thresholdHigh) {
                    false
                } else {
                    // Inside deadband: verify energy & rhythm compatibility
                    val rmsOut = outgoingFeaturesTail?.rms ?: 0f
                    val rmsIn = incomingFeaturesHead?.rms ?: 0f
                    val safeEnergy = if (min(rmsOut, rmsIn) > 0f) (max(rmsOut, rmsIn) / min(rmsOut, rmsIn)) <= DEADBAND_MAX_ENERGY_RATIO else true
                    val safeRhythm = minRhythm >= DEADBAND_MIN_RHYTHM
                    val safeKey = !keyClash(outgoingFeaturesTail?.key, incomingFeaturesHead?.key)
                    safeEnergy && safeRhythm && safeKey
                }

                log.debug(
                    "planner level0 guild={} bpmOut={} bpmIn={} octaveMultiplier={} deltaLog={} deadband={}..{} minRhythm={} isSync={}",
                    guildId, outGrid.bpm, inGrid.bpm, octaveMultiplier, deltaLog, thresholdLow, thresholdHigh, minRhythm, isSync,
                )

                val syncRateRatio = ((outGrid.bpm * octaveMultiplier) / inGrid.bpm).toFloat()
                if (isSync && abs(syncRateRatio - 1f) >= 0.0001f && minRhythm < SYNC_MIN_RHYTHM) {
                    // A grid fitted to a soft intro or rubato section: stretching to it drags
                    // the track without locking beats. A plain crossfade keeps both tempos.
                    log.debug("planner level0 guild={} unstable rhythm {} < {}; plain crossfade", guildId, minRhythm, SYNC_MIN_RHYTHM)
                    return asyncCueCrossfade(
                        requestedCrossfadeMs, contentEndMs, incomingLeadMs, incomingDurationMs,
                        outgoingFeaturesTail, incomingFeaturesHead, "unstable_rhythm",
                    )
                }

                if (isSync) {
                    val rateRatio = syncRateRatio
                    val hasDownbeats = outGrid.downbeatConfidence >= DOWNBEAT_GATE && inGrid.downbeatConfidence >= DOWNBEAT_GATE &&
                        !outGrid.isNon44Meter && !inGrid.isNon44Meter
                    val periodMs = 60_000.0 / outGrid.bpm.toDouble()
                    val periodSamples = (SAMPLE_RATE * 60.0 / outGrid.bpm.toDouble())
                    val recoveryMs = recoveryMsFor(rateRatio, periodMs, contentEndMs)
                    val recoverySamples = recoveryMs * SAMPLE_RATE / 1000L

                    val chosen = if (hasDownbeats) {
                        val hasPhrases = outGrid.phraseConfidence >= PHRASE_GATE && inGrid.phraseConfidence >= PHRASE_GATE
                        val candidates = if (hasPhrases) {
                            listOf(
                                TransitionStrategy.PHRASE_MATCHED_BASS_SWAP to 1.0f,
                                TransitionStrategy.SHORT_BASS_SWAP to 0.85f,
                                TransitionStrategy.BEATMATCHED_BLEND to 0.70f,
                            )
                        } else {
                            listOf(
                                TransitionStrategy.SHORT_BASS_SWAP to 1.0f,
                                TransitionStrategy.BEATMATCHED_BLEND to 0.80f,
                            )
                        }
                        selectWithMemory(candidates, guildId, memory, trackPairSeed)
                    } else {
                        TransitionStrategy.BEATMATCHED_BLEND
                    }

                    return buildSyncRecipe(
                        strategy = chosen,
                        outGrid = outGrid,
                        inGrid = inGrid,
                        outgoingFeaturesTail = outgoingFeaturesTail,
                        incomingFeaturesHead = incomingFeaturesHead,
                        periodMs = periodMs,
                        periodSamples = periodSamples,
                        requestedCrossfadeMs = requestedCrossfadeMs,
                        contentEndMs = contentEndMs,
                        incomingLeadMs = incomingLeadMs,
                        incomingDurationMs = incomingDurationMs,
                        rateRatio = rateRatio,
                        recoveryMs = recoveryMs,
                        recoverySamples = recoverySamples,
                    )
                }

                // Async domain: a bar-line cut when both downbeats are confident and energetic.
                if (outGrid.downbeatConfidence >= DOWNBEAT_CUT_GATE && inGrid.downbeatConfidence >= DOWNBEAT_CUT_GATE) {
                    val highEnergy = (outgoingFeaturesTail?.rms ?: 0f) > DOWNBEAT_CUT_MIN_RMS && (incomingFeaturesHead?.rms ?: 0f) > DOWNBEAT_CUT_MIN_RMS
                    if (highEnergy) {
                        val totalSamples = 480L // 10ms quick cut
                        val outBarMs = outGrid.periodMs * 4.0
                        val targetEnd = resolveTargetAEndMs(contentEndMs, 0L, outgoingFeaturesTail)
                        val outgoingBarIndex = floor((targetEnd - outGrid.downbeatMs) / outBarMs).toLong()
                        val snappedCutMs = (outGrid.downbeatMs + round(outgoingBarIndex * outBarMs).toLong())
                            .coerceIn(minOf(10L, contentEndMs), contentEndMs)
                        val inDownbeatMs = resolveIncomingStartMs(
                            inGrid = inGrid,
                            incomingLeadMs = incomingLeadMs,
                            incomingFeaturesHead = incomingFeaturesHead,
                            overlapMs = 0L,
                            rateRatio = 1.0f,
                            isSync = true,
                            snapToDownbeat = true,
                        )
                        log.debug(
                            "planner async downbeat_cut guild={} cutMs={} inStartMs={}",
                            guildId, snappedCutMs, inDownbeatMs,
                        )
                        return nonSyncWindowRecipe(
                            TransitionStrategy.DOWNBEAT_CUT,
                            totalSamples,
                            snappedCutMs,
                            1.0f,
                            0L,
                            incomingStartSample = inDownbeatMs * SAMPLE_RATE / 1000L,
                            reason = "tempo_diff_exceeded",
                        )
                    }
                }
            }

            // Tempos too far apart, or no usable incoming grid: plain crossfade at native tempo.
            val reason = when {
                inGrid != null -> "tempo_diff_exceeded"
                incomingGridHead != null -> "low_confidence_incoming_grid"
                else -> "missing_incoming_grid"
            }
            log.debug("planner async plain crossfade guild={} bpmOut={} reason={}", guildId, outGrid.bpm, reason)
            return asyncCueCrossfade(
                requestedCrossfadeMs, contentEndMs, incomingLeadMs, incomingDurationMs,
                outgoingFeaturesTail, incomingFeaturesHead, reason,
            )
        }

        // Level 1: BeatGrid failed, but waveform features are valid
        if (outgoingFeaturesTail != null && incomingFeaturesHead != null &&
            outgoingFeaturesTail.unknownReason == null && incomingFeaturesHead.unknownReason == null) {
            val hasCue = incomingFeaturesHead.introDropMs != null
            val overlapMs = if (hasCue) {
                minOf(requestedCrossfadeMs, ASYNC_CUE_MAX_OVERLAP_MS, contentEndMs)
            } else {
                minOf(requestedCrossfadeMs, 4000L, contentEndMs)
            }
            val totalSamples = overlapMs * SAMPLE_RATE / 1000L
            val aEndMs = resolveTargetAEndMs(contentEndMs, 0L, outgoingFeaturesTail).coerceAtLeast(overlapMs)
            val startMs = (aEndMs - overlapMs).coerceAtLeast(0L)
            val inStartMs = resolveIncomingStartMs(
                inGrid = null,
                incomingLeadMs = incomingLeadMs,
                incomingFeaturesHead = incomingFeaturesHead,
                overlapMs = overlapMs,
                rateRatio = 1.0f,
                isSync = false,
                snapToDownbeat = false,
                incomingDurationMs = incomingDurationMs,
            )
            log.debug("planner level1 degraded_filter_sweep guild={} totalSamples={} inStartMs={}", guildId, totalSamples, inStartMs)
            return TransitionRecipe(
                strategy = TransitionStrategy.DEGRADED_FILTER_SWEEP,
                totalSamples = totalSamples,
                sync = BeatSyncConfig(
                    enabled = false,
                    targetBpm = 0f,
                    startSample = startMs * SAMPLE_RATE / 1000L,
                    bStartSample = startMs * SAMPLE_RATE / 1000L,
                    aEndSample = aEndMs * SAMPLE_RATE / 1000L,
                    handoffSample = aEndMs * SAMPLE_RATE / 1000L,
                    incomingStartSample = inStartMs * SAMPLE_RATE / 1000L,
                ),
                automations = listOf(
                    ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, totalSamples, 1.0f, 0.0f, RampCurve.LINEAR),
                    ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, totalSamples, 0.0f, 1.0f, RampCurve.LINEAR),
                    ParamAutomation.FilterCutoff(TrackTarget.OUTGOING, FilterType.HIGH_PASS, 0L, totalSamples, 20f, 3000f),
                ),
                fadeSamples = totalSamples,
            )
        }

        // Level 2: Absolute safe fallback
        log.debug("planner level2 absolute_fallback guild={}", guildId)
        return plainCrossfade(requestedCrossfadeMs, contentEndMs, "missing_all_metadata", incomingStartSample = incomingLeadMs.coerceAtLeast(0L) * SAMPLE_RATE / 1000L)
    }

    /** Equal-power crossfade at native tempo over the requested window. */
    /**
     * Timed fade over the end of the outgoing track with no beat analysis: the window automix uses when
     * the incoming track cannot be analyzed ([incomingStartSample] is the offset into it, if any).
     */
    internal fun windowCrossfade(
        requestedCrossfadeMs: Long, contentEndMs: Long, reason: String, incomingStartSample: Long = 0L,
    ): TransitionRecipe = plainCrossfade(requestedCrossfadeMs, contentEndMs, reason, incomingStartSample)

    private fun plainCrossfade(
        requestedCrossfadeMs: Long, contentEndMs: Long, reason: String, incomingStartSample: Long = 0L,
    ): TransitionRecipe {
        val totalSamples = minOf(requestedCrossfadeMs, contentEndMs) * SAMPLE_RATE / 1000L
        val startSample = (contentEndMs - totalSamples * 1000L / SAMPLE_RATE).coerceAtLeast(0L) * SAMPLE_RATE / 1000L
        val endSample = contentEndMs * SAMPLE_RATE / 1000L
        return TransitionRecipe(
            strategy = TransitionStrategy.ABSOLUTE_FALLBACK,
            totalSamples = totalSamples,
            sync = BeatSyncConfig(
                enabled = false,
                targetBpm = 0f,
                startSample = startSample,
                bStartSample = startSample,
                aEndSample = endSample,
                handoffSample = endSample,
                incomingStartSample = incomingStartSample,
            ),
            automations = listOf(
                ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, totalSamples, 1.0f, 0.0f, RampCurve.EQUAL_POWER),
                ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, totalSamples, 0.0f, 1.0f, RampCurve.EQUAL_POWER),
            ),
            reason = reason,
            fadeSamples = totalSamples,
        )
    }

    /**
     * Async cue-aligned crossfade: honors Deck A [TransitionFeatures.outroStartMs] and
     * Deck B [TransitionFeatures.introDropMs] instead of hardcoding `incomingStartSample = 0`.
     */
    private fun asyncCueCrossfade(
        requestedCrossfadeMs: Long,
        contentEndMs: Long,
        incomingLeadMs: Long,
        incomingDurationMs: Long,
        outgoingFeaturesTail: TransitionFeatures?,
        incomingFeaturesHead: TransitionFeatures?,
        reason: String,
    ): TransitionRecipe {
        val hasIntroCue = incomingFeaturesHead?.introDropMs != null
        val overlapMs = if (hasIntroCue) {
            minOf(requestedCrossfadeMs, ASYNC_CUE_MAX_OVERLAP_MS, contentEndMs)
        } else {
            minOf(requestedCrossfadeMs, contentEndMs)
        }
        val totalSamples = overlapMs * SAMPLE_RATE / 1000L
        val aEndMs = resolveTargetAEndMs(contentEndMs, 0L, outgoingFeaturesTail).coerceAtLeast(overlapMs)
        val startMs = (aEndMs - overlapMs).coerceAtLeast(0L)
        val inStartMs = resolveIncomingStartMs(
            inGrid = null,
            incomingLeadMs = incomingLeadMs,
            incomingFeaturesHead = incomingFeaturesHead,
            overlapMs = overlapMs,
            rateRatio = 1.0f,
            isSync = false,
            snapToDownbeat = false,
            incomingDurationMs = incomingDurationMs,
        )
        return TransitionRecipe(
            strategy = TransitionStrategy.ABSOLUTE_FALLBACK,
            totalSamples = totalSamples,
            sync = BeatSyncConfig(
                enabled = false,
                targetBpm = 0f,
                startSample = startMs * SAMPLE_RATE / 1000L,
                bStartSample = startMs * SAMPLE_RATE / 1000L,
                aEndSample = aEndMs * SAMPLE_RATE / 1000L,
                handoffSample = aEndMs * SAMPLE_RATE / 1000L,
                incomingStartSample = inStartMs * SAMPLE_RATE / 1000L,
            ),
            automations = listOf(
                ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, totalSamples, 1.0f, 0.0f, RampCurve.EQUAL_POWER),
                ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, totalSamples, 0.0f, 1.0f, RampCurve.EQUAL_POWER),
            ),
            reason = reason,
            fadeSamples = totalSamples,
        )
    }

    /**
     * Target end of Zone 2 (where Deck A dry reaches 0). For non-hard endings with a detected
     * low-energy outro, cuts Deck A shortly after [TransitionFeatures.outroStartMs] while
     * always respecting `contentEndMs - postTailMs`.
     */
    internal fun resolveTargetAEndMs(
        contentEndMs: Long,
        postTailMs: Long,
        outgoingFeaturesTail: TransitionFeatures?,
    ): Long {
        val maxAEnd = (contentEndMs - postTailMs).coerceAtLeast(0L)
        if (outgoingFeaturesTail == null) return maxAEnd
        val isHardEnd = outgoingFeaturesTail.rms > 0f && outgoingFeaturesTail.endRms >= outgoingFeaturesTail.rms * 0.7f
        val outroStart = outgoingFeaturesTail.outroStartMs
        if (!isHardEnd && outroStart != null && outroStart in 1L until maxAEnd) {
            return minOf(maxAEnd, outroStart + OUTRO_ALLOWANCE_MS)
        }
        return maxAEnd
    }

    /**
     * Shared Deck B cue resolver for both Sync and Async transitions.
     * - Sync: aligns [TransitionFeatures.introDropMs] to arrive around `aEndMs` (after `overlapMs * rateRatio`),
     *   then snaps onto Deck B's beat/downbeat grid.
     * - Async: cues just before [TransitionFeatures.introDropMs] (`min(overlapMs * 0.4, 1200ms)` pre-roll).
     */
    internal fun resolveIncomingStartMs(
        inGrid: ExtendedBeatGrid?,
        incomingLeadMs: Long,
        incomingFeaturesHead: TransitionFeatures?,
        overlapMs: Long,
        rateRatio: Float,
        isSync: Boolean,
        snapToDownbeat: Boolean,
        incomingDurationMs: Long = -1L,
    ): Long {
        val leadMs = incomingLeadMs.coerceAtLeast(0L)
        val introDrop = incomingFeaturesHead?.introDropMs
        val rawTargetMs = if (introDrop != null && introDrop > leadMs) {
            if (isSync) {
                val preRollMs = round(overlapMs * rateRatio.toDouble()).toLong()
                maxOf(leadMs, (introDrop - preRollMs).coerceAtLeast(0L))
            } else {
                val preRollMs = minOf((overlapMs * 0.4).toLong(), 1_200L)
                maxOf(leadMs, (introDrop - preRollMs).coerceAtLeast(0L))
            }
        } else {
            leadMs
        }
        val snapped = if (isSync && inGrid != null && inGrid.periodMs.isFinite() && inGrid.periodMs > 0.0) {
            val inStep = if (snapToDownbeat) inGrid.periodMs * 4.0 else inGrid.periodMs
            val inAnchor = if (snapToDownbeat) inGrid.downbeatMs else inGrid.phaseMs
            val m = if (rawTargetMs <= inAnchor) 0L else ceil((rawTargetMs - inAnchor) / inStep).toLong()
            (inAnchor + round(m * inStep).toLong()).coerceAtLeast(0L)
        } else {
            rawTargetMs.coerceAtLeast(0L)
        }
        return if (incomingDurationMs > 500L) {
            snapped.coerceAtMost((incomingDurationMs - 500L).coerceAtLeast(0L))
        } else {
            snapped
        }
    }

    private fun buildSyncRecipe(
        strategy: TransitionStrategy,
        outGrid: ExtendedBeatGrid,
        inGrid: ExtendedBeatGrid,
        outgoingFeaturesTail: TransitionFeatures?,
        incomingFeaturesHead: TransitionFeatures?,
        periodMs: Double,
        periodSamples: Double,
        requestedCrossfadeMs: Long,
        contentEndMs: Long,
        incomingLeadMs: Long,
        incomingDurationMs: Long,
        rateRatio: Float,
        recoveryMs: Long,
        recoverySamples: Long,
    ): TransitionRecipe {
        val isBassSwap = strategy == TransitionStrategy.PHRASE_MATCHED_BASS_SWAP || strategy == TransitionStrategy.SHORT_BASS_SWAP
        // Zone 3 (postTailMs) holds tempo recovery so recoveryMs does not eat into requestedCrossfadeMs,
        // while still guaranteeing fadeMs + postTailMs <= contentEndMs on short tracks.
        val postTailMs = recoveryMs
        val maxFadeMs = minOf(requestedCrossfadeMs, (contentEndMs - postTailMs).coerceAtLeast(0L))
        // Bar-multiple fades for bass swap (no half-bar 2-beat inversion).
        val beatOptions = when (strategy) {
            TransitionStrategy.PHRASE_MATCHED_BASS_SWAP -> listOf(32, 16, 8, 4)
            TransitionStrategy.SHORT_BASS_SWAP -> listOf(8, 4)
            else -> listOf(16, 8, 4, 2)
        }
        val fadeBeats = beatOptions.firstOrNull { b -> round(b * periodMs).toLong() <= maxFadeMs }
            ?: return asyncCueCrossfade(
                requestedCrossfadeMs, contentEndMs, incomingLeadMs, incomingDurationMs,
                outgoingFeaturesTail, incomingFeaturesHead, "fade_window_too_short",
            )
        val fadeMs = round(fadeBeats * periodMs).toLong()
        val fadeSamples = Math.round(fadeBeats * periodSamples)
        val window = syncWindow(
            outGrid, inGrid, outgoingFeaturesTail, incomingFeaturesHead,
            fadeMs, postTailMs, contentEndMs, incomingLeadMs, incomingDurationMs, rateRatio,
            snapToDownbeat = isBassSwap,
        ) ?: return if (isBassSwap) {
            beatmatchBlendOrFallback(outGrid, inGrid, requestedCrossfadeMs, contentEndMs, incomingLeadMs, incomingDurationMs, rateRatio)
        } else {
            nonSyncWindowRecipe(
                TransitionStrategy.BEATMATCHED_BLEND, requestedCrossfadeMs * SAMPLE_RATE / 1000L, contentEndMs, rateRatio,
                recoverySamples.coerceAtMost(requestedCrossfadeMs * SAMPLE_RATE / 2000L),
                targetBpm = outGrid.bpm,
            )
        }
        val preLeadSamples = (window.bStartSample - window.mixStartSample).coerceAtLeast(0L)
        val totalSamples = (window.handoffSample - window.mixStartSample).coerceAtLeast(fadeSamples + recoverySamples)
        val automations = buildList {
            add(ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, preLeadSamples, preLeadSamples + fadeSamples, 1.0f, 0.0f, RampCurve.EQUAL_POWER))
            add(ParamAutomation.VolumeRamp(TrackTarget.INCOMING, preLeadSamples, preLeadSamples + fadeSamples, 0.0f, 1.0f, RampCurve.EQUAL_POWER))
            if (isBassSwap) {
                // Swap bass at the Zone 2 midpoint (a bar line for 8/16-beat fades) so both
                // tracks overlap with the incoming low end muted, then trade places.
                val swapSample = preLeadSamples + Math.round(fadeBeats / 2 * periodSamples)
                add(ParamAutomation.BassCut(TrackTarget.INCOMING, preLeadSamples, muteLow = true))
                add(ParamAutomation.BassCut(TrackTarget.INCOMING, swapSample, muteLow = false))
                add(ParamAutomation.BassCut(TrackTarget.OUTGOING, swapSample, muteLow = true))
            }
        }
        return TransitionRecipe(
            strategy = strategy,
            totalSamples = totalSamples,
            sync = BeatSyncConfig(
                enabled = true,
                targetBpm = outGrid.bpm,
                rateRatio = rateRatio,
                startSample = window.mixStartSample,
                bStartSample = window.bStartSample,
                aEndSample = window.aEndSample,
                handoffSample = window.handoffSample,
                incomingStartSample = window.incomingStartSample,
                recoverySamples = recoverySamples,
            ),
            automations = automations,
            fadeSamples = fadeSamples,
            preLeadSamples = preLeadSamples,
        )
    }

    private fun selectWithMemory(
        candidates: List<Pair<TransitionStrategy, Float>>,
        guildId: Long?,
        memory: TransitionMemory?,
        trackPairSeed: Int = 0,
    ): TransitionStrategy {
        val primary = candidates.first().first
        if (guildId == null || memory == null || candidates.size <= 1) return primary
        val chosen = memory.rank(guildId, candidates, trackPairSeed)
        if (chosen != primary) {
            log.debug("planner memory variation guild={}: {} penalized -> selected {}", guildId, primary, chosen)
        }
        return chosen
    }

    /**
     * 3-Zone forward beat-snapped sync window anchored on `bStartMs` (Deck B entry).
     * Guarantees `handoffMs <= contentEndMs` and phase-exact `bStartMs` / `aEndMs`
     * independent of `postTailMs` (`recoveryMs`).
     */
    private fun syncWindow(
        outgoing: ExtendedBeatGrid,
        incoming: ExtendedBeatGrid,
        outgoingFeaturesTail: TransitionFeatures?,
        incomingFeaturesHead: TransitionFeatures?,
        fadeMs: Long,
        postTailMs: Long,
        contentEndMs: Long,
        incomingLeadMs: Long,
        incomingDurationMs: Long,
        rateRatio: Float,
        snapToDownbeat: Boolean = false,
        preLeadMs: Long = 0L,
    ): SyncWindow? {
        val targetAEndMs = resolveTargetAEndMs(contentEndMs, postTailMs, outgoingFeaturesTail)
            .coerceAtLeast(fadeMs.coerceAtMost((contentEndMs - postTailMs).coerceAtLeast(0L)))
        val outStep = if (snapToDownbeat) outgoing.periodMs * 4.0 else outgoing.periodMs
        val outAnchor = if (snapToDownbeat) outgoing.downbeatMs else outgoing.phaseMs

        val rawBStartMs = (targetAEndMs - fadeMs).coerceAtLeast(0L)
        var k = floor((rawBStartMs - outAnchor) / outStep).toLong()
        var bStartMs = (outAnchor + round(k * outStep).toLong()).coerceAtLeast(0L)
        while (bStartMs + fadeMs + postTailMs > contentEndMs && k > 0L) {
            k--
            bStartMs = (outAnchor + round(k * outStep).toLong()).coerceAtLeast(0L)
        }
        if (bStartMs + fadeMs + postTailMs > contentEndMs) {
            // Fall back to 1-beat step when bar alignment cannot fit inside contentEndMs.
            val kBeat = floor(((contentEndMs - postTailMs - fadeMs).coerceAtLeast(0L) - outgoing.phaseMs) / outgoing.periodMs).toLong()
            bStartMs = (outgoing.phaseMs + round(kBeat * outgoing.periodMs).toLong())
                .coerceIn(0L, (contentEndMs - postTailMs - fadeMs).coerceAtLeast(0L))
        }
        val aEndMs = bStartMs + fadeMs
        val mixStartMs = (bStartMs - preLeadMs).coerceAtLeast(0L)
        val handoffMs = minOf(contentEndMs, aEndMs + postTailMs)

        val rawIncomingStartMs = resolveIncomingStartMs(
            inGrid = incoming,
            incomingLeadMs = incomingLeadMs,
            incomingFeaturesHead = incomingFeaturesHead,
            overlapMs = fadeMs,
            rateRatio = rateRatio,
            isSync = true,
            snapToDownbeat = snapToDownbeat,
            incomingDurationMs = incomingDurationMs,
        )
        if (incomingDurationMs > 0 && rawIncomingStartMs + fadeMs * rateRatio + postTailMs * (rateRatio + 1f) / 2 >= incomingDurationMs - 500) {
            return null
        }
        return SyncWindow(
            mixStartSample = mixStartMs * SAMPLE_RATE / 1000L,
            bStartSample = bStartMs * SAMPLE_RATE / 1000L,
            aEndSample = aEndMs * SAMPLE_RATE / 1000L,
            handoffSample = handoffMs * SAMPLE_RATE / 1000L,
            incomingStartSample = rawIncomingStartMs * SAMPLE_RATE / 1000L,
        )
    }

    /**
     * Unshifted recovery after the fade, a whole number of outgoing beats. A short
     * glide back to unity is heard as the incoming track abruptly speeding up, so the
     * preferred length is at least [MIN_RECOVERY_BEATS]. It shrinks to leave room for
     * the shortest (2-beat) fade inside [budgetMs], but never below the
     * minimum glide of 500 ms plus 200 ms per 1% of tempo change.
     */
    internal fun recoveryMsFor(rateRatio: Float, periodMs: Double, budgetMs: Long = Long.MAX_VALUE): Long {
        if (abs(rateRatio - 1f) < 0.0001f) return 0L
        val change = abs(rateRatio - 1f).toDouble()
        val preferredBeats = ceil(maxOf(MIN_RECOVERY_BEATS * periodMs, change * RECOVERY_MS_PER_TEMPO_CHANGE) / periodMs - 1e-9)
        val floorBeats = ceil(maxOf(500.0, change * MIN_RECOVERY_MS_PER_TEMPO_CHANGE) / periodMs - 1e-9)
        val budgetBeats = floor((budgetMs.toDouble() - 2 * periodMs) / periodMs)
        val beats = preferredBeats.coerceAtMost(budgetBeats).coerceAtLeast(floorBeats)
        return round(beats * periodMs).toLong()
    }

    private data class SyncWindow(
        val mixStartSample: Long,
        val bStartSample: Long,
        val aEndSample: Long,
        val handoffSample: Long,
        val incomingStartSample: Long,
    )

    private fun beatmatchBlendOrFallback(
        outGrid: ExtendedBeatGrid,
        inGrid: ExtendedBeatGrid,
        requestedCrossfadeMs: Long,
        contentEndMs: Long,
        incomingLeadMs: Long,
        incomingDurationMs: Long,
        rateRatio: Float,
    ): TransitionRecipe {
        val recoveryMs = recoveryMsFor(rateRatio, 60_000.0 / outGrid.bpm.toDouble(), requestedCrossfadeMs)
        val totalSamples = requestedCrossfadeMs * SAMPLE_RATE / 1000L
        return nonSyncWindowRecipe(
            TransitionStrategy.BEATMATCHED_BLEND, totalSamples, contentEndMs, rateRatio,
            (recoveryMs * SAMPLE_RATE / 1000L).coerceAtMost(totalSamples / 2),
            targetBpm = outGrid.bpm,
        )
    }

    /** [targetBpm] is the outgoing tempo a tempo-matched [TransitionStrategy.BEATMATCHED_BLEND] reports; 0 otherwise. */
    private fun nonSyncWindowRecipe(
        strategy: TransitionStrategy,
        totalSamples: Long,
        contentEndMs: Long,
        rateRatio: Float,
        recoverySamples: Long,
        incomingStartSample: Long = 0L,
        reason: String = strategy.name.lowercase(),
        targetBpm: Float = 0f,
    ): TransitionRecipe {
        val fadeSamples = (totalSamples - recoverySamples).coerceAtLeast(0L)
        val startSample = (contentEndMs - totalSamples * 1000L / SAMPLE_RATE).coerceAtLeast(0L) * SAMPLE_RATE / 1000L
        return TransitionRecipe(
            strategy = strategy,
            totalSamples = totalSamples,
            sync = BeatSyncConfig(
                enabled = strategy == TransitionStrategy.BEATMATCHED_BLEND,
                targetBpm = targetBpm,
                rateRatio = rateRatio,
                startSample = startSample,
                handoffSample = contentEndMs * SAMPLE_RATE / 1000L,
                incomingStartSample = incomingStartSample,
                recoverySamples = recoverySamples,
            ),
            automations = listOf(
                ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, fadeSamples, 1.0f, 0.0f, RampCurve.EQUAL_POWER),
                ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, fadeSamples, 0.0f, 1.0f, RampCurve.EQUAL_POWER),
            ),
            reason = reason,
            fadeSamples = fadeSamples,
        )
    }

    internal fun keyClash(a: KeyEstimate?, b: KeyEstimate?): Boolean {
        if (a == null || b == null || a !is KeyEstimate.Candidate || b !is KeyEstimate.Candidate || minOf(a.confidence, b.confidence) < 0.6f) return false
        val relA = (a.pitchClass + if (a.mode == KeyMode.MINOR) 3 else 0) % 12
        val relB = (b.pitchClass + if (b.mode == KeyMode.MINOR) 3 else 0) % 12
        val distance = abs(relA - relB)
        return distance !in setOf(0, 5, 7)
    }

    /** Maps a strategy to the wire `transitionKind` vocabulary preserved from protocol v2. */
    fun legacyKind(strategy: TransitionStrategy): String = when (strategy) {
        TransitionStrategy.PHRASE_MATCHED_BASS_SWAP,
        TransitionStrategy.SHORT_BASS_SWAP,
        TransitionStrategy.BEATMATCHED_BLEND -> "beat_matched"
        TransitionStrategy.ABSOLUTE_FALLBACK -> "short_crossfade"
        TransitionStrategy.DOWNBEAT_CUT,
        TransitionStrategy.DEGRADED_FILTER_SWEEP -> "crossfade"
    }

    /** Derives the crossfade window from a recipe. [contentEndMs] is the audible content end in track milliseconds. */
    fun toCrossfadePlan(recipe: TransitionRecipe, contentEndMs: Long): CrossfadePlan? {
        if (recipe.strategy == TransitionStrategy.ABSOLUTE_FALLBACK && recipe.totalSamples == 0L) {
            return null
        }
        val startMs = recipe.sync.startSample * 1000L / SAMPLE_RATE
        val bStartMs = recipe.sync.bStartSample * 1000L / SAMPLE_RATE
        val aEndMs = recipe.sync.aEndSample * 1000L / SAMPLE_RATE
        val handoffMs = recipe.sync.handoffSample * 1000L / SAMPLE_RATE
        val durationMs = ((handoffMs - startMs).takeIf { it > 0L } ?: (recipe.totalSamples * 1000L / SAMPLE_RATE)).coerceAtLeast(1L)
        val recoveryMs = recipe.sync.recoverySamples * 1000L / SAMPLE_RATE
        val overlapMs = ((aEndMs - bStartMs).takeIf { it > 0L } ?: (recipe.fadeSamples * 1000L / SAMPLE_RATE)).coerceAtLeast(1L)
        val incomingStartMs = recipe.sync.incomingStartSample * 1000L / SAMPLE_RATE
        val beatMatched = recipe.sync.enabled
        val targetBpm = recipe.sync.targetBpm
        val isBassSwap = recipe.strategy == TransitionStrategy.PHRASE_MATCHED_BASS_SWAP ||
            recipe.strategy == TransitionStrategy.SHORT_BASS_SWAP
        val outStepMs = if (beatMatched && targetBpm > 0f) {
            (60_000.0 / targetBpm.toDouble()) * (if (isBassSwap) 4.0 else 1.0)
        } else 0.0
        val fadeBeats = if (beatMatched && targetBpm > 0f) {
            Math.round(overlapMs.toDouble() / (60_000.0 / targetBpm.toDouble())).toInt()
        } else 0
        return CrossfadePlan(
            startMs = startMs,
            handoffMs = handoffMs,
            durationMs = durationMs,
            beatMatched = beatMatched,
            rateRatio = recipe.sync.rateRatio,
            incomingStartMs = incomingStartMs,
            fadeBeats = fadeBeats,
            targetBpm = targetBpm,
            fallbackReason = recipe.reason,
            overlapMs = overlapMs,
            recoveryMs = recoveryMs,
            transitionKind = legacyKind(recipe.strategy),
            reason = recipe.reason,
            bStartMs = bStartMs,
            aEndMs = aEndMs,
            outStepMs = outStepMs,
        )
    }
}
