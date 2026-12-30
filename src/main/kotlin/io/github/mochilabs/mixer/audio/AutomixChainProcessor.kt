package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack

/**
 * The automix signal chain of one [MixerFilter]: filter sweeps, EQ (two bands at 200 Hz or three bands
 * at 250 Hz / 2.5 kHz), the effect send, the outgoing dry cut and incoming cut-in gates, and the final
 * sum with the wet signal from [TransitionEffectBus].
 *
 * Runs on the audio thread only; every buffer is allocated here. Gains from the recipe change
 * linearly across a chunk (faders and EQ bands) or per sample (the 10 ms cut gates, so they never click).
 */
internal class AutomixChainProcessor {
    private val sweepMain = arrayOf(PcmBiquadFilter(), PcmBiquadFilter())
    private val sweepSub = arrayOf(PcmBiquadFilter(), PcmBiquadFilter())
    private val main2 = CrossoverLR4()
    private val sub2 = CrossoverLR4()
    private val main3 = arrayOf(Crossover3BandLR4(), Crossover3BandLR4())
    private val sub3 = arrayOf(Crossover3BandLR4(), Crossover3BandLR4())

    private val mainEq = Array(2) { FloatArray(SEG) }
    private val subEq = Array(2) { FloatArray(SEG) }
    private val preSend = Array(2) { FloatArray(SEG) }
    private val lowA = Array(2) { FloatArray(SEG) }
    private val midA = Array(2) { FloatArray(SEG) }
    private val highA = Array(2) { FloatArray(SEG) }
    private val lowB = Array(2) { FloatArray(SEG) }
    private val midB = Array(2) { FloatArray(SEG) }
    private val highB = Array(2) { FloatArray(SEG) }
    private val mainFactor = FloatArray(SEG)
    private val subFactor = FloatArray(SEG)
    private val normMain = FloatArray(SEG)
    private val preRollL = FloatArray(PRE_ROLL)
    private val preRollR = FloatArray(PRE_ROLL)

    private var primed = false
    private var prevMainFader = 1f
    private var prevSubFader = 0f
    private var prevMainNorm = 1f
    private var prevSubNorm = 1f

    /** A new recipe became active: clear filter state and warm the main-side crossovers with recent PCM. */
    fun onRecipe(recentMain: RecentPcmBuffer) {
        primed = false
        for (f in sweepMain) f.reset()
        for (f in sweepSub) f.reset()
        main2.reset(); sub2.reset()
        for (c in main3) c.reset()
        for (c in sub3) c.reset()
        recentMain.copyRecent(preRollL, preRollR, PRE_ROLL)
        val one = arrayOf(preRollL, preRollR)
        main2.preRoll(one, PRE_ROLL)
        main3[0].preRoll(preRollL, PRE_ROLL)
        main3[1].preRoll(preRollR, PRE_ROLL)
    }

    /**
     * Mixes one chunk in place. [main] is the filter's input (offset [off]), [sub] holds the incoming
     * track from index 0, [parallel] the already-summed announcement overlays (or null). The chunk's
     * recipe-time range is `[sampleFrom, sampleTo]`.
     */
    fun process(
        recipe: TransitionRecipe, sampleFrom: Long, sampleTo: Long, gains: Gains,
        main: Array<FloatArray>, sub: Array<FloatArray>, off: Int, len: Int,
        parallel: Array<FloatArray>?, bus: TransitionEffectBus, currentTrack: AudioTrack?,
    ) {
        if (!primed) {
            prevMainFader = recipe.gainAt(TrackTarget.OUTGOING, sampleFrom, 1f) * gains.duckFrom
            prevSubFader = recipe.gainAt(TrackTarget.INCOMING, sampleFrom, 0f) * gains.duckFrom
            prevMainNorm = gains.mainNorm
            prevSubNorm = gains.subNorm
            primed = true
        }
        val mf0 = prevMainFader; val sf0 = prevSubFader; val mn0 = prevMainNorm; val sn0 = prevSubNorm
        val mf1 = gains.mainFader; val sf1 = gains.subFader; val mn1 = gains.mainNorm; val sn1 = gains.subNorm
        var done = 0
        while (done < len) {
            val n = minOf(SEG, len - done)
            val t0 = done.toFloat() / len
            val t1 = (done + n).toFloat() / len
            val s0 = sampleFrom + ((sampleTo - sampleFrom) * done / len)
            val s1 = sampleFrom + ((sampleTo - sampleFrom) * (done + n) / len)
            segment(
                recipe, s0, s1, main, sub, off + done, done, n, parallel,
                lerp(mf0, mf1, t0), lerp(mf0, mf1, t1), lerp(sf0, sf1, t0), lerp(sf0, sf1, t1),
                lerp(mn0, mn1, t0), lerp(mn0, mn1, t1), lerp(sn0, sn1, t0), lerp(sn0, sn1, t1),
                lerp(gains.duckFrom, gains.duck, t0), lerp(gains.duckFrom, gains.duck, t1),
                bus, currentTrack,
            )
            done += n
        }
        prevMainFader = mf1; prevSubFader = sf1; prevMainNorm = mn1; prevSubNorm = sn1
    }

    private fun segment(
        recipe: TransitionRecipe, s0: Long, s1: Long,
        main: Array<FloatArray>, sub: Array<FloatArray>, mOff: Int, sOff: Int, n: Int, parallel: Array<FloatArray>?,
        mf0: Float, mf1: Float, sf0: Float, sf1: Float, mn0: Float, mn1: Float, sn0: Float, sn1: Float, d0: Float, d1: Float,
        bus: TransitionEffectBus, currentTrack: AudioTrack?,
    ) {
        sweep(recipe, TrackTarget.OUTGOING, sweepMain, main, mOff, n, s0, s1)
        sweep(recipe, TrackTarget.INCOMING, sweepSub, sub, sOff, n, s0, s1)
        val threeBand = recipe.axes?.eq == EqMode.THREE_BAND_FADE
        equalize(recipe, TrackTarget.OUTGOING, main, mOff, n, s0, s1, threeBand, main2, main3, lowA, midA, highA, mainEq)
        equalize(recipe, TrackTarget.INCOMING, sub, sOff, n, s0, s1, threeBand, sub2, sub3, lowB, midB, highB, subEq)

        // Send point: after EQ and normalization, before the fader.
        for (c in 0..1) {
            val src = mainEq[c]
            val dst = preSend[c]
            for (i in 0 until n) dst[i] = src[i] * lerp(mn0, mn1, (i + 1).toFloat() / n)
        }
        bus.process(recipe, preSend, s0, s1, n, currentTrack)
        val wet = bus.wet

        for (i in 0 until n) {
            val u = (i + 1).toFloat() / n
            val sample = s0 + ((s1 - s0) * (i + 1) / n)
            mainFactor[i] = lerp(mf0, mf1, u) * lerp(mn0, mn1, u) * recipe.dryGainAt(sample)
            subFactor[i] = lerp(sf0, sf1, u) * lerp(sn0, sn1, u) * recipe.cutGainAt(TrackTarget.INCOMING, sample)
        }
        for (c in 0..1) {
            val out = main[c]
            val m = mainEq[c]
            val s = subEq[c]
            val w = wet[c]
            val p = parallel?.get(c)
            for (i in 0 until n) {
                var sum = m[i] * mainFactor[i] + s[i] * subFactor[i] + w[i] * lerp(d0, d1, (i + 1).toFloat() / n)
                if (p != null) sum += p[sOff + i]
                out[mOff + i] = softLimitSample(sum)
            }
        }
    }

    /** Applies the log-frequency sweep for [target] in blocks of [SWEEP_BLOCK] samples, in place. */
    private fun sweep(
        recipe: TransitionRecipe, target: TrackTarget, filters: Array<PcmBiquadFilter>,
        data: Array<FloatArray>, off: Int, n: Int, s0: Long, s1: Long,
    ) {
        val type = recipe.filterTypeOf(target) ?: return
        val q = recipe.filterQOf(target).toDouble()
        var done = 0
        while (done < n) {
            val b = minOf(SWEEP_BLOCK, n - done)
            val at = s0 + ((s1 - s0) * (done + b) / n)
            val hz = recipe.filterCutoffHz(target, at)
            if (!hz.isNaN()) {
                for (c in 0..1) {
                    val f = filters[c]
                    if (type == FilterType.LOW_PASS) f.setLowPass(48000, hz, q) else f.setHighPass(48000, hz, q)
                    f.process(data[c], data[c], off + done, off + done, b)
                }
            }
            done += b
        }
    }

    /** Splits [src] into bands, applies the recipe's band gains (linear across the segment), and recombines into [dst]. */
    private fun equalize(
        recipe: TransitionRecipe, target: TrackTarget, src: Array<FloatArray>, off: Int, n: Int, s0: Long, s1: Long,
        threeBand: Boolean, two: CrossoverLR4, three: Array<Crossover3BandLR4>,
        low: Array<FloatArray>, mid: Array<FloatArray>, high: Array<FloatArray>, dst: Array<FloatArray>,
    ) {
        if (threeBand) {
            for (c in 0..1) three[c].process(src[c], off, n, low[c], mid[c], high[c])
            val l0 = recipe.eqBandGainAt(target, EqBand.LOW, s0); val l1 = recipe.eqBandGainAt(target, EqBand.LOW, s1)
            val m0 = recipe.eqBandGainAt(target, EqBand.MID, s0); val m1 = recipe.eqBandGainAt(target, EqBand.MID, s1)
            val h0 = recipe.eqBandGainAt(target, EqBand.HIGH, s0); val h1 = recipe.eqBandGainAt(target, EqBand.HIGH, s1)
            for (c in 0..1) {
                val d = dst[c]
                for (i in 0 until n) {
                    val u = (i + 1).toFloat() / n
                    d[i] = low[c][i] * lerp(l0, l1, u) + mid[c][i] * lerp(m0, m1, u) + high[c][i] * lerp(h0, h1, u)
                }
            }
        } else {
            two.processTrack(src[0], src[1], low[0], low[1], high[0], high[1], n, off)
            val l0 = recipe.eqBandGainAt(target, EqBand.LOW, s0); val l1 = recipe.eqBandGainAt(target, EqBand.LOW, s1)
            for (c in 0..1) {
                val d = dst[c]
                for (i in 0 until n) d[i] = low[c][i] * lerp(l0, l1, (i + 1).toFloat() / n) + high[c][i]
            }
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        /** Segment length; chunks are split so no buffer grows on the audio thread. */
        const val SEG = 1024
        private const val SWEEP_BLOCK = 128
        private const val PRE_ROLL = 4800
    }
}
