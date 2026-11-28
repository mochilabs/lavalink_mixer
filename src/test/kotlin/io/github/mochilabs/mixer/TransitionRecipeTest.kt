package io.github.mochilabs.mixer


import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransitionRecipeTest {
    @Test
    fun `evaluates volume ramps and bass cut automation correctly`() {
        val totalSamples = 96000L // 2.0s @ 48kHz
        val recipe = TransitionRecipe(
            strategy = TransitionStrategy.PHRASE_MATCHED_BASS_SWAP,
            totalSamples = totalSamples,
            sync = BeatSyncConfig(
                enabled = true,
                targetBpm = 120f,
                rateRatio = 1.0f,
                startSample = 0L,
                handoffSample = totalSamples,
            ),
            automations = listOf(
                ParamAutomation.VolumeRamp(
                    target = TrackTarget.OUTGOING,
                    startSample = 0L,
                    endSample = totalSamples,
                    fromGain = 1.0f,
                    toGain = 0.0f,
                    curve = RampCurve.LINEAR,
                ),
                ParamAutomation.VolumeRamp(
                    target = TrackTarget.INCOMING,
                    startSample = 0L,
                    endSample = totalSamples,
                    fromGain = 0.0f,
                    toGain = 1.0f,
                    curve = RampCurve.LINEAR,
                ),
                ParamAutomation.BassCut(
                    target = TrackTarget.INCOMING,
                    atSample = 0L,
                    muteLow = true,
                ),
                ParamAutomation.BassCut(
                    target = TrackTarget.INCOMING,
                    atSample = 48000L, // At 1 second, un-mute incoming bass
                    muteLow = false,
                ),
                ParamAutomation.BassCut(
                    target = TrackTarget.OUTGOING,
                    atSample = 48000L, // At 1 second, mute outgoing bass
                    muteLow = true,
                ),
            ),
        )

        // Mid-point gains (linear)
        assertEquals(0.5f, recipe.gainAt(TrackTarget.OUTGOING, 48000L, 1.0f), 0.01f)
        assertEquals(0.5f, recipe.gainAt(TrackTarget.INCOMING, 48000L, 0.0f), 0.01f)

        // Bass swap state before 48,000
        assertTrue(recipe.isBassMutedAt(TrackTarget.INCOMING, 24000L), "incoming bass must be muted before swap point")
        assertFalse(recipe.isBassMutedAt(TrackTarget.OUTGOING, 24000L), "outgoing bass must not be muted before swap point")

        // Bass swap state after 48,000
        assertFalse(recipe.isBassMutedAt(TrackTarget.INCOMING, 72000L), "incoming bass must be unmuted after swap point")
        assertTrue(recipe.isBassMutedAt(TrackTarget.OUTGOING, 72000L), "outgoing bass must be muted after swap point")
    }

    @Test
    fun `fade curves meet at the ends and differ in the middle`() {
        for (curve in RampCurve.entries) {
            assertEquals(1f, curve.gain(1f, 0f, 0f), 1e-6f, "$curve fade-out start")
            assertEquals(0f, curve.gain(1f, 0f, 1f), 1e-6f, "$curve fade-out end")
            assertEquals(0f, curve.gain(0f, 1f, 0f), 1e-6f, "$curve fade-in start")
            assertEquals(1f, curve.gain(0f, 1f, 1f), 1e-6f, "$curve fade-in end")
        }
        // A quarter in, the incoming track is quietest under the s-curve.
        val linear = RampCurve.LINEAR.gain(0f, 1f, 0.25f)
        val equalPower = RampCurve.EQUAL_POWER.gain(0f, 1f, 0.25f)
        val sCurve = RampCurve.S_CURVE.gain(0f, 1f, 0.25f)
        assertEquals(0.25f, linear, 1e-6f)
        assertEquals(0.38268f, equalPower, 1e-4f)
        assertEquals(0.15625f, sCurve, 1e-6f)
        // Ramps that do not end at zero start and finish at their own endpoints.
        for (curve in RampCurve.entries) {
            assertEquals(0.2f, curve.gain(0.2f, 1f, 0f), 1e-6f, "$curve partial fade-in start")
            assertEquals(1f, curve.gain(0.2f, 1f, 1f), 1e-6f, "$curve partial fade-in end")
            assertEquals(1f, curve.gain(1f, 0.2f, 0f), 1e-6f, "$curve partial fade-out start")
            assertEquals(0.2f, curve.gain(1f, 0.2f, 1f), 1e-6f, "$curve partial fade-out end")
        }
        // Out-of-range progress clamps instead of overshooting.
        assertEquals(1f, RampCurve.S_CURVE.gain(0f, 1f, 1.5f), 1e-6f)
    }

    @Test
    fun `curve wire names parse leniently and reject unknown names`() {
        assertEquals(RampCurve.EQUAL_POWER, RampCurve.fromWire("equalPower"))
        assertEquals(RampCurve.EQUAL_POWER, RampCurve.fromWire("equal-power"))
        assertEquals(RampCurve.S_CURVE, RampCurve.fromWire("sCurve"))
        assertEquals(RampCurve.S_CURVE, RampCurve.fromWire("S_CURVE"))
        assertEquals(RampCurve.LINEAR, RampCurve.fromWire("LINEAR"))
        assertEquals(null, RampCurve.fromWire("exponential"))
        for (curve in RampCurve.entries) assertEquals(curve, RampCurve.fromWire(curve.wireName))
    }

    @Test
    fun `withFadeCurve swaps equal power fades and keeps linear filter sweep ramps`() {
        val n = 48_000L
        val recipe = TransitionRecipe(
            strategy = TransitionStrategy.BEATMATCHED_BLEND,
            totalSamples = n,
            sync = BeatSyncConfig(enabled = false, targetBpm = 0f),
            automations = listOf(
                ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, n, 1f, 0f, RampCurve.EQUAL_POWER),
                ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, n, 0f, 1f, RampCurve.LINEAR),
                ParamAutomation.BassCut(TrackTarget.INCOMING, 0L, muteLow = true),
            ),
        )
        val swapped = recipe.withFadeCurve(RampCurve.S_CURVE)
        assertEquals(listOf(RampCurve.S_CURVE, RampCurve.LINEAR), swapped.volumeRamps.map { it.curve })
        assertEquals(1, swapped.bassCuts.size)
        assertTrue(recipe.withFadeCurve(RampCurve.EQUAL_POWER) === recipe)
        assertEquals(0.15625f, swapped.gainAt(TrackTarget.OUTGOING, n * 3 / 4, 1f), 1e-5f)
    }
}
