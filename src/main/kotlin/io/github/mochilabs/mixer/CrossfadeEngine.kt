package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.format.AudioDataFormat
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventListener
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame
import com.sedmelluq.discord.lavaplayer.track.playback.ImmutableAudioFrame
import dev.arbjerg.lavalink.api.IPlayer
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/** Identity of a planned transition; any change to these fields means the plan is stale. */
internal data class TransitionFence(val outgoing: AudioTrack?, val incoming: AudioTrack?, val epoch: Long, val seq: Long, val slotRevision: Long)

/** What [CrossfadeEngine] needs from its guild mixer. */
internal interface CrossfadeHost {
    val guildId: Long
    /** The guild state lock; every `...Locked` member here must be called while holding it. */
    val lock: Any
    /** Outer lock serializing main-player mutations. Never acquired while holding [lock]. */
    val playerMutationLock: Any
    val mainPlayer: IPlayer?
    val playingTrack: AudioTrack?
    /** A sequential overlay holds the deck. */
    val overlayActive: Boolean
    /** [GuildMixer.destroy] ran; no new players may be created. */
    val destroyedLocked: Boolean
    /** Decode-side position of the main chain, in samples. */
    val chainPosSamples: Long
    val slotRevision: Long
    /** Send effects that keep ringing across the handoff to the incoming track. */
    val effectBus: TransitionEffectBus
    /** Listener installed on the deck's player when it is first created. */
    val subListener: AudioEventListener

    /** The ready slot, else the pending slot. */
    fun nextQueuedLocked(): AudioTrack?
    /** Empties whichever slot holds exactly [track]. */
    fun consumeQueuedLocked(track: AudioTrack)
    /** Puts [track] back into the first free slot; false when both are taken. */
    fun restoreQueuedLocked(track: AudioTrack): Boolean
    fun matchesFenceLocked(fence: TransitionFence): Boolean
    /** [armed] is the main track that just reported its end, within the grace window. */
    fun mainEndedRecentlyLocked(armed: AudioTrack): Boolean
    /** Marks [track] as starting behind the handoff mask ramp; null clears it. */
    fun setMaskingLocked(track: AudioTrack?)
    fun resetTailCut()

    fun syncChainPos(positionMs: Long)
    fun safePosition(track: AudioTrack): Long
    fun leadForLocked(track: AudioTrack): Long
    /** Takes [lock] itself. */
    fun seekPastLead(track: AudioTrack)
    fun incomingNormGainLocked(next: AudioTrack): Float
    fun setTransitionStatusLocked(kind: String, reason: String?)

    /** Takes both locks itself; call with neither held, or with only [playerMutationLock]. */
    fun fallbackAdvanceOrIdle()
    fun notifyMixerEvent(type: String, body: JsonObjectBuilder.() -> Unit)
    fun notifyAdvanced(handoffType: String, epoch: Long, seq: Long, encodedTrack: String?)
}

/**
 * One guild's overlap crossfade: prepares the incoming track on the [SubDeck],
 * drives the fade gains from the voice thread, and hands the incoming track
 * over to the main player.
 *
 * Deciding when to start a transition and the gapless advance stay with the
 * host. Lock order is unchanged: never take the host's `playerMutationLock`
 * while holding its `lock`.
 */
internal class CrossfadeEngine(
    private val host: CrossfadeHost,
    private val settings: MixerSettings,
    private val deck: SubDeck,
    private val protocol: ProtocolController,
    private val mainNorm: GainRamp,
    private val subNorm: GainRamp,
    private val playerManager: AudioPlayerManager,
) {
    /** Voice thread reads this without taking [lock]; races only shift a fade by a chunk. */
    @Volatile var xfadeActive: Boolean = false
        private set
    @Volatile var activeRecipe: TransitionRecipe? = null
        private set

    /** Test seam: run [recipe] over the given chain window without players. */
    fun setActiveRecipeForTest(
        recipe: TransitionRecipe?,
        startSample: Long = 0L,
        endSample: Long = 0L,
    ) {
        activeRecipe = recipe
        xfadeActive = (recipe != null)
        xfadeStartSample = startSample
        xfadeBStartSample = if (recipe != null) startSample + recipe.subDequeueOffsetSamples else startSample
        xfadeAEndSample = if (recipe != null) startSample + recipe.aEndRecipeSample else endSample
        xfadeEndSample = endSample
        xfadeFadeEndSample = xfadeAEndSample
    }
    val currentXfadeSample: Long get() = xfadeRecipeSampleAt(host.chainPosSamples)

    /**
     * Maps a chain position to the recipe timeline without linear time compression,
     * preserving exact beat/bar alignment of swaps, cuts, and tempo recovery.
     */
    fun xfadeRecipeSampleAt(chainSample: Long): Long {
        val start = xfadeStartSample
        if (start < 0L) return 0L
        return (chainSample - start).coerceAtLeast(0L)
    }

    /** Fence of the overlap being prepared on the action worker, if any. */
    var overlapPreparation: TransitionFence? = null
        private set

    /**
     * Handoffs that cleared [xfadeActive] but still stop and reset the deck.
     * An overlay started meanwhile would be muted and un-ducked. Guarded by the host lock.
     */
    private var handoffsInFlight = 0
    val handoffInFlightLocked: Boolean get() = handoffsInFlight > 0
    var xfadeHandoffMs: Long = -1L
        private set

    fun destroyLocked() {
        overlapPreparation = null
        xfadeActive = false
        activeRecipe = null
    }

    /** Main-track instance the armed overlap belongs to; a handoff must never fire after that track was replaced. */
    var xfadeMainTrack: AudioTrack? = null
        private set
    /** Position within [SubDeck.track] that has reached the audible output. */
    private val subOutputSamples = AtomicLong(0L)
    private val subSourceMilliSamples = AtomicLong(0L)
    /** Per-chunk incoming source position, so a handoff can bridge already-mixed output. */
    private val handoffSourceMap = HandoffSourceMap()

    fun lastRecordedBridgeSample(): Long = handoffSourceMap.lastRecordedChainEnd()
    @Volatile private var xfadeBeatMatched: Boolean = false
    @Volatile private var xfadeFallbackReason: String? = null
    private var subStartPositionMs: Long = 0L

    private val underrunLogAt = AtomicLong(0L)
    private var xfadeLogMs: Long = 0L

    /** Written by the voice thread every chunk; control plane only (re)starts the fade. */
    @Volatile private var xfadeLeft: Int = 0
    @Volatile private var xfadeTotal: Int = 1
    /**
     * Decode-side window the fade runs over. Anchored to the *plan*, not to
     * the moment poll() happened to notice the chain crossing [plan.startMs]:
     * the mixer-loop only samples every few milliseconds while the decoder can
     * burst, so a fade that starts "now" would begin late and still be ramping
     * when the outgoing track ends - a crossfade that never gets loud enough
     * to hear. -1 while no planned overlap is running (test seams fall back to
     * the counted-down form).
     */
    @Volatile var xfadeStartSample: Long = -1L
        private set
    /** Main-chain sample where Deck B begins dequeuing from [SiphonQueue] (`subDeck` sample 0). */
    @Volatile var xfadeBStartSample: Long = -1L
        private set
    /** Main-chain sample where Zone 2 ends and Deck A dry reaches 0. */
    @Volatile var xfadeAEndSample: Long = -1L
        private set
    @Volatile var xfadeEndSample: Long = -1L
        private set
    @Volatile private var xfadeFadeEndSample: Long = -1L
    /** Fade shape of the running overlap when it has no recipe. */
    @Volatile private var xfadeCurve: RampCurve = RampCurve.EQUAL_POWER

    /** Sets the main and sub gains for the chunk ending at [endOfChunk]; voice thread, lock-free. */
    fun applyFadeGains(endOfChunk: Long, samples: Int) {
        // A parallel announcement can talk over the crossfade: both tracks stay ducked.
        val duck = deck.duck.current
        val recipe = activeRecipe
        if (recipe != null) {
            val currentSample = xfadeRecipeSampleAt(endOfChunk)
            val m = recipe.gainAt(TrackTarget.OUTGOING, currentSample, 1.0f)
            val s = recipe.gainAt(TrackTarget.INCOMING, currentSample, 0.0f)
            deck.mainGain.setNow(m * duck)
            deck.subGain.setNow(s * duck)
        } else {
            val start = xfadeStartSample
            val end = xfadeFadeEndSample.takeIf { it >= 0 } ?: xfadeEndSample
            val t = if (start >= 0 && end > start) {
                val elapsed = (endOfChunk - start).coerceIn(0L, end - start)
                xfadeLeft = (end - endOfChunk).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                elapsed.toFloat() / (end - start)
            } else {
                val total = xfadeTotal.coerceAtLeast(1)
                val left = (xfadeLeft - samples).coerceAtLeast(0)
                xfadeLeft = left
                1f - left.toFloat() / total
            }
            val curve = xfadeCurve
            deck.mainGain.setNow(curve.gain(1f, 0f, t) * duck)
            deck.subGain.setNow(curve.gain(0f, 1f, t) * duck)
        }
    }

    fun takeSub(samples: Int, channels: Int, out: Array<FloatArray>): Int {
        if (!xfadeActive) return deck.siphon.take(samples, channels, out)
        val bStart = if (xfadeBStartSample >= 0L) xfadeBStartSample else xfadeStartSample
        if (bStart < 0) {
            val read = deck.siphon.takeWithSource(samples, channels, out)
            subSourceMilliSamples.addAndGet(read.sourceMilliSamples)
            return read.outputSamples
        }
        val chunkStart = host.chainPosSamples - samples
        // SubDeck dequeue gate: do not consume Deck B PCM before bStart (Zone 1 / delayed CutIn).
        if (chunkStart + samples <= bStart) {
            for (c in 0 until minOf(channels, out.size)) out[c].fill(0f, 0, samples)
            return 0
        }
        val desired = (chunkStart - bStart).coerceAtLeast(0L)
        val prefix = (bStart - chunkStart).coerceIn(0L, samples.toLong()).toInt()
        val read = deck.siphon.takeAt(desired, samples - prefix, channels, out)
        if (prefix > 0) {
            for (c in 0 until minOf(channels, out.size)) {
                out[c].copyInto(out[c], prefix, 0, samples - prefix)
                out[c].fill(0f, 0, prefix)
            }
        }
        val end = xfadeEndSample
        if (end < 0 || chunkStart < end) {
            subSourceMilliSamples.set(read.sourcePositionMilliSamples)
        }
        if (read.outputSamples > 0) handoffSourceMap.record(chunkStart + samples, read.sourcePositionMilliSamples)
        return read.outputSamples
    }

    /** Counts only PCM that is actually mixed into the Discord output. */
    fun noteSubOutput(samples: Int) {
        if (samples <= 0 || !xfadeActive) return
        subOutputSamples.addAndGet(samples.toLong())
    }

    /**
     * Throttled DEBUG diagnostic: an overlap is fading in but the
     * secondary decoder did not supply the whole chunk, so the mix dropped
     * to silence on the sub side for this frame.
     */
    fun noteUnderrun(missing: Int, requested: Int) {
        if (!log.isDebugEnabled) return
        val bStart = if (xfadeBStartSample >= 0L) xfadeBStartSample else xfadeStartSample
        val prefix = if (bStart >= 0L) {
            (bStart - (host.chainPosSamples - requested)).coerceIn(0L, requested.toLong()).toInt()
        } else 0
        val starved = (missing - prefix).coerceAtLeast(0)
        if (starved == 0) return
        if (!xfadeActive || missing <= 0) return
        val now = System.currentTimeMillis()
        val last = underrunLogAt.get()
        if (now - last < 1000 || !underrunLogAt.compareAndSet(last, now)) return
        log.debug(
            "crossfade sub starvation on guild {}: {} of {} samples silent " +
                "(pending={}f/{}ms dropped={}f/{}ms subOut={}ms)",
            host.guildId, starved, requested - prefix,
            deck.siphon.pendingFrames, deck.siphon.pendingSamples * 1000L / SAMPLE_RATE,
            deck.siphon.droppedFrames, deck.siphon.droppedSamples,
            subOutputSamples.get() * 1000L / SAMPLE_RATE,
        )
    }

    /** Test seam: arm a fake overlap so [GuildMixer.advance]/[noteSubOutput] can be driven without players. */
    fun beginXfadeForTest(totalSamples: Int, curve: RampCurve = RampCurve.EQUAL_POWER) {
        xfadeCurve = curve
        xfadeTotal = totalSamples.coerceAtLeast(1)
        xfadeLeft = xfadeTotal
        xfadeStartSample = -1L
        xfadeBStartSample = -1L
        xfadeAEndSample = -1L
        xfadeEndSample = -1L
        xfadeFadeEndSample = -1L
        subOutputSamples.set(0L)
        subSourceMilliSamples.set(0L)
        xfadeActive = true
    }

    fun endXfadeForTest() {
        xfadeActive = false
        activeRecipe = null
    }

    /** Test seam: fully reset overlap state without touching sub listeners. */
    fun clearXfadeForTest() {
        synchronized(host.lock) {
            xfadeActive = false
            activeRecipe = null
            xfadeHandoffMs = -1L
            xfadeStartSample = -1L
            xfadeBStartSample = -1L
            xfadeAEndSample = -1L
            xfadeEndSample = -1L
            xfadeFadeEndSample = -1L
            xfadeMainTrack = null
            deck.siphon.clear()
            deck.subGain.setNow(0f)
        }
    }

    /** Test seam: arm the handoff state as if [mainTrack]'s overlap were running, without driving players. */
    fun armHandoffForTest(mainTrack: AudioTrack?, handoffMs: Long) {
        synchronized(host.lock) {
            xfadeActive = true
            xfadeHandoffMs = handoffMs
            xfadeMainTrack = mainTrack
        }
    }

    fun subOutputSamplesForTest(): Long = subOutputSamples.get()
    fun subSourceSamples(): Long = (subSourceMilliSamples.get() + 500L) / 1000L
    fun isXfadeBeatMatchedForTest(): Boolean = xfadeBeatMatched

    /** Test seam: pin the planned fade window as a running overlap would. */
    fun setXfadeWindowForTest(startSample: Long, endSample: Long, bStartSample: Long = startSample) {
        xfadeStartSample = startSample
        xfadeBStartSample = bStartSample
        xfadeAEndSample = endSample
        xfadeEndSample = endSample
    }

    /** Detailed overlap progress, logged at most once per second at DEBUG. */
    fun logXfadeProgress(action: Any, filterRuns: Long) {
        val now = System.currentTimeMillis()
        if (now - xfadeLogMs < 1000) return
        xfadeLogMs = now
        val track = host.playingTrack ?: return
        val pos = host.safePosition(track)
        val chain = host.chainPosSamples * 1000L / SAMPLE_RATE
        val handoff: Long
        val subPos: Long
        val subOutMs: Long
        synchronized(host.lock) {
            handoff = xfadeHandoffMs
            subPos = deck.track?.let { host.safePosition(it) } ?: -1L
            subOutMs = subOutputSamples.get()
        }
        log.debug(
            "crossfade progress guild {} at {}ms (decoded {}ms) /handoff {}ms ({}ms left, action={}): " +
                "pending={}f/{}ms dropped={}f subOut={}ms subPos={}ms mixerFilterCalls={}",
            host.guildId, pos, chain, handoff, (handoff - pos).coerceAtLeast(0), action,
            deck.siphon.pendingFrames, deck.siphon.pendingSamples * 1000L / SAMPLE_RATE,
            deck.siphon.droppedFrames,
            subOutMs * 1000L / SAMPLE_RATE,
            subPos,
            filterRuns,
        )
    }

    fun refreshBeatmatchStatusLocked() {
        if (xfadeBeatMatched && deck.factory?.nativeFailed == true) {
            xfadeBeatMatched = false
            xfadeFallbackReason = "timescale_native_failed"
            host.setTransitionStatusLocked("crossfade", "timescale_native_failed")
        }
    }

    /** Milliseconds until an armed overlap hands off; null when no crossfade is running. */
    fun crossfadeHandoffInMs(): Long? = synchronized(host.lock) {
        if (!xfadeActive || xfadeHandoffMs < 0) return null
        val pos = host.playingTrack?.let { host.safePosition(it) } ?: 0L
        (xfadeHandoffMs - pos).coerceAtLeast(0)
    }

    fun prepareOverlap(plan: CrossfadePlan, fence: TransitionFence, analysisLog: String) {
        synchronized(host.lock) {
            if (overlapPreparation != null || host.overlayActive || xfadeActive || !host.matchesFenceLocked(fence)) return
            overlapPreparation = fence
        }
        protocol.executeAction {
            try {
                startOverlap(plan, fence, analysisLog)
            } catch (e: Exception) {
                log.warn("overlap preparation failed on guild {}", host.guildId, e)
            } finally {
                synchronized(host.lock) { if (overlapPreparation === fence) overlapPreparation = null }
            }
        }
    }

    private fun startOverlap(plan: CrossfadePlan, expected: TransitionFence, analysisLog: String) {
        data class OverlapSetup(val next: AudioTrack, val epoch: Long, val seq: Long, val revision: Long, val requestedStartMs: Long)
        data class StartedOverlap(val generation: Long, val startSample: Long, val beatMatched: Boolean, val fallbackReason: String?)
        // Keep the original queued until PCM is ready, so natural track end can still advance it.
        val (queued, epochAtStart, seqAtStart, revisionAtStart, requestedStartMs) = synchronized(host.lock) {
            if (host.destroyedLocked || !settings.crossfadeEnabled || protocol.preserveTransition) return
            if (!host.matchesFenceLocked(expected)) return
            val n = host.nextQueuedLocked() ?: return
            OverlapSetup(n, protocol.gate.lastKnownEpoch, protocol.advanceSeq.get(), host.slotRevision, protocol.armedStartPositionMs)
        }
        val next = queued.makeClone()
        if ((plan.beatMatched || plan.incomingStartMs > 0 || requestedStartMs > 0) && next.isSeekable) {
            val lead = if (settings.silenceSkipEnabled) synchronized(host.lock) { host.leadForLocked(next) } else 0L
            val target = maxOf(lead, plan.incomingStartMs, requestedStartMs)
            if (target > 0L) {
                try {
                    val duration = next.duration
                    next.position = if (duration > 0) target.coerceIn(0, (duration - 500).coerceAtLeast(0)) else target
                    log.debug("beatmatch seek to {}ms on guild {}", target, host.guildId)
                } catch (e: Exception) {
                    log.warn("beatmatch seek failed on guild {}", host.guildId, e)
                }
            }
        } else {
            host.seekPastLead(next)
        }
        val incomingStartPosition = host.safePosition(next)
        val subDequeueOffsetSamples = plan.recipe?.subDequeueOffsetSamples ?: (plan.preLeadMs * SAMPLE_RATE / 1000L)
        val aEndRecipeSamples = plan.recipe?.aEndRecipeSample ?: ((plan.preLeadMs + plan.overlapMs) * SAMPLE_RATE / 1000L)
        val tempoHoldSamples = (aEndRecipeSamples - subDequeueOffsetSamples).coerceAtLeast(1L)
        val tempoRecoverySamples = plan.recoveryMs * SAMPLE_RATE / 1000L
        // playTrack starts decoding asynchronously. Wait for captured PCM on the
        // action worker, keeping the shared scheduler and main PCM path running.
        val sub = synchronized(host.lock) {
            if (host.destroyedLocked) return
            val s = deck.ensureLocked(host.subListener)
            deck.siphon.clear()
            if (plan.beatMatched) {
                deck.factory?.configureTempo(plan.rateRatio.toDouble(), tempoHoldSamples, tempoRecoverySamples)
            } else {
                deck.factory?.resetSpeed()
            }
            s
        }
        try {
            sub.playTrack(next)
        } catch (e: Exception) {
            log.warn("overlap pre-start play failed on guild {}", host.guildId, e)
        }
        val ready = deck.prefill(sub) {
            synchronized(host.lock) { settings.crossfadeEnabled && !protocol.preserveTransition && host.matchesFenceLocked(expected) && !host.overlayActive && !xfadeActive }
        }
        val started = synchronized(host.lock) {
            val plannedStartSample = plan.startMs * SAMPLE_RATE / 1000L
            val plannedHandoffSample = plan.handoffMs * SAMPLE_RATE / 1000L
            // Late prefill: preserve beat alignment by shifting startSample forward by whole outSteps
            // instead of linearly compressing the recipe timeline.
            val startSample = if (host.chainPosSamples > plannedStartSample) {
                if (plan.beatMatched && plan.outStepMs > 0.0) {
                    val stepSamples = plan.outStepMs * SAMPLE_RATE / 1000.0
                    val stepsLate = kotlin.math.ceil((host.chainPosSamples - plannedStartSample) / stepSamples).toLong()
                    plannedStartSample + Math.round(stepsLate * stepSamples)
                } else {
                    host.chainPosSamples
                }
            } else {
                plannedStartSample
            }
            if (!ready || !settings.crossfadeEnabled || protocol.preserveTransition || host.overlayActive || xfadeActive ||
                startSample >= plannedHandoffSample ||
                (startSample + subDequeueOffsetSamples >= plannedHandoffSample) ||
                !host.matchesFenceLocked(expected) ||
                protocol.gate.lastKnownEpoch != epochAtStart || protocol.advanceSeq.get() != seqAtStart ||
                host.slotRevision != revisionAtStart || protocol.playbackState != PlaybackState.ARMED) {
                if (!xfadeActive) deck.factory?.resetSpeed()
                null
            } else {
                host.consumeQueuedLocked(queued)
                val nativeFailed = deck.factory?.nativeFailed == true
                if (plan.beatMatched && nativeFailed) {
                    deck.factory?.resetSpeed()
                }
                xfadeBeatMatched = plan.beatMatched && !nativeFailed
                xfadeFallbackReason = if (plan.beatMatched && nativeFailed) "timescale_native_failed" else plan.fallbackReason

                deck.track = next
                // The started kind, not the planned one, is what overlapStart, overlapEnd,
                // and MixerAdvancedEvent report (notifyMixerEvent adds it to each).
                host.setTransitionStatusLocked(
                    if (nativeFailed) "crossfade" else plan.transitionKind,
                    if (nativeFailed) "timescale_native_failed" else plan.reason,
                )
                xfadeHandoffMs = plan.handoffMs
                xfadeMainTrack = host.playingTrack
                subOutputSamples.set(0L)
                subSourceMilliSamples.set(0L)
                handoffSourceMap.reset()
                subStartPositionMs = incomingStartPosition
                deck.startMs = System.currentTimeMillis()
                xfadeTotal = GuildMixer.msToSamples(plan.durationMs).coerceAtLeast(1)
                xfadeLeft = xfadeTotal
                xfadeStartSample = startSample
                xfadeBStartSample = startSample + subDequeueOffsetSamples
                xfadeAEndSample = (startSample + aEndRecipeSamples).coerceAtMost(plannedHandoffSample)
                xfadeEndSample = plannedHandoffSample
                xfadeFadeEndSample = maxOf(xfadeBStartSample + 1, xfadeAEndSample)
                xfadeCurve = plan.curve
                // Sub-track normalization gain: applied on top of the fade curve.
                if (plan.recipe?.axes != null) host.effectBus.ensureAllocated()
                activeRecipe = plan.recipe
                plan.recipe?.let {
                    TransitionMemory.global.record(host.guildId, it.strategy)
                    it.axes?.let { axes -> TransitionMemory.global.recordAxes(host.guildId, axes) }
                }
                subNorm.setNow(host.incomingNormGainLocked(next))
                if (startSample > plan.startMs * SAMPLE_RATE / 1000) {
                    log.debug(
                        "crossfade on guild {} armed {}ms after its window opened " +
                            "(chain at {}ms, window {}ms..{}ms); the fade starts late",
                        host.guildId, (startSample - plan.startMs * SAMPLE_RATE / 1000) * 1000L / SAMPLE_RATE,
                        host.chainPosSamples * 1000L / SAMPLE_RATE, plan.startMs, plan.handoffMs,
                    )
                }
                xfadeLogMs = 0L
                xfadeActive = true
                StartedOverlap(++deck.gen, startSample, xfadeBeatMatched, xfadeFallbackReason)
            }
        }
        if (started == null) {
            if (sub.playingTrack === next) {
                runCatching { sub.stopTrack() }.onFailure { log.warn("superseded overlap stop failed on guild {}", host.guildId, it) }
            }
            if (synchronized(host.lock) { !xfadeActive && !host.overlayActive }) deck.siphon.clear()
            return
        }
        // A control command (override/invalidate/reset/arm) that aborted the fade
        // while playTrack was in flight bumps deck.gen and stops an empty sub —
        // the playTrack above then decodes a zombie into a torn-down slot.
        // Detect and unwind it: stop the decoder and only restore if not superseded by control plane.
        val stillCurrent = synchronized(host.lock) { deck.gen == started.generation && xfadeActive && deck.track === next }
        if (!stillCurrent) {
            log.warn("overlap superseded during start on guild {}; unwinding '{}'", host.guildId, titleOf(next))
            if (sub.playingTrack === next) {
                try {
                    sub.stopTrack()
                } catch (e: Exception) {
                    log.warn("superseded overlap stop failed on guild {}", host.guildId, e)
                }
            }
            synchronized(host.lock) {
                if (!xfadeActive || deck.track === next) {
                    deck.factory?.resetSpeed()
                    xfadeBeatMatched = false
                    xfadeFallbackReason = null
                }
                // Only restore if the same arm epoch/seq is still active (e.g. transient sub contention),
                // never when superseded by invalidate/override/reset/re-arm. Restore the original:
                // `next` already played on the deck, and Lavaplayer refuses to play an instance twice.
                if (protocol.gate.lastKnownEpoch == epochAtStart && protocol.advanceSeq.get() == seqAtStart &&
                    host.slotRevision == revisionAtStart && protocol.playbackState == PlaybackState.ARMED) {
                    if (!host.restoreQueuedLocked(queued)) {
                        log.warn("dropping superseded overlap on guild {}: slot busy", host.guildId)
                    }
                }
            }
            if (synchronized(host.lock) { !xfadeActive && !host.overlayActive }) deck.siphon.clear()
            return
        }
        val recipeStrategy = activeRecipe?.strategy?.name?.lowercase() ?: "crossfade"
        val beatmatchLog = if (started.beatMatched) {
            "strategy=$recipeStrategy targetBpm=${plan.targetBpm} rateRatio=${plan.rateRatio} fadeBeats=${plan.fadeBeats}"
        } else "strategy=$recipeStrategy rateRatio=1.0"
        // A filter-sweep recipe keeps its own linear ramps, so report what the recipe runs.
        val curveLog = "curve=${(plan.recipe?.volumeRamps?.firstOrNull()?.curve ?: plan.curve).wireName}"
        val shownAxes = plan.recipe?.let { it.axes ?: it.reportedAxes }
        val modeLog = if (shownAxes == null) "mode=simple" else {
            "mode=automix axes=${shownAxes.describe()}" +
                (plan.axesNote?.let { " axesReason={${it.reason}} axesScore=${"%.2f".format(java.util.Locale.ROOT, it.score)}" } ?: "")
        }
        log.info(
            "crossfade guild={} from='{}' to='{}' beatMatched={} reason={} durationMs={} lateMs={} {} {} {} {}",
            host.guildId, expected.outgoing?.let { titleOf(it) }?.replace('\n', ' ')?.replace('\r', ' '),
            titleOf(next).replace('\n', ' ').replace('\r', ' '), started.beatMatched,
            started.fallbackReason ?: plan.reason ?: "none",
            (plan.handoffMs * SAMPLE_RATE / 1000 - started.startSample) * 1000 / SAMPLE_RATE,
            (started.startSample - plan.startMs * SAMPLE_RATE / 1000) * 1000 / SAMPLE_RATE,
            beatmatchLog, curveLog, analysisLog, modeLog,
        )
        val mainPosMs = host.playingTrack?.let { host.safePosition(it) } ?: 0L
        host.notifyMixerEvent("overlapStart") {
            put("crossfadeMs", plan.durationMs)
            put("overlapMs", plan.overlapMs)
            put("recoveryMs", plan.recoveryMs)
            put("handoffInMs", (plan.handoffMs - mainPosMs).coerceAtLeast(0L))
            put("incomingStartMs", incomingStartPosition)
            put("beatMatched", xfadeBeatMatched)
            put("mode", if (shownAxes == null) "simple" else "automix")
            if (shownAxes != null) {
                putJsonObject("axes") {
                    put("volume", shownAxes.volume.wireName)
                    put("eq", shownAxes.eq.wireName)
                    put("filter", shownAxes.filter.wireName)
                    put("effect", shownAxes.effect.wireName)
                }
                plan.axesNote?.let {
                    put("axesReason", it.reason)
                    put("axesScore", it.score)
                }
            }
            if (xfadeBeatMatched) {
                put("fadeBeats", plan.fadeBeats)
                put("targetBpm", plan.targetBpm)
                put("rateRatio", plan.rateRatio)
            } else if (xfadeFallbackReason != null) {
                put("fallbackReason", xfadeFallbackReason)
            }
            putTrack(next)
        }
    }

    private data class Handoff(
        val source: AudioTrack,
        val clone: AudioTrack,
        val encodedTrack: String?,
        val outputPosition: Long,
        val subReportedMs: Long,
        val subOutMs: Long,
        val droppedFrames: Long,
        val subStartPositionMs: Long,
        val sourceMap: HandoffSourceMap.Snapshot,
        val incomingIsLocal: Boolean,
    )

    fun doHandoff() {
        val handoffAllowed = synchronized(host.lock) {
            val armed = xfadeMainTrack ?: return@synchronized true
            val playing = host.playingTrack
            // Lavaplayer nulls playingTrack before dispatching FINISHED/LOAD_FAILED,
            // so a handoff driven by onTrackEnd legitimately sees no playing track;
            // the host keeps that just-ended instance recognizable for a short
            // window. Anything else means the overlap was armed on a track that was
            // really replaced — never hand off into it.
            val endedRecently = host.mainEndedRecentlyLocked(armed)
            playing === armed || endedRecently
        }
        if (!handoffAllowed) {
            // Callers decide under the lock and act after releasing it, so a
            // client replace can slip in between; never hand off into a track
            // the overlap was not armed on. Re-evaluate the slot so a stuck
            // main track still advances instead of stalling silent.
            abortXfade("handoff arrived after the armed main track was replaced")
            host.fallbackAdvanceOrIdle()
            return
        }
        data class Plan(
            val handoff: Handoff?,
            val epochAtStart: Long,
            val seqAtStart: Long,
            val wasBeatMatched: Boolean,
            val fallbackReason: String?,
        )
        val plan = synchronized(host.lock) {
            // poll(), mainListener.onTrackEnd and recoverFromMainStall all read
            // xfadeActive under the lock and then call us *after* releasing it.
            // A main track hitting FINISHED at the exact handoff position can
            // therefore race the position-based handoff; without this guard the
            // second caller replays the whole transition and throws away the
            // mask ramp it just armed.
            if (!xfadeActive) return@doHandoff
            val sub = deck.track
            // Clone before tearing anything down, so a failed clone leaves an
            // intact overlap for abortXfade to unwind.
            val clone = try {
                sub?.makeClone()
            } catch (e: Exception) {
                log.warn("handoff clone failed on guild {}", host.guildId, e)
                return@synchronized null
            }
            // Before anything below changes what the feeder mixes: output
            // after this point is never bridged.
            val sourceMap = handoffSourceMap.freeze()
            val incomingIsLocal = sub?.let {
                try { it.sourceManager?.sourceName == "local" } catch (_: Exception) { false }
            } ?: false
            refreshBeatmatchStatusLocked()
            val wasBeatMatched = xfadeBeatMatched
            val fallbackReason = xfadeFallbackReason
            xfadeBeatMatched = false
            xfadeFallbackReason = null
            val armedEnc = protocol.armedEncodedTrack
            protocol.armedTrack = null
            protocol.armedEncodedTrack = null
            protocol.armedStartPositionMs = 0L
            protocol.armedOutgoingEndPositionMs = 0L
            protocol.armedOutgoingTrack = null
            xfadeActive = false
            activeRecipe = null
            // of playback: the state must reflect audio that keeps flowing.
            protocol.playbackState = PlaybackState.PLAYING
            xfadeHandoffMs = -1L
            xfadeStartSample = -1L
            xfadeBStartSample = -1L
            xfadeAEndSample = -1L
            xfadeEndSample = -1L
            xfadeFadeEndSample = -1L
            xfadeMainTrack = null
            val epochAtStart = protocol.gate.lastKnownEpoch
            val seqAtStart = protocol.advanceSeq.get()
            val built = if (sub == null || clone == null) {
                deck.resetGainsLocked()
                Plan(null, epochAtStart, seqAtStart, wasBeatMatched, fallbackReason)
            } else {
                val subOutMs = subOutputSamples.get() * 1000L / SAMPLE_RATE
                val subSourceMs = subSourceSamples() * 1000L / SAMPLE_RATE
                Plan(
                    Handoff(
                        source = sub,
                        clone = clone,
                        encodedTrack = armedEnc,
                        outputPosition = subStartPositionMs + subSourceMs,
                        subReportedMs = host.safePosition(sub),
                        subOutMs = subOutMs,
                        droppedFrames = deck.siphon.droppedFrames,
                        subStartPositionMs = subStartPositionMs,
                        sourceMap = sourceMap,
                        incomingIsLocal = incomingIsLocal,
                    ),
                    epochAtStart,
                    seqAtStart,
                    wasBeatMatched,
                    fallbackReason,
                )
            }
            // Last in the block: the finally below releases it, so nothing may throw in between.
            handoffsInFlight++
            built
        } ?: run {
            // Nothing was changed: unwind the overlap and let the main track
            // play out (or advance) instead of handing off into a broken clone.
            abortXfade("handoff clone failed")
            host.fallbackAdvanceOrIdle()
            return
        }
        try {
            val handoff = plan.handoff ?: run {
                // sub==null while xfadeActive was true: inconsistent arming. Do not
                // leave the state machine PLAYING with nothing queued.
                host.fallbackAdvanceOrIdle()
                return
            }
            try {
                if (handoff.clone.isSeekable) {
                    val duration = handoff.clone.duration
                    handoff.clone.position = if (duration > 0) {
                        handoff.outputPosition.coerceIn(0, duration)
                    } else {
                        handoff.outputPosition.coerceAtLeast(0)
                    }
                }
            } catch (e: Exception) {
                log.warn("handoff seek failed on guild {}, starting from 0", host.guildId, e)
            }
            val sub = synchronized(host.lock) { deck.player }
            synchronized(host.playerMutationLock) {
                // Re-check under lock inside playerMutationLock: if an override/invalidate/reset
                // arrived while seeking or waiting for playerMutationLock, abort before touching
                // deck.mainGain or replacing the new main track.
                val committedSeq = synchronized(host.lock) {
                    if (protocol.gate.lastKnownEpoch != plan.epochAtStart || protocol.advanceSeq.get() != plan.seqAtStart) {
                        if (deck.track === handoff.source) deck.track = null
                        deck.resetGainsLocked()
                        null
                    } else {
                        if (deck.track === handoff.source) deck.track = null
                        // The wet tail follows the incoming track onto the main player.
                        host.effectBus.setOwner(handoff.clone)
                        host.setMaskingLocked(handoff.clone)
                        protocol.lastCountedTrack = handoff.clone
                        protocol.advanceSeq.incrementAndGet()
                    }
                }
                if (committedSeq == null) {
                    stopDeckIfPlaying(sub, handoff.source)
                    deck.factory?.resetSpeed()
                    deck.siphon.clear()
                    log.warn("crossfade handoff superseded on guild {}; dropping '{}'", host.guildId, titleOf(handoff.source))
                    // xfadeActive is already false, so the superseding command's abort sends nothing.
                    host.notifyMixerEvent("overlapEnd") {
                        put("reason", "aborted")
                        put("detail", "handoff superseded")
                        put("beatMatched", plan.wasBeatMatched)
                        if (!plan.wasBeatMatched && plan.fallbackReason != null) {
                            put("fallbackReason", plan.fallbackReason)
                        }
                        putTrack(handoff.source)
                    }
                    return
                }
                stopDeckIfPlaying(sub, handoff.source)
                deck.factory?.resetSpeed()
                deck.siphon.clear()
                deck.subGain.setNow(0f)
                // A parallel announcement still talking over the music keeps its duck.
                val maskTarget = deck.duck.target
                // Handoff carries the sub track's normalization gain over to the
                // main slot so the incoming track keeps its level through the mask.
                mainNorm.copyFrom(subNorm)
                subNorm.setNow(1f)
                host.resetTailCut()
                val mainPlayer = host.mainPlayer
                if (mainPlayer == null) {
                    synchronized(host.lock) {
                        host.setMaskingLocked(null)
                        deck.resetGainsLocked()
                    }
                    host.fallbackAdvanceOrIdle()
                    return
                }
                try {
                    val bridge = playHandoffClone(mainPlayer, handoff, maskTarget)
                    log.debug(
                        "crossfade handoff on guild {} at {}ms (sub decoder was at {}ms, " +
                            "{}ms of sub audio heard, {} frames dropped; {})",
                        host.guildId, bridge.positionMs.takeIf { it >= 0 } ?: handoff.outputPosition,
                        handoff.subReportedMs, handoff.subOutMs, handoff.droppedFrames, bridge.describe(),
                    )
                    host.notifyMixerEvent("overlapEnd") {
                        put("reason", "handoff")
                        put("beatMatched", plan.wasBeatMatched)
                        if (!plan.wasBeatMatched && plan.fallbackReason != null) {
                            put("fallbackReason", plan.fallbackReason)
                        }
                        putTrack(handoff.source)
                    }
                    host.notifyAdvanced("CROSSFADE", plan.epochAtStart, committedSeq, handoff.encodedTrack)
                } catch (e: Exception) {
                    log.warn("handoff play failed on guild {}", host.guildId, e)
                    synchronized(host.lock) {
                        host.setMaskingLocked(null)
                        deck.resetGainsLocked()
                    }
                    host.fallbackAdvanceOrIdle()
                }
            }
        } finally {
            synchronized(host.lock) { handoffsInFlight-- }
        }
    }

    /**
     * Stops [sub] only while it still plays [track]. Teardown runs after the
     * deck was released under the lock, so an overlay may already own it.
     */
    private fun stopDeckIfPlaying(sub: com.sedmelluq.discord.lavaplayer.player.AudioPlayer?, track: AudioTrack?) {
        if (sub == null || (track != null && sub.playingTrack !== track)) return
        try {
            sub.stopTrack()
        } catch (e: Exception) {
            log.warn("sub stop failed on guild {}", host.guildId, e)
        }
    }

    private class BridgeResult {
        @Volatile var frames: Int = 0
        @Volatile var bridgeMs: Long = 0L
        @Volatile var positionMs: Long = -1L
        @Volatile var skipped: String? = null

        fun describe(): String =
            skipped?.let { "no bridge: $it" } ?: "bridged ${bridgeMs}ms ($frames frames), clone starts at ${positionMs}ms"
    }

    private fun armMaskRamp(target: Float) {
        deck.mainGain.setNow(0f)
        deck.mainGain.rampTo(target, GuildMixer.msToSamples(settings.maskMs).coerceAtLeast(1))
    }

    /**
     * Starts the handoff clone behind the outgoing track's already-mixed
     * frames (see [HandoffBridge]). The clone starts where those frames end,
     * so its open/seek latency is covered instead of heard as a gap. Falls
     * back to a plain start at [Handoff.outputPosition] with the mask ramp.
     */
    private fun playHandoffClone(mainPlayer: IPlayer, handoff: Handoff, mainLevel: Float): BridgeResult {
        val result = BridgeResult()
        val outgoingBuffer = HandoffBridge.bufferOf(mainPlayer.audioPlayer.playingTrack)
        val sourceMap = handoff.sourceMap
        result.skipped = when {
            !handoff.clone.isSeekable -> "incoming track is not seekable"
            outgoingBuffer == null -> "outgoing track has no local frame buffer"
            sourceMap.chainEnds.isEmpty() -> "no mixed incoming audio recorded"
            !HandoffBridge.install(playerManager.configuration) -> "frame buffer factory unavailable"
            else -> null
        }
        if (result.skipped != null || outgoingBuffer == null) {
            if (result.skipped != null && !handoff.incomingIsLocal) {
                log.warn("handoff bridge skipped on guild {}: {}", host.guildId, result.skipped)
            }
            armMaskRamp(mainLevel)
            mainPlayer.play(handoff.clone)
            return result
        }
        val startedAt = System.nanoTime()
        // Cleared by the builder; stays set when Lavaplayer did not create the
        // clone's buffer through the wrapped factory on this thread.
        result.skipped = "clone buffer was not created through the bridge factory"
        var builderHandledGain = false
        val builder = object : HandoffBridge.PrefixBuilder {
            override fun build(format: AudioDataFormat): List<AudioFrame>? {
                val frameMs = format.frameDuration().toLong()
                val lastChainEndMs = sourceMap.lastChainEnd * 1000L / SAMPLE_RATE
                val frames = HandoffBridge.drain(outgoingBuffer, lastChainEndMs - frameMs, format)
                if (frames.isEmpty()) {
                    result.skipped = "outgoing buffer held no mixed incoming audio"
                    armMaskRamp(mainLevel)
                    builderHandledGain = true
                    return null
                }
                val endMs = frames.last().timecode + frameMs
                val mappedSample = (endMs * SAMPLE_RATE / 1000L).coerceAtMost(sourceMap.lastChainEnd)
                val source = sourceMap.sourceAt(mappedSample)
                if (source == null) {
                    result.skipped = "buffered audio ends outside the recorded source map"
                    armMaskRamp(mainLevel)
                    builderHandledGain = true
                    return null
                }
                val duration = handoff.clone.duration
                val positionMs = (handoff.subStartPositionMs + ((source + 500L) / 1000L) * 1000L / SAMPLE_RATE).let {
                    if (duration > 0) it.coerceIn(0L, duration) else it.coerceAtLeast(0L)
                }
                // Runs before the clone's executor exists: this becomes its initial seek.
                handoff.clone.position = positionMs
                host.syncChainPos(positionMs)
                // The seam is continuous; the mask ramp would only dip it.
                deck.mainGain.setNow(mainLevel)
                builderHandledGain = true
                result.skipped = null
                result.frames = frames.size
                result.bridgeMs = frames.size * frameMs
                result.positionMs = positionMs
                return frames.map {
                    ImmutableAudioFrame((positionMs - (endMs - it.timecode)).coerceAtLeast(0L), it.data, it.volume, it.format)
                }
            }

            override fun onSourceStarted(startupMs: Long, prefixLeftFrames: Int) {
                if (prefixLeftFrames > 0) {
                    log.debug(
                        "handoff clone on guild {} produced audio after {}ms with {}ms of bridge left",
                        host.guildId, startupMs, prefixLeftFrames * 20L,
                    )
                } else {
                    // The bridge ran dry before the clone produced audio: a gap was heard.
                    log.info(
                        "handoff clone on guild {} took {}ms to produce audio; the {}ms bridge left a ~{}ms gap",
                        host.guildId, startupMs, result.bridgeMs, (startupMs - result.bridgeMs).coerceAtLeast(0L),
                    )
                }
            }
        }
        HandoffBridge.withPrefix(builder) { mainPlayer.play(handoff.clone) }
        if (!builderHandledGain && result.skipped != null) {
            armMaskRamp(mainLevel)
        }
        if (result.skipped == null) {
            log.debug(
                "handoff bridge on guild {}: {}ms of mixed audio covers the clone's start (built in {}us)",
                host.guildId, result.bridgeMs, (System.nanoTime() - startedAt) / 1000L,
            )
        } else if (!handoff.incomingIsLocal) {
            log.warn("handoff bridge skipped on guild {}: {}", host.guildId, result.skipped)
        }
        return result
    }

    fun abortXfade(reason: String) {
        var wasBeatMatched = false
        var fallbackReason: String? = null
        val (sub, armedSub, subName) = synchronized(host.lock) {
            // Idempotent: nothing armed means a duplicate/late abort (e.g. a
            // deliberate sub.stopTrack() racing the listener) must not replay
            // teardown, clobber a handoff mask ramp, or spam overlapEnd.
            if (!xfadeActive && deck.track == null) return@abortXfade
            refreshBeatmatchStatusLocked()
            wasBeatMatched = xfadeBeatMatched
            fallbackReason = xfadeFallbackReason
            xfadeBeatMatched = false
            xfadeFallbackReason = null
            val subPosMs = deck.track?.let { host.safePosition(it) } ?: -1L
            val subOutMs = subOutputSamples.get() * 1000L / SAMPLE_RATE
            val elapsed = if (deck.startMs > 0) System.currentTimeMillis() - deck.startMs else -1L
            val name = deck.track?.let { titleOf(it) } ?: "-"
            log.warn(
                "crossfade aborted on guild {} after {}ms: {} " +
                    "(sub '{}' subPos={}ms subOut={}ms pending={}f dropped={}f)",
                host.guildId, elapsed, reason, name, subPosMs, subOutMs,
                deck.siphon.pendingFrames, deck.siphon.droppedFrames,
            )
            xfadeActive = false
            activeRecipe = null
            host.effectBus.requestRelease()
            xfadeHandoffMs = -1L
            xfadeStartSample = -1L
            xfadeBStartSample = -1L
            xfadeAEndSample = -1L
            xfadeEndSample = -1L
            xfadeFadeEndSample = -1L
            xfadeMainTrack = null
            val armed = deck.track
            deck.track = null
            protocol.armedHandoffId = null
            // Commit consumed the queue slot; without this an internal abort (seek,
            // incoming failure) leaves ARMED with nothing queued and JIT silent.
            if (host.nextQueuedLocked() == null) protocol.reopenAfterLostArmLocked()
            subNorm.setNow(1f)
            deck.gen++
            deck.siphon.clear()
            deck.mainGain.rampTo(deck.duck.target, GuildMixer.msToSamples(settings.duckFadeMs))
            deck.subGain.setNow(0f)
            Triple(deck.player, armed, name)
        }
        if (sub != null && (armedSub == null || sub.playingTrack === armedSub)) {
            try {
                sub.stopTrack()
            } catch (e: Exception) {
                log.warn("sub stop failed on guild {} (was '{}')", host.guildId, subName, e)
            }
        }
        deck.factory?.resetSpeed()
        host.notifyMixerEvent("overlapEnd") {
            put("reason", "aborted")
            put("detail", reason)
            put("beatMatched", wasBeatMatched)
            fallbackReason?.let { put("fallbackReason", it) }
            putTrack(armedSub)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(CrossfadeEngine::class.java)
        private const val SAMPLE_RATE = 48000
    }
}
