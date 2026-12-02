package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreeZoneAutomixTest {
    private fun frames(seconds: Int, signal: (Int) -> Float): List<Array<FloatArray>> {
        val mono = FloatArray(seconds * 48000, signal)
        return mono.asList().chunked(1920).map { chunk -> arrayOf(chunk.toFloatArray(), chunk.toFloatArray()) }
    }

    @Test
    fun `AC1 bStartMs and aEndMs align to Deck A downbeat independent of recoveryMs`() {
        val outGrid = ExtendedBeatGrid(bpm = 124f, phaseSample = 4800L, bpmConfidence = 0.92f, downbeatSample = 4800L, downbeatConfidence = 0.85f, phraseConfidence = 0.8f)
        val inGrid = ExtendedBeatGrid(bpm = 130f, phaseSample = 0L, bpmConfidence = 0.90f, downbeatSample = 0L, downbeatConfidence = 0.85f, phraseConfidence = 0.8f)
        val feat = TransitionFeatures(0, 30000, 0.25f, 0.9f, KeyEstimate.Unknown("percussive"), emptyList(), endRms = 0.24f, peakBodyRms = 0.26f)

        val recipe = AdaptiveTransitionPlanner.plan(
            outgoingGridTail = outGrid,
            incomingGridHead = inGrid,
            outgoingFeaturesTail = feat,
            incomingFeaturesHead = feat,
            requestedCrossfadeMs = 8000L,
            contentEndMs = 180_000L,
        )
        val plan = AdaptiveTransitionPlanner.toCrossfadePlan(recipe, 180_000L)
        assertNotNull(plan)
        assertTrue(plan.beatMatched)
        assertTrue(plan.recoveryMs > 0L, "tempo shift 124->130 BPM must have non-zero recoveryMs")
        assertEquals(TransitionStrategy.PHRASE_MATCHED_BASS_SWAP, recipe.strategy)
        // Bass swap must never pick half-bar (2 beats); with 8000ms budget at 124 BPM (~1935ms/bar), 16 beats fits!
        assertTrue(plan.fadeBeats >= 4 && plan.fadeBeats % 4 == 0, "fadeBeats=${plan.fadeBeats} must be bar-multiple >= 4")

        val barMs = outGrid.periodMs * 4.0
        val bRem = ((plan.bStartMs - outGrid.downbeatMs) % barMs + barMs) % barMs
        val bDist = minOf(bRem, barMs - bRem)
        val aRem = ((plan.aEndMs - outGrid.downbeatMs) % barMs + barMs) % barMs
        val aDist = minOf(aRem, barMs - aRem)
        assertTrue(bDist <= 2.0, "bStartMs=${plan.bStartMs} must align to downbeat (dist=${bDist}ms)")
        assertTrue(aDist <= 2.0, "aEndMs=${plan.aEndMs} must align to downbeat (dist=${aDist}ms)")
        assertTrue(plan.handoffMs <= 180_000L)
        assertEquals(plan.recoveryMs, plan.postTailMs, "recoveryMs must live in Zone 3 (postTailMs)")
    }

    @Test
    fun `AC2 subDequeueOffsetSamples gates Deck B siphon until CutIn so opening audio is never discarded`() {
        val base = TransitionRecipe(
            strategy = TransitionStrategy.BEATMATCHED_BLEND,
            totalSamples = 48000L * 4,
            sync = BeatSyncConfig(enabled = true, targetBpm = 120f, startSample = 0L, bStartSample = 0L, aEndSample = 48000L * 4, handoffSample = 48000L * 4),
            fadeSamples = 48000L * 4,
        )
        val centerCut = AutomixRecipeBuilder.build(
            base, 48000L * 4,
            ResolvedAxes(VolumeMode.CENTER_CUT, EqMode.NONE, FilterMode.NONE, EffectMode.NONE),
            swapHint = null, beatPeriodSamples = 24000.0,
        )
        assertTrue(centerCut.subDequeueOffsetSamples >= 48000L, "CENTER_CUT must delay Deck B dequeue until mid-window cut-in")

        val manager = com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager()
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val mixer = GuildMixer(9901L, manager, MixerConfig(), pool)
        try {
            mixer.setActiveRecipeForTest(centerCut, startSample = 0L, endSample = centerCut.totalSamples)
            // Push a distinct marker (0.77f) as Deck B's very first samples
            val marker = FloatArray(960) { 0.77f }
            mixer.siphon.push(arrayOf(marker, marker), 0, 960)
            val beforePending = mixer.siphon.pendingSamples
            assertEquals(960, beforePending)

            // Process chunks well BEFORE subDequeueOffsetSamples
            val filter = MixerFilter(mixer, null)
            val silence = arrayOf(FloatArray(960), FloatArray(960))
            filter.process(silence, 0, 960)
            filter.process(silence, 0, 960)
            // Siphon must NOT have been consumed yet!
            assertEquals(960, mixer.siphon.pendingSamples, "Deck B PCM must not be dequeued before bStartSample")
        } finally {
            mixer.destroy()
            manager.shutdown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `AC4 endRms excludes trailing silence and outroStartMs plus introDropMs align transition cues`() {
        // Track A tail (20s window at 100s..120s): 8s full body (0.3), 10s quiet fadeout (0.04), 2s silence
        val outFrames = frames(20) { i ->
            val sec = i / 48000.0
            val amp = when {
                sec < 8.0 -> 0.30
                sec < 18.0 -> 0.04
                else -> 0.0
            }
            (amp * sin(2 * PI * 220 * i / 48000.0)).toFloat()
        }
        val outFeat = TransitionFeatureAnalyzer.analyze(outFrames, windowStartMs = 100_000L)
        assertEquals(2000L, outFeat.trailingSilenceMs)
        assertNotNull(outFeat.outroStartMs, "fadeout outro must detect outroStartMs")
        assertTrue(outFeat.outroStartMs!! in 107_000L..110_000L, "outroStartMs=${outFeat.outroStartMs} should be near 108s")

        // Hard-ending track with 2s trailing silence must STILL be recognized as hardEnd (endRms before silence!)
        val hardFrames = frames(6) { i ->
            val sec = i / 48000.0
            if (sec < 4.0) (0.30 * sin(2 * PI * 220 * i / 48000.0)).toFloat() else 0f
        }
        val hardFeat = TransitionFeatureAnalyzer.analyze(hardFrames, windowStartMs = 54_000L)
        assertEquals(2000L, hardFeat.trailingSilenceMs)
        assertTrue(hardFeat.endRms > 0.15f, "endRms=${hardFeat.endRms} must measure audible 1s before trailing silence")
        assertNull(hardFeat.outroStartMs, "hard ending must not report outroStartMs")

        // Track B head (20s window at 0..20s): 10s soft pad (0.05 high freq), then 10s bass+body drop (0.35)
        val inFrames = frames(20) { i ->
            val sec = i / 48000.0
            if (sec < 10.0) {
                (0.05 * sin(2 * PI * 880 * i / 48000.0)).toFloat()
            } else {
                (0.25 * sin(2 * PI * 80 * i / 48000.0) + 0.20 * sin(2 * PI * 440 * i / 48000.0)).toFloat()
            }
        }
        val inGrid = ExtendedBeatGrid(bpm = 120f, phaseSample = 0L, bpmConfidence = 0.9f, downbeatSample = 0L, downbeatConfidence = 0.85f, phraseConfidence = 0.8f)
        val inFeat = TransitionFeatureAnalyzer.analyze(inFrames, windowStartMs = 0L, grid = inGrid)
        assertNotNull(inFeat.introDropMs, "soft pad intro -> drop must detect introDropMs")
        assertTrue(inFeat.introDropMs!! in 8_000L..12_000L, "introDropMs=${inFeat.introDropMs} should be near 10s")

        // Planner aligns Deck A aEndMs near outroStartMs + allowance, and Deck B incomingStartMs before introDropMs
        val outGrid = ExtendedBeatGrid(bpm = 120f, phaseSample = 0L, bpmConfidence = 0.9f, downbeatSample = 0L, downbeatConfidence = 0.85f, phraseConfidence = 0.8f)
        val recipe = AdaptiveTransitionPlanner.plan(
            outgoingGridTail = outGrid,
            incomingGridHead = inGrid,
            outgoingFeaturesTail = outFeat,
            incomingFeaturesHead = inFeat,
            requestedCrossfadeMs = 6000L,
            contentEndMs = 118_000L,
            incomingDurationMs = 180_000L,
        )
        val plan = AdaptiveTransitionPlanner.toCrossfadePlan(recipe, 118_000L)!!
        assertTrue(plan.aEndMs < 114_000L, "aEndMs=${plan.aEndMs} must cut fadeout outro early instead of waiting until 118s")
        assertTrue(plan.incomingStartMs > 2_000L, "incomingStartMs=${plan.incomingStartMs} must skip soft pad intro to align drop with aEndMs")
    }

    @Test
    fun `AC5 async fallbacks cue Deck B using introDropMs instead of resetting to 0`() {
        val outGrid = ExtendedBeatGrid(bpm = 145f, phaseSample = 0L, bpmConfidence = 0.9f, downbeatConfidence = 0.2f)
        val inGrid = ExtendedBeatGrid(bpm = 95f, phaseSample = 0L, bpmConfidence = 0.9f, downbeatConfidence = 0.2f)
        val outFeat = TransitionFeatures(90_000L, 120_000L, 0.2f, 0.8f, KeyEstimate.Unknown("t"), emptyList(), endRms = 0.05f, peakBodyRms = 0.25f, outroStartMs = 105_000L)
        val inFeat = TransitionFeatures(0L, 30_000L, 0.2f, 0.8f, KeyEstimate.Unknown("t"), emptyList(), peakBodyRms = 0.3f, introDropMs = 12_000L)

        val recipe = AdaptiveTransitionPlanner.plan(
            outgoingGridTail = outGrid,
            incomingGridHead = inGrid,
            outgoingFeaturesTail = outFeat,
            incomingFeaturesHead = inFeat,
            requestedCrossfadeMs = 8000L,
            contentEndMs = 120_000L,
            incomingDurationMs = 180_000L,
        )
        assertEquals("tempo_diff_exceeded", recipe.reason)
        val plan = AdaptiveTransitionPlanner.toCrossfadePlan(recipe, 120_000L)!!
        assertTrue(plan.overlapMs <= 3500L, "async cue overlap=${plan.overlapMs}ms should be capped to avoid beat clashing")
        assertTrue(plan.incomingStartMs in 10_000L..12_000L, "async incomingStartMs=${plan.incomingStartMs} must cue right before introDropMs=12000")
        assertTrue(plan.aEndMs <= 108_000L, "async aEndMs=${plan.aEndMs} must honor Deck A outroStartMs=105000")
    }
}
