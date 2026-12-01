package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AutomixAxisSelectorTest {
    private val none = AxisHistory.EMPTY

    private fun grid(bpm: Float = 120f, conf: Float = 0.9f) = ExtendedBeatGrid(bpm, 0L, conf)

    private fun feat(rms: Float, endRms: Float = 0f, key: KeyEstimate = KeyEstimate.Unknown("test")) = TransitionFeatures(
        windowStartMs = 0L, windowEndMs = 30_000L, rms = rms, rhythmicStability = 0.8f, key = key,
        candidates = emptyList(), endRms = endRms,
    )

    private fun inputs(
        fadeMs: Long = 5000L,
        base: TransitionStrategy? = TransitionStrategy.ABSOLUTE_FALLBACK,
        outGrid: ExtendedBeatGrid? = grid(),
        inGrid: ExtendedBeatGrid? = grid(),
        out: TransitionFeatures? = feat(0.2f),
        inc: TransitionFeatures? = feat(0.2f),
    ) = SelectorInputs(fadeMs, base, outGrid, inGrid, out, inc)

    private val clashKeys = KeyEstimate.Candidate(0, KeyMode.MAJOR, 0.9f) to KeyEstimate.Candidate(6, KeyMode.MAJOR, 0.9f)

    /** A spread of situations covering every flag and window length. */
    private fun situations(): List<SelectorInputs> = buildList {
        val bases = listOf(
            null, TransitionStrategy.PHRASE_MATCHED_BASS_SWAP, TransitionStrategy.SHORT_BASS_SWAP,
            TransitionStrategy.BEATMATCHED_BLEND, TransitionStrategy.ABSOLUTE_FALLBACK, TransitionStrategy.DEGRADED_FILTER_SWEEP,
        )
        val shapes = listOf(
            feat(0.2f) to feat(0.2f),
            feat(0.1f) to feat(0.3f), // rising
            feat(0.3f) to feat(0.1f), // falling
            feat(0.2f, endRms = 0.19f) to feat(0.2f), // hard end
            feat(0.2f, key = clashKeys.first) to feat(0.2f, key = clashKeys.second), // clash
        )
        for (fade in listOf(1000L, 2000L, 3000L, 4000L, 5000L, 8000L, 12000L)) {
            for (b in bases) for ((o, i) in shapes) for (g in listOf(grid() to grid(), grid(conf = 0.2f) to grid(conf = 0.2f), null to null)) {
                add(inputs(fade, b, g.first, g.second, o, i))
            }
            add(inputs(fade, null, null, null, null, null)) // noData
        }
    }

    private fun allAxes(): List<ResolvedAxes> = buildList {
        for (v in VolumeMode.entries) for (e in EqMode.entries) for (fi in FilterMode.entries) for (x in EffectMode.entries) {
            add(ResolvedAxes(v, e, fi, x))
        }
    }

    @Test
    fun `selection is always eligible and never uses a banned combination`() {
        for (ctx in situations()) {
            val sel = AutomixAxisSelector.select(ctx, none, seed = 7)
            val a = sel.axes
            assertTrue(AutomixAxisSelector.eligible(a, ctx), "ineligible ${a.describe()} for $ctx")
            if (a.effect.isCutEnd) {
                assertTrue(a.volume !in setOf(VolumeMode.OVERLAP, VolumeMode.FADE_IN_FADE_OUT, VolumeMode.CENTER_CUT), a.describe())
            }
            assertFalse(a.volume == VolumeMode.FADE_IN_FADE_OUT && (a.effect.isOutEnd || a.effect == EffectMode.REVERB_OUT_CENTER), a.describe())
            assertFalse(a.eq == EqMode.THREE_BAND_FADE && a.filter in setOf(
                FilterMode.LOWPASS_IN, FilterMode.LOWPASS_IN_LOWPASS_OUT, FilterMode.LOWPASS_IN_HIGHPASS_OUT,
            ), a.describe())
            if (ctx.fadeMs < AutomixAxisSelector.MID_GATE_MS) assertEquals(EqMode.QUICK_BASS_CUT, a.eq, "short window")
        }
    }

    @Test
    fun `banned combinations are never eligible in any situation`() {
        val ctxs = situations()
        for (a in allAxes()) {
            val banned = (a.effect.isCutEnd && a.volume == VolumeMode.OVERLAP) ||
                (a.effect.isCutEnd && a.volume == VolumeMode.FADE_IN_FADE_OUT) ||
                (a.volume == VolumeMode.FADE_IN_FADE_OUT && (a.effect.isOutEnd || a.effect == EffectMode.REVERB_OUT_CENTER)) ||
                (a.eq == EqMode.THREE_BAND_FADE && a.filter in setOf(
                    FilterMode.LOWPASS_IN, FilterMode.LOWPASS_IN_LOWPASS_OUT, FilterMode.LOWPASS_IN_HIGHPASS_OUT,
                )) ||
                // Bass holes: the outgoing track is gone before the incoming bass arrives.
                (a.volume == VolumeMode.CENTER_CUT && a.effect != EffectMode.NONE) ||
                (a.volume == VolumeMode.CENTER_CUT && a.eq in setOf(EqMode.END_BASS_SWAP, EqMode.THREE_BAND_FADE)) ||
                (a.volume == VolumeMode.FADE_IN_FAST_OUT && a.eq in setOf(
                    EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.THREE_BAND_FADE,
                )) ||
                (a.eq == EqMode.THREE_BAND_FADE && a.volume !in setOf(VolumeMode.SMOOTH_CROSSFADE, VolumeMode.OVERLAP)) ||
                (a.eq == EqMode.NONE && a.volume.isOverlapping) ||
                (a.filter.borrowsEffectSlot && (a.effect != EffectMode.NONE || a.volume == VolumeMode.CENTER_CUT)) ||
                (a.filter == FilterMode.NOISE_OUT_END && a.volume.isOverlapping) ||
                // A high-passed incoming track brings its bass late; a high-passed outgoing one loses it early.
                (a.filter.highpassesIncoming && a.eq !in setOf(EqMode.END_BASS_SWAP, EqMode.NONE, EqMode.BASS_FADE_OUT)) ||
                (a.filter.highpassesIncoming && a.volume in setOf(
                    VolumeMode.CENTER_CUT, VolumeMode.FADE_IN_FAST_OUT, VolumeMode.FADE_IN_FADE_OUT,
                )) ||
                (a.filter.highpassesOutgoing && a.eq in setOf(
                    EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.THREE_BAND_FADE,
                ))
            if (banned) for (c in ctxs) assertFalse(AutomixAxisSelector.eligible(a, c), "${a.describe()} must be banned")
        }
    }

    @Test
    fun `window length gates the modes that need room`() {
        val short = inputs(fadeMs = 1000L)
        assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.QUICK_BASS_CUT, FilterMode.NONE, EffectMode.NONE), short))
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.NONE), short))
        val mid = inputs(fadeMs = 3000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.OVERLAP, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.NONE), mid), "overlap needs 3.5 s")
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.THREE_BAND_FADE, FilterMode.NONE, EffectMode.NONE), mid))
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.LOWPASS_IN_LOWPASS_OUT, EffectMode.NONE), mid))
        val long = inputs(fadeMs = 4000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.OVERLAP, EqMode.THREE_BAND_FADE, FilterMode.NONE, EffectMode.NONE), long))
        assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.LOWPASS_IN_LOWPASS_OUT, EffectMode.NONE), long))
    }

    @Test
    fun `echo needs two beats and half a second of room`() {
        val a = ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.ECHO_HALF_CUT_END)
        // 120 bpm: 2 beats + 0.5 s = 1.5 s, so a 3 s window is enough.
        assertTrue(AutomixAxisSelector.eligible(a, inputs(fadeMs = 3000L, outGrid = grid(120f))))
        // 40 bpm: beat = 1.5 s, needs 3.5 s.
        assertFalse(AutomixAxisSelector.eligible(a, inputs(fadeMs = 3000L, outGrid = grid(40f))))
        assertTrue(AutomixAxisSelector.eligible(a, inputs(fadeMs = 3600L, outGrid = grid(40f))))
        // Unsure tempo or a synced pair never gets an echo.
        assertFalse(AutomixAxisSelector.eligible(a, inputs(fadeMs = 5000L, outGrid = grid(120f, conf = 0.2f))))
        assertFalse(AutomixAxisSelector.eligible(a, inputs(fadeMs = 5000L, base = TransitionStrategy.BEATMATCHED_BLEND)))
    }

    @Test
    fun `no analysis still picks a sweep or reverb, with a smooth crossfade and center swap, deterministically`() {
        val ctx = inputs(fadeMs = 5000L, base = null, outGrid = null, inGrid = null, out = null, inc = null)
        val first = AutomixAxisSelector.select(ctx, none, seed = 3)
        assertEquals(VolumeMode.SMOOTH_CROSSFADE, first.axes.volume)
        assertEquals(EqMode.CENTER_BASS_SWAP, first.axes.eq)
        // No analysis is no reason for a plain fade: one tempo-free sweep or the reverb still runs, not both.
        assertTrue(first.axes.filter != FilterMode.NONE || first.axes.effect != EffectMode.NONE, first.axes.describe())
        assertTrue(first.axes.filter == FilterMode.NONE || first.axes.effect == EffectMode.NONE, first.axes.describe())
        repeat(5) { assertEquals(first, AutomixAxisSelector.select(ctx, none, seed = 3)) }
    }

    @Test
    fun `an 85 to 132 bpm pair gets an effect, cut-end when the outgoing track ends hard`() {
        fun pick(out: TransitionFeatures) = AutomixAxisSelector.select(
            inputs(fadeMs = 6000L, base = TransitionStrategy.ABSOLUTE_FALLBACK, outGrid = grid(85f, 0.9f), inGrid = grid(132f, 0.9f), out = out),
            none, seed = 1,
        ).axes
        // A soft ending may keep a tail ringing over the incoming track; any effect will do, with a volume mode it allows.
        val soft = pick(feat(0.2f))
        assertTrue(soft.effect != EffectMode.NONE || soft.filter == FilterMode.NOISE_OUT_END, soft.describe())
        assertTrue(soft.volume !in setOf(VolumeMode.OVERLAP, VolumeMode.CENTER_CUT), soft.describe())
        // An abrupt ending wants the dry signal gone before it, so the effect is a cut-end one (or the riser).
        val hard = pick(feat(0.2f, endRms = 0.19f))
        assertTrue(hard.effect.isCutEnd || hard.filter == FilterMode.NOISE_OUT_END, hard.describe())
        assertTrue(hard.volume !in setOf(VolumeMode.OVERLAP, VolumeMode.FADE_IN_FADE_OUT, VolumeMode.CENTER_CUT), hard.describe())
    }

    @Test
    fun `a synced pair with a key clash excludes overlap and three band fade`() {
        val ctx = inputs(
            fadeMs = 8000L, base = TransitionStrategy.PHRASE_MATCHED_BASS_SWAP,
            out = feat(0.2f, key = clashKeys.first), inc = feat(0.2f, key = clashKeys.second),
        )
        assertTrue(ctx.clash && ctx.sync)
        for (a in allAxes()) if (AutomixAxisSelector.eligible(a, ctx)) {
            assertFalse(a.volume == VolumeMode.OVERLAP || a.eq == EqMode.THREE_BAND_FADE, a.describe())
        }
    }

    @Test
    fun `the same pair does not alternate between two equal options`() {
        // Repeating transitions rotate through the close alternatives instead of locking onto one.
        val ctx = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        var history = none
        val seen = mutableSetOf<ResolvedAxes>()
        repeat(12) {
            val a = AutomixAxisSelector.select(ctx, history, seed = 5).axes
            seen += a
            history = history.plus(a)
        }
        // Two near-equal volume modes (overlap, overlapCutOutBarBefore) swap places; the coupled filter
        // and EQ choices have no close alternative on their own, so they may stay put.
        assertTrue(seen.size >= 2, "expected variety, got ${seen.map { it.describe() }}")
        assertTrue(seen.map { it.volume }.toSet().size >= 2, "volume never rotated")
    }

    @Test
    fun `memory penalty is ignored when the alternative is clearly worse`() {
        val ctx = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        val best = AutomixAxisSelector.select(ctx, none, seed = 5).axes
        // Pretend the winner just played twice; if every alternative is >0.15 worse nothing changes,
        // otherwise a close alternative may win. Either way the result must stay eligible.
        val h = none.plus(best).plus(best)
        val next = AutomixAxisSelector.select(ctx, h, seed = 5).axes
        assertTrue(AutomixAxisSelector.eligible(next, ctx))
    }

    @Test
    fun `a single eligible value on an axis may repeat`() {
        val ctx = inputs(fadeMs = 1000L, base = null, outGrid = null, inGrid = null, out = null, inc = null)
        var history = none
        repeat(4) {
            history = history.plus(AutomixAxisSelector.select(ctx, history, seed = 2).axes)
        }
        // Short window: EQ is quickBassCut every time, volume is smoothCrossfade every time.
        assertTrue(history.eq.all { it == EqMode.QUICK_BASS_CUT })
        assertTrue(history.volume.all { it == VolumeMode.SMOOTH_CROSSFADE })
    }

    @Test
    fun `the tape stop needs no tempo but only pairs with cutting volumes and an unthinned outgoing track`() {
        fun ok(v: VolumeMode, fi: FilterMode, ctx: SelectorInputs, eq: EqMode = EqMode.NONE) =
            AutomixAxisSelector.eligible(ResolvedAxes(v, eq, fi, EffectMode.TAPE_STOP), ctx)
        val noBeat = inputs(fadeMs = 4000L, outGrid = null, inGrid = null)
        assertTrue(ok(VolumeMode.FADE_IN_CUT_OUT, FilterMode.NONE, noBeat), "no tempo needed")
        assertTrue(ok(VolumeMode.FADE_IN_CUT_OUT, FilterMode.LOWPASS_IN, noBeat))
        assertTrue(ok(VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, FilterMode.NONE, inputs(fadeMs = 8000L)))
        assertFalse(ok(VolumeMode.FADE_IN_CUT_OUT, FilterMode.NONE, inputs(fadeMs = 2000L)), "window too short")
        // The incoming track enters late, so an earlier bass swap would leave the middle of the window without bass.
        for (eq in EqMode.entries) if (eq != EqMode.NONE) {
            assertFalse(ok(VolumeMode.FADE_IN_CUT_OUT, FilterMode.NONE, noBeat, eq), "tapeStop with ${eq.wireName}")
            assertFalse(
                AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, eq, FilterMode.NONE, EffectMode.REVERB_OUT_END), noBeat),
                "reverbOutEnd with ${eq.wireName}",
            )
        }
        assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.NONE, FilterMode.NONE, EffectMode.REVERB_OUT_END), noBeat))
        // The send point is before the fader, so a volume mode that fades the outgoing track early would let it jump back.
        for (v in listOf(VolumeMode.SMOOTH_CROSSFADE, VolumeMode.LINEAR_CROSSFADE, VolumeMode.FADE_IN_FAST_OUT, VolumeMode.CUT_IN_FADE_OUT, VolumeMode.OVERLAP)) {
            assertFalse(ok(v, FilterMode.NONE, inputs(fadeMs = 8000L)), v.wireName)
        }
        for (fi in listOf(FilterMode.LOWPASS_OUT, FilterMode.HIGHPASS_OUT, FilterMode.HIGHPASS_HALF_OUT, FilterMode.LOWPASS_IN_LOWPASS_OUT, FilterMode.NOISE_OUT_END)) {
            assertFalse(ok(VolumeMode.FADE_IN_CUT_OUT, fi, inputs(fadeMs = 8000L)), fi.wireName)
        }
    }

    @Test
    fun `the unsure-beat fallbacks need only a window long enough, never a tempo`() {
        val noBeat = inputs(fadeMs = 4000L, outGrid = null, inGrid = null)
        val unsure = inputs(fadeMs = 4000L, outGrid = grid(120f, 0.2f))
        for (ctx in listOf(noBeat, unsure)) {
            for (fi in listOf(FilterMode.RESONANT_LOWPASS_OUT, FilterMode.DISTANCE_OUT)) {
                assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, fi, EffectMode.NONE), ctx), fi.wireName)
            }
            assertTrue(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.ECHO_FREE_OUT_END), ctx))
        }
        val short = inputs(fadeMs = 2000L)
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.QUICK_BASS_CUT, FilterMode.RESONANT_LOWPASS_OUT, EffectMode.NONE), short))
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.QUICK_BASS_CUT, FilterMode.DISTANCE_OUT, EffectMode.NONE), short))
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.QUICK_BASS_CUT, FilterMode.NONE, EffectMode.ECHO_FREE_OUT_END), short))
        // The distance mode brings its own reverb, so it cannot share the effect slot or follow a center cut.
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.DISTANCE_OUT, EffectMode.REVERB_OUT_END), unsure))
        assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.CENTER_CUT, EqMode.CENTER_BASS_SWAP, FilterMode.DISTANCE_OUT, EffectMode.NONE), unsure))
        // The tape stop needs the outgoing signal whole, so none of the new outgoing sweeps pair with it.
        for (fi in listOf(FilterMode.RESONANT_LOWPASS_OUT, FilterMode.DISTANCE_OUT)) {
            assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.FADE_IN_CUT_OUT, EqMode.NONE, fi, EffectMode.TAPE_STOP), unsure), fi.wireName)
        }
    }

    @Test
    fun `a pair with an unsure beat gets one of the fallbacks often`() {
        var hits = 0
        var total = 0
        for (seed in 0 until 200) {
            val ctx = inputs(fadeMs = 4000L, base = TransitionStrategy.DEGRADED_FILTER_SWEEP, outGrid = grid(70f, 0.19f), inGrid = grid(170f, 0.4f))
            val a = AutomixAxisSelector.select(ctx, none, seed).axes
            total++
            if (a.filter == FilterMode.RESONANT_LOWPASS_OUT || a.filter == FilterMode.DISTANCE_OUT ||
                a.effect == EffectMode.ECHO_FREE_OUT_END || a.effect == EffectMode.REVERB_OUT_END
            ) {
                hits++
            }
        }
        assertTrue(hits * 100 / total >= 30, "fallbacks $hits of $total")
    }

    @Test
    fun `synced pairs never get the noise riser over two full-level tracks`() {
        // The beat-alignment output tests pin their axes, so this is where the selector's own synced picks are checked:
        // a wideband riser over an overlap would mask the beats the sync lines up.
        var synced = 0
        for (ctx in situations()) if (ctx.sync) {
            synced++
            var history = none
            repeat(12) { i ->
                val a = AutomixAxisSelector.select(ctx, history, seed = i * 31 + ctx.fadeMs.toInt()).axes
                assertFalse(a.filter == FilterMode.NOISE_OUT_END && a.volume.isOverlapping, a.describe())
                history = history.plus(a)
            }
        }
        assertTrue(synced > 0)
    }

    @Test
    fun `every mode gets selected somewhere`() {
        val seen = mutableSetOf<Any>()
        for (ctx in situations()) {
            var history = none
            repeat(12) { i ->
                val a = AutomixAxisSelector.select(ctx, history, seed = i * 13 + ctx.fadeMs.toInt()).axes
                seen += a.volume; seen += a.eq; seen += a.filter; seen += a.effect
                history = history.plus(a)
            }
        }
        val missing = (VolumeMode.entries + EqMode.entries + FilterMode.entries + EffectMode.entries).filter { it !in seen }
        assertTrue(missing.isEmpty(), "never selected: $missing")
    }

    @Test
    fun `new volume and eq modes have gates tied to window length and tempo`() {
        fun ok(v: VolumeMode, e: EqMode, ctx: SelectorInputs) =
            AutomixAxisSelector.eligible(ResolvedAxes(v, e, FilterMode.NONE, EffectMode.NONE), ctx)
        val short = inputs(fadeMs = 1000L)
        for (v in listOf(VolumeMode.CENTER_CUT, VolumeMode.FADE_IN_FAST_OUT)) assertFalse(ok(v, EqMode.QUICK_BASS_CUT, short), v.name)
        assertFalse(ok(VolumeMode.SMOOTH_CROSSFADE, EqMode.NONE, short))
        assertFalse(ok(VolumeMode.SMOOTH_CROSSFADE, EqMode.LONG_BASS_CUT, short))
        assertTrue(ok(VolumeMode.LINEAR_CROSSFADE, EqMode.QUICK_BASS_CUT, short))
        // 120 bpm: a bar is 2 s, so the bar cut needs 4 s and a sure beat.
        assertFalse(ok(VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, EqMode.QUICK_BASS_CUT, inputs(fadeMs = 3500L)))
        assertTrue(ok(VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, EqMode.QUICK_BASS_CUT, inputs(fadeMs = 4000L)))
        assertFalse(ok(VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, EqMode.QUICK_BASS_CUT, inputs(fadeMs = 8000L, outGrid = grid(conf = 0.2f))))
        // Overlap with a bar cut also needs a synced pair without a key clash.
        val synced = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        assertTrue(ok(VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE, EqMode.CENTER_BASS_SWAP, synced))
        assertFalse(ok(VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE, EqMode.NONE, synced), "two full tracks need an EQ")
        assertFalse(ok(VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE, EqMode.CENTER_BASS_SWAP, inputs(fadeMs = 8000L)))
        // No analysis: no grid, so the center cut has nothing to snap to and is not offered.
        assertFalse(ok(VolumeMode.CENTER_CUT, EqMode.QUICK_BASS_CUT, inputs(fadeMs = 8000L, base = null, outGrid = null, inGrid = null, out = null, inc = null)))
    }

    @Test
    fun `highpass sweeps need the window length of their lowpass twins`() {
        fun ok(f: FilterMode, ctx: SelectorInputs, e: EqMode = EqMode.NONE) =
            AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, e, f, EffectMode.NONE), ctx)
        val mid = inputs(fadeMs = 3000L)
        for (f in listOf(FilterMode.HIGHPASS_IN, FilterMode.HIGHPASS_OUT, FilterMode.HIGHPASS_HALF_OUT)) {
            assertTrue(ok(f, mid, EqMode.BASS_FADE_OUT), f.name)
            assertFalse(ok(f, inputs(fadeMs = 2000L), EqMode.BASS_FADE_OUT), f.name)
        }
        for (f in listOf(FilterMode.HIGHPASS_IN_HIGHPASS_OUT, FilterMode.HIGHPASS_IN_LOWPASS_OUT)) {
            assertFalse(ok(f, mid, EqMode.BASS_FADE_OUT), f.name)
            assertTrue(ok(f, inputs(fadeMs = 4000L), EqMode.BASS_FADE_OUT), f.name)
        }
        // The bass-safe pairings: incoming high-pass keeps the late swap, outgoing high-pass keeps the early one.
        assertTrue(ok(FilterMode.HIGHPASS_IN, inputs(), EqMode.END_BASS_SWAP))
        assertFalse(ok(FilterMode.HIGHPASS_IN, inputs(), EqMode.START_BASS_SWAP))
        assertTrue(ok(FilterMode.HIGHPASS_OUT, inputs(), EqMode.START_BASS_SWAP))
        assertFalse(ok(FilterMode.HIGHPASS_OUT, inputs(), EqMode.CENTER_BASS_SWAP))
        assertFalse(ok(FilterMode.HIGHPASS_IN_HIGHPASS_OUT, inputs(), EqMode.END_BASS_SWAP))
    }

    @Test
    fun `longer echo delays need a tempo whose delay fits the 650 ms line`() {
        fun ok(x: EffectMode, bpm: Float, fadeMs: Long = 8000L) = AutomixAxisSelector.eligible(
            ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, x),
            inputs(fadeMs = fadeMs, outGrid = grid(bpm)),
        )
        // 120 bpm: beat 500 ms, so every delay fits.
        for (x in EffectMode.entries.filter { it.isTempoDelay }) assertTrue(ok(x, 120f), x.name)
        // 80 bpm: beat 750 ms. Half and three-quarter beats are 375 / 562 ms; one beat is 750 ms and is out.
        assertTrue(ok(EffectMode.ECHO_THREE_QUARTER_CUT_END, 80f))
        assertFalse(ok(EffectMode.ECHO_ONE_CUT_END, 80f))
        assertFalse(ok(EffectMode.ECHO_ONE_OUT_END, 80f))
        // 40 bpm: even three quarters of a beat is too long, but the half-beat modes keep their old gate.
        assertFalse(ok(EffectMode.ECHO_THREE_QUARTER_OUT_END, 40f, 8000L))
        assertTrue(ok(EffectMode.ECHO_HALF_OUT_END, 40f, 8000L))
        assertTrue(ok(EffectMode.DELAY_HALF_CUT_END, 40f, 8000L))
        // Every one of them needs an unsynced pair.
        val synced = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        for (x in EffectMode.entries.filter { it.isTempoDelay }) {
            assertFalse(AutomixAxisSelector.eligible(ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, x), synced), x.name)
        }
    }

    @Test
    fun `an echo is not followed by another echo when a nearly as good alternative exists`() {
        val ctx = inputs(fadeMs = 8000L, base = TransitionStrategy.ABSOLUTE_FALLBACK, outGrid = grid(120f, 0.9f), inGrid = grid(132f, 0.9f))
        val afterEcho = none.copy(effect = listOf(EffectMode.ECHO_HALF_CUT_END))
        val fresh = (0 until 40).map { AutomixAxisSelector.select(ctx, none, seed = it).axes.effect }
        assertTrue(fresh.any { it.family == EffectFamily.ECHO }, "an echo is a normal pick without history")
        for (seed in 0 until 40) {
            val x = AutomixAxisSelector.select(ctx, afterEcho, seed).axes.effect
            assertFalse(x.family == EffectFamily.ECHO, "seed $seed picked $x right after an echo")
        }
    }

    @Test
    fun `the noise riser needs a sure beat and a long window and never shares the effect slot`() {
        fun ok(ctx: SelectorInputs, x: EffectMode = EffectMode.NONE, e: EqMode = EqMode.START_BASS_SWAP) = AutomixAxisSelector.eligible(
            ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, e, FilterMode.NOISE_OUT_END, x), ctx,
        )
        assertTrue(ok(inputs(fadeMs = 4000L)))
        assertFalse(ok(inputs(fadeMs = 3000L)), "needs 3.5 s")
        assertFalse(ok(inputs(fadeMs = 8000L, outGrid = grid(conf = 0.2f))), "needs a sure beat")
        assertFalse(ok(inputs(fadeMs = 8000L), x = EffectMode.REVERB_OUT_END))
        assertFalse(ok(inputs(fadeMs = 8000L), x = EffectMode.DELAY_HALF_CUT_END))
        // It high-passes the outgoing track, so the late bass swaps are out like for the other outgoing high-passes.
        assertFalse(ok(inputs(fadeMs = 8000L), e = EqMode.CENTER_BASS_SWAP))
        assertTrue(ok(inputs(fadeMs = 8000L), e = EqMode.NONE))
    }

    @Test
    fun `selection always comes from the eligible set`() {
        for (ctx in situations()) {
            val sel = AutomixAxisSelector.select(ctx, none, seed = 11)
            val best = allAxes().filter { AutomixAxisSelector.eligible(it, ctx) }
            assertTrue(best.isNotEmpty())
            assertTrue(sel.axes in best, "${sel.axes.describe()} not eligible for $ctx")
        }
    }

    @Test
    fun `cache returns one choice per pair across polls and reselects when the gate fails`() {
        val cache = AxisSelectionCache()
        val out = track()
        val inc = track()
        val key = AxisSelectionCache.Key(out, inc, 4L)
        val ctx = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        val first = cache.getOrSelectLocked(key, ctx, none, 1)
        // Same key, different history and seed: still the cached object.
        repeat(5) { assertSame(first, cache.getOrSelectLocked(AxisSelectionCache.Key(out, inc, 4L), ctx, none.plus(first.axes), it + 9)) }
        // A shorter window than the cached choice allows forces a fresh pick.
        val tight = inputs(fadeMs = 1000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        val reselected = cache.getOrSelectLocked(key, tight, none, 1)
        if (!AutomixAxisSelector.eligible(first.axes, tight)) assertNotSame(first, reselected)
        assertTrue(AutomixAxisSelector.eligible(reselected.axes, tight))
    }

    @Test
    fun `a choice made before analysis arrived is replaced once it has, then stays fixed`() {
        val cache = AxisSelectionCache()
        val key = AxisSelectionCache.Key(track(), track(), 1L)
        val early = inputs(fadeMs = 8000L, base = null, outGrid = null, inGrid = null, out = null, inc = null)
        val first = cache.getOrSelectLocked(key, early, none, 1)
        assertEquals(VolumeMode.SMOOTH_CROSSFADE, first.axes.volume)
        // The tail grid and features land: an unsynced pair with a sure beat and an abrupt end.
        val late = inputs(
            fadeMs = 8000L, base = TransitionStrategy.ABSOLUTE_FALLBACK, outGrid = grid(120f), inGrid = grid(90f),
            out = feat(0.2f, endRms = 0.19f), inc = feat(0.2f),
        )
        val second = cache.getOrSelectLocked(key, late, none, 1)
        assertNotSame(first, second)
        assertFalse(late.noData)
        // Later polls with a slightly different window length keep that choice.
        repeat(5) { assertSame(second, cache.getOrSelectLocked(key, late.copy(fadeMs = 7900L + it), none.plus(second.axes), it + 3)) }
    }

    @Test
    fun `cache keys compare tracks by identity and sequence`() {
        val cache = AxisSelectionCache()
        val a = track()
        val b = track()
        val ctx = inputs(fadeMs = 8000L, base = TransitionStrategy.BEATMATCHED_BLEND)
        val first = cache.getOrSelectLocked(AxisSelectionCache.Key(a, b, 1L), ctx, none, 1)
        assertNotSame(first, cache.getOrSelectLocked(AxisSelectionCache.Key(a, b, 2L), ctx, none, 1), "new advance sequence")
        val second = cache.getOrSelectLocked(AxisSelectionCache.Key(a, b, 2L), ctx, none, 1)
        assertNotSame(second, cache.getOrSelectLocked(AxisSelectionCache.Key(b, a, 2L), ctx, none, 1), "swapped tracks")
        val third = cache.getOrSelectLocked(AxisSelectionCache.Key(a, b, 3L), ctx, none, 1)
        cache.clearLocked()
        assertNotSame(third, cache.getOrSelectLocked(AxisSelectionCache.Key(a, b, 3L), ctx, none, 1), "cleared")
    }

    @Test
    fun `memory records axes per guild and clear forgets them`() {
        val memory = TransitionMemory(historySize = 3)
        val g = 5151L
        val a = ResolvedAxes(VolumeMode.OVERLAP, EqMode.THREE_BAND_FADE, FilterMode.NONE, EffectMode.NONE)
        val b = ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.LOWPASS_OUT, EffectMode.REVERB_OUT_END)
        repeat(4) { memory.recordAxes(g, if (it % 2 == 0) a else b) }
        val h = memory.historyAxes(g)
        assertEquals(listOf(VolumeMode.SMOOTH_CROSSFADE, VolumeMode.OVERLAP, VolumeMode.SMOOTH_CROSSFADE), h.volume)
        assertEquals(3, h.effect.size)
        memory.clear(g)
        assertTrue(memory.historyAxes(g).volume.isEmpty())
    }

    @Test
    fun `end rms separates an abrupt end from a fade out`() {
        val n = 48_000 * 6
        fun frames(gain: (Int) -> Float) = listOf(arrayOf(
            FloatArray(n) { gain(it) * kotlin.math.sin(it * 0.05f) },
            FloatArray(n) { gain(it) * kotlin.math.sin(it * 0.05f) },
        ))
        val loudEnd = TransitionFeatureAnalyzer.analyze(frames { 0.5f })
        val fadeOut = TransitionFeatureAnalyzer.analyze(frames { 0.5f * (1f - it / n.toFloat()) })
        assertTrue(loudEnd.endRms >= loudEnd.rms * 0.9f, "constant level: ${loudEnd.endRms} vs ${loudEnd.rms}")
        assertTrue(fadeOut.endRms < fadeOut.rms * 0.3f, "fade out: ${fadeOut.endRms} vs ${fadeOut.rms}")
        assertEquals(0f, TransitionFeatureAnalyzer.analyze(emptyList()).endRms)
    }

    private fun AxisHistory.copy(effect: List<EffectMode>) = AxisHistory(volume, eq, filter, effect)

    private fun AxisHistory.plus(a: ResolvedAxes) = AxisHistory(
        (listOf(a.volume) + volume).take(5), (listOf(a.eq) + eq).take(5),
        (listOf(a.filter) + filter).take(5), (listOf(a.effect) + effect).take(5),
    )

    private fun track(): AudioTrack = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(AudioTrack::class.java),
    ) { _, _, _ -> null } as AudioTrack
}
