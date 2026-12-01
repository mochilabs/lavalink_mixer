package io.github.mochilabs.mixer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutomixRecipeBuilderTest {
    private val f = 240_000L // 5 s
    private val total = f + 24_000L
    private val progress = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    private val base = TransitionRecipe(
        strategy = TransitionStrategy.BEATMATCHED_BLEND,
        totalSamples = total,
        sync = BeatSyncConfig(enabled = true, targetBpm = 120f, handoffSample = total),
        reason = "beat_matched",
    )

    private fun build(axes: ResolvedAxes, hint: Long? = null, beat: Double? = 24_000.0) =
        AutomixRecipeBuilder.build(base, f, axes, hint, beat)

    private fun allAxes(): List<ResolvedAxes> = buildList {
        for (v in VolumeMode.entries) for (e in EqMode.entries) for (fi in FilterMode.entries) for (x in EffectMode.entries) {
            add(ResolvedAxes(v, e, fi, x))
        }
    }

    private fun axes(
        v: VolumeMode = VolumeMode.SMOOTH_CROSSFADE, e: EqMode = EqMode.CENTER_BASS_SWAP,
        fi: FilterMode = FilterMode.NONE, x: EffectMode = EffectMode.NONE,
    ) = ResolvedAxes(v, e, fi, x)

    @Test
    fun `the tape stop starts at the shared cut, crosses over inside the cut ramp, and runs to the window end`() {
        val r = build(axes(v = VolumeMode.FADE_IN_CUT_OUT, x = EffectMode.TAPE_STOP), beat = null)
        val p = assertNotNull(r.effect)
        assertEquals(EffectType.TAPE_STOP, p.type)
        // One second, since the window (5 s) is long enough; the cut and the stop start one second before the end.
        val start = f - 48_000L
        assertEquals(48_000, p.delaySamples)
        assertEquals(TapeStop.FADE_SAMPLES, p.tailMaxSamples)
        assertEquals(0f, r.effectSendAt(start - 1))
        assertEquals(1f, r.effectSendAt(start + CUT_RAMP_SAMPLES), 1e-4f)
        assertEquals(1f, r.effectSendAt(f - 1), 1e-4f)
        assertEquals(1f, r.dryGainAt(start - 1))
        assertEquals(0f, r.dryGainAt(start + CUT_RAMP_SAMPLES), 1e-4f)
        // The dry and wet levels cross over without a hole or a bump: their sum stays within the cut ramp's bounds.
        for (s in start..start + CUT_RAMP_SAMPLES step 40L) {
            val sum = r.dryGainAt(s) + r.effectSendAt(s)
            assertTrue(sum in 0.95f..1.05f, "dry+wet at $s: $sum")
        }
    }

    @Test
    fun `the tape stop shortens on a short window and follows an earlier bar cut`() {
        val short = AutomixRecipeBuilder.build(base, 120_000L, axes(v = VolumeMode.FADE_IN_CUT_OUT, x = EffectMode.TAPE_STOP), null, null)
        assertEquals(48_000, assertNotNull(short.effect).delaySamples, "2.5 s window: 40% is 1 s")
        val tiny = AutomixRecipeBuilder.build(base, 48_000L, axes(v = VolumeMode.FADE_IN_CUT_OUT, x = EffectMode.TAPE_STOP), null, null)
        assertEquals(19_200, assertNotNull(tiny.effect).delaySamples, "40% of a 1 s window")
        // A bar before the end is earlier than the stop's own start here (4 beats of 0.5 s = 2 s): the stop starts at the
        // cut and is capped at 1.5 s, so it ends before the window does.
        val bar = build(axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, x = EffectMode.TAPE_STOP), beat = 24_000.0)
        val p = assertNotNull(bar.effect)
        assertEquals(72_000, p.delaySamples)
        val cut = f - 96_000L
        assertEquals(0f, bar.effectSendAt(cut - 1))
        assertEquals(1f, bar.effectSendAt(cut + CUT_RAMP_SAMPLES), 1e-4f)
        assertEquals(1f, bar.dryGainAt(cut - 1))
    }

    @Test
    fun `the tape stop and the growing reverb keep the incoming track out until the effect is nearly over`() {
        // Tape stop: the stop runs the last second (192,000..240,000); the incoming track drops in 75% of the way through.
        val tape = build(axes(v = VolumeMode.FADE_IN_CUT_OUT, e = EqMode.NONE, x = EffectMode.TAPE_STOP), beat = null)
        val tapeEntry = f - 48_000L + 36_000L
        assertEquals(0f, tape.cutGainAt(TrackTarget.INCOMING, f / 2))
        assertEquals(0f, tape.cutGainAt(TrackTarget.INCOMING, tapeEntry))
        assertEquals(1f, tape.cutGainAt(TrackTarget.INCOMING, tapeEntry + CUT_RAMP_SAMPLES), 1e-4f)
        assertEquals(1f, tape.cutGainAt(TrackTarget.OUTGOING, f / 2), "the outgoing track is not gated")
        // Reverb that grows to the end: the incoming track enters at 80% of the window over 50 ms.
        val reverb = build(axes(v = VolumeMode.SMOOTH_CROSSFADE, e = EqMode.NONE, x = EffectMode.REVERB_OUT_END))
        val entry = (f * 0.8).toLong()
        assertEquals(0f, reverb.cutGainAt(TrackTarget.INCOMING, entry - 1))
        assertEquals(1f, reverb.cutGainAt(TrackTarget.INCOMING, entry + 2_400), 1e-4f)
        // The incoming volume mode has already brought the track up by then, so it does not start from zero twice.
        assertTrue(reverb.gainAt(TrackTarget.INCOMING, entry + 2_400, 0f) > 0.8f)
        // Other effects and no effect leave the incoming track alone.
        for (x in listOf(EffectMode.NONE, EffectMode.REVERB_OUT_CENTER, EffectMode.REVERB_CUT_END, EffectMode.ECHO_HALF_OUT_END)) {
            val r = build(axes(v = VolumeMode.SMOOTH_CROSSFADE, x = x))
            assertEquals(1f, r.cutGainAt(TrackTarget.INCOMING, 0L), x.wireName)
        }
        // A cut-in volume mode keeps its own, earlier cut-in; the later effect entry wins.
        val both = build(axes(v = VolumeMode.CUT_IN_FADE_OUT, e = EqMode.NONE, x = EffectMode.REVERB_OUT_END))
        assertEquals(0f, both.cutGainAt(TrackTarget.INCOMING, entry - 1))
    }

    @Test
    fun `resonantLowpassOut sweeps the outgoing track down with a resonant peak`() {
        val r = build(axes(fi = FilterMode.RESONANT_LOWPASS_OUT))
        assertEquals(FilterType.LOW_PASS, r.filterTypeOf(TrackTarget.OUTGOING))
        assertEquals(3.0f, r.filterQOf(TrackTarget.OUTGOING))
        assertNull(r.filterTypeOf(TrackTarget.INCOMING))
        assertNull(r.effect)
        val start = r.filterCutoffHz(TrackTarget.OUTGOING, 0L)
        val end = r.filterCutoffHz(TrackTarget.OUTGOING, f)
        assertEquals(20_000f, start, 1f)
        assertEquals(220f, end, 1f)
        // The plain low-pass sweep stays Butterworth.
        assertEquals(0.70710677f, build(axes(fi = FilterMode.LOWPASS_OUT)).filterQOf(TrackTarget.OUTGOING), 1e-5f)
    }

    @Test
    fun `distanceOut low-passes the outgoing track and adds a short quiet reverb through the effect slot`() {
        val r = build(axes(fi = FilterMode.DISTANCE_OUT))
        assertEquals(FilterType.LOW_PASS, r.filterTypeOf(TrackTarget.OUTGOING))
        assertEquals(1_500f, r.filterCutoffHz(TrackTarget.OUTGOING, f), 1f)
        val p = assertNotNull(r.effect)
        assertEquals(EffectType.REVERB, p.type)
        assertEquals(0.6f, p.rt60Sec)
        assertEquals(38_400, p.tailMaxSamples)
        assertEquals(0f, r.effectSendAt((f * 0.1).toLong()), 1e-3f)
        assertEquals(0.35f, r.effectSendAt(f - 1), 0.01f)
        assertEquals(0f, r.effectSendAt(f))
        assertTrue((0 until 20).all { r.effectSendAt(f * it / 20) in 0f..0.35f })
    }

    @Test
    fun `echoFreeOutEnd is a fixed 360 ms echo that rises over the last 1_2 s and ignores the beat`() {
        val noBeat = build(axes(x = EffectMode.ECHO_FREE_OUT_END), beat = null)
        val fast = build(axes(x = EffectMode.ECHO_FREE_OUT_END), beat = 6_000.0)
        val slow = build(axes(x = EffectMode.ECHO_FREE_OUT_END), beat = 40_000.0)
        for (r in listOf(noBeat, fast, slow)) {
            val p = assertNotNull(r.effect)
            assertEquals(EffectType.ECHO, p.type)
            assertEquals(17_280, p.delaySamples)
            assertEquals(0.4f, p.feedback)
            assertTrue(p.loopFilter, "the repeats darken in the loop filter")
            assertEquals(69_120, p.tailMaxSamples)
            val start = f - 57_600L
            assertEquals(0f, r.effectSendAt(start - 1))
            assertEquals(0.75f, r.effectSendAt(f - 1), 0.01f)
            assertEquals(0f, r.effectSendAt(f))
            // The dry signal is not cut: the volume mode fades it.
            assertEquals(1f, r.dryGainAt(f - 1))
        }
        // The beat only moves the bass swap; the echo and its send are the same.
        assertEquals(noBeat.effect, fast.effect)
        assertEquals(noBeat.effect, slow.effect)
        for (at in listOf(f - 60_000L, f - 30_000L, f - 1)) assertEquals(noBeat.effectSendAt(at), slow.effectSendAt(at), 1e-6f)
        // A window shorter than the build-up (forced here; the selector needs 2.5 s) starts at 30% of it.
        val tiny = AutomixRecipeBuilder.build(base, 60_000L, axes(x = EffectMode.ECHO_FREE_OUT_END), null, null)
        assertEquals(0f, tiny.effectSendAt((60_000 * 0.3).toLong() - 1))
        assertTrue(tiny.effectSendAt(60_000 * 6 / 10) > 0f)
        // The 2.5 s window the selector allows starts at 52%.
        val gate = AutomixRecipeBuilder.build(base, 120_000L, axes(x = EffectMode.ECHO_FREE_OUT_END), null, null)
        assertEquals(0f, gate.effectSendAt(120_000 * 5 / 10))
        assertTrue(gate.effectSendAt(120_000 * 8 / 10) > 0f)
    }

    @Test
    fun `every axis combination builds on windows too short for its gates`() {
        // The selector never picks these, but forced axes skip its gates; the builder must clamp, not throw.
        for (tiny in listOf(1L, 100L, 480L, 960L, 2_000L)) for (a in allAxes()) {
            val r = AutomixRecipeBuilder.build(base, tiny, a, null, 24_000.0)
            assertEquals(tiny, r.fadeSamples, a.describe())
            for (s in listOf(0L, tiny / 2, tiny)) assertTrue(r.effectSendAt(s) in 0f..1f, "${a.describe()} f=$tiny s=$s")
        }
    }

    @Test
    fun `every axis combination builds a bounded finite recipe`() {
        for (a in allAxes()) {
            val r = build(a)
            assertEquals(f, r.fadeSamples, a.describe())
            assertEquals(a, r.axes)
            assertEquals(base.strategy, r.strategy)
            assertEquals(base.sync, r.sync)
            assertEquals(total, r.totalSamples)
            for (auto in r.automations) {
                when (auto) {
                    is ParamAutomation.VolumeRamp -> assertBounds(a, auto.startSample, auto.endSample)
                    is ParamAutomation.EqBandRamp -> assertBounds(a, auto.startSample, auto.endSample)
                    is ParamAutomation.EffectSend -> assertBounds(a, auto.startSample, auto.endSample)
                    is ParamAutomation.FilterCutoff -> {
                        assertBounds(a, auto.startSample, auto.endSample)
                        assertTrue(auto.startHz in 20f..20_000f && auto.endHz in 20f..20_000f, a.describe())
                    }
                    is ParamAutomation.DryCut -> assertBounds(a, auto.atSample, auto.atSample + auto.rampSamples)
                    is ParamAutomation.CutIn -> assertBounds(a, auto.atSample, auto.atSample + auto.rampSamples)
                    is ParamAutomation.BassCut -> error("axes recipes use EqBandRamp, not BassCut: ${a.describe()}")
                }
            }
            for (p in progress) {
                val s = (p * f).toLong()
                for (t in TrackTarget.entries) {
                    val g = r.gainAt(t, s, if (t == TrackTarget.OUTGOING) 1f else 0f)
                    assertTrue(g.isFinite() && g in -0.001f..1.001f, "${a.describe()} $t p=$p gain=$g")
                    assertTrue(r.cutGainAt(t, s) in 0f..1f)
                    for (b in EqBand.entries) assertTrue(r.eqBandGainAt(t, b, s) in -0.001f..1.001f)
                }
                assertTrue(r.effectSendAt(s) in 0f..1f)
                assertTrue(r.dryGainAt(s) in 0f..1f)
            }
            assertEquals(0f, r.effectSendAt(f), a.describe())
            assertEquals(0f, r.dryGainAt(f), a.describe())
            assertEquals(a.effect == EffectMode.NONE && !a.filter.borrowsEffectSlot, r.effect == null, a.describe())
        }
    }

    private fun assertBounds(a: ResolvedAxes, start: Long, end: Long) {
        assertTrue(start >= 0L && end <= f && start <= end, "${a.describe()} automation [$start,$end] outside [0,$f]")
    }

    @Test
    fun `smooth crossfade is an S curve over the whole window`() {
        val r = build(axes())
        assertEquals(1f, r.gainAt(TrackTarget.OUTGOING, 0L, 1f), 1e-5f)
        assertEquals(0.5f, r.gainAt(TrackTarget.OUTGOING, f / 2, 1f), 1e-4f)
        assertEquals(0.5f, r.gainAt(TrackTarget.INCOMING, f / 2, 0f), 1e-4f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f, 0f), 1e-5f)
    }

    @Test
    fun `overlap holds the outgoing track until three quarters`() {
        val r = build(axes(v = VolumeMode.OVERLAP))
        assertEquals(1f, r.gainAt(TrackTarget.OUTGOING, f / 2, 1f), 1e-5f)
        assertEquals(0f, r.gainAt(TrackTarget.OUTGOING, f, 1f), 1e-5f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f / 4, 0f), 1e-5f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f * 3 / 4, 0f), 1e-5f)
    }

    @Test
    fun `fade in fade out never plays both tracks at once`() {
        val r = build(axes(v = VolumeMode.FADE_IN_FADE_OUT))
        assertEquals(0f, r.gainAt(TrackTarget.OUTGOING, f / 2, 1f), 1e-5f)
        assertEquals(0f, r.gainAt(TrackTarget.INCOMING, f / 2, 0f), 1e-5f)
        assertEquals(0f, r.gainAt(TrackTarget.INCOMING, f / 4, 0f), 1e-5f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f, 0f), 1e-5f)
    }

    @Test
    fun `cut in lines up with the bass swap point`() {
        val a = axes(v = VolumeMode.CUT_IN_FADE_OUT, e = EqMode.CENTER_BASS_SWAP)
        val r = build(a, beat = null)
        val cut = r.automations.filterIsInstance<ParamAutomation.CutIn>().single()
        val swap = r.automations.filterIsInstance<ParamAutomation.EqBandRamp>()
            .first { it.target == TrackTarget.OUTGOING && it.band == EqBand.LOW }
        assertEquals(swap.startSample, cut.atSample)
        assertEquals(0f, r.cutGainAt(TrackTarget.INCOMING, cut.atSample - 1))
        assertEquals(1f, r.cutGainAt(TrackTarget.INCOMING, cut.atSample + CUT_RAMP_SAMPLES))
        // quick bass cut and three-band have no swap point, so the cut-in sits mid window.
        for (e in listOf(EqMode.QUICK_BASS_CUT, EqMode.THREE_BAND_FADE)) {
            val c = build(axes(v = VolumeMode.CUT_IN_FADE_OUT, e = e)).automations
                .filterIsInstance<ParamAutomation.CutIn>().single()
            assertEquals(f / 2, c.atSample)
        }
    }

    @Test
    fun `fade in cut out cuts at the effect dry cut or just before the window ends`() {
        val plain = build(axes(v = VolumeMode.FADE_IN_CUT_OUT))
        assertEquals(f - CUT_RAMP_SAMPLES, plain.automations.filterIsInstance<ParamAutomation.DryCut>().single().atSample)
        for ((effect, frac) in listOf(EffectMode.REVERB_CUT_END to 0.85, EffectMode.ECHO_HALF_CUT_END to 0.88)) {
            val r = build(axes(v = VolumeMode.FADE_IN_CUT_OUT, x = effect))
            val cuts = r.automations.filterIsInstance<ParamAutomation.DryCut>()
            assertEquals(1, cuts.size, effect.name)
            assertEquals(Math.round(f * frac), cuts.single().atSample, effect.name)
            val inRamp = r.volumeRamps.first { it.target == TrackTarget.INCOMING }
            assertEquals(cuts.single().atSample, inRamp.endSample, "incoming is fully up when the dry signal is cut")
        }
    }

    @Test
    fun `swap point stays at least one swap ramp before the dry cut`() {
        val swapRamp = AutomixRecipeBuilder.swapRampSamples(f)
        for (e in listOf(EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.START_BASS_SWAP)) {
            for (x in listOf(EffectMode.REVERB_CUT_END, EffectMode.ECHO_HALF_CUT_END)) {
                for (hint in listOf(null, (f * 0.89).toLong())) {
                    for (v in listOf(VolumeMode.SMOOTH_CROSSFADE, VolumeMode.CUT_IN_FADE_OUT, VolumeMode.FADE_IN_CUT_OUT)) {
                        val r = build(axes(v = v, e = e, x = x), hint)
                        val dry = r.automations.filterIsInstance<ParamAutomation.DryCut>().single().atSample
                        val w = r.automations.filterIsInstance<ParamAutomation.EqBandRamp>()
                            .first { it.target == TrackTarget.OUTGOING }.startSample
                        assertTrue(w <= dry - swapRamp, "$e $x hint=$hint w=$w dry=$dry")
                        r.automations.filterIsInstance<ParamAutomation.CutIn>().forEach {
                            assertTrue(it.atSample <= dry - swapRamp, "cut-in $e $x")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `bass swap uses the hint, else snaps to a beat, else the default`() {
        val swapStart = { r: TransitionRecipe ->
            r.automations.filterIsInstance<ParamAutomation.EqBandRamp>()
                .first { it.target == TrackTarget.OUTGOING }.startSample
        }
        assertEquals(100_000L, swapStart(build(axes(), hint = 100_000L)))
        // Out-of-range hint falls back to the mode default (0.485F).
        assertEquals(Math.round(f * 0.485), swapStart(build(axes(), hint = 5L, beat = null)))
        // No hint: 0.485F = 116400 snaps to the nearest 24000-sample beat.
        assertEquals(120_000L, swapStart(build(axes())))
        assertEquals(Math.round(f * 0.20), swapStart(build(axes(e = EqMode.START_BASS_SWAP), beat = null)))
        assertEquals(Math.round(f * 0.80), swapStart(build(axes(e = EqMode.END_BASS_SWAP), beat = null)))
    }

    @Test
    fun `incoming low band is muted until the swap and the outgoing one is gone after it`() {
        val r = build(axes(e = EqMode.CENTER_BASS_SWAP), beat = null)
        val w = Math.round(f * 0.485)
        assertEquals(0f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, 0L))
        assertEquals(0f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, w))
        assertEquals(1f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, f))
        assertEquals(1f, r.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, w))
        assertEquals(0f, r.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, f))
    }

    @Test
    fun `quick bass cut drops the outgoing bass early and leaves the incoming one alone`() {
        val r = build(axes(e = EqMode.QUICK_BASS_CUT))
        val at = Math.round(f * 0.05)
        assertEquals(1f, r.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, at))
        assertEquals(0f, r.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, at + 384), 1e-5f)
        assertEquals(1f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, 0L))
    }

    @Test
    fun `three band fade moves the faders only in the outer thirds`() {
        val r = build(axes(e = EqMode.THREE_BAND_FADE))
        assertEquals(1f, r.gainAt(TrackTarget.OUTGOING, f * 2 / 3, 1f), 1e-5f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f / 3, 0f), 1e-5f)
        assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f - 1, 0f), 1e-5f)
        assertEquals(0f, r.gainAt(TrackTarget.OUTGOING, f, 1f), 1e-5f)
        // Band ramps follow the table: out high ends at 0.65F, in low starts at 0.35F.
        assertEquals(0f, r.eqBandGainAt(TrackTarget.OUTGOING, EqBand.HIGH, Math.round(f * 0.65)), 1e-5f)
        assertEquals(0f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, Math.round(f * 0.35)), 1e-5f)
        assertEquals(1f, r.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, Math.round(f * 0.85)), 1e-5f)
    }

    @Test
    fun `filters sweep on a log scale and hold their end value`() {
        val r = build(axes(fi = FilterMode.LOWPASS_IN_HIGHPASS_OUT))
        val mid = f / 2
        assertEquals(Math.sqrt(220.0 * 20_000.0).toFloat(), r.filterCutoffHz(TrackTarget.INCOMING, mid), 20f)
        assertEquals(Math.sqrt(20.0 * 4_500.0).toFloat(), r.filterCutoffHz(TrackTarget.OUTGOING, mid), 2f)
        assertEquals(20_000f, r.filterCutoffHz(TrackTarget.INCOMING, f + 5000L))
        assertTrue(build(axes()).filterCutoffHz(TrackTarget.OUTGOING, mid).isNaN())
        assertEquals(FilterType.HIGH_PASS, r.filterSweeps.first { it.target == TrackTarget.OUTGOING }.type)
        assertEquals(FilterType.LOW_PASS, r.filterSweeps.first { it.target == TrackTarget.INCOMING }.type)
    }

    @Test
    fun `highpass modes sweep the right track on a log scale and hold the end value`() {
        val mid = f / 2
        fun hz(r: TransitionRecipe, t: TrackTarget) = r.filterCutoffHz(t, mid)
        val inOnly = build(axes(e = EqMode.NONE, fi = FilterMode.HIGHPASS_IN))
        assertEquals(Math.sqrt(4_500.0 * 20.0).toFloat(), hz(inOnly, TrackTarget.INCOMING), 2f)
        assertTrue(hz(inOnly, TrackTarget.OUTGOING).isNaN())
        assertEquals(20f, inOnly.filterCutoffHz(TrackTarget.INCOMING, f + 5000L))
        assertEquals(FilterType.HIGH_PASS, inOnly.filterTypeOf(TrackTarget.INCOMING))
        val outOnly = build(axes(e = EqMode.NONE, fi = FilterMode.HIGHPASS_OUT))
        assertEquals(Math.sqrt(20.0 * 4_500.0).toFloat(), hz(outOnly, TrackTarget.OUTGOING), 2f)
        assertEquals(4_500f, outOnly.filterCutoffHz(TrackTarget.OUTGOING, f))
        assertTrue(hz(outOnly, TrackTarget.INCOMING).isNaN())
        val half = build(axes(e = EqMode.NONE, fi = FilterMode.HIGHPASS_HALF_OUT))
        assertEquals(1_000f, half.filterCutoffHz(TrackTarget.OUTGOING, f))
        assertEquals(FilterType.HIGH_PASS, half.filterTypeOf(TrackTarget.OUTGOING))
        val both = build(axes(e = EqMode.NONE, fi = FilterMode.HIGHPASS_IN_HIGHPASS_OUT))
        assertEquals(FilterType.HIGH_PASS, both.filterTypeOf(TrackTarget.OUTGOING))
        assertEquals(FilterType.HIGH_PASS, both.filterTypeOf(TrackTarget.INCOMING))
        val mixed = build(axes(e = EqMode.NONE, fi = FilterMode.HIGHPASS_IN_LOWPASS_OUT))
        assertEquals(FilterType.LOW_PASS, mixed.filterTypeOf(TrackTarget.OUTGOING))
        assertEquals(FilterType.HIGH_PASS, mixed.filterTypeOf(TrackTarget.INCOMING))
        assertEquals(220f, mixed.filterCutoffHz(TrackTarget.OUTGOING, f))
        assertEquals(20f, mixed.filterCutoffHz(TrackTarget.INCOMING, f))
        // The bass of a high-passed track is gone once the cutoff passes about 100 Hz: later than a quarter of the window.
        val gone = (0..100).first { hz(outOnly, TrackTarget.OUTGOING).let { _ -> outOnly.filterCutoffHz(TrackTarget.OUTGOING, f * it / 100) > 100f } }
        assertTrue(gone in 25..35, "outgoing bass gone at $gone%")
    }

    @Test
    fun `reverb effects send from the outgoing track and bound the tail`() {
        val center = build(axes(x = EffectMode.REVERB_OUT_CENTER))
        assertEquals(0f, center.effectSendAt((f * 0.29).toLong()))
        assertEquals(0.7f, center.effectSendAt(f / 2), 1e-4f)
        assertEquals(0f, center.effectSendAt((f * 0.71).toLong()), 1e-4f)
        val params = assertNotNull(center.effect)
        assertEquals(EffectType.REVERB, params.type)
        assertEquals(1.0f, params.rt60Sec)
        assertEquals(57_600, params.tailMaxSamples)
        val outEnd = build(axes(x = EffectMode.REVERB_OUT_END))
        assertEquals(0.45f, outEnd.effectSendAt(f - 1), 0.01f)
        assertEquals(0f, outEnd.effectSendAt(f))
        // The reverb must already be there while the outgoing track is still audible: a fifth of the peak by a
        // quarter of the window, well over half by the middle (a linear ramp from 0.3F gave 0.27 of 0.75 at the middle).
        assertEquals(0f, outEnd.effectSendAt((f * 0.1).toLong()), 1e-3f)
        assertTrue(outEnd.effectSendAt(f / 4) > 0.45f * 0.2f, "send at a quarter: ${outEnd.effectSendAt(f / 4)}")
        assertTrue(outEnd.effectSendAt(f / 2) > 0.45f * 0.55f, "send at the middle: ${outEnd.effectSendAt(f / 2)}")
        val cutEnd = build(axes(x = EffectMode.REVERB_CUT_END))
        assertEquals(0.85f, cutEnd.effectSendAt(Math.round(f * 0.85)), 1e-3f)
        assertEquals(1f, cutEnd.dryGainAt(Math.round(f * 0.85) - 1))
        assertEquals(0f, cutEnd.dryGainAt(Math.round(f * 0.85) + CUT_RAMP_SAMPLES))
    }

    @Test
    fun `echo is half a beat, clamped, with a bounded tail`() {
        val r = build(axes(x = EffectMode.ECHO_HALF_CUT_END), beat = 24_000.0)
        val p = assertNotNull(r.effect)
        assertEquals(EffectType.ECHO, p.type)
        assertEquals(12_000, p.delaySamples)
        assertEquals(0.45f, p.feedback)
        assertTrue(kotlin.math.abs(p.tailMaxSamples - Math.round(8.7 * 12_000).toInt()) <= 1)
        // Slow tempo: the half beat is clamped to 650 ms and the tail to 4 s.
        val slow = assertNotNull(build(axes(x = EffectMode.ECHO_HALF_CUT_END), beat = 80_000.0).effect)
        assertEquals(31_200, slow.delaySamples)
        assertEquals(4 * 48_000, slow.tailMaxSamples)
        // Fast tempo clamps to 100 ms.
        assertEquals(4_800, assertNotNull(build(axes(x = EffectMode.ECHO_HALF_CUT_END), beat = 6_000.0).effect).delaySamples)
        // Send starts two beats before the end (1 - 2*beat/F), never later than 0.86F.
        val send = r.automations.filterIsInstance<ParamAutomation.EffectSend>().first()
        assertTrue(kotlin.math.abs(send.startSample - Math.round(f * (1.0 - 2.0 * 24_000.0 / f))) <= 1)
        val late = build(axes(x = EffectMode.ECHO_HALF_CUT_END), beat = 200.0)
        assertTrue(late.automations.filterIsInstance<ParamAutomation.EffectSend>().first().startSample >= Math.round(f * 0.86) - 1)
        assertEquals(0f, r.effectSendAt(f))
    }

    private fun cuts(r: TransitionRecipe) = r.automations.filterIsInstance<ParamAutomation.DryCut>()

    @Test
    fun `center cut cuts the outgoing track and gates the incoming one at the same sample`() {
        // Bar = 96000, so 0.5F = 120000 snaps to one bar (0.4F), inside the allowed 0.35F..0.65F.
        val r = build(axes(v = VolumeMode.CENTER_CUT, e = EqMode.START_BASS_SWAP))
        val cut = cuts(r).single()
        assertEquals(96_000L, cut.atSample)
        assertEquals(cut.atSample, r.automations.filterIsInstance<ParamAutomation.CutIn>().single().atSample)
        assertEquals(0f, r.cutGainAt(TrackTarget.INCOMING, cut.atSample - 1))
        assertEquals(1f, r.dryGainAt(cut.atSample - 1))
        assertEquals(0f, r.dryGainAt(cut.atSample + CUT_RAMP_SAMPLES))
        // Without a grid the cut sits at mid-window.
        assertEquals(f / 2, cuts(build(axes(v = VolumeMode.CENTER_CUT), beat = null)).single().atSample)
    }

    @Test
    fun `linear crossfade is a straight line and fade in fast out loses the outgoing track by a quarter`() {
        val lin = build(axes(v = VolumeMode.LINEAR_CROSSFADE))
        assertEquals(0.75f, lin.gainAt(TrackTarget.OUTGOING, f / 4, 1f), 1e-4f)
        assertEquals(0.5f, lin.gainAt(TrackTarget.INCOMING, f / 2, 0f), 1e-4f)
        val fast = build(axes(v = VolumeMode.FADE_IN_FAST_OUT, e = EqMode.START_BASS_SWAP))
        assertEquals(0f, fast.gainAt(TrackTarget.OUTGOING, f / 4, 1f), 1e-5f)
        assertTrue(fast.gainAt(TrackTarget.INCOMING, f / 2, 0f) in 0.1f..0.9f)
        assertEquals(1f, fast.gainAt(TrackTarget.INCOMING, f, 0f), 1e-5f)
        // The incoming bass is in before the outgoing track is gone, even for a late hint.
        val swapRamp = AutomixRecipeBuilder.swapRampSamples(f)
        val late = build(axes(v = VolumeMode.FADE_IN_FAST_OUT, e = EqMode.START_BASS_SWAP), hint = (f * 0.2).toLong())
        val inEnd = late.automations.filterIsInstance<ParamAutomation.EqBandRamp>()
            .last { it.target == TrackTarget.INCOMING }.endSample
        assertTrue(inEnd <= f / 4, "incoming bass in at $inEnd, outgoing gone at ${f / 4} (ramp $swapRamp)")
    }

    @Test
    fun `bar cut modes cut one bar before the end and keep the outgoing track at full until then`() {
        for (v in listOf(VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE)) {
            val r = build(axes(v = v))
            assertEquals(f - 96_000L, cuts(r).single().atSample, v.name)
            assertEquals(1f, r.gainAt(TrackTarget.OUTGOING, f - 100_000L, 1f), 1e-5f)
            assertEquals(1f, r.gainAt(TrackTarget.INCOMING, f, 0f), 1e-5f)
        }
        // Overlap: the incoming track is up by a quarter. Fade-in: it only arrives at the cut.
        assertEquals(1f, build(axes(v = VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE)).gainAt(TrackTarget.INCOMING, f / 4, 0f), 1e-5f)
        assertTrue(build(axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE)).gainAt(TrackTarget.INCOMING, f / 4, 0f) < 0.95f)
        // A bar longer than half the window never pulls the cut before mid-window.
        assertEquals(f / 2, cuts(build(axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE), beat = 100_000.0)).single().atSample)
    }

    @Test
    fun `the earlier of a volume cut and an effect cut wins and the swap and send follow it`() {
        val swapRamp = AutomixRecipeBuilder.swapRampSamples(f)
        for (x in listOf(EffectMode.REVERB_CUT_END, EffectMode.ECHO_HALF_CUT_END)) {
            val r = build(axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, x = x))
            val cut = cuts(r).single().atSample
            assertEquals(f - 96_000L, cut, x.name) // 0.6F is earlier than 0.85F / 0.88F
            val sends = r.automations.filterIsInstance<ParamAutomation.EffectSend>()
            assertTrue(sends.all { it.startSample <= cut }, "send starts after the cut: $x")
            assertEquals(cut, sends.first().endSample, x.name)
            val swap = r.automations.filterIsInstance<ParamAutomation.EqBandRamp>().first { it.target == TrackTarget.OUTGOING }
            assertTrue(swap.startSample <= cut - swapRamp, "swap ${swap.startSample} cut $cut")
        }
        // The effect's own cut stays when it comes first (long bar, late cut).
        val own = build(axes(v = VolumeMode.FADE_IN_CUT_OUT, x = EffectMode.REVERB_CUT_END))
        assertEquals(Math.round(f * 0.85), cuts(own).single().atSample)
    }

    @Test
    fun `every cutting volume mode keeps the swap one ramp before its cut`() {
        val swapRamp = AutomixRecipeBuilder.swapRampSamples(f)
        for (v in VolumeMode.entries.filter { it.cutsOutgoing }) {
            for (e in listOf(EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.START_BASS_SWAP)) {
                for (hint in listOf(null, (f * 0.89).toLong())) {
                    val r = build(axes(v = v, e = e), hint)
                    val cut = cuts(r).single().atSample
                    val w = r.automations.filterIsInstance<ParamAutomation.EqBandRamp>().first { it.target == TrackTarget.OUTGOING }.startSample
                    assertTrue(w <= cut - swapRamp, "$v $e hint=$hint w=$w cut=$cut")
                }
            }
        }
    }

    @Test
    fun `long bass cut and bass fade out only touch the outgoing low band`() {
        val long = build(axes(e = EqMode.LONG_BASS_CUT))
        assertEquals(1f, long.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, Math.round(f * 0.05)), 1e-5f)
        assertTrue(long.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, Math.round(f * 0.15)) in 0.2f..0.9f)
        assertEquals(0f, long.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, Math.round(f * 0.25)), 1e-5f)
        assertEquals(0f, long.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, f), 1e-5f)
        assertEquals(1f, long.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, 0L))
        val fade = build(axes(e = EqMode.BASS_FADE_OUT))
        assertEquals(1f, fade.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, 0L), 1e-5f)
        assertTrue(fade.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, f / 2) in 0.3f..0.9f)
        assertEquals(0f, fade.eqBandGainAt(TrackTarget.OUTGOING, EqBand.LOW, f), 1e-5f)
        assertEquals(1f, fade.eqBandGainAt(TrackTarget.INCOMING, EqBand.LOW, f / 2))
    }

    @Test
    fun `eq none adds no band automation`() {
        assertTrue(build(axes(e = EqMode.NONE)).automations.none { it is ParamAutomation.EqBandRamp })
    }

    @Test
    fun `echo and delay modes size their delay from the beat and differ in feedback and loop filter`() {
        val modes = listOf(
            Triple(EffectMode.ECHO_HALF_CUT_END, 12_000, true), Triple(EffectMode.ECHO_HALF_OUT_END, 12_000, false),
            Triple(EffectMode.ECHO_THREE_QUARTER_CUT_END, 18_000, true), Triple(EffectMode.ECHO_THREE_QUARTER_OUT_END, 18_000, false),
            Triple(EffectMode.ECHO_ONE_CUT_END, 24_000, true), Triple(EffectMode.ECHO_ONE_OUT_END, 24_000, false),
            Triple(EffectMode.DELAY_HALF_CUT_END, 12_000, true), Triple(EffectMode.DELAY_THREE_QUARTER_CUT_END, 18_000, true),
        )
        for ((x, delay, cutEnd) in modes) {
            val r = build(axes(x = x), beat = 24_000.0)
            val p = assertNotNull(r.effect, x.name)
            assertEquals(EffectType.ECHO, p.type, x.name)
            assertEquals(delay, p.delaySamples, x.name)
            val isDelay = x.family == EffectFamily.DELAY
            assertEquals(if (isDelay) 0.3f else 0.45f, p.feedback, x.name)
            assertEquals(!isDelay, p.loopFilter, x.name)
            assertTrue(p.tailMaxSamples in delay..4 * 48_000, "${x.name} tail ${p.tailMaxSamples}")
            assertEquals(0f, r.effectSendAt(f), x.name)
            val cuts = cuts(r)
            if (cutEnd) {
                assertEquals(Math.round(f * 0.88), cuts.single().atSample, x.name)
                assertEquals(0.85f, r.effectSendAt(Math.round(f * 0.88)), 1e-3f, x.name)
            } else {
                assertTrue(cuts.isEmpty(), "${x.name} must not cut the dry signal")
                assertTrue(r.effectSendAt(f - 1) > 0.7f, x.name)
                assertEquals(0f, r.effectSendAt(Math.round(f * 0.5)), x.name)
            }
        }
        // A slow tempo clamps one beat to 650 ms; a delay's tail is shorter than the echo's.
        assertEquals(31_200, assertNotNull(build(axes(x = EffectMode.ECHO_ONE_OUT_END), beat = 80_000.0).effect).delaySamples)
        val echoTail = assertNotNull(build(axes(x = EffectMode.ECHO_HALF_CUT_END)).effect).tailMaxSamples
        val delayTail = assertNotNull(build(axes(x = EffectMode.DELAY_HALF_CUT_END)).effect).tailMaxSamples
        assertTrue(delayTail < echoTail)
    }

    @Test
    fun `noise out end high-passes the outgoing track and ramps a riser over the last bars`() {
        // Beat 12000: two bars = 96000 fit before the end (start 0.6F), so the riser is two bars long.
        val r = build(axes(e = EqMode.START_BASS_SWAP, fi = FilterMode.NOISE_OUT_END), beat = 12_000.0)
        val p = assertNotNull(r.effect)
        assertEquals(EffectType.NOISE, p.type)
        assertEquals(FilterType.HIGH_PASS, r.filterTypeOf(TrackTarget.OUTGOING))
        assertEquals(1_000f, r.filterCutoffHz(TrackTarget.OUTGOING, f))
        assertTrue(r.filterCutoffHz(TrackTarget.INCOMING, f / 2).isNaN())
        assertEquals(0f, r.effectSendAt(f - 96_000L - 1))
        assertEquals(0.35f, r.effectSendAt(f - 48_000L - 240), 0.02f)
        assertEquals(0.7f, r.effectSendAt(f - 480), 1e-3f)
        assertTrue(r.effectSendAt(f - 100) < 0.2f, "dropped by the end")
        assertEquals(0f, r.effectSendAt(f))
        // Beat 24000: two bars (192000) would start before 0.4F, so one bar is used.
        val one = build(axes(e = EqMode.START_BASS_SWAP, fi = FilterMode.NOISE_OUT_END), beat = 24_000.0)
        assertEquals(0f, one.effectSendAt(f - 96_000L - 1))
        assertTrue(one.effectSendAt(f - 90_000L) > 0f)
        // A bar longer than the window falls back to the last 60%.
        val long = build(axes(e = EqMode.START_BASS_SWAP, fi = FilterMode.NOISE_OUT_END), beat = 100_000.0)
        assertEquals(0f, long.effectSendAt(f - Math.round(f * 0.6) - 1))
        assertTrue(long.effectSendAt(f - Math.round(f * 0.6) + 10_000) > 0f)
        // No effect axis, so no echo or reverb tail either.
        assertTrue(r.automations.none { it is ParamAutomation.DryCut })
    }

    @Test
    fun `no effect leaves the recipe without effect params or sends`() {
        val r = build(axes())
        assertNull(r.effect)
        assertTrue(r.automations.none { it is ParamAutomation.EffectSend || it is ParamAutomation.DryCut })
    }

    @Test
    fun `fade length never exceeds the base total and metadata is kept`() {
        val r = build(axes(x = EffectMode.REVERB_OUT_END))
        assertTrue(r.fadeSamples <= r.totalSamples)
        assertEquals("beat_matched", r.reason)
        assertNull(r.reportedAxes)
    }
}
