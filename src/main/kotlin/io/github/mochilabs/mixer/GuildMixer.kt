package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventListener
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason
import dev.arbjerg.lavalink.api.IPlayer
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-guild mixing state. Owns:
 * - a gapless "next track" slot, preloaded via [MixerPlugin.preloadNext],
 * - an overlap crossfade (secondary player decoding the next track while the
 *   main player's tail fades out),
 * - TTS/announcement overlays with music ducking.
 *
 * The secondary player never touches the voice connection; its PCM is
 * siphoned into [siphon] and mixed into the main chain by [MixerFilter].
 * A shared scheduler in [MixerPlugin] calls [drain] (~50Hz, keeps the
 * secondary decoder flowing) and [poll] (~10Hz, crossfade trigger).
 *
 * All mutable state is guarded by [lock]; [advance] is called from the voice
 * thread and only snapshots gains.
 */
class GuildMixer(
    val guildId: Long,
    private val playerManager: AudioPlayerManager,
    config: MixerConfig,
    private val analysisExecutor: Executor,
) {
    private val settings = MixerSettings(config)
    private val deck = SubDeck(guildId, playerManager, config.nativeEnabled, config.nativeTimescaleEnabled)
    private val lock = Any()
    /** One automix axis choice per track pair, reused across polls. Guarded by [lock]. */
    private val axisCache = AxisSelectionCache()
    /** Transition send effects; they outlive any one filter chain, so the mixer owns them. */
    val effectBus = TransitionEffectBus()
    /** Spatial audio stage; its room tail also outlives any one filter chain. */
    val spatial = SpatialProcessor(
        settings.spatialEnabled,
        settings.spatialIntensity,
        config.defaultHrtf().engine,
        settings.spatialTone,
        nativeEnabled = config.nativeEnabled,
        nativeSpatialEnabled = config.nativeSpatialEnabled,
        guildId = guildId,
    )
    /** Name of the selected HRTF, `aura` for the built-in head model. */
    @Volatile var spatialHrtf: String = config.defaultHrtf().name
        private set
    /** Outer lock serializing main.play/main.stop across doHandoff, advanceNext, and override. Never acquired while holding [lock]. */
    private val playerMutationLock = Any()
    @Volatile var main: IPlayer? = null
    /** Set once by [destroy]; guarded by [lock]. */
    private var destroyed = false
        private set

    var crossfadeEnabled: Boolean by settings::crossfadeEnabled
    var crossfadeMs: Long by settings::crossfadeMs
    var crossfadeCurve: RampCurve by settings::crossfadeCurve
    var fadeInMs: Long by settings::fadeInMs
    var duckLevel: Float by settings::duckLevel
    var duckFadeMs: Long by settings::duckFadeMs
    var maskMs: Long by settings::maskMs
    var handoffBridgeMs: Long by settings::handoffBridgeMs
    var maxParallelOverlays: Int by settings::maxParallelOverlays

    var normalizationEnabled: Boolean by settings::normalizationEnabled
    var targetLufs: Float by settings::targetLufs

    fun updateNormalization(enabledOrNull: Boolean?, newTargetLufs: Float? = null) {
        var needsBaselineTrack: AudioTrack? = null
        synchronized(lock) {
            val enabled = enabledOrNull ?: normalizationEnabled
            normalizationEnabled = enabled
            newTargetLufs?.let { targetLufs = it.coerceIn(-30.0f, -6.0f) }
            if (!enabled) {
                mainNorm.rampTo(1f, msToSamples(NORM_RAMP_MS))
                subNorm.rampTo(1f, msToSamples(NORM_RAMP_MS))
                return
            }
            val playing = mainTrack()
            if (playing != null) {
                knownNormGainLocked(playing)?.let { mainNorm.rampTo(it, msToSamples(NORM_RAMP_MS)) }
                val id = idOf(playing)
                if (normGainBaseline == 0f &&
                    !analysis.activeLocked &&
                    (id == null || !AnalysisCaches.norm.contains(id))
                ) {
                    needsBaselineTrack = playing
                }
            }
            val activeSub = deck.track
            if (crossfade.xfadeActive && activeSub != null) {
                knownNormGainLocked(activeSub)?.let { subNorm.rampTo(it, msToSamples(NORM_RAMP_MS)) }
            }
        }
        needsBaselineTrack?.let { scheduleBaselineAnalysis(it) }
    }

    val spatialEnabled: Boolean by settings::spatialEnabled
    val spatialIntensity: Float by settings::spatialIntensity
    val spatialTone: Boolean by settings::spatialTone
    private var spatialEngine = config.defaultHrtf().engine

    /** [hrtf] comes loaded from [HrtfLibrary.select], so nothing here reads files under the lock. */
    fun updateSpatial(
        enabledOrNull: Boolean?, intensity: Float? = null, hrtf: HrtfLibrary.Selection? = null, tone: Boolean? = null,
    ) = synchronized(lock) {
        enabledOrNull?.let { settings.spatialEnabled = it }
        intensity?.let { settings.spatialIntensity = it.coerceIn(0f, 1f) }
        tone?.let { settings.spatialTone = it }
        if (hrtf != null) {
            spatialHrtf = hrtf.name
            spatialEngine = hrtf.engine
        }
        spatial.use(spatialEngine, spatialTone)
        spatial.configure(spatialEnabled, spatialIntensity)
    }

    fun updateKey(enabledOrNull: Boolean?, scanMs: Long? = null) {
        val playing = synchronized(lock) {
            val enabled = enabledOrNull ?: keyDetectionEnabled
            keyDetectionEnabled = enabled
            scanMs?.let { keyScanMs = it.coerceIn(5000, 60000) }
            if (enabled) mainTrack() else null
        }
        playing?.let { track ->
            runCatching { track.makeClone() }.getOrNull()?.let { requestPreanalysis(it) }
        }
    }

    fun updateSilence(
        enabledOrNull: Boolean?,
        thresholdDb: Float? = null,
        minSoundMs: Long? = null,
        headScanMs: Long? = null,
        tailScanMs: Long? = null,
        confirmMs: Long? = null,
    ) {
        val playing = synchronized(lock) {
            val enabled = enabledOrNull ?: silenceSkipEnabled
            silenceSkipEnabled = enabled
            thresholdDb?.let { silenceThresholdDb = it.coerceIn(-90f, -20f) }
            minSoundMs?.let { silenceMinSoundMs = it.coerceIn(20, 2000) }
            headScanMs?.let { silenceHeadScanMs = it.coerceIn(1000, 60000) }
            tailScanMs?.let { silenceTailScanMs = it.coerceIn(1000, 60000) }
            confirmMs?.let { tailConfirmMs = it.coerceIn(300, 10000) }
            tailWatch = enabled && !protocol.preserveTransition
            if (!enabled) tailCutter.reset()
            if (enabled) mainTrack() else null
        }
        playing?.let { track ->
            runCatching { track.makeClone() }.getOrNull()?.let { requestPreanalysis(it) }
        }
    }

    var silenceSkipEnabled: Boolean by settings::silenceSkipEnabled
    var silenceThresholdDb: Float by settings::silenceThresholdDb
    var silenceMinSoundMs: Long by settings::silenceMinSoundMs
    var silenceHeadScanMs: Long by settings::silenceHeadScanMs
    var silenceTailScanMs: Long by settings::silenceTailScanMs
    /** Sustained realtime silence needed before an early cut. */
    var tailConfirmMs: Long by settings::tailConfirmMs
    /** Set by poll(): realtime tail watch armed (cheap per-chunk check reads this). */
    @Volatile var tailWatch: Boolean = config.silenceSkipEnabled
    var crossfadeMode: CrossfadeMode by settings::crossfadeMode
    /** Automix needs tempo analysis, so each preloaded track decodes one extra window while it is on. */
    val automixActive: Boolean get() = settings.automixActive
    var automixPrefetchLeadMs: Long by settings::automixPrefetchLeadMs
    var bpmScanMs: Long by settings::bpmScanMs
    var keyDetectionEnabled: Boolean by settings::keyDetectionEnabled
    var keyScanMs: Long by settings::keyScanMs
    var maxTempoChange: Float by settings::maxTempoChange
    var beatmatchMinConfidence: Float by settings::beatmatchMinConfidence

    // ---- Protocol State ----
    private val protocol: ProtocolController = ProtocolController(object : MixerCore {
        override val guildId: Long get() = this@GuildMixer.guildId
        override val lock: Any get() = this@GuildMixer.lock
        override val playerMutationLock: Any get() = this@GuildMixer.playerMutationLock
        override val playerManager: AudioPlayerManager get() = this@GuildMixer.playerManager
        override val mainPlayer: IPlayer? get() = main
        override val playingTrack: AudioTrack? get() = mainTrack()
        override val crossfadeMs: Long get() = this@GuildMixer.crossfadeMs
        override val prefetchLeadMs: Long get() = if (automixActive) settings.automixPrefetchLeadMs else 7000L
        override val isXfadeActive: Boolean get() = crossfade.xfadeActive
        override val isOverlayActive: Boolean get() = overlays.overlayActive

        override fun safePosition(track: AudioTrack): Long = this@GuildMixer.safePosition(track)

        override fun clearNextLocked() {
            transitionStatus = TransitionStatus("none", null)
            clearNext()
        }

        override fun preloadArmedTrackLocked(track: AudioTrack) {
            readyNextTrack = null
            pendingNextTrack = track
            promoteIfPendingLocked()
            if (readyNextTrack == null && pendingNextTrack != null) {
                promoteForcedLocked()
            }
        }

        override fun scheduleArmedAnalysis(track: AudioTrack) {
            val cloneForAnalysis = runCatching { track.makeClone() }.getOrNull() ?: return
            // Called from arm() after ARMED is committed; a rejection must not fail the request.
            try {
                analysisExecutor.execute {
                    try {
                        analyzeBlocking(cloneForAnalysis)
                    } catch (e: Exception) {
                        log.warn("silence analysis failed on guild {}", this@GuildMixer.guildId, e)
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                log.warn("analysis executor rejected armed-track scan on guild {}", this@GuildMixer.guildId, e)
            }
        }

        override fun clearMaskingLocked() {
            masking = false
            maskingTrack = null
        }

        override fun restoreUnityGainAfterStopLocked() {
            deck.mainGain.rampTo(deck.duck.target, msToSamples(duckFadeMs))
        }

        override fun syncPlayingStateOnResetLocked(playing: AudioTrack?) {
            if (playing != null) {
                val alreadyTracking = (playing === lastMainTrack || playing === protocol.lastCountedTrack) &&
                    feeder.filterRuns > 0L
                if (!alreadyTracking) {
                    syncChainPos(this@GuildMixer.safePosition(playing))
                }
                if (normalizationEnabled) {
                    knownNormGainLocked(playing)?.let { mainNorm.rampTo(it, msToSamples(NORM_RAMP_MS)) }
                }
            }
        }

        override fun abortXfadeOutsideLock(reason: String) {
            crossfade.abortXfade(reason)
        }

        override fun cancelOverlayOutsideLock(): Boolean = this@GuildMixer.cancelOverlay()
        override fun notifyEvent(type: String, body: JsonObjectBuilder.() -> Unit) {
            notifyMixerEvent(type, body)
        }
    })

    val playbackState: PlaybackState
        get() = protocol.playbackState
    val lastKnownEpoch: Long
        get() = protocol.gate.lastKnownEpoch
    val windowOpenAt: Long
        get() = protocol.gate.windowOpenAt
    // ---- volume normalization ----

    /**
     * Normalization gain for the currently playing main track. Only the elected
     * feeder advances it in [advance]; a loudness result that arrives mid-track
     * ramps over [NORM_RAMP_MS] instead of stepping the level.
     */
    private val mainNorm = GainRamp()
    /** Normalization gain for the armed sub (crossfade) track; 1 while no overlap is armed. */
    private val subNorm = GainRamp()
    /**
     * Test-only anchor: when non-zero, [normGainForLocked] normalizes every
     * track to this loudness instead of [targetLufs]. Production always
     * normalizes to [targetLufs] (-14 LUFS); see commit 1f80569 which removed
     * the first-track anchor in favor of a fixed target.
     */
    @Volatile private var normGainBaseline: Float = 0f

    private val tailCutter = TailCutDecider()

    private var pendingNextTrack: AudioTrack? = null
    private var slotRevision: Long = 0L
    private var preservedStartTrack: AudioTrack? = null
    data class TransitionStatus(val kind: String, val reason: String?)
    @Volatile var transitionStatus = TransitionStatus("none", null)
        private set
    private var readyNextTrack: AudioTrack? = null
    private var attachedPlayers = mutableSetOf<AudioPlayer>()

    private val analysis = AnalysisCoordinator(object : AnalysisHost {
        override val guildId: Long get() = this@GuildMixer.guildId
        override val lock: Any get() = this@GuildMixer.lock
        override val normGainBaseline: Float get() = this@GuildMixer.normGainBaseline
        override val playingTrack: AudioTrack? get() = mainTrack()

        override fun queuedTracksLocked(): List<AudioTrack> = listOfNotNull(pendingNextTrack, readyNextTrack)

        override fun promoteIfPendingLocked(expectedId: String?) =
            this@GuildMixer.promoteIfPendingLocked(expectedId)

        override fun applyAnalyzedNormGain(identifier: String) =
            this@GuildMixer.applyAnalyzedNormGain(identifier)
    }, settings, playerManager, analysisExecutor, config.nativeEnabled, config.nativeAnalysisEnabled)
    private val overlays: OverlayController = OverlayController(object : OverlayHost {
        override val guildId: Long get() = this@GuildMixer.guildId
        override val lock: Any get() = this@GuildMixer.lock
        override val transitionBusyLocked: Boolean get() =
            crossfade.xfadeActive || crossfade.overlapPreparation != null || crossfade.handoffInFlightLocked
        override val destroyedLocked: Boolean get() = destroyed
        override val subListener: AudioEventListener get() = this@GuildMixer.subListener

        override fun resetSubNormLocked() = subNorm.setNow(1f)
        override fun isFeeder(feederId: Long): Boolean = this@GuildMixer.isFeeder(feederId)
        override fun notifyMixerEvent(type: String, body: JsonObjectBuilder.() -> Unit) =
            this@GuildMixer.notifyMixerEvent(type, body)
    }, settings, deck, playerManager)
    private val crossfade: CrossfadeEngine = CrossfadeEngine(object : CrossfadeHost {
        override val guildId: Long get() = this@GuildMixer.guildId
        override val lock: Any get() = this@GuildMixer.lock
        override val playerMutationLock: Any get() = this@GuildMixer.playerMutationLock
        override val mainPlayer: IPlayer? get() = main
        override val playingTrack: AudioTrack? get() = mainTrack()
        override val overlayActive: Boolean get() = overlays.overlayActive
        override val destroyedLocked: Boolean get() = destroyed
        override val chainPosSamples: Long get() = chainPos.get()
        override val slotRevision: Long get() = this@GuildMixer.slotRevision
        override val effectBus: TransitionEffectBus get() = this@GuildMixer.effectBus
        override val subListener: AudioEventListener get() = this@GuildMixer.subListener

        override fun nextQueuedLocked(): AudioTrack? = readyNextTrack ?: pendingNextTrack

        override fun consumeQueuedLocked(track: AudioTrack) {
            if (readyNextTrack === track) readyNextTrack = null
            if (pendingNextTrack === track) pendingNextTrack = null
        }

        override fun restoreQueuedLocked(track: AudioTrack): Boolean {
            if (readyNextTrack == null) readyNextTrack = track
            else if (pendingNextTrack == null) pendingNextTrack = track
            else return false
            return true
        }

        override fun matchesFenceLocked(fence: TransitionFence): Boolean = this@GuildMixer.matchesFenceLocked(fence)

        override fun mainEndedRecentlyLocked(armed: AudioTrack): Boolean = lastEndedMain === armed &&
            System.currentTimeMillis() - lastEndedMainAt <= LAST_ENDED_MAIN_GRACE_MS

        override fun setMaskingLocked(track: AudioTrack?) {
            masking = track != null
            maskingTrack = track
        }

        override fun resetTailCut() = tailCutter.reset()
        override fun syncChainPos(positionMs: Long) = this@GuildMixer.syncChainPos(positionMs)
        override fun safePosition(track: AudioTrack): Long = this@GuildMixer.safePosition(track)
        override fun leadForLocked(track: AudioTrack): Long = this@GuildMixer.leadForLocked(track)
        override fun seekPastLead(track: AudioTrack) = this@GuildMixer.seekPastLead(track)
        override fun incomingNormGainLocked(next: AudioTrack): Float = this@GuildMixer.incomingNormGainLocked(next)

        override fun setTransitionStatusLocked(kind: String, reason: String?) {
            transitionStatus = TransitionStatus(kind, reason)
        }

        override fun fallbackAdvanceOrIdle() = this@GuildMixer.fallbackAdvanceOrIdle()
        override fun notifyMixerEvent(type: String, body: JsonObjectBuilder.() -> Unit) =
            this@GuildMixer.notifyMixerEvent(type, body)

        override fun notifyAdvanced(handoffType: String, epoch: Long, seq: Long, encodedTrack: String?) {
            this@GuildMixer.notifyAdvanced(handoffType, epoch, seq, encodedTrack)
        }
    }, settings, deck, protocol, mainNorm, subNorm, playerManager)
    val activeRecipe: TransitionRecipe? get() = crossfade.activeRecipe

    fun setActiveRecipeForTest(
        recipe: TransitionRecipe?,
        startSample: Long = 0L,
        endSample: Long = 0L,
    ) = crossfade.setActiveRecipeForTest(recipe, startSample, endSample)
    val currentXfadeSample: Long get() = crossfade.currentXfadeSample

    /** Chain position (samples) the voice thread has mixed up to. */
    val chainSamplePos: Long get() = chainPos.get()

    fun xfadeRecipeSampleAt(chainSample: Long): Long = crossfade.xfadeRecipeSampleAt(chainSample)

    /** Incoming track whose analysis the poll loop is waiting on, and the chain position the wait began at. */
    private var featureWaitTrack: AudioTrack? = null
    private var featureWaitStartSample: Long = 0L
    private var masking: Boolean = false
    private var maskingTrack: AudioTrack? = null

    private var lastMainTrack: AudioTrack? = null
    private var lastPosition: Long = 0L

    /**
     * Lavaplayer nulls `audioPlayer.playingTrack` *before* dispatching the
     * FINISHED/LOAD_FAILED end event, so the handoff guard cannot see the
     * ended track through the player anymore. Recorded under [lock] in
     * [mainListener]'s onTrackEnd; [CrossfadeEngine.doHandoff] accepts it as the armed track
     * for [LAST_ENDED_MAIN_GRACE_MS] — a handoff driven by that very end event
     * is a natural finish, not a replace.
     */
    private var lastEndedMain: AudioTrack? = null
    private var lastEndedMainAt: Long = 0L


    // ---- voice-thread feed arbitration ----

    private val feeder = FeederElection(guildId)
    /** Test seam; production budget is ~50 voice-thread chunks of silence. */
    var feederStaleMs: Long by feeder::staleMs

    private val chainPos = AtomicLong(0L)
    @Volatile private var hasFilterSeekSync: Boolean = false
    @Volatile private var lastFilterSeekSyncNanos: Long = 0L
    val siphon: SiphonQueue get() = deck.siphon

    private data class StartSnap(val xfade: Boolean, val leadMs: Long, val fadeInMs: Long, val fadeTarget: Float)

    val mainListener = object : AudioEventAdapter() {
        override fun onTrackStart(player: AudioPlayer, track: AudioTrack) {
            // The idle carrier is not playback: no state machine, analysis or
            // sequence bookkeeping. Anything else starting means a real track
            // took over the player, so the carrier reference is stale.
            if (SilenceAudioTrack.isCarrier(track)) return
            // Snapshot under lock; the (potentially blocking) seek runs outside it
            // so the voice thread never stalls behind us.
            var foreignPlayer = false
            val snap = synchronized(lock) {
                val currentMain = main?.audioPlayer
                if (currentMain != null && player !== currentMain) {
                    foreignPlayer = true
                    return@synchronized null
                }
                idleCarrierIdleSinceMs = 0L
                feeder.reset()
                tailCutter.reset()
                tailWatch = silenceSkipEnabled && !protocol.preserveTransition
                // The client-side play() is the ground truth for "audio is
                // flowing"; recover the state machine if it lagged behind.
                if (protocol.playbackState == PlaybackState.IDLE || protocol.playbackState == PlaybackState.NO_NEXT) {
                    protocol.playbackState = PlaybackState.PLAYING
                }
                if (track !== protocol.lastCountedTrack) {
                    protocol.lastCountedTrack = track
                    protocol.advanceSeq.incrementAndGet()
                }
                // The mask is identity-checked: another player's TrackStart (two
                // socket sessions) or a client-initiated play must not consume a
                // handoff mask armed for a specific clone.
                if (masking && maskingTrack === track) {
                    masking = false
                    maskingTrack = null
                    null
                } else {
                    if (masking) {
                        masking = false
                        maskingTrack = null
                    }
                    val preserveStart = preservedStartTrack === track
                    preservedStartTrack = null
                    StartSnap(
                        crossfade.xfadeActive,
                        if (silenceSkipEnabled && !preserveStart) leadForLocked(track) else -1L,
                        if (preserveStart) 0L else fadeInMs,
                        deck.duck.target,
                    )
                }
            }
            if (foreignPlayer) return
            if (snap == null) {
                // Masked handoff start: doHandoff already carried the sub's
                // normalization gain over for this track; do not reset it.
                // Re-sync chainPos immediately so a subsequent handoff bridge
                // doesn't observe the outgoing track's end before seekPerformed.
                syncChainPos(safePosition(track))
                return
            }
            // Track-level normalization toward targetLufs. A track whose loudness
            // is not known yet keeps the previous track's level rather than
            // jumping to unity; the scan below ramps it once an estimate lands.
            if (normalizationEnabled) {
                synchronized(lock) { knownNormGainLocked(track) }?.let { mainNorm.setNow(it) }
            } else {
                mainNorm.setNow(1f)
            }
            // Unmeasured track started directly: scan it in the background
            // outside the lock (sub plays block on source I/O). A busy analysis
            // slot is covered by the playing-track backfill in analyzeBlocking.
            val needsBaselineAnalysis = if (normalizationEnabled) {
                synchronized(lock) {
                    val id = idOf(track)
                    normGainBaseline == 0f &&
                        !analysis.activeLocked &&
                        (id == null || !AnalysisCaches.norm.contains(id))
                }
            } else false
            // Unify main-track loudness baseline and head/tail preanalysis into a single
            // open when BPM, key, or silence detection is also enabled.
            val scheduledPreanalysis = if (automixActive || keyDetectionEnabled || silenceSkipEnabled) {
                val clone = runCatching { track.makeClone() }.getOrNull()
                if (clone != null) {
                    requestPreanalysis(clone, includeNormalization = needsBaselineAnalysis)
                } else false
            } else false
            if (needsBaselineAnalysis && !scheduledPreanalysis) {
                scheduleBaselineAnalysis(track)
            }
            if (snap.xfade) {
                // The overlap's own handoff start is masked above, so an
                // unmasked start while armed means the client replaced or
                // stopped the main track. onTrackEnd ignores REPLACED/STOPPED,
                // so without this teardown the armed fade survives in the old
                // track's coordinates and a stale handoff can replace THIS
                // track mid-play. The replacement is a fresh track: lead skip
                // and fade-in below apply to it normally.
                crossfade.abortXfade("main track replaced mid-crossfade; now '${titleOf(track)}'")
            }
            // Leading-silence skip: start at content, not file start.
            // Queued tracks already seek in seekPastLead; this covers
            // the first track (played via Lavalink REST) when its trim
            // was cached by an earlier preload/analysis.
            if (snap.leadMs > 200 && track.isSeekable) {
                try {
                    val duration = track.duration
                    track.position = if (duration > 0) {
                        maxOf(safePosition(track), snap.leadMs).coerceIn(0, (duration - 500).coerceAtLeast(0))
                    } else maxOf(safePosition(track), snap.leadMs)
                } catch (e: Exception) {
                    log.warn("lead skip seek failed on guild {}", guildId, e)
                }
            }
            if (!snap.xfade && snap.fadeInMs > 0) {
                deck.mainGain.setNow(0f)
                deck.mainGain.rampTo(snap.fadeTarget, msToSamples(snap.fadeInMs))
            }
            // After the lead-skip seek above: this is where the chain resumes.
            syncChainPos(track.position)
        }

        override fun onTrackEnd(player: AudioPlayer, track: AudioTrack, endReason: AudioTrackEndReason) {
            if (SilenceAudioTrack.isCarrier(track)) return
            val currentMain = synchronized(lock) { main?.audioPlayer }
            if (currentMain != null && player !== currentMain) return
            if (endReason != AudioTrackEndReason.FINISHED && endReason != AudioTrackEndReason.LOAD_FAILED) {
                if (endReason == AudioTrackEndReason.STOPPED || endReason == AudioTrackEndReason.CLEANUP) {
                    effectBus.requestRelease()
                    synchronized(lock) {
                        if (!crossfade.xfadeActive && mainTrack() == null) {
                            protocol.playbackState = PlaybackState.IDLE
                        }
                    }
                }
                return
            }
            synchronized(lock) {
                // The player has already null'ed playingTrack by now (lavaplayer
                // clears it before dispatching this event); remember the ended
                // instance so doHandoff can tell a natural finish from a replace.
                lastEndedMain = track
                lastEndedMainAt = System.currentTimeMillis()
            }
            scheduleMainRecovery(player, track)
        }

        override fun onTrackStuck(player: AudioPlayer, track: AudioTrack, thresholdMs: Long) {
            if (SilenceAudioTrack.isCarrier(track)) return
            val currentMain = synchronized(lock) { main?.audioPlayer }
            if (currentMain != null && player !== currentMain) return
            val title = runCatching { track.info.title }.getOrDefault("unknown")
            log.warn("main track '{}' stuck on guild {} (threshold {}ms); mixer failover", title, guildId, thresholdMs)
            scheduleMainRecovery(player, track)
        }

        override fun onTrackException(player: AudioPlayer, track: AudioTrack, exception: com.sedmelluq.discord.lavaplayer.tools.FriendlyException) {
            if (SilenceAudioTrack.isCarrier(track)) return
            val currentMain = synchronized(lock) { main?.audioPlayer }
            if (currentMain != null && player !== currentMain) return
            val title = runCatching { track.info.title }.getOrDefault("unknown")
            log.warn("main track '{}' failed on guild {}; mixer failover", title, guildId, exception)
            scheduleMainRecovery(player, track)
        }
    }

    private fun scheduleMainRecovery(player: AudioPlayer, track: AudioTrack) {
        val fence = synchronized(lock) {
            if (main?.audioPlayer !== player) return
            val playing = player.playingTrack
            if (playing != null && playing !== track) return
            transitionFenceLocked()
        }
        protocol.executeAction {
            synchronized(playerMutationLock) {
                val current = synchronized(lock) { main?.audioPlayer === player && matchesFenceLocked(fence) }
                if (current) recoverFromMainStall()
            }
        }
    }

    /**
     * A stalled main track never reaches FINISHED, so without this the mixer
     * would hang: during a crossfade the handoff position never arrives (the
     * position is frozen), and otherwise the queued track never starts.
     * Failing over keeps audio flowing; the TrackStuck/Exception event itself
     * is still delivered to the client by the server's own listener.
     */
    private fun recoverFromMainStall() {
        val handoff = synchronized(lock) { crossfade.xfadeActive }
        if (handoff) {
            crossfade.doHandoff()
            return
        }
        fallbackAdvanceOrIdle()
    }

    private val subListener: AudioEventListener = object : AudioEventAdapter() {
        override fun onTrackEnd(player: AudioPlayer, track: AudioTrack, endReason: AudioTrackEndReason) {
            // Starting an overlay on a deck that still holds another track ends
            // that track with REPLACED; only the overlay's own end finishes it.
            val (overlay, ownOverlay) = synchronized(lock) { overlays.overlayActive to (deck.track === track) }
            if (overlay) {
                if (ownOverlay) overlays.finishOverlay()
                return
            }
            val abort = synchronized(lock) {
                if (!crossfade.xfadeActive || deck.track !== track) false
                else {
                    val bStart = crossfade.xfadeBStartSample.takeIf { it >= 0 } ?: crossfade.xfadeStartSample
                    !(endReason == AudioTrackEndReason.FINISHED && bStart >= 0 &&
                        siphon.capturedOutputEnd() >= crossfade.xfadeEndSample - bStart)
                }
            }
            if (abort) crossfade.abortXfade("sub track ended: $endReason")
        }

        override fun onTrackException(player: AudioPlayer, track: AudioTrack, exception: com.sedmelluq.discord.lavaplayer.tools.FriendlyException) {
            log.warn("secondary track '{}' failed on guild {}: {}", titleOf(track), guildId, exception.toString())
            subFailed(track)
        }

        override fun onTrackStuck(player: AudioPlayer, track: AudioTrack, thresholdMs: Long) {
            log.warn("secondary track '{}' stuck on guild {} ({}ms); failover", titleOf(track), guildId, thresholdMs)
            subFailed(track)
        }

        /** Only a failure of the track that currently holds the deck tears it down. */
        private fun subFailed(track: AudioTrack) {
            val action = synchronized(lock) {
                when {
                    deck.track !== track -> 0
                    overlays.overlayActive -> 1
                    crossfade.xfadeActive -> 2
                    else -> 0
                }
            }
            when (action) {
                1 -> overlays.finishOverlay()
                2 -> crossfade.abortXfade("sub track stuck/failed")
            }
        }
    }

    fun attachMain(player: IPlayer): Boolean {
        synchronized(playerMutationLock) {
            val newAudioPlayer = player.audioPlayer
            val (previousPlayers, addListener) = synchronized(lock) {
                if (destroyed) return false
                val previous = attachedPlayers.filter { it !== newAudioPlayer }
                attachedPlayers.removeAll(previous.toSet())
                main = player
                val added = attachedPlayers.add(newAudioPlayer)
                if (previous.isNotEmpty()) feeder.reset()
                previous to added
            }
            // Listener registration also takes Lavaplayer's trackSwitchLock.
            for (old in previousPlayers) old.removeListener(mainListener)
            if (addListener) newAudioPlayer.addListener(mainListener)
            for (old in previousPlayers) {
                try {
                    old.stopTrack()
                } catch (e: Exception) {
                    log.debug("stopping replaced session player failed on guild {}: {}", guildId, e.toString())
                }
            }
            return true
        }
    }

    /** Whether this mixer's main (newest attached) player is [player]. */
    fun isMain(player: IPlayer): Boolean = main === player

    /**
     * The track the bot is playing on the main player. Null while the player is
     * idle or only plays the internal [SilenceAudioTrack] carrier: the carrier
     * must never look like playback to transitions, JIT, analysis or recovery.
     */
    internal fun mainTrack(): AudioTrack? {
        val playing = main?.audioPlayer?.playingTrack
        return if (SilenceAudioTrack.isCarrier(playing)) null else playing
    }

    /** True while the idle-announcement carrier is what the main player plays. */
    fun isIdleCarrierActive(): Boolean = SilenceAudioTrack.isCarrier(main?.audioPlayer?.playingTrack)

    /** Wall-clock time the carrier last became unneeded; 0 while needed. Guarded by [lock]. */
    private var idleCarrierIdleSinceMs: Long = 0L

    private enum class CarrierAction { NONE, START, STOP }

    /**
     * Scheduler tick. Plays the silent carrier on an idle main player while an
     * announcement is queued, resolving or audible, so [MixerFilter] gets chunks to
     * mix into; stops it once nothing needs it for [IDLE_CARRIER_GRACE_MS]. A track
     * the bot starts replaces the carrier through Lavaplayer, so yielding needs no
     * work here.
     */
    fun maintainIdleCarrier() {
        val action = synchronized(lock) {
            val player = main?.audioPlayer ?: return
            val playing = player.playingTrack
            val needed = overlays.overlayActive || overlays.hasParallelLocked || overlays.queueHasWorkLocked
            when {
                needed -> {
                    idleCarrierIdleSinceMs = 0L
                    if (playing == null && !player.isPaused) CarrierAction.START else CarrierAction.NONE
                }
                SilenceAudioTrack.isCarrier(playing) -> {
                    val now = System.currentTimeMillis()
                    if (idleCarrierIdleSinceMs == 0L) idleCarrierIdleSinceMs = now
                    if (now - idleCarrierIdleSinceMs >= IDLE_CARRIER_GRACE_MS) CarrierAction.STOP else CarrierAction.NONE
                }
                else -> {
                    idleCarrierIdleSinceMs = 0L
                    CarrierAction.NONE
                }
            }
        }
        when (action) {
            CarrierAction.START -> startIdleCarrier()
            CarrierAction.STOP -> stopIdleCarrier("no announcement left")
            CarrierAction.NONE -> Unit
        }
    }

    private fun startIdleCarrier() {
        synchronized(playerMutationLock) {
            val player = synchronized(lock) { main?.audioPlayer } ?: return
            // noInterrupt: a track the bot started since the check above wins.
            val started = try {
                player.startTrack(SilenceAudioTrack(), true)
            } catch (e: Exception) {
                log.warn("idle announcement carrier failed to start on guild {}", guildId, e)
                false
            }
            if (started) log.info("idle announcement carrier started on guild {}", guildId)
        }
    }

    /**
     * Ends the carrier with `stopTrack()` so the client sees a `stopped` end.
     * Lavaplayer has no compare-and-stop, so the identity check below leaves a
     * microsecond window in which a bot track started right now would be stopped.
     */
    private fun stopIdleCarrier(reason: String, force: Boolean = false) {
        synchronized(playerMutationLock) {
            val player = synchronized(lock) {
                if (!force && (overlays.overlayActive || overlays.hasParallelLocked || overlays.queueHasWorkLocked)) {
                    idleCarrierIdleSinceMs = 0L
                    return
                }
                main?.audioPlayer
            } ?: return
            if (!SilenceAudioTrack.isCarrier(player.playingTrack)) return
            try {
                player.stopTrack()
                log.info("idle announcement carrier stopped on guild {} ({})", guildId, reason)
            } catch (e: Exception) {
                log.warn("idle announcement carrier stop failed on guild {}", guildId, e)
            }
        }
    }

    fun newFilter(downstream: com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter? = null): MixerFilter =
        MixerFilter(this, downstream)

    // ---- voice-thread entry points ----

    /** Advances ramps by [samples] and returns the gains to mix with. */
    fun advance(samples: Int, feederId: Long): Gains {
        if (!feeder.claim(feederId)) {
            // Rival chain: snapshot only — mutating ramps/chainPos here would
            // double every fade and run the chain counter at 2x.
            return currentGains()
        }
        val endOfChunk = chainPos.addAndGet(samples.toLong())
        // Lock-free on purpose: this runs on the voice thread for every ~20ms
        // chunk, and blocking here stalls main-track output until Lavaplayer
        // reports the (healthy) track as stuck. GainRamp fields are volatile;
        // a race with the control plane only shifts a fade by one chunk.
        val duckFrom = deck.duck.current
        deck.duck.advance(samples)
        if (crossfade.xfadeActive) {
            crossfade.applyFadeGains(endOfChunk, samples)
        } else {
            deck.mainGain.advance(samples)
            deck.subGain.advance(samples)
        }
        mainNorm.advance(samples)
        subNorm.advance(samples)
        return currentGains(duckFrom)
    }

    /** Fader and normalization stay separate because the automix chain places the effect send between them. */
    private fun currentGains(duckFrom: Float = deck.duck.current): Gains = Gains(
        main = deck.mainGain.current * mainNorm.current,
        sub = deck.subGain.current * subNorm.current,
        mainFader = deck.mainGain.current,
        mainNorm = mainNorm.current,
        subFader = deck.subGain.current,
        subNorm = subNorm.current,
        duckFrom = duckFrom,
        duck = deck.duck.current,
    )

    fun takeSub(samples: Int, channels: Int, out: Array<FloatArray>): Int =
        crossfade.takeSub(samples, channels, out)

    /** Whether [feederId] currently owns the feed; settle the claim (via [advance]) before reading. */
    fun isFeeder(feederId: Long): Boolean = feeder.isFeeder(feederId)

    /** Called by [MixerFilter.close] when Lavaplayer tears its chain down (hot-swap, track end). */
    fun retireFeeder(feederId: Long) = feeder.retire(feederId)

    fun advanceParallelOverlays(samples: Int, feederId: Long): List<OverlaySlot> =
        overlays.advanceParallel(samples, feederId)

    /** Counts only PCM that is actually mixed into the Discord output. */
    fun noteSubOutput(samples: Int) = crossfade.noteSubOutput(samples)

    /** Heartbeat from the voice path: the mixer filter processed a chunk. */
    fun noteFilterRun() = feeder.noteFilterRun()

    /** Re-bases the decode-side position after a track start or a seek. */
    fun syncChainPos(positionMs: Long) {
        if (positionMs >= 0) chainPos.set(positionMs * SAMPLE_RATE / 1000)
    }

    /** Re-bases the decode-side position from [MixerFilter.seekPerformed] so [decidePollLocked] does not overwrite it with audible lag. */
    fun syncChainPosFromFilter(positionMs: Long, feederId: Long = 0L) {
        if (positionMs < 0) return
        if (feederId != 0L && !feeder.allowsSeekSync(feederId)) return
        chainPos.set(positionMs * SAMPLE_RATE / 1000)
        lastFilterSeekSyncNanos = System.nanoTime()
        hasFilterSeekSync = true
    }

    private fun recentFilterSeekSync(): Boolean =
        hasFilterSeekSync && System.nanoTime() - lastFilterSeekSyncNanos <= FILTER_SEEK_SYNC_GRACE_NANOS

    internal fun chainPosSamples(): Long = chainPos.get()

    fun noteUnderrun(missing: Int, requested: Int) = crossfade.noteUnderrun(missing, requested)

    /**
     * Threshold amp for realtime tail watching, or null when no peak
     * computation is needed this chunk (voice-thread fast path).
     */
    fun realtimeTailAmp(): Float? =
        if (tailWatch && silenceSkipEnabled && !SilenceAudioTrack.isCarrier(main?.audioPlayer?.playingTrack) && !protocol.preserveTransition) SilenceAnalyzer.thresholdAmp(silenceThresholdDb) else null

    fun noteChunk(peak: Float, samples: Int, thresholdAmp: Float) =
        tailCutter.note(peak, samples, thresholdAmp, chainPos.get())

    /** Test only: when set, automix uses these axes instead of the selector (demo renders). */
    @Volatile internal var forcedAxesForTest: ResolvedAxes? = null

    /** Test seam: bypass ramps and pin gains. */
    internal fun gainsForTest(main: Float, sub: Float) {
        deck.mainGain.setNow(main)
        deck.subGain.setNow(sub)
    }

    /** Test seam: install a stub secondary player before the deck creates its own. */
    internal fun installSubPlayerForTest(sub: AudioPlayer) = synchronized(lock) { deck.player = sub }

    /** Test seam: pin the normalization gains without a decoder. */
    internal fun normalizeForTest(mainGain: Float, subGain: Float = 1f) {
        mainNorm.setNow(mainGain)
        subNorm.setNow(subGain)
    }

    /** Test seam: read the sub normalization gain without a decoder. */
    internal fun subNormGainForTest(): Float = subNorm.current

    /** Test seam: deliver a loudness result as the analysis thread would. */
    internal fun loudnessForTest(identifier: String, lufs: Float, provisional: Boolean = false) {
        if (provisional) {
            analysis.noteProvisionalLoudness(identifier, lufs)
        } else {
            AnalysisCaches.norm[identifier] = lufs
            applyAnalyzedNormGain(identifier)
        }
    }

    /** Test seam: arm an overlap's incoming normalization exactly as the crossfade path does. */
    internal fun armSubNormForTest(next: AudioTrack) = synchronized(lock) {
        subNorm.setNow(incomingNormGainLocked(next))
    }

    /**
     * Test seam: seed the first-track baseline and optionally the track's
     * measured RMS so [normGainForLocked] can compute a real gain.
     */
    internal fun normBaselineForTest(rms: Float, trackId: String? = null, trackRms: Float? = null) {
        normGainBaseline = rms
        if (trackId != null && trackRms != null) {
            AnalysisCaches.norm[trackId] = trackRms
        }
    }

    /** Test seam: arm a fake overlap so [advance]/[noteSubOutput] can be driven without players. */
    internal fun beginXfadeForTest(totalSamples: Int, curve: RampCurve = RampCurve.EQUAL_POWER) =
        crossfade.beginXfadeForTest(totalSamples, curve)

    internal fun endXfadeForTest() = crossfade.endXfadeForTest()

    /** Test seam: fully reset overlap state without touching sub listeners. */
    internal fun clearXfadeForTest() = crossfade.clearXfadeForTest()

    /** Test seam: arm the handoff state as if [mainTrack]'s overlap were running, without driving players. */
    internal fun armHandoffForTest(mainTrack: AudioTrack?, handoffMs: Long) =
        crossfade.armHandoffForTest(mainTrack, handoffMs)

    /** Test seam: pin the planned fade window as a running overlap would. */
    internal fun setXfadeWindowForTest(startSample: Long, endSample: Long) =
        crossfade.setXfadeWindowForTest(startSample, endSample)

    internal fun subOutputSamplesForTest(): Long = crossfade.subOutputSamplesForTest()
    internal fun subSourceSamples(): Long = crossfade.subSourceSamples()
    internal fun isXfadeBeatMatchedForTest(): Boolean = crossfade.isXfadeBeatMatchedForTest()
    internal fun currentSubEffectiveSpeedForTest(): Double = deck.factory?.effectiveSpeed ?: 1.0

    internal fun filterRunsForTest(): Long = feeder.filterRuns

    internal fun filterMissingForTest(): Boolean = feeder.filterMissing

    /** Advances the heartbeat baseline as if a fresh main track just started. */
    internal fun resetFilterHeartbeatForTest(position: Long = 0L) {
        synchronized(lock) { feeder.resetHeartbeatLocked(position) }
    }

    internal fun trimForTest(identifier: String): TrimPoints? =
        synchronized(lock) { AnalysisCaches.trim[identifier] }

    /** Test seam: count currently active parallel overlay slots. */
    internal val overlaysForTest: OverlayController get() = overlays
    internal fun parallelOverlayCountForTest(): Int = overlays.parallelCountForTest()
    internal fun installParallelOverlayForTest(slot: OverlaySlot) = overlays.installParallelForTest(slot)
    internal fun overlayForTest(active: Boolean, channel: AnnounceChannel = AnnounceChannel.BOTH) =
        overlays.overlayForTest(active, channel)

    /** Test seam: simulate [count] active parallel slots without players (for the limit check). */
    internal fun armParallelForTest(count: Int) = overlays.armParallelForTest(count)

    // ---- scheduler entry points ----

    /** Keeps the secondary decoder flowing; its PCM is captured by the siphon filter. */
    fun drain() {
        val (sub, xfade) = synchronized(lock) {
            deck.player?.takeIf { it.playingTrack != null } to crossfade.xfadeActive
        }
        // Providing frees the decoder's frame buffer and lets it produce more PCM.
        // Keep prewarmed audio bounded while the main decoder has not reached the fade;
        // once the overlap is active, pump up to a bounded burst per tick so main-decoder
        // bursts, tempo > 1.0, and post-fade bridge headroom do not starve the siphon.
        if (sub != null) {
            try {
                if (xfade) {
                    val targetSamples = minOf(siphon.capacitySamples / 2, SAMPLE_RATE * 2)
                    var pumped = 0
                    while (pumped < MAX_XFADE_DRAIN_FRAMES && siphon.pendingSamples < targetSamples) {
                        if (!sub.provide(deck.drainFrame)) break
                        pumped++
                    }
                } else if (overlays.overlayActive || siphon.pendingSamples < SAMPLE_RATE) {
                    sub.provide(deck.drainFrame)
                }
            } catch (e: Exception) {
                log.warn("sub drain failed on guild {}", guildId, e)
            }
        }
        // Drive every active parallel overlay decoder too; each has its own
        // player and siphon, and none of them are drained anywhere else.
        val parallels = synchronized(lock) {
            overlays.drainableParallelsLocked()
        }
        for (slot in parallels) {
            try {
                slot.player.provide(deck.drainFrame)
            } catch (e: Exception) {
                log.warn("parallel overlay drain failed on guild {}", guildId, e)
            }
        }
    }


    private fun transitionFenceLocked() = TransitionFence(mainTrack(),
        readyNextTrack ?: pendingNextTrack, protocol.gate.lastKnownEpoch, protocol.advanceSeq.get(), slotRevision)

    private fun matchesFenceLocked(fence: TransitionFence): Boolean =
        mainTrack() === fence.outgoing && (readyNextTrack ?: pendingNextTrack) === fence.incoming &&
            protocol.gate.lastKnownEpoch == fence.epoch && protocol.advanceSeq.get() == fence.seq && slotRevision == fence.slotRevision

    private sealed interface PollAction {
        data object None : PollAction
        data class StartOverlap(val plan: CrossfadePlan, val fence: TransitionFence, val analysisLog: String) : PollAction
        data object Handoff : PollAction
        data class AdvanceNext(val fence: TransitionFence) : PollAction
        data class AbortXfade(val reason: String) : PollAction
    }

    /**
     * Starts/finalizes a transition against the final *audible* sample.
     * A detected trailing silent segment is never played or included in a
     * crossfade: the overlap ends at `duration - trailingSilence`.
     *
     * Only cheap state reads happen under [lock]; player/track calls
     * (play, seek, stop) run outside it so a slow source can never stall
     * the voice thread into a false TrackStuck.
     */
    fun poll() {
        val action = synchronized(lock) { decidePollLocked() }
        executePoll(action)
    }

    private fun executePoll(action: PollAction) {
        // Read the transition state before acting on it: doHandoff clears it.
        if (crossfade.xfadeActive && log.isDebugEnabled) crossfade.logXfadeProgress(action, feeder.filterRuns)
        when (action) {
            is PollAction.None -> Unit
            is PollAction.StartOverlap -> crossfade.prepareOverlap(action.plan, action.fence, action.analysisLog)
            is PollAction.Handoff -> crossfade.doHandoff()
            is PollAction.AdvanceNext -> advanceNext(action.fence)
            is PollAction.AbortXfade -> crossfade.abortXfade(action.reason)
        }
        checkJitWindow()
    }

    private fun decidePollLocked(): PollAction {
        crossfade.refreshBeatmatchStatusLocked()
        val audioPlayer = main?.audioPlayer ?: return PollAction.None
        val track = mainTrack() ?: run {
            lastMainTrack = null
            tailWatch = false
            return PollAction.None
        }
        if (track !== lastMainTrack) {
            lastMainTrack = track
            lastPosition = safePosition(track)
            feeder.resetHeartbeatLocked(lastPosition)
            // TrackStart should already have torn down an armed overlap; this
            // covers event ordering/loss so a zombie fade never hands off on
            // a track it was not armed on.
            if (crossfade.xfadeActive) return PollAction.AbortXfade("main track changed")
            return PollAction.None
        }
        val pos = safePosition(track)
        val playingBridgePrefix = HandoffBridge.isPlayingPrefix(track)
        if (!playingBridgePrefix) {
            if (pos < lastPosition - 1500) {
                // User seeked backwards: any armed overlap is stale.
                effectBus.requestRelease()
                tailCutter.reset()
                feeder.resetHeartbeatLocked(pos)
                if (!recentFilterSeekSync()) syncChainPos(pos)
                if (crossfade.xfadeActive) return PollAction.AbortXfade("seek during crossfade")
            } else if (pos > lastPosition + 2500 && pos * SAMPLE_RATE / 1000 > chainPos.get() + SAMPLE_RATE) {
                // Forward seek (e.g. fresh session restore seeking to saved position):
                // re-base chainPos if track.position jumped ahead of the decoded chain.
                effectBus.requestRelease()
                tailCutter.reset()
                feeder.resetHeartbeatLocked(pos)
                if (!recentFilterSeekSync()) syncChainPos(pos)
            }
        }
        lastPosition = pos
        if (!playingBridgePrefix) {
            feeder.checkHeartbeatLocked(main != null, audioPlayer, pos)
        }
        // Opportunistic promotion: analysis may have finished since queue.
        promoteIfPendingLocked()
        tailWatch = silenceSkipEnabled && !protocol.preserveTransition
        if (!crossfade.xfadeActive && (readyNextTrack != null || pendingNextTrack != null)) {
            val duration = track.duration
            if (duration > 0 && duration < Long.MAX_VALUE / 2) {
                val trail = if (silenceSkipEnabled && !protocol.preserveTransition) trailForLocked(track) else 0L
                val requestedEnd = protocol.armedOutgoingEndPositionMs.takeIf {
                    it > 0L && protocol.armedOutgoingTrack === track
                }
                val contentEnd = minOf(TrimTransition.contentEnd(duration, trail), requestedEnd ?: duration)
                val incomingTrack = readyNextTrack ?: pendingNextTrack
                val plan = planCrossfadeLocked(track, incomingTrack, bridgeSafeEndLocked(contentEnd, duration, incomingTrack))
                val silenceBeforeOverlap = !protocol.preserveTransition && silenceSkipEnabled && plan != null &&
                    tailCutter.isConfirmedBefore(plan.startMs, duration, tailConfirmMs, silenceTailScanMs)
                if (!protocol.preserveTransition && silenceSkipEnabled &&
                    tailCutter.shouldCut(pos, duration, tailConfirmMs, silenceTailScanMs)
                ) {
                    // Realtime fallback: sustained silence inside the tail window.
                    if (readyNextTrack == null) promoteForcedLocked()
                    return PollAction.AdvanceNext(transitionFenceLocked())
                } else if (crossfade.overlapPreparation == null && readyNextTrack != null && plan != null && !silenceBeforeOverlap &&
                    chainPos.get() >= (plan.startMs - 2000L).coerceAtLeast(0L) * SAMPLE_RATE / 1000
                ) {
                    // Chain, not track.position: the mix lands on frames as they
                    // are decoded, which runs a frame buffer ahead of playback.
                    val incoming = readyNextTrack!!
                    if (!analysis.incomingFeaturesReadyLocked(incoming)) {
                        // A late arm left the incoming track's beatmatching scan
                        // still running when the fade window opened. Wait for the
                        // scan to land instead of firing a plain fade with
                        // missing_features. The wait is bounded: if the scan never
                        // lands (failed, aborted, never scheduled) start the overlap
                        // anyway and let the planner degrade; at file end advance.
                        if (pos >= duration - 500) return PollAction.AdvanceNext(transitionFenceLocked())
                        if (featureWaitTrack !== incoming) {
                            featureWaitTrack = incoming
                            featureWaitStartSample = chainPos.get()
                        }
                        if (chainPos.get() - featureWaitStartSample < FEATURE_WAIT_MS * SAMPLE_RATE / 1000) return PollAction.None
                    }
                    val fence = transitionFenceLocked()
                    val analysisLog = transitionAnalysisLog(fence.outgoing?.let { idOf(it) }, fence.incoming?.let { idOf(it) }) +
                        " limits={minConfidence=$beatmatchMinConfidence maxTempoChange=$maxTempoChange}"
                    return PollAction.StartOverlap(plan, fence, analysisLog)
                } else if (requestedEnd != null && pos >= contentEnd) {
                    if (readyNextTrack == null) promoteForcedLocked()
                    return PollAction.AdvanceNext(transitionFenceLocked())
                } else if (!protocol.preserveTransition && silenceSkipEnabled && trail > 0 && pos >= contentEnd) {
                    // End exactly at the last audible sample; do not emit the file's tail silence.
                    // Force-promote pending so a slow analysis never plays silence.
                    if (readyNextTrack == null) promoteForcedLocked()
                    return PollAction.AdvanceNext(transitionFenceLocked())
                } else if (readyNextTrack == null && pendingNextTrack != null && pos >= duration - 500) {
                    // Analysis still running at file end: advance anyway (degraded, no trim).
                    promoteForcedLocked()
                    return PollAction.AdvanceNext(transitionFenceLocked())
                }
            } else if (!protocol.preserveTransition && silenceSkipEnabled &&
                tailCutter.shouldCut(pos, -1, tailConfirmMs, silenceTailScanMs)
            ) {
                // Streams have no pre-analysis tail; realtime is the only signal.
                if (readyNextTrack == null) promoteForcedLocked()
                return PollAction.AdvanceNext(transitionFenceLocked())
            }
            return PollAction.None
        } else if (crossfade.xfadeActive && crossfade.xfadeMainTrack != null && track !== crossfade.xfadeMainTrack) {
            // The armed window is in the replaced track's coordinates; firing
            // it now would swap this track for the fading-in sub track.
            return PollAction.AbortXfade("armed main track no longer playing")
        } else if (crossfade.xfadeActive && crossfade.xfadeHandoffMs >= 0 && shouldHandoffLocked(pos)) {
            // Remote sources hand off once the decoder finishes mixing the
            // crossfade so the full outgoing frame buffer bridges clone open/seek.
            // Local files stay on audible position.
            return PollAction.Handoff
        } else {
            return PollAction.None
        }
    }

    private fun shouldHandoffLocked(pos: Long): Boolean {
        if (pos >= crossfade.xfadeHandoffMs) return true
        if (handoffBridgeMs <= 0L) return false
        val subTrack = deck.track ?: return false
        if (isLocalSource(subTrack) || !subTrack.isSeekable) return false
        val startSample = crossfade.xfadeStartSample
        val endSample = crossfade.xfadeEndSample
        if (startSample < 0L || endSample < 0L) return false
        val startMs = startSample * 1000L / SAMPLE_RATE
        return pos >= startMs && chainPos.get() >= endSample && crossfade.lastRecordedBridgeSample() >= endSample
    }

    /**
     * Reserves post-fade outgoing headroom when a remote incoming track's
     * crossfade is shorter than [handoffBridgeMs]. With decode-side handoff,
     * the buffered crossfade frames themselves cover clone open/seek, so only
     * the remainder (at least 500ms) needs to stay before the outgoing EOF.
     * Local files open in microseconds and keep the full window.
     */
    private fun bridgeSafeEndLocked(contentEnd: Long, duration: Long, incoming: AudioTrack?): Long {
        val headroom = handoffBridgeMs
        if (headroom <= 0L || incoming == null || isLocalSource(incoming)) return contentEnd
        val maxBridge = (deck.frameBufferDurationMs() - 500).coerceAtLeast(0).toLong()
        val targetBridge = minOf(headroom, maxBridge)
        val postFadeHeadroom = maxOf(500L, targetBridge - crossfadeMs)
        val latest = duration - postFadeHeadroom
        if (latest <= 0L) return contentEnd
        return minOf(contentEnd, latest)
    }

    private fun isLocalSource(track: AudioTrack): Boolean =
        try { track.sourceManager?.sourceName == "local" } catch (_: Exception) { false }

    private fun planCrossfadeLocked(
        outgoingTrack: AudioTrack,
        incomingTrack: AudioTrack?,
        contentEndMs: Long,
    ): CrossfadePlan? {
        if (protocol.preserveTransition) {
            transitionStatus = TransitionStatus("preserve", "preserve_context")
            return null
        }
        if (!outgoingTrack.isSeekable || !crossfadeEnabled) {
            transitionStatus = TransitionStatus("preserve", "crossfade_unavailable")
            return null
        }
        if (incomingTrack != null && !incomingTrack.isSeekable) {
            transitionStatus = TransitionStatus("preserve", "incoming_unseekable")
            return null
        }
        if (crossfadeMode != CrossfadeMode.AUTOMIX) {
            transitionStatus = TransitionStatus("crossfade", "simple_mode")
            return TrimTransition.crossfade(contentEndMs, crossfadeMs)?.copy(
                beatMatched = false, fallbackReason = "simple_mode", curve = crossfadeCurve,
            )
        }
        return planAutomixLocked(outgoingTrack, incomingTrack, contentEndMs)
    }

    /**
     * Automix: the adaptive planner (or a plain window when the incoming track cannot be analyzed)
     * decides window, tempo sync, and handoff; the axis selector then picks volume/EQ/filter/effect
     * modes from tempo, key, and energy, and [AutomixRecipeBuilder] turns them into automations.
     */
    private fun planAutomixLocked(outgoingTrack: AudioTrack, incomingTrack: AudioTrack?, contentEndMs: Long): CrossfadePlan? {
        val outId = idOf(outgoingTrack)
        val inId = incomingTrack?.let { idOf(it) }
        val outGrid = outId?.let { AnalysisCaches.bpmTail[it] ?: AnalysisCaches.bpmHead[it] }
        val inGrid = inId?.let { AnalysisCaches.bpmHead[it] }
        val outFeatures = outId?.let { AnalysisCaches.featuresTail[it] }
        val inFeatures = inId?.let { AnalysisCaches.featuresHead[it] }
        val windowReason = when {
            incomingTrack == null -> "missing_incoming_track"
            protocol.armedStartPositionMs > 0L &&
                (inFeatures == null || protocol.armedStartPositionMs >= inFeatures.windowEndMs - 500L) ->
                "incoming_start_outside_analysis"
            else -> null
        }
        val base = if (windowReason != null) {
            AdaptiveTransitionPlanner.windowCrossfade(
                crossfadeMs, contentEndMs, windowReason,
                incomingStartSample = protocol.armedStartPositionMs * SAMPLE_RATE / 1000L,
            )
        } else {
            val inLead = maxOf(
                if (silenceSkipEnabled) leadForLocked(incomingTrack!!) else 0L,
                inFeatures?.leadingSilenceMs ?: 0L,
                protocol.armedStartPositionMs,
            )
            val inDuration = try { incomingTrack!!.duration } catch (e: Exception) { -1L }
            AdaptiveTransitionPlanner.plan(
                outgoingGridTail = outGrid,
                incomingGridHead = inGrid,
                outgoingFeaturesTail = outFeatures,
                incomingFeaturesHead = inFeatures,
                requestedCrossfadeMs = crossfadeMs,
                contentEndMs = contentEndMs,
                incomingLeadMs = inLead,
                incomingDurationMs = inDuration,
                maxTempoChange = maxTempoChange,
                minConfidence = beatmatchMinConfidence,
                preserveContext = protocol.preserveTransition,
                guildId = guildId,
                memory = TransitionMemory.global,
                trackPairSeed = 31 * (outId?.hashCode() ?: 0) + (inId?.hashCode() ?: 0),
            )
        }
        var note: AxesNote? = null
        val recipe = when {
            base.totalSamples <= 0L -> base
            base.strategy == TransitionStrategy.DOWNBEAT_CUT ->
                // A 10 ms cut on a bar line has no room for axes: keep the planner's recipe and report what it does.
                base.withFadeCurve(crossfadeCurve).copy(
                    reportedAxes = ResolvedAxes(VolumeMode.FADE_IN_CUT_OUT, EqMode.QUICK_BASS_CUT, FilterMode.NONE, EffectMode.NONE),
                )
            else -> {
                val fadeMs = base.fadeSamples * 1000L / SAMPLE_RATE
                val ctx = SelectorInputs(fadeMs, base.strategy, outGrid, inGrid, outFeatures, inFeatures)
                val seed = 31 * (outId?.hashCode() ?: 0) + (inId?.hashCode() ?: 0)
                val history = TransitionMemory.global.historyAxes(guildId)
                val forced = forcedAxesForTest
                val selection = if (forced != null) {
                    AutomixAxisSelector.Selection(forced, 0f, "forced")
                } else if (incomingTrack != null) {
                    axisCache.getOrSelectLocked(AxisSelectionCache.Key(outgoingTrack, incomingTrack, protocol.advanceSeq.get()), ctx, history, seed)
                } else {
                    AutomixAxisSelector.select(ctx, history, seed)
                }
                note = AxesNote(selection.reason, selection.score)
                val swapHint = base.bassCuts.firstOrNull { it.target == TrackTarget.OUTGOING && it.muteLow }?.atSample
                AutomixRecipeBuilder.build(base, base.fadeSamples, selection.axes, swapHint, outGrid?.periodSamples)
            }
        }
        transitionStatus = TransitionStatus(AdaptiveTransitionPlanner.legacyKind(recipe.strategy), recipe.reason)
        return AdaptiveTransitionPlanner.toCrossfadePlan(recipe, contentEndMs)?.copy(
            transitionKind = transitionStatus.kind, reason = transitionStatus.reason, recipe = recipe,
            curve = crossfadeCurve, axesNote = note,
        )
    }

    // ---- control-plane entry points (REST) ----

    fun queueNext(future: CompletableFuture<AudioTrack>) {
        future.whenComplete { track, err ->
            if (err == null && track != null) {
                synchronized(lock) {
                    slotRevision++
                    protocol.preserveTransition = false
                    protocol.armedStartPositionMs = 0L
                    protocol.armedOutgoingEndPositionMs = 0L
                    protocol.armedOutgoingTrack = null
                    // Overwrite any previous slot; promote immediately when
                    // trim is already cached, otherwise wait for analysis.
                    readyNextTrack = null
                    pendingNextTrack = track
                    protocol.playbackState = PlaybackState.ARMED
                    promoteIfPendingLocked()
                }
                log.info("queued next track '{}' ({}) on guild {}", track.info.title, track.identifier, guildId)
            }
        }
    }

    fun clearNext(): Boolean = synchronized(lock) {
        slotRevision++
        val had = pendingNextTrack != null || readyNextTrack != null
        val cleared = readyNextTrack ?: pendingNextTrack
        pendingNextTrack = null
        readyNextTrack = null
        if (cleared != null) {
            log.info("cleared queued next track '{}' on guild {}", titleOf(cleared), guildId)
        }
        had
    }

    fun hasNext(): Boolean = synchronized(lock) { pendingNextTrack != null || readyNextTrack != null }

    fun isOverlayActive(): Boolean = overlays.overlayActive
    fun currentOverlayChannel(): AnnounceChannel = overlays.sequentialChannel
    fun isXfadeActive(): Boolean = synchronized(lock) { crossfade.xfadeActive }

    /** Axes of the automix transition running now, or null (idle, or a simple fade). */
    data class CurrentTransition(val mode: String, val axes: ResolvedAxes)

    fun currentTransition(): CurrentTransition? {
        val recipe = synchronized(lock) { if (crossfade.xfadeActive) crossfade.activeRecipe else null } ?: return null
        val axes = recipe.axes ?: recipe.reportedAxes ?: return null
        return CurrentTransition(CrossfadeMode.AUTOMIX.wireName, axes)
    }
    fun isSubBusy(): Boolean = synchronized(lock) { overlays.overlayActive || crossfade.xfadeActive || crossfade.overlapPreparation != null || analysis.activeLocked || overlays.hasParallelLocked }

    // ---- announcements and overlays ----

    /** Queues an announcement; returns its id and 1-based position among queued announcements. */
    fun enqueueAnnouncement(
        identifier: String?,
        encodedTrack: String?,
        duckLevel: Float,
        mode: AnnounceMode = AnnounceMode.SEQUENTIAL,
        channel: AnnounceChannel = AnnounceChannel.BOTH,
        gain: Float = 1f,
    ): Pair<Long, Int> = overlays.enqueueAnnouncement(identifier, encodedTrack, duckLevel, mode, channel, gain)

    fun takeNextAnnouncement(): AnnouncementItem? = overlays.takeNextAnnouncement()

    /** Puts an item back at the head after a busy race or transient failure. */
    fun requeueAnnouncement(item: AnnouncementItem, cause: Throwable?) = overlays.requeueAnnouncement(item, cause)

    /** Drops an item whose track could not be resolved/started. */
    fun onAnnouncementFailed(item: AnnouncementItem, cause: Throwable?) = overlays.onAnnouncementFailed(item, cause)

    fun onAnnouncementStarted(item: AnnouncementItem) = overlays.onAnnouncementStarted(item)

    fun announcementQueueSize(): Int = overlays.announcementQueueSize()

    /** Removes all queued (not active) announcements; returns how many were dropped. */
    fun clearAnnouncements(): Int = overlays.clearAnnouncements()

    fun startOverlay(
        track: AudioTrack,
        duck: Float,
        announcementId: Long? = null,
        mode: AnnounceMode = AnnounceMode.SEQUENTIAL,
        channel: AnnounceChannel = AnnounceChannel.BOTH,
        gain: Float = 1f,
    ): AudioTrack = overlays.startOverlay(track, duck, announcementId, mode, channel, gain)

    fun cancelOverlay(): Boolean = overlays.cancelOverlay()

    /**
     * Normalization gain the main track is playing at or ramping toward (1 while
     * disabled). An unmeasured track reports the level it inherited.
     */
    fun currentTrackGain(): Float = mainNorm.target

    /** Analyzed gain of the queued next track; null while analysis is pending. */
    fun nextTrackGain(): Float? = synchronized(lock) {
        val next = readyNextTrack ?: pendingNextTrack ?: return null
        knownNormGainLocked(next)
    }

    /** Identifier of the preheated next track (pending or ready), so clients can verify which track the server will start. */
    fun nextTrackIdentifier(): String? = synchronized(lock) { (readyNextTrack ?: pendingNextTrack)?.let { idOf(it) } }

    fun nextTrackTitle(): String? = synchronized(lock) { (readyNextTrack ?: pendingNextTrack)?.let { titleOf(it) } }

    /** Identifier of the armed overlay/overlap sub track; non-null while the secondary decoder is in use. */
    fun subTrackIdentifier(): String? = synchronized(lock) { deck.track?.let { idOf(it) } }

    fun analysisState(): String = synchronized(lock) {
        when {
            analysis.activeLocked -> "analyzing"
            readyNextTrack != null -> "ready"
            pendingNextTrack != null -> "pending"
            else -> "idle"
        }
    }

    /** False once the heartbeat probe proved the mixer filter never entered the running track's chain. */
    fun mixerFilterActive(): Boolean = synchronized(lock) { !feeder.filterMissing }

    /** Milliseconds until an armed overlap hands off; null when no crossfade is running. */
    fun crossfadeHandoffInMs(): Long? = crossfade.crossfadeHandoffInMs()

    /**
     * Tears the mixer down once. Afterwards [attachMain] returns false and the
     * overlay and overlap paths refuse to create players, so late async work
     * (announcement resolution, overlap preparation) cannot leak them.
     */
    fun destroy() {
        destroyWhen { true }
    }

    /**
     * Tears the mixer down once if [player] is still the attached main player.
     * Both [main] and [destroyed] are checked under [lock], making this atomic
     * with [attachMain].
     */
    fun destroyIfMain(player: IPlayer): Boolean = destroyWhen { main === player }

    /** Test seam: whether [destroy] ran. */
    fun isDestroyedForTest(): Boolean = synchronized(lock) { destroyed }

    private inline fun destroyWhen(condition: () -> Boolean): Boolean {
        val (sub, parallels) = synchronized(lock) {
            if (destroyed || !condition()) return false
            destroyed = true
            axisCache.clearLocked()
            effectBus.requestRelease()
            pendingNextTrack = null
            readyNextTrack = null
            protocol.clearArmedLocked()
            deck.track = null
            crossfade.destroyLocked()
            analysis.resetLocked()
            deck.factory?.resetSpeed()
            val p = overlays.destroyLocked()
            deck.player.also { deck.player = null } to p
        }
        try {
            sub?.destroy()
        } catch (e: Exception) {
            log.warn("sub destroy failed on guild {}", guildId, e)
        }
        spatial.close()
        analysis.destroy()
        TransitionMemory.global.clear(guildId)
        for (slot in parallels) {
            try {
                slot.player.destroy()
            } catch (e: Exception) {
                log.warn("parallel overlay destroy failed on guild {}", guildId, e)
            }
        }
        stopIdleCarrier("mixer destroyed", force = true)
        protocol.shutdown()
        return true
    }

    // ---- internals (all called under lock) ----

    private fun notifyMixerEvent(type: String, body: JsonObjectBuilder.() -> Unit) =
        sendMixerEvent(main, guildId, type) {
            if (type == "MixerAdvancedEvent" || type == "overlapStart" || type == "overlapEnd") {
                val status = transitionStatus
                put("transitionKind", status.kind)
                status.reason?.let { put("decisionReason", it) }
            }
            body()
        }

    /** After an aborted/stale handoff, fall back to advancing the slot or idle. */
    private fun fallbackAdvanceOrIdle() {
        val hasNext = synchronized(lock) { readyNextTrack != null || pendingNextTrack != null }
        if (hasNext) {
            advanceNext()
        } else {
            synchronized(lock) {
                if (mainTrack() == null) {
                    protocol.playbackState = PlaybackState.IDLE
                }
            }
        }
    }

    /** Plays the queued track now, seeking past analyzed leading silence. */
    private fun advanceNext(expected: TransitionFence? = null) {
        data class GaplessPlan(val next: AudioTrack, val epochAtStart: Long, val seqAtStart: Long, val revision: Long, val encodedTrack: String?, val preserve: Boolean, val leadMs: Long?, val requestedStartMs: Long)
        val plan = synchronized(lock) {
            if (expected != null && !matchesFenceLocked(expected)) return
            val n = readyNextTrack ?: pendingNextTrack ?: return
            val enc = protocol.armedEncodedTrack
            val requestedStartMs = protocol.armedStartPositionMs
            readyNextTrack = null
            pendingNextTrack = null
            protocol.armedTrack = null
            protocol.armedEncodedTrack = null
            protocol.armedStartPositionMs = 0L
            protocol.armedOutgoingEndPositionMs = 0L
            protocol.armedOutgoingTrack = null
            // Consuming the slot is a transition, not an end: PLAYING even if
            // play() below fails (the failure path logs and falls back to IDLE).
            protocol.playbackState = PlaybackState.PLAYING
            lastMainTrack = null
            tailCutter.reset()
            // Inherit the analyzed normalization gain immediately before play
            // so the gapless transition doesn't reset the gain to 1.0f mid-stream.
            if (normalizationEnabled) {
                knownNormGainLocked(n)?.let { mainNorm.setNow(it) }
            }
            GaplessPlan(n, protocol.gate.lastKnownEpoch, protocol.advanceSeq.get(), slotRevision, enc, protocol.preserveTransition, null, requestedStartMs)
        }
        seekPastLead(plan.next, plan.preserve, plan.leadMs, plan.requestedStartMs)
        synchronized(playerMutationLock) {
            val committedSeq = synchronized(lock) {
                if (protocol.gate.lastKnownEpoch != plan.epochAtStart || protocol.advanceSeq.get() != plan.seqAtStart ||
                    slotRevision != plan.revision) {
                    null
                } else {
                    preservedStartTrack = if (plan.preserve) plan.next else null
                    protocol.preserveTransition = false
                    protocol.lastCountedTrack = plan.next
                    protocol.advanceSeq.incrementAndGet()
                }
            }
            if (committedSeq == null) {
                log.warn("gapless advance superseded on guild {}; dropping '{}'", guildId, titleOf(plan.next))
                return
            }
            val mainPlayer = main
            if (mainPlayer == null) {
                fallbackAdvanceOrIdle()
                return
            }
            try {
                mainPlayer.play(plan.next)
                log.info("gapless advance on guild {}: now '{}'", guildId, titleOf(plan.next))
                notifyAdvanced("GAPLESS", plan.epochAtStart, committedSeq, plan.encodedTrack)
            } catch (e: Exception) {
                log.warn("gapless play failed on guild {}", guildId, e)
                fallbackAdvanceOrIdle()
            }
        }
    }

    private fun seekPastLead(track: AudioTrack, preserve: Boolean = false, plannedLeadMs: Long? = null, requestedStartMs: Long = 0L) {
        val lead = maxOf(requestedStartMs, if (preserve) 0L else synchronized(lock) { plannedLeadMs ?: if (silenceSkipEnabled) leadForLocked(track) else 0L })
        if (lead > 0 && track.isSeekable) {
            try {
                val duration = track.duration
                track.position = if (duration > 0) lead.coerceIn(0, (duration - 500).coerceAtLeast(0)) else lead
                log.debug("skipped {}ms leading silence on guild {}", lead, guildId)
            } catch (e: Exception) {
                log.warn("lead skip seek failed on guild {}", guildId, e)
            }
        }
    }

    // ---- silence analysis ----

    private fun trimForLocked(track: AudioTrack): TrimPoints = AnalysisCaches.trimFor(track)

    private fun leadForLocked(track: AudioTrack): Long = maxOf(
        trimForLocked(track).leadMs,
        idOf(track)?.let { AnalysisCaches.featuresHead[it]?.leadingSilenceMs } ?: 0L,
    )
    private fun trailForLocked(track: AudioTrack): Long = maxOf(
        trimForLocked(track).trailMs,
        idOf(track)?.let { AnalysisCaches.featuresTail[it]?.trailingSilenceMs } ?: 0L,
    )

    private fun normGainForLocked(track: AudioTrack): Float =
        AnalysisCaches.normGainFor(track, targetLufs, normGainBaseline)

    /** Gain from the full or provisional loudness of [track]; null while neither is known. */
    private fun knownNormGainLocked(track: AudioTrack): Float? =
        AnalysisCaches.knownNormGainFor(track, targetLufs, normGainBaseline)

    /**
     * Starting normalization gain for an incoming crossfade track. An unmeasured
     * track inherits the outgoing level, so a late analysis ramps it rather than
     * making it enter at unity and then drop.
     */
    private fun incomingNormGainLocked(next: AudioTrack): Float =
        if (normalizationEnabled) knownNormGainLocked(next) ?: mainNorm.target else 1f
    fun peekNextTrim(): TrimPoints? = synchronized(lock) {
        val next = readyNextTrack ?: pendingNextTrack ?: return null
        trimForLocked(next).takeIf { it != TrimPoints.NONE }
    }

    data class CurrentTempo(val identifier: String, val bpm: Float)

    data class TrackKey(val identifier: String, val analysis: KeyAnalysis)

    /** Identity and estimate are captured together; an unknown estimate still represents a completed scan. */
    fun currentKey(): TrackKey? = synchronized(lock) {
        if (!keyDetectionEnabled) return null
        val track = mainTrack() ?: return null
        val result = idOf(track)?.let { AnalysisCaches.key[it] } ?: return null
        TrackKey(track.info.identifier, result)
    }

    fun peekNextKey(): TrackKey? = synchronized(lock) {
        if (!keyDetectionEnabled) return null
        val track = readyNextTrack ?: pendingNextTrack ?: return null
        val result = idOf(track)?.let { AnalysisCaches.key[it] } ?: return null
        TrackKey(track.info.identifier, result)
    }

    fun currentTempo(): CurrentTempo? = synchronized(lock) {
        if (!automixActive) return null
        val track = mainTrack() ?: return null
        val id = idOf(track) ?: return null
        val bpm = AnalysisCaches.bpmHead[id]?.bpm ?: AnalysisCaches.bpmTail[id]?.bpm ?: AnalysisCaches.bpm[id]?.bpm ?: return null
        if (!bpm.isFinite() || bpm <= 0f) return null
        CurrentTempo(track.info.identifier, bpm)
    }

    /** Cached tempo of the queued next track; null while detection is pending or disabled. */
    fun peekNextBpm(): BpmDetector.BpmResult? = synchronized(lock) {
        if (!automixActive) return null
        val next = readyNextTrack ?: pendingNextTrack ?: return null
        val id = idOf(next) ?: return null
        AnalysisCaches.bpm[id]
    }

    fun peekNextBeatGrid(): ExtendedBeatGrid? = synchronized(lock) {
        if (!automixActive) return null
        val next = readyNextTrack ?: pendingNextTrack ?: return null
        val id = idOf(next) ?: return null
        AnalysisCaches.bpmHead[id]
    }

    /** Moves pending → ready once its trim and gain are known (or no analysis needed). */
    private fun promoteIfPendingLocked(expectedId: String? = null) {
        val pending = pendingNextTrack ?: return
        // A finished analysis must only promote the track it analyzed: a late
        // queueNext/arm can replace pendingNextTrack mid-scan, and promoting the
        // replacement with the stale scan's identity would hand the mixer a
        // mismatched (or partially-cached) track.
        if (expectedId != null && idOf(pending) != expectedId) return
        val id = idOf(pending) ?: run {
            pendingNextTrack = null
            readyNextTrack = pending
            return
        }
        val silenceDone = !silenceSkipEnabled || AnalysisCaches.trim.contains(id)
        val normDone = !normalizationEnabled || AnalysisCaches.norm.contains(id)
        if (silenceDone && normDone) {
            pendingNextTrack = null
            readyNextTrack = pending
        }
    }

    /** Forced promotion when we must advance despite incomplete analysis. */
    private fun promoteForcedLocked() {
        val pending = pendingNextTrack ?: return
        pendingNextTrack = null
        if (readyNextTrack == null) readyNextTrack = pending
    }



    internal fun scheduleBaselineAnalysis(track: AudioTrack) = analysis.scheduleBaselineAnalysis(track)

    /** A clone to rescan with [runAnalysisRetry]; none is offered again until that scan ends or [analysisRetryRejected]. */
    fun maybeRetryAnalysis(): AudioTrack? = analysis.maybeRetryAnalysis()

    /** Scans a clone from [maybeRetryAnalysis] and then allows the next retry. */
    fun runAnalysisRetry(clone: AudioTrack) = analysis.runRetry(clone)

    fun analysisRetryRejected() = analysis.retryRejected()

    /** Bounded, cache-only warmup; it never arms a queue slot or mutates playback. */
    fun requestPreanalysis(
        track: AudioTrack,
        includeNormalization: Boolean = analysis.shouldWarmNormFor(track),
    ): Boolean = analysis.requestPreanalysis(track, includeNormalization)

    /** Scans a clone on the isolated analysis player. A concurrent scan defers this work. */
    fun analyzeBlocking(
        track: AudioTrack,
        cacheOnly: Boolean = false,
        includeSilence: Boolean = !cacheOnly,
        includeNormalization: Boolean = !cacheOnly,
    ) = analysis.analyzeBlocking(track, cacheOnly, includeSilence, includeNormalization)

    /** Ramps the playing and overlapping track toward a newly known loudness. */
    private fun applyAnalyzedNormGain(identifier: String) {
        synchronized(lock) {
            if (!normalizationEnabled) return
            val playing = mainTrack()
            if (playing != null && idOf(playing) == identifier) {
                knownNormGainLocked(playing)?.let { mainNorm.rampTo(it, msToSamples(NORM_RAMP_MS)) }
            }
            val activeSub = deck.track
            if (crossfade.xfadeActive && activeSub != null && idOf(activeSub) == identifier) {
                knownNormGainLocked(activeSub)?.let { subNorm.rampTo(it, msToSamples(NORM_RAMP_MS)) }
            }
        }
    }


    private fun safePosition(track: AudioTrack): Long = try {
        track.position
    } catch (e: Exception) {
        lastPosition
    }

    // ==========================================
    // ====== v2 Core Protocol Implementation ===
    // ==========================================

    fun encodeTrackBase64(track: AudioTrack): String = protocol.encodeTrackBase64(track)

    fun arm(
        epoch: Long,
        idemKey: String,
        track: AudioTrack?,
        isEmpty: Boolean,
        rawEncodedTrack: String? = null,
        preserveTransition: Boolean = false,
        startPositionMs: Long? = null,
        outgoingEndPositionMs: Long? = null,
    ): ArmResult = protocol.arm(epoch, idemKey, track, isEmpty, rawEncodedTrack, preserveTransition, startPositionMs, outgoingEndPositionMs)

    fun invalidate(epoch: Long, idemKey: String): InvalidateResult = protocol.invalidate(epoch, idemKey)

    fun override(
        epoch: Long,
        idemKey: String,
        action: String,
        newTrack: AudioTrack?,
        rawEncodedTrack: String? = null,
    ): OverrideResult = protocol.override(epoch, idemKey, action, newTrack, rawEncodedTrack)

    fun reset(epoch: Long, idemKey: String, windowOpenGraceMs: Long = 1500L): ResetResult =
        protocol.reset(epoch, idemKey, windowOpenGraceMs)

    fun checkJitWindow() = protocol.checkJitWindow()

    fun notifyAdvanced(
        handoffType: String,
        expectedEpoch: Long = lastKnownEpoch,
        expectedSeq: Long = protocol.advanceSeq.get(),
        encodedOverride: String? = null,
    ) = protocol.notifyAdvanced(handoffType, expectedEpoch, expectedSeq, encodedOverride)

    companion object {
        private val log = LoggerFactory.getLogger(GuildMixer::class.java)
        private const val SAMPLE_RATE = 48000
        /** The idle carrier outlives the last announcement by this long, bridging back-to-back requests and the audible tail. */
        internal const val IDLE_CARRIER_GRACE_MS = 1_000L
        /** Per-announcement gain bound; non-finite or negative values fall back to unity/zero. */
        internal const val MAX_ANNOUNCE_GAIN = 4f
        internal fun sanitizeAnnounceGain(gain: Float): Float =
            if (gain.isNaN()) 1f else gain.coerceIn(0f, MAX_ANNOUNCE_GAIN)
        /** Normalization gain changes from late loudness results glide over this span. */
        internal const val NORM_RAMP_MS = 3_000L

        /** Max time past the window opening to wait for incoming-track analysis before overlapping anyway. */
        private const val FEATURE_WAIT_MS = 2000L

        /** Max non-blocking secondary frames drained per 20ms scheduler tick while a crossfade is active. */
        private const val MAX_XFADE_DRAIN_FRAMES = 16

        /** Grace window after [MixerFilter.seekPerformed] during which [decidePollLocked] preserves decode-side [chainPos]. */
        private const val FILTER_SEEK_SYNC_GRACE_NANOS = 2_000_000_000L

        /**
         * How long a FINISHED/LOAD_FAILED main track counts as "the armed track,
         * just ended" for the handoff guard; see [lastEndedMain].
         */
        private const val LAST_ENDED_MAIN_GRACE_MS = 10_000L

        fun msToSamples(ms: Long): Int = ((ms.coerceAtLeast(0) * SAMPLE_RATE) / 1000).toInt().coerceAtLeast(1)
    }
}
