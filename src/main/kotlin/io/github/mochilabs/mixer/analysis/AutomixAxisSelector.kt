package io.github.mochilabs.mixer

/** Everything the selector knows about one track pair. Missing analysis is null, never a guess. */
internal data class SelectorInputs(
    val fadeMs: Long,
    val baseStrategy: TransitionStrategy?,
    val outGrid: ExtendedBeatGrid?,
    val inGrid: ExtendedBeatGrid?,
    val outFeat: TransitionFeatures?,
    val inFeat: TransitionFeatures?,
) {
    /** The planner found a usable beat alignment, so both tracks run at one tempo. */
    val sync: Boolean = baseStrategy == TransitionStrategy.PHRASE_MATCHED_BASS_SWAP ||
        baseStrategy == TransitionStrategy.SHORT_BASS_SWAP ||
        baseStrategy == TransitionStrategy.BEATMATCHED_BLEND
    val clash: Boolean = AdaptiveTransitionPlanner.keyClash(outFeat?.key, inFeat?.key)
    val rising: Boolean = outFeat != null && inFeat != null && inFeat.rms > outFeat.rms * 1.25f
    val falling: Boolean = outFeat != null && inFeat != null && outFeat.rms > inFeat.rms * 1.25f

    /** The outgoing track keeps its energy to the last second, so its end is abrupt. */
    val hardEnd: Boolean = outFeat != null && outFeat.rms > 0f && outFeat.endRms >= outFeat.rms * 0.7f
    val beatSure: Boolean = (outGrid?.bpmConfidence ?: 0f) >= 0.5f
    val noData: Boolean = outGrid == null && inGrid == null && outFeat == null && inFeat == null
    val beatMs: Double = outGrid?.periodMs ?: 0.0

    /**
     * True when [other] describes the same situation as far as the choice goes: the same flags, not the
     * same numbers. The window length is left out on purpose (each poll replans it); a change in what
     * analysis knows, such as the tail grid landing after the first poll, is not.
     */
    fun sameSituation(other: SelectorInputs): Boolean =
        sync == other.sync && clash == other.clash && rising == other.rising && falling == other.falling &&
            hardEnd == other.hardEnd && beatSure == other.beatSure && noData == other.noData
}

internal object AutomixAxisSelector {
    /** Chosen axes, their score, and a short explanation for the log. */
    data class Selection(val axes: ResolvedAxes, val score: Float, val reason: String)

    const val LONG_GATE_MS = 3500L
    const val MID_GATE_MS = 2500L

    /** Longest tempo-derived delay the echo line holds; matches the builder's 31,200 samples. */
    private const val MAX_DELAY_MS = 650.0

    /** Memory penalty only counts when the best alternative on that axis is this close. */
    private const val MEMORY_CLOSE = 0.15f
    private const val REPEAT_PENALTY = 0.10f
    private const val DOUBLE_REPEAT_PENALTY = 0.25f
    private const val DENSITY_PENALTY = 0.15f
    private const val TAPE_STOP_BONUS = 0.25f
    private const val RESONANT_BONUS = 0.3f
    private const val DISTANCE_BONUS = 0.4f
    private const val ECHO_FREE_BONUS = 0.35f

    /**
     * Spread of the per-pair hash added to every score. Combinations within this much of the best take
     * turns across track pairs, so one situation does not always produce the same transition.
     */
    private const val JITTER = 0.08f

    private val V = VolumeMode.entries
    private val E = EqMode.entries
    private val FI = FilterMode.entries
    private val X = EffectMode.entries

    // ---- gates -----------------------------------------------------------------------------

    private fun volumeOk(v: VolumeMode, c: SelectorInputs, x: EffectMode): Boolean = when (v) {
        VolumeMode.SMOOTH_CROSSFADE -> true
        VolumeMode.OVERLAP -> c.sync && !c.clash && c.fadeMs >= LONG_GATE_MS
        VolumeMode.FADE_IN_FADE_OUT -> c.fadeMs >= MID_GATE_MS && (c.clash || !c.sync)
        VolumeMode.CUT_IN_FADE_OUT -> !c.noData && c.fadeMs >= MID_GATE_MS
        VolumeMode.FADE_IN_CUT_OUT -> c.hardEnd || x.isCutEnd
        VolumeMode.CENTER_CUT -> !c.noData && c.fadeMs >= MID_GATE_MS
        VolumeMode.LINEAR_CROSSFADE -> true
        VolumeMode.FADE_IN_FAST_OUT -> c.fadeMs >= MID_GATE_MS
        VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE -> c.beatSure && c.fadeMs.toDouble() >= 2.0 * barMs(c)
        VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE -> c.sync && !c.clash && c.beatSure &&
            c.fadeMs >= LONG_GATE_MS && c.fadeMs.toDouble() >= 2.0 * barMs(c)
    }

    private fun barMs(c: SelectorInputs): Double = 4.0 * c.beatMs

    private fun eqOk(e: EqMode, c: SelectorInputs, v: VolumeMode): Boolean = when (e) {
        // The swap must land while the outgoing track is still audible, so the early-exit volumes rule out the late swaps.
        EqMode.CENTER_BASS_SWAP -> c.fadeMs >= MID_GATE_MS && v != VolumeMode.FADE_IN_FAST_OUT
        EqMode.END_BASS_SWAP -> c.fadeMs >= MID_GATE_MS && v != VolumeMode.FADE_IN_FADE_OUT &&
            v != VolumeMode.FADE_IN_FAST_OUT && v != VolumeMode.CENTER_CUT
        EqMode.START_BASS_SWAP -> c.fadeMs >= MID_GATE_MS && v != VolumeMode.FADE_IN_FADE_OUT
        EqMode.THREE_BAND_FADE -> c.fadeMs >= LONG_GATE_MS && !c.clash &&
            (v == VolumeMode.SMOOTH_CROSSFADE || v == VolumeMode.OVERLAP)
        EqMode.QUICK_BASS_CUT -> true
        // Two full-range tracks held together for most of the window would pile up bass.
        EqMode.NONE -> c.fadeMs >= MID_GATE_MS && !v.isOverlapping
        EqMode.LONG_BASS_CUT, EqMode.BASS_FADE_OUT -> c.fadeMs >= MID_GATE_MS
    }

    private fun filterOk(f: FilterMode, c: SelectorInputs): Boolean = when (f) {
        FilterMode.NONE -> true
        FilterMode.LOWPASS_OUT, FilterMode.LOWPASS_IN, FilterMode.RESONANT_LOWPASS_OUT, FilterMode.DISTANCE_OUT -> c.fadeMs >= MID_GATE_MS
        FilterMode.LOWPASS_IN_LOWPASS_OUT, FilterMode.LOWPASS_IN_HIGHPASS_OUT -> c.fadeMs >= LONG_GATE_MS
        FilterMode.HIGHPASS_IN, FilterMode.HIGHPASS_OUT, FilterMode.HIGHPASS_HALF_OUT -> c.fadeMs >= MID_GATE_MS
        FilterMode.HIGHPASS_IN_HIGHPASS_OUT, FilterMode.HIGHPASS_IN_LOWPASS_OUT -> c.fadeMs >= LONG_GATE_MS
        FilterMode.NOISE_OUT_END -> c.beatSure && c.fadeMs >= LONG_GATE_MS
    }

    private fun effectOk(x: EffectMode, c: SelectorInputs): Boolean = when (x) {
        EffectMode.NONE -> true
        EffectMode.REVERB_OUT_CENTER, EffectMode.REVERB_OUT_END -> c.fadeMs >= MID_GATE_MS
        EffectMode.REVERB_CUT_END -> c.fadeMs >= MID_GATE_MS && !c.sync
        // The stop needs a window long enough to hear a slowdown, and no tempo at all.
        EffectMode.TAPE_STOP -> c.fadeMs >= MID_GATE_MS
        // A fixed 360 ms delay needs no beat grid, only room for the build-up and a few repeats.
        EffectMode.ECHO_FREE_OUT_END -> c.fadeMs >= MID_GATE_MS
        // Echo and delay: a sure beat, no tempo sync, and room for two beats. Longer delays than a half beat must
        // also fit the 650 ms line, or the builder would clamp them off the beat grid (one beat needs about 92 bpm).
        else -> c.beatSure && !c.sync && c.fadeMs.toDouble() >= 2.0 * c.beatMs + 500.0 &&
            (x.beatFraction <= 0.5 || c.beatMs * x.beatFraction <= MAX_DELAY_MS)
    }

    private fun isLowpassIn(f: FilterMode) =
        f == FilterMode.LOWPASS_IN || f == FilterMode.LOWPASS_IN_LOWPASS_OUT || f == FilterMode.LOWPASS_IN_HIGHPASS_OUT

    private fun crossOk(a: ResolvedAxes): Boolean {
        if (a.effect.isCutEnd) {
            // The dry signal is cut near the end, so the volume mode must not need the outgoing track at full.
            if (a.volume == VolumeMode.OVERLAP) return false
            if (a.volume == VolumeMode.FADE_IN_FADE_OUT) return false
        }
        if (a.volume == VolumeMode.FADE_IN_FADE_OUT &&
            (a.effect.isOutEnd || a.effect == EffectMode.REVERB_OUT_CENTER)
        ) {
            return false
        }
        if (a.eq == EqMode.THREE_BAND_FADE && isLowpassIn(a.filter)) return false
        // A high-passed incoming track brings its bass in only after about two thirds of the window, so the
        // outgoing bass must still be there then. A high-passed outgoing track loses its bass by 0.3F to 0.4F,
        // so the incoming bass must already be in. Anything else leaves the middle of the window without bass.
        if (a.filter.highpassesIncoming) {
            if (a.eq != EqMode.END_BASS_SWAP && a.eq != EqMode.NONE && a.eq != EqMode.BASS_FADE_OUT) return false
            if (a.volume == VolumeMode.CENTER_CUT || a.volume == VolumeMode.FADE_IN_FAST_OUT ||
                a.volume == VolumeMode.FADE_IN_FADE_OUT
            ) {
                return false
            }
        }
        if (a.filter.highpassesOutgoing && a.eq in setOf(
                EqMode.CENTER_BASS_SWAP, EqMode.END_BASS_SWAP, EqMode.THREE_BAND_FADE,
            )
        ) {
            return false
        }
        // The stop is played from the send point, before the fader, so the outgoing track must still be at full level
        // when it starts (a volume mode that cuts it) or it would jump back up. It also needs the outgoing signal
        // whole: a high-pass would leave a thin hiss to slow down, and a low-pass a dull one.
        if (a.effect == EffectMode.TAPE_STOP &&
            (!a.volume.cutsOutgoing ||
                (a.filter != FilterMode.NONE && a.filter != FilterMode.LOWPASS_IN && a.filter != FilterMode.HIGHPASS_IN))
        ) {
            return false
        }
        // These effects keep the incoming track out until they are nearly over, so a bass swap earlier than that would
        // leave the middle of the window without bass; with no swap the outgoing bass simply plays out under the effect.
        if (a.effect.entersLate && a.eq != EqMode.NONE) return false
        // The riser is the effect slot's other occupant, and it would sound over the incoming track alone after a center cut.
        // Over two tracks held at full level the wideband riser masks the beats the overlap is there to line up.
        if (a.filter == FilterMode.NOISE_OUT_END && a.volume.isOverlapping) return false
        // Both borrow the effect slot, and after a center cut their send would sound over the incoming track alone.
        if (a.filter.borrowsEffectSlot && (a.effect != EffectMode.NONE || a.volume == VolumeMode.CENTER_CUT)) return false
        // The outgoing track is cut at mid-window, so there is no dry left for an effect to follow.
        if (a.volume == VolumeMode.CENTER_CUT && a.effect != EffectMode.NONE) return false
        return true
    }

    /** Gates plus the cross-axis ban list. Also used to re-check a cached choice against fresh inputs. */
    fun eligible(axes: ResolvedAxes, ctx: SelectorInputs): Boolean =
        volumeOk(axes.volume, ctx, axes.effect) &&
            eqOk(axes.eq, ctx, axes.volume) &&
            filterOk(axes.filter, ctx) &&
            effectOk(axes.effect, ctx) &&
            crossOk(axes)

    // ---- scoring (all tuning numbers live here) ----------------------------------------------

    private fun vScore(v: VolumeMode, c: SelectorInputs): Float {
        var s = 0f
        if (v == VolumeMode.SMOOTH_CROSSFADE) s += 0.2f
        if (c.sync && v == VolumeMode.OVERLAP) s += 0.3f
        if (!c.sync && c.beatSure && v == VolumeMode.FADE_IN_CUT_OUT) s += 0.2f
        if (!c.sync && !c.beatSure && !c.noData && v == VolumeMode.SMOOTH_CROSSFADE) s += 0.2f
        if (c.clash && v == VolumeMode.FADE_IN_FADE_OUT) s += 0.3f
        if (c.hardEnd && v == VolumeMode.FADE_IN_CUT_OUT) s += 0.3f
        if (c.noData && v == VolumeMode.SMOOTH_CROSSFADE) s += 0.3f
        if (c.rising && v == VolumeMode.CUT_IN_FADE_OUT) s += 0.25f
        if (c.clash && v == VolumeMode.CENTER_CUT) s += 0.25f
        if (c.sync && !c.noData && v == VolumeMode.LINEAR_CROSSFADE) s += 0.2f
        if (c.falling && v == VolumeMode.FADE_IN_FAST_OUT) s += 0.25f
        if (c.clash && v == VolumeMode.FADE_IN_FAST_OUT) s += 0.1f
        if (c.hardEnd && v == VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE) s += 0.25f
        if (!c.sync && c.beatSure && v == VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE) s += 0.15f
        if (c.sync && v == VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE) s += 0.25f
        return s
    }

    private fun eScore(e: EqMode, v: VolumeMode, c: SelectorInputs): Float {
        var s = 0f
        // A hard cut hides a bass clash by itself, so there is nothing for the EQ to do.
        if (e == EqMode.NONE && v.cutsOutgoing) s += 0.3f
        if (c.clash && e == EqMode.LONG_BASS_CUT) s += 0.2f
        if (c.falling && e == EqMode.BASS_FADE_OUT) s += 0.2f
        if (e == EqMode.CENTER_BASS_SWAP) s += 0.2f
        if (c.sync && e == EqMode.THREE_BAND_FADE) s += 0.4f
        if (c.sync && e == EqMode.CENTER_BASS_SWAP) s += 0.2f
        if (c.rising && e == EqMode.START_BASS_SWAP) s += 0.2f
        if (c.falling && e == EqMode.END_BASS_SWAP) s += 0.2f
        if (c.clash && e == EqMode.QUICK_BASS_CUT) s += 0.15f
        if (c.noData && e == EqMode.CENTER_BASS_SWAP) s += 0.3f
        return s
    }

    private fun fScore(f: FilterMode, c: SelectorInputs): Float {
        var s = 0f
        if (f == FilterMode.NONE) s += 0.15f
        if (!c.sync && !c.beatSure && !c.noData && f == FilterMode.LOWPASS_OUT) s += 0.2f
        if (c.rising && f == FilterMode.LOWPASS_IN) s += 0.25f
        if (c.rising && f == FilterMode.LOWPASS_IN_HIGHPASS_OUT) s += 0.3f
        if (c.falling && f == FilterMode.LOWPASS_OUT) s += 0.25f
        // The fallback when the beat is unsure: a sweep and a reverb need no tempo, and the resonant peak or the
        // sense of distance makes it audible without any cut.
        if (!c.sync && !c.beatSure && !c.noData && f == FilterMode.RESONANT_LOWPASS_OUT) s += RESONANT_BONUS
        if (c.falling && f == FilterMode.RESONANT_LOWPASS_OUT) s += 0.25f
        if (!c.sync && !c.beatSure && !c.noData && f == FilterMode.DISTANCE_OUT) s += DISTANCE_BONUS
        if (c.falling && f == FilterMode.DISTANCE_OUT) s += 0.2f
        // Without any analysis there is still a safe sweep that needs no tempo, key, or energy.
        if (c.noData && f == FilterMode.LOWPASS_OUT) s += 0.35f
        // The riser occupies the effect slot, so it competes with the effect bonuses as well as the sweeps.
        if (c.beatSure && f == FilterMode.NOISE_OUT_END) s += 0.2f
        if (!c.sync && c.beatSure && c.hardEnd && f == FilterMode.NOISE_OUT_END) s += 0.2f
        if (c.rising && f == FilterMode.HIGHPASS_IN) s += 0.25f
        if (c.falling && f == FilterMode.HIGHPASS_OUT) s += 0.25f
        if (c.falling && f == FilterMode.HIGHPASS_HALF_OUT) s += 0.2f
        if (!c.sync && !c.beatSure && !c.noData && f == FilterMode.HIGHPASS_HALF_OUT) s += 0.2f
        // Two sweeps that pass each other read as one gesture on a long, synced window.
        if (c.sync && c.fadeMs >= 5000 && f == FilterMode.HIGHPASS_IN_HIGHPASS_OUT) s += 0.25f
        if (!c.sync && c.beatSure && c.fadeMs >= 5000 && f == FilterMode.HIGHPASS_IN_HIGHPASS_OUT) s += 0.1f
        // Low-passed outgoing plus high-passed incoming keep the tracks in different bands, which hides a key clash.
        if (c.clash && f == FilterMode.HIGHPASS_IN_LOWPASS_OUT) s += 0.25f
        // Long windows leave room for both sweeps to read as one gesture.
        if (c.fadeMs >= 5000 && !c.noData && f == FilterMode.LOWPASS_IN_LOWPASS_OUT) s += 0.2f
        return s
    }

    private fun xScore(x: EffectMode, c: SelectorInputs): Float {
        var s = 0f
        if (x == EffectMode.NONE) s += 0.15f
        if (c.sync && x == EffectMode.NONE) s += 0.2f
        if (!c.sync && c.beatSure && (x == EffectMode.REVERB_CUT_END || x.isTempoDelay)) s += 0.3f
        if (!c.sync && !c.beatSure && !c.noData && x == EffectMode.REVERB_OUT_END) s += 0.3f
        // A cut-end effect also unlocks the cut volume and EQ none (+0.5 together); an outgoing track that
        // fades on its own suits a tail that keeps ringing instead.
        if (!c.sync && c.beatSure && !c.hardEnd && x.isTempoDelay && x.isOutEnd) s += 0.1f
        if (c.falling && x == EffectMode.REVERB_OUT_CENTER) s += 0.3f
        if (c.clash && (x == EffectMode.REVERB_OUT_CENTER || x == EffectMode.REVERB_CUT_END || x == EffectMode.REVERB_OUT_END)) s += 0.15f
        if (c.hardEnd && x.isCutEnd) s += 0.2f
        if (!c.beatSure && !c.noData && x == EffectMode.ECHO_FREE_OUT_END) s += ECHO_FREE_BONUS
        if (c.noData && x == EffectMode.REVERB_OUT_END) s += 0.2f
        return s
    }

    private fun rawScore(a: ResolvedAxes, c: SelectorInputs): Float {
        var eq = eScore(a.eq, a.volume, c)
        // A high-pass sweep hands the bass over by itself, and the ban list then forces a weaker EQ mode.
        // Score the bass handling as the reference swap would, so the sweep is not punished for that.
        if (a.filter.highpassesIncoming || a.filter.highpassesOutgoing) {
            eq = maxOf(eq, eScore(EqMode.CENTER_BASS_SWAP, VolumeMode.SMOOTH_CROSSFADE, c))
        }
        var s = vScore(a.volume, c) + eq + fScore(a.filter, c) + xScore(a.effect, c)
        // Using a filter sweep and an effect together is a rare treat, not the default.
        if (a.filter != FilterMode.NONE && a.effect != EffectMode.NONE) s -= DENSITY_PENALTY
        // The stop only pairs with the cutting volume modes, which carry no tempo bonus of their own on an unsure beat.
        if (a.effect == EffectMode.TAPE_STOP) s += TAPE_STOP_BONUS
        return s
    }

    private fun repeatPenalty(history: List<*>, value: Any): Float = when {
        history.isEmpty() || history[0] != value -> 0f
        history.size > 1 && history[1] == value -> DOUBLE_REPEAT_PENALTY
        else -> REPEAT_PENALTY
    }

    /**
     * Small deterministic tie-break from the track pair; no Random objects (control thread, but cheap).
     * The ordinals are hashed in, not added: with a linear mix the highest ordinal would win every tie.
     */
    private fun jitter(seed: Int, a: ResolvedAxes): Float {
        var h = seed
        for (o in intArrayOf(a.volume.ordinal, a.eq.ordinal, a.filter.ordinal, a.effect.ordinal)) {
            h = (h xor o) * -1640531535 // 0x9E3779B1
            h = h xor (h ushr 15)
        }
        return ((h ushr 1) % 997) / 997f * JITTER
    }

    /**
     * Scores every eligible combination and returns the best after the per-axis repetition penalty.
     * A penalty on one axis only counts when swapping just that axis would cost at most [MEMORY_CLOSE];
     * with a single eligible value on an axis, repeating it is fine.
     */
    fun select(ctx: SelectorInputs, history: AxisHistory, seed: Int): Selection {
        val raw = HashMap<ResolvedAxes, Float>()
        // Prune on the gates before building a combination; same result as testing every one with [eligible].
        for (v in V) for (x in X) {
            if (!volumeOk(v, ctx, x) || !effectOk(x, ctx)) continue
            for (e in E) {
                if (!eqOk(e, ctx, v)) continue
                for (fi in FI) {
                    if (!filterOk(fi, ctx)) continue
                    val a = ResolvedAxes(v, e, fi, x)
                    if (crossOk(a)) raw[a] = rawScore(a, ctx)
                }
            }
        }
        // Smooth crossfade + quick bass cut with nothing else is always eligible, so raw is never empty.
        var best: ResolvedAxes? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var bestPenalized = Float.NEGATIVE_INFINITY
        for ((a, base) in raw) {
            var total = base
            total -= axisPenalty(base, raw, history.volume, VolumeMode.entries, a.volume) { a.copy(volume = it) }
            total -= axisPenalty(base, raw, history.eq, EqMode.entries, a.eq) { a.copy(eq = it) }
            total -= axisPenalty(base, raw, history.filter, FilterMode.entries, a.filter) { a.copy(filter = it) }
            total -= axisPenalty(base, raw, history.effect, EffectMode.entries, a.effect) { a.copy(effect = it) }
            total -= familyPenalty(base, raw, history.effect, a)
            val withJitter = total + jitter(seed, a)
            if (withJitter > bestPenalized) {
                bestPenalized = withJitter
                bestScore = total
                best = a
            }
        }
        val chosen = best!!
        return Selection(chosen, bestScore, describe(ctx))
    }

    private inline fun <T : Any> axisPenalty(
        base: Float, raw: Map<ResolvedAxes, Float>, history: List<T>, values: List<T>, value: T,
        replace: (T) -> ResolvedAxes,
    ): Float {
        val penalty = repeatPenalty(history, value)
        if (penalty == 0f) return 0f
        var alt = Float.NEGATIVE_INFINITY
        for (other in values) {
            if (other == value) continue
            val s = raw[replace(other)] ?: continue
            if (s > alt) alt = s
        }
        if (alt == Float.NEGATIVE_INFINITY) return 0f // nothing else to switch to
        return if (base - alt <= MEMORY_CLOSE) penalty else 0f
    }

    /**
     * Seven echo and delay modes score alike, so repeats of the exact mode are rare while "an echo again"
     * would not be. A different mode of the same family as the last transition's effect costs the same
     * single-repeat penalty, again only when an effect of another family (or none) is nearly as good.
     */
    private fun familyPenalty(base: Float, raw: Map<ResolvedAxes, Float>, history: List<EffectMode>, a: ResolvedAxes): Float {
        val family = a.effect.family ?: return 0f
        val last = history.firstOrNull() ?: return 0f
        if (last == a.effect || last.family != family) return 0f
        var alt = Float.NEGATIVE_INFINITY
        for (other in EffectMode.entries) {
            if (other.family == family) continue
            val s = raw[a.copy(effect = other)] ?: continue
            if (s > alt) alt = s
        }
        if (alt == Float.NEGATIVE_INFINITY) return 0f
        return if (base - alt <= MEMORY_CLOSE) REPEAT_PENALTY else 0f
    }

    private fun describe(c: SelectorInputs): String = buildString {
        append("F=").append(c.fadeMs).append("ms")
        append(" sync=").append(c.sync)
        append(" clash=").append(c.clash)
        append(" rising=").append(c.rising)
        append(" falling=").append(c.falling)
        append(" hardEnd=").append(c.hardEnd)
        append(" beatSure=").append(c.beatSure)
        append(" noData=").append(c.noData)
    }
}
