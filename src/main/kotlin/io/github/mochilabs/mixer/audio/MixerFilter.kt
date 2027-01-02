package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import org.slf4j.LoggerFactory
import kotlin.math.abs

/**
 * Mix point on the main player's filter chain (registered via the
 * "mixer" [MixerFilterExtension]).
 *
 * Lavaplayer pipelines data only through build-time downstream references:
 * the decoder writes into the chain head and each filter must feed its
 * [downstream], ending at the frame buffer. [MixerFilterExtension.build]
 * receives exactly that downstream and hands it here — so after mixing,
 * [process] forwards the same (mutated) array to it. Without the forward
 * the chain is severed: no frame ever reaches the buffer and Lavaplayer
 * reports a healthy track as stuck.
 *
 * The [GuildMixer] is resolved through [mixerProvider] on every chunk rather
 * than captured at build time. The factory is only consulted once, when the
 * track starts; capturing then would pin whatever instance existed at that
 * instant, and a guild mixer that is created (or replaced) afterwards would
 * never see a single sample — a silent "crossfade that only starts the next
 * track when the old one ends". Resolving costs one ConcurrentHashMap read
 * per 20ms chunk.
 *
 * output = main * mainGain + sub * subGain, soft-limited into [-1, 1] (see
 * [softLimit]).
 * Gains are advanced once per process() call (per chunk, not per sample);
 * with ~20ms chunks that is ~50 gain steps/second, free of zipper noise
 * for ramps >= 80ms. When idle (main=1, sub=0) chunks pass through
 * unmodified.
 *
 * With spatial audio on, [SpatialProcessor] then renders the music mix, and announcements join after it.
 *
 * Never lets mixer bugs break main output: a mixer exception degrades to
 * passthrough (logged, throttled) while the chunk still goes downstream —
 * the worst case is unmixed audio, never silence.
 */
class MixerFilter(
    private val guildId: Long,
    private val mixerProvider: () -> GuildMixer?,
    private val downstream: FloatPcmAudioFilter?,
) : FloatPcmAudioFilter {

    constructor(mixer: GuildMixer, downstream: FloatPcmAudioFilter?) : this(mixer.guildId, { mixer }, downstream)

    /**
     * Identity for GuildMixer's feed arbitration: two chains can resolve to
     * one mixer when two players exist for the guild (stale session vs fresh
     * restore), and only one of them may advance mixer state.
     */
    private val feederId: Long = FILTER_SEQ.incrementAndGet()
    private var subScratch = emptyArray<FloatArray>()
    private var parallelScratch = emptyArray<FloatArray>()
    private var overlayScratch = emptyArray<FloatArray>()
    /** Announcement audio kept out of the music mix while spatial audio runs; null when there is none. */
    private var heldVoice: Array<FloatArray>? = null
    private var voiceScratch = emptyArray<FloatArray>()
    private val crossoverMain = CrossoverLR4()
    private val crossoverSub = CrossoverLR4()
    private var scratchMainLow = emptyArray<FloatArray>()
    private var scratchMainHigh = emptyArray<FloatArray>()
    private var scratchSubLow = emptyArray<FloatArray>()
    private var scratchSubHigh = emptyArray<FloatArray>()
    private val recentMain = RecentPcmBuffer(PRE_ROLL_SAMPLES)
    private val sweepFilterL = PcmBiquadFilter()
    private val sweepFilterR = PcmBiquadFilter()
    private var lastRecipe: TransitionRecipe? = null
    private val automix = AutomixChainProcessor()
    // Allocated once: the last ~100ms of main PCM replayed through crossoverMain at recipe activation.
    private val preRollFrames = arrayOf(FloatArray(PRE_ROLL_SAMPLES), FloatArray(PRE_ROLL_SAMPLES))

    override fun process(input: Array<FloatArray>, offset: Int, length: Int) {
        if (length <= 0) return
        val mixer = mixerProvider()
        if (mixer == null) {
            warnUnbound()
            downstream?.process(input, offset, length)
            return
        }
        // Heartbeat for GuildMixer's "is this filter actually in the chain"
        // probe: a playing track whose position advances while this never
        // ticks means the filters op never reached the running track.
        mixer.noteFilterRun()
        try {
            mixInto(mixer, input, offset, length)
        } catch (e: Exception) {
            // Leave input (possibly) untouched and throttle the log:
            if (now() - lastWarn >= 60_000) {
                lastWarn = now()
                log.warn("mixer filter failed on guild {}, degrading to passthrough", guildId, e)
            }
        }
        // Always forward, even after a mixer failure — stock chain semantics.
        downstream?.process(input, offset, length)
    }

    private fun mixInto(mixer: GuildMixer, input: Array<FloatArray>, offset: Int, length: Int) {
        // Runs the feed election first; [isFeeder] below reads the settled state.
        val gains = mixer.advance(length, feederId)
        // A rival chain (a second player exists for this guild) must neither
        // drain the shared sub siphons nor count into tail watch — it feeds
        // dead audio anyway, so leave its chunk untouched.
        if (!mixer.isFeeder(feederId)) return

        val spatial = input.size >= 2 && mixer.spatial.isActive
        heldVoice = null
        mixSources(mixer, gains, spatial, input, offset, length)
        if (!spatial) return
        mixer.spatial.process(input, offset, length, mixer.mainTrack())
        val voice = heldVoice
        for (c in 0..1) {
            val channel = input[c]
            val v = voice?.get(c)
            for (i in 0 until length) {
                val sample = channel[offset + i] + (v?.get(i) ?: 0f)
                channel[offset + i] = softLimitSample(sample)
            }
        }
    }

    /**
     * Mixes main, secondary, overlays, and effect tails into [input]. With [holdVoice], announcements go
     * to [heldVoice] instead, so they stay dry and keep their left/right placement.
     */
    private fun mixSources(
        mixer: GuildMixer, gains: Gains, holdVoice: Boolean, input: Array<FloatArray>, offset: Int, length: Int,
    ) {
        // Realtime tail watch runs on the raw main input, before gains.
        mixer.realtimeTailAmp()?.let { thresholdAmp ->
            var peak = 0f
            for (c in input.indices) {
                val channel = input[c]
                val end = offset + length
                for (i in offset until end) {
                    val a = abs(channel[i])
                    if (a > peak) peak = a
                }
            }
            mixer.noteChunk(peak, length, thresholdAmp)
        }

        val parallels = mixer.advanceParallelOverlays(length, feederId)
        val recipe = mixer.activeRecipe
        if (recipe !== lastRecipe) {
            lastRecipe = recipe
            mixer.effectBus.onRecipe(recipe, mixer.mainTrack())
            if (recipe != null) {
                if (recipe.axes != null) automix.onRecipe(recentMain)
                // recentMain still holds main PCM up to the previous chunk (this chunk is written below),
                // so replaying its tail leaves the crossover state continuous with this chunk.
                crossoverMain.reset()
                recentMain.copyRecent(preRollFrames[0], preRollFrames[1], PRE_ROLL_SAMPLES)
                crossoverMain.preRoll(preRollFrames, PRE_ROLL_SAMPLES)
                crossoverSub.reset()
                sweepFilterL.reset()
                sweepFilterR.reset()
                log.debug(
                    "mixer filter activated recipe strategy={} totalSamples={} on guild {}",
                    recipe.strategy, recipe.totalSamples, guildId,
                )
            }
        }
        val isRecipeActive = (recipe != null)
        val endChainSample = mixer.chainSamplePos
        val currentSample = mixer.xfadeRecipeSampleAt(endChainSample)

        recentMain.write(input[0], if (input.size > 1) input[1] else input[0], offset, length)
        if (isRecipeActive && recipe.axes == null) {
            val mainCutoffHz = recipe.filterCutoffAt(TrackTarget.OUTGOING, currentSample)
            if (mainCutoffHz != null) {
                sweepFilterL.setHighPass(48000, mainCutoffHz)
                sweepFilterL.process(input[0], input[0], inputOffset = offset, outputOffset = offset, length = length)
                if (input.size > 1) {
                    sweepFilterR.setHighPass(48000, mainCutoffHz)
                    sweepFilterR.process(input[1], input[1], inputOffset = offset, outputOffset = offset, length = length)
                }
            }
        }
        val busIdle = mixer.effectBus.isIdle
        if (!isRecipeActive && busIdle && gains.main >= 0.999f && gains.sub <= 0.001f && parallels.isEmpty()) return // idle passthrough
        if (!isRecipeActive && gains.sub <= 0.001f && parallels.isEmpty()) {
            // Main-only (fade-in/mask/duck release): scale in place, no sub buffer.
            if (gains.main < 0.999f) {
                for (c in input.indices) {
                    val channel = input[c]
                    val end = offset + length
                    for (i in offset until end) {
                        channel[i] = (channel[i] * gains.main).coerceIn(-1f, 1f)
                    }
                }
            }
            if (!busIdle) addEffectTail(mixer, gains, input, offset, length)
            return
        }

        subScratch = ensureScratch(subScratch, input.size, length)
        val sub = subScratch
        val subSamples = mixer.takeSub(length, input.size, sub)
        mixer.noteSubOutput(subSamples)
        if (subSamples < length) mixer.noteUnderrun(length - subSamples, length)

        if (input.size >= 2 && mixer.isOverlayActive()) {
            val hasRight = sub.size > 1 && hasSignal(sub[1], length)
            val srcR = if (hasRight) sub[1] else sub[0]
            when (mixer.currentOverlayChannel()) {
                AnnounceChannel.LEFT -> {
                    sub[1].fill(0f, 0, length)
                }
                AnnounceChannel.RIGHT -> {
                    srcR.copyInto(sub[1], 0, 0, length)
                    sub[0].fill(0f, 0, length)
                }
                AnnounceChannel.BOTH -> {
                    if (!hasRight) {
                        sub[0].copyInto(sub[1], 0, 0, length)
                    }
                }
            }
        }

        // Sum each parallel overlay's siphon at its fade-ramp gain.
        val overlayMix = if (parallels.isEmpty()) null else {
            parallelScratch = ensureScratch(parallelScratch, input.size, length)
            parallelScratch.also { scratch -> scratch.forEach { it.fill(0f, 0, length) } }
        }
        if (overlayMix != null) {
            overlayScratch = ensureScratch(overlayScratch, input.size, length)
            val buf = overlayScratch
            for (slot in parallels) {
                slot.siphon.take(length, input.size, buf)
                val g = slot.ramp.current
                if (input.size >= 2) {
                    val srcL = buf[0]
                    val hasRight = buf.size > 1 && hasSignal(buf[1], length)
                    val srcR = if (hasRight) buf[1] else buf[0]
                    when (slot.channel) {
                        AnnounceChannel.LEFT -> {
                            val pc = overlayMix[0]
                            for (i in 0 until length) pc[i] += srcL[i] * g
                        }
                        AnnounceChannel.RIGHT -> {
                            val pc = overlayMix[1]
                            for (i in 0 until length) pc[i] += srcR[i] * g
                        }
                        AnnounceChannel.BOTH -> {
                            val pc0 = overlayMix[0]
                            val pc1 = overlayMix[1]
                            for (i in 0 until length) {
                                pc0[i] += srcL[i] * g
                                pc1[i] += srcR[i] * g
                            }
                        }
                    }
                } else {
                    for (c in input.indices) {
                        val pc = overlayMix[c]
                        val bc = buf[c]
                        for (i in 0 until length) pc[i] += bc[i] * g
                    }
                }
            }
        }

        if (holdVoice) holdVoice(mixer, gains, sub, overlayMix, length)
        val parallel = if (holdVoice) null else overlayMix

        if (recipe != null && recipe.axes != null && input.size >= 2) {
            val chunkStart = mixer.xfadeRecipeSampleAt(endChainSample - length)
            automix.process(
                recipe, chunkStart, currentSample, gains, input, sub, offset, length,
                parallel, mixer.effectBus, mixer.mainTrack(),
            )
            return
        }

        val doBassProcessing = isRecipeActive && (
            recipe.strategy == TransitionStrategy.PHRASE_MATCHED_BASS_SWAP ||
            recipe.strategy == TransitionStrategy.SHORT_BASS_SWAP ||
            recipe.hasBassCuts
        )

        if (doBassProcessing) {
            // Bass ramps (~15 ms) can be shorter than one chunk, so evaluate per sample
            // while a ramp is in flight and use the constant gain once both ends agree.
            val chunkStartSample = mixer.xfadeRecipeSampleAt(endChainSample - length)
            val mainBassStart = recipe.bassGainAt(TrackTarget.OUTGOING, chunkStartSample)
            val mainBassEnd = recipe.bassGainAt(TrackTarget.OUTGOING, currentSample)
            val subBassStart = recipe.bassGainAt(TrackTarget.INCOMING, chunkStartSample)
            val subBassEnd = recipe.bassGainAt(TrackTarget.INCOMING, currentSample)
            val bassRamping = mainBassStart != mainBassEnd || subBassStart != subBassEnd
            val sampleSpan = (currentSample - chunkStartSample).coerceAtLeast(0L)
            scratchMainLow = ensureScratch(scratchMainLow, input.size, length)
            scratchMainHigh = ensureScratch(scratchMainHigh, input.size, length)
            scratchSubLow = ensureScratch(scratchSubLow, input.size, length)
            scratchSubHigh = ensureScratch(scratchSubHigh, input.size, length)

            val inL = input[0]
            val inR = if (input.size > 1) input[1] else input[0]
            crossoverMain.processTrack(
                inL, inR,
                scratchMainLow[0], if (input.size > 1) scratchMainLow[1] else scratchMainLow[0],
                scratchMainHigh[0], if (input.size > 1) scratchMainHigh[1] else scratchMainHigh[0],
                length, offset
            )

            val subL = sub[0]
            val subR = if (sub.size > 1) sub[1] else sub[0]
            crossoverSub.processTrack(
                subL, subR,
                scratchSubLow[0], if (sub.size > 1) scratchSubLow[1] else scratchSubLow[0],
                scratchSubHigh[0], if (sub.size > 1) scratchSubHigh[1] else scratchSubHigh[0],
                length, 0
            )

            for (c in input.indices) {
                val channel = input[c]
                val end = offset + length
                val mLow = scratchMainLow[c]
                val mHigh = scratchMainHigh[c]
                val sLow = scratchSubLow[c]
                val sHigh = scratchSubHigh[c]

                for (i in offset until end) {
                    val idx = i - offset
                    var mainBassGain = mainBassEnd
                    var subBassGain = subBassEnd
                    if (bassRamping) {
                        val at = chunkStartSample + sampleSpan * (idx + 1) / length
                        mainBassGain = recipe.bassGainAt(TrackTarget.OUTGOING, at)
                        subBassGain = recipe.bassGainAt(TrackTarget.INCOMING, at)
                    }
                    val mainAudio = mLow[idx] * mainBassGain + mHigh[idx]
                    val subAudio = sLow[idx] * subBassGain + sHigh[idx]
                    var sum = mainAudio * gains.main + subAudio * gains.sub
                    if (parallel != null) sum += parallel[c][idx]
                    channel[i] = softLimit(sum)
                }
            }
            if (!busIdle) addEffectTail(mixer, gains, input, offset, length)
            return
        }

        for (c in input.indices) {
            val channel = input[c]
            val subChannel = sub[c]
            val end = offset + length
            for (i in offset until end) {
                var sum = channel[i] * gains.main + subChannel[i - offset] * gains.sub
                if (parallel != null) sum += parallel[c][i - offset]
                channel[i] = softLimit(sum)
            }
        }
        if (!busIdle) addEffectTail(mixer, gains, input, offset, length)
    }

    /** Moves the sequential announcement out of [sub] and joins it with [overlayMix] in [heldVoice]. */
    private fun holdVoice(
        mixer: GuildMixer, gains: Gains, sub: Array<FloatArray>, overlayMix: Array<FloatArray>?, length: Int,
    ) {
        val sequential = mixer.isOverlayActive()
        if (!sequential && overlayMix == null) return
        voiceScratch = ensureScratch(voiceScratch, sub.size, length)
        for (c in sub.indices) {
            val out = voiceScratch[c]
            val p = overlayMix?.get(c)
            for (i in 0 until length) out[i] = (if (sequential) sub[c][i] * gains.sub else 0f) + (p?.get(i) ?: 0f)
            if (sequential) sub[c].fill(0f, 0, length)
        }
        heldVoice = voiceScratch
    }

    /**
     * Adds the effect bus's ringing tail to a chunk the simple path just mixed. The tail outlives the
     * recipe that made it (and the filter that started it), so every feeder chain checks the bus.
     */
    private fun addEffectTail(mixer: GuildMixer, gains: Gains, input: Array<FloatArray>, offset: Int, length: Int) {
        val bus = mixer.effectBus
        val track = mixer.mainTrack()
        var done = 0
        while (done < length) {
            val n = minOf(TransitionEffectBus.MAX_BLOCK, length - done)
            bus.process(null, null, 0L, 0L, n, track)
            for (c in input.indices) {
                val channel = input[c]
                val wet = bus.wet[minOf(c, 1)]
                for (i in 0 until n) {
                    val duck = gains.duckFrom + (gains.duck - gains.duckFrom) * (done + i + 1) / length
                    channel[offset + done + i] = softLimit(channel[offset + done + i] + wet[i] * duck)
                }
            }
            done += n
        }
    }

    /** Scratch buffers are reused across chunk sizes, so only the first [length] samples are this chunk's. */
    private fun hasSignal(channel: FloatArray, length: Int): Boolean {
        for (i in 0 until minOf(length, channel.size)) if (channel[i] != 0f) return true
        return false
    }

    private fun ensureScratch(buffer: Array<FloatArray>, channels: Int, samples: Int): Array<FloatArray> {
        if (buffer.size == channels && buffer.all { it.size >= samples }) return buffer
        return Array(channels) { channel ->
            buffer.getOrNull(channel)?.takeIf { it.size >= samples } ?: FloatArray(samples)
        }
    }
    private fun warnUnbound() {
        val t = now()
        if (t - lastWarn < 60_000) return
        lastWarn = t
        log.warn("mixer filter for guild {} has no GuildMixer; passing audio through untouched", guildId)
    }

    // Lifecycle events are delivered to every filter in the pipeline by
    // Lavaplayer itself; forwarding them here would double-call downstream.
    override fun seekPerformed(requestedTime: Long, providedTime: Long) {
        recentMain.reset()
        if (providedTime >= 0) mixerProvider()?.syncChainPosFromFilter(providedTime, feederId)
    }

    override fun flush() = Unit

    override fun close() {
        // Lavaplayer closes a chain on hot-swap and track end: release the
        // feed so a replacement filter takes over without a silence gap.
        mixerProvider()?.retireFeeder(feederId)
    }

    /**
     * Soft-knee limiter for the crossfade sum. The equal-power curve
     * (cos/sin) keeps perceived loudness flat through the overlap, but two
     * correlated full-scale sources sum to ~1.414x at the midpoint — the
     * old hard clamp flattened that into a square wave (the clipping).
     *
     * The curve is identity up to [SOFT_LIMIT_KNEE] so normal audio is
     * untouched; only the excursion past the threshold is compressed, smoothly
     * and monotonically toward ±1 with no discontinuity. The knee starts just
     * below full scale because a limiter that is exactly unity AT 1.0 has no
     * headroom left — it would either hard-clip or drop over-limit samples to
     * silence. Starting at 0.9 compresses only the top 10% of the range by a
     * hair (0.9 stays 0.9, full scale is pulled to ~0.95, a 1.414 sum to
     * ~0.98) — inaudible, and only ever active during an overlap.
     */
    private fun softLimit(sample: Float): Float = softLimitSample(sample)

    companion object {
        private val log = LoggerFactory.getLogger(MixerFilter::class.java)

        private val FILTER_SEQ = java.util.concurrent.atomic.AtomicLong(0L)

        /** 100ms at 48kHz: enough for the 200Hz LR4 crossover state to settle. */
        private const val PRE_ROLL_SAMPLES = 4800

        @Volatile
        private var lastWarn: Long = 0L

        private fun now(): Long = System.currentTimeMillis()
    }
}
