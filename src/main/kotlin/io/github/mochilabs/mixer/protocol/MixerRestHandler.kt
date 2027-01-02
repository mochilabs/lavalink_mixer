package io.github.mochilabs.mixer

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import kotlin.math.log10

@Serializable
data class PluginInfoResponse(
    val protocolVersion: Int,
    val version: String,
    val incomingStartPositionSupported: Boolean,
    val outgoingEndPositionSupported: Boolean,
    val keyDetectionSupported: Boolean,
    val nativeLoaded: Boolean = false,
    val nativeAbiVersion: Int? = null,
    val nativeFeatures: Int = 0,
    val nativeFallbackReason: String? = null,
)

@Serializable
data class ArmRequest(
    val guildId: String,
    val epoch: Long,
    val encodedTrack: String? = null,
    val isEmpty: Boolean = false,
    val preserveTransition: Boolean = false,
    val startPositionMs: Long? = null,
    val outgoingEndPositionMs: Long? = null,
)

@Serializable
data class AnalyzeRequest(val guildId: String, val encodedTrack: String)

@Serializable
data class InvalidateRequest(val guildId: String, val epoch: Long)

@Serializable
data class OverrideRequest(
    val guildId: String,
    val epoch: Long,
    val action: String,
    val encodedTrack: String? = null,
)

@Serializable
data class ResetRequest(val guildId: String, val epoch: Long, val windowOpenGraceMs: Long = 1500L)
@Serializable
data class ConflictErrorResponse(val error: String, val lastKnownEpoch: Long)

@Serializable
data class AnnounceRequest(
    val guildId: String,
    val identifier: String? = null,
    val encodedTrack: String? = null,
    val duckLevel: Float? = null,
    /** Linear gain applied to this announcement only (default 1.0, clamped to [0, 4]). Does not affect the music duck. */
    val gain: Float? = null,
    /** `sequential` (default, plays after the current overlay finishes) or `parallel` (plays concurrently, up to maxParallelOverlays). */
    val mode: String? = null,
    /** Target stereo channel: `left` / `l`, `right` / `r`, or `both` / null (default). */
    val channel: String? = null,
)

@Serializable
data class AnnounceCancelRequest(val guildId: String)

@Serializable
data class AnnounceQueuedResponse(
    val guildId: String,
    val id: Long,
    /** 1-based position among queued announcements at enqueue time. */
    val position: Int,
    val queueLength: Int,
)

/** One partial update of a guild's settings; only the sections and fields present are applied. */
@Serializable
data class MixerPatchRequest(
    val crossfade: CrossfadePatch? = null,
    val normalization: NormalizationPatch? = null,
    val silenceSkip: SilenceSkipPatch? = null,
    val key: KeyPatch? = null,
    val spatial: SpatialPatch? = null,
)

@Serializable
data class CrossfadePatch(
    val enabled: Boolean? = null,
    val durationMs: Long? = null,
    /** `equalPower`, `linear`, or `sCurve`; omitted keeps the current curve. */
    val curve: String? = null,
    /** `simple` or `automix`; omitted keeps the current mode. */
    val mode: String? = null,
)

@Serializable
data class NormalizationPatch(val enabled: Boolean? = null, val targetLufs: Float? = null)

@Serializable
data class SilenceSkipPatch(
    val enabled: Boolean? = null,
    val thresholdDb: Float? = null,
    val minSoundMs: Long? = null,
    val headScanMs: Long? = null,
    val tailScanMs: Long? = null,
    val tailConfirmMs: Long? = null,
)

@Serializable
data class KeyPatch(val enabled: Boolean? = null, val scanMs: Long? = null)

/** Binaural spatial audio; [intensity] is clamped to 0..1, [hrtf] is a name from `GET /mixer/hrtfs`, [tone] is for the presets that shape it. */
@Serializable
data class SpatialPatch(val enabled: Boolean? = null, val intensity: Float? = null, val hrtf: String? = null, val tone: Boolean? = null)

/** One selectable HRTF; [source] is `builtin` or `folder`. */
@Serializable
data class HrtfEntry(val name: String, val source: String)

@Serializable
data class HrtfListResponse(val hrtfs: List<HrtfEntry>)

/** Axes automix chose for the transition that is running now. */
@Serializable
data class CurrentTransitionResponse(
    val mode: String,
    val volume: String,
    val eq: String,
    val filter: String,
    val effect: String,
)

@Serializable
sealed class TrackKeyResponse {
    abstract val identifier: String
    abstract val windowStartMs: Long
    abstract val windowEndMs: Long

    @Serializable
    @SerialName("estimated")
    data class Estimated(
        override val identifier: String,
        override val windowStartMs: Long,
        override val windowEndMs: Long,
        val key: String,
        val scale: String,
        val confidence: Float,
    ) : TrackKeyResponse()

    @Serializable
    @SerialName("unknown")
    data class Unknown(
        override val identifier: String,
        override val windowStartMs: Long,
        override val windowEndMs: Long,
        val reason: String,
    ) : TrackKeyResponse()
}

private fun GuildMixer.TrackKey.toResponse(): TrackKeyResponse {
    val start = analysis.windowStartMs
    val end = analysis.windowEndMs
    return when (val estimate = analysis.estimate) {
        is KeyEstimate.Unknown -> TrackKeyResponse.Unknown(identifier, start, end, estimate.reason)
        is KeyEstimate.Candidate -> TrackKeyResponse.Estimated(
            identifier, start, end,
            listOf("C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B")[estimate.pitchClass],
            when (estimate.mode) { KeyMode.MAJOR -> "major"; KeyMode.MINOR -> "minor" },
            estimate.confidence,
        )
    }
}

@Serializable
data class BeatmatchRequest(
    val guildId: String,
    val enabled: Boolean,
    val maxTempoChange: Float? = null,
    val minConfidence: Float? = null,
)

@Serializable
data class MixerState(
    /** Echoes the request guild id verbatim (string snowflake). */
    val guildId: String,
    val hasNext: Boolean,
    val overlayActive: Boolean,
    /** True while the internal silent carrier (`lavalink-mixer:idle-carrier`) keeps the filter chain alive for idle announcements. */
    val idleCarrierActive: Boolean,
    val crossfadeActive: Boolean,
    val crossfadeEnabled: Boolean,
    val crossfadeMs: Long,
    /** Fade shape of planned crossfades: `equalPower`, `linear`, or `sCurve`. */
    val crossfadeCurve: String,
    /** `simple` (timed fade) or `automix` (tempo/key/energy aware, with EQ, filter, and effects). */
    val crossfadeMode: String,
    /** Axes of the transition running now; null while none runs or when the fade is simple. */
    val currentTransition: CurrentTransitionResponse?,
    val duckLevel: Float,
    /** Wire protocol version of this plugin's control plane. */
    val protocolVersion: Int,
    /** Protocol state-machine name ("IDLE"|"PLAYING"|"ARMED"|"NO_NEXT"). */
    val state: String,
    /** Highest epoch the mixer has accepted (v2 protocol bookkeeping). */
    val lastKnownEpoch: Long,
    val normalizationEnabled: Boolean,
    val spatialEnabled: Boolean,
    val spatialIntensity: Float,
    /** Selected HRTF; `aura` is the built-in head model. */
    val spatialHrtf: String,
    /** False when `focus`, `vocal`, and `wide` keep the music's own tone and loudness. */
    val spatialTone: Boolean,
    val silenceEnabled: Boolean,
    val silenceThresholdDb: Float,
    val tailConfirmMs: Long,
    /** [leadMs, trailMs] of the queued track when already analyzed, else null. */
    val nextTrimMs: List<Long>?,
    /** Identifier of the queued next track (pending or ready), so clients can verify server-side ownership. */
    val nextTrackIdentifier: String?,
    val nextTrackTitle: String?,
    /** Silence-analysis progress of the queued next track: idle | pending | analyzing | ready. */
    val analysisState: String,
    /** Identifier of the armed overlay/overlap sub track, while the secondary decoder is in use. */
    val subTrackIdentifier: String?,
    /** False once the heartbeat probe proved the mixer filter never entered the running track's chain. */
    val mixerFilterActive: Boolean,
    /** Milliseconds until an armed overlap hands off; null when no crossfade is running. */
    val crossfadeHandoffInMs: Long?,
    /** Announcements (TTS/overlay) waiting for the secondary player, in queue order. */
    val announcementsQueued: Int,
    /** Applied gain of the currently playing main track (1 while unknown/disabled). */
    val currentTrackGain: Float,
    /** [currentTrackGain] in dB (negative = attenuated). */
    val currentTrackGainDb: Float,
    /** Analyzed gain of the queued next track; null while analysis is pending. */
    val nextTrackGain: Float?,
    /** [nextTrackGain] in dB. */
    val nextTrackGainDb: Float?,
    val keyDetectionEnabled: Boolean,
    val keyScanMs: Long,
    val currentTrackKey: TrackKeyResponse?,
    val nextTrackKey: TrackKeyResponse?,
    val adaptiveTransitionsSupported: Boolean,
    val currentTrackBpm: Float?,
    val currentTrackBpmIdentifier: String?,
    val transitionKind: String,
    val decisionReason: String?,
    /** Detected tempo (BPM) of the queued next track; null while detection is pending or disabled. */
    val nextTrackBpm: Float?,
    /** Track-relative beat-grid phase offset in milliseconds, when available. */
    val nextTrackPhaseMs: Long?,
    val nextTrackBpmConfidence: Float?,
)

/**
 * Control plane for the mixer plugin. All endpoints live under the /mixer
 * path prefix alongside the server's own routes.
 *
 * Note enabling audio output also requires the filters op once per guild:
 * `"pluginFilters": { "mixer": { "guildId": "<id>" } }`.
 */
@Service
@RestController
class MixerRestHandler(private val plugin: MixerPlugin) {

    @GetMapping("/mixer/info")
    fun info(): ResponseEntity<PluginInfoResponse> {
        val native = plugin.nativeInfo()
        return ResponseEntity.ok(
            PluginInfoResponse(
                protocolVersion = MixerVersion.PROTOCOL_VERSION,
                version = MixerVersion.version,
                incomingStartPositionSupported = true,
                outgoingEndPositionSupported = true,
                keyDetectionSupported = true,
                nativeLoaded = native.nativeLoaded,
                nativeAbiVersion = native.nativeAbiVersion,
                nativeFeatures = native.nativeFeatures,
                nativeFallbackReason = native.nativeFallbackReason,
            )
        )
    }

    @PostMapping("/mixer/queue/arm")
    fun arm(
        @org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key", required = false) idemKey: String?,
        @RequestBody body: ArmRequest,
    ): ResponseEntity<Any> {
        val key = idemKey ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Idempotency-Key header")
        val guildId = gid(body.guildId)
        val mixer = plugin.getOrCreate(guildId)
        val track = body.encodedTrack?.let {
            try {
                plugin.decodeTrack(it)
            } catch (e: Exception) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid encodedTrack: ${e.message}", e)
            }
        }
        return when (val res = mixer.arm(body.epoch, key, track, body.isEmpty, body.encodedTrack, body.preserveTransition, body.startPositionMs, body.outgoingEndPositionMs)) {
            is ArmResult.Success -> ResponseEntity.ok(mapOf("state" to res.state.name, "epoch" to res.epoch))
            is ArmResult.Duplicate -> ResponseEntity.ok(mapOf("duplicate" to true))
            is ArmResult.BadRequest -> ResponseEntity.badRequest().body(mapOf("error" to res.message))
            is ArmResult.Stale -> ResponseEntity.status(HttpStatus.CONFLICT).body(ConflictErrorResponse("STALE_EPOCH", res.lastKnown))
            is ArmResult.Superseded -> ResponseEntity.status(HttpStatus.CONFLICT).body(ConflictErrorResponse("SUPERSEDED", res.lastKnownEpoch))
            is ArmResult.PreResetArrival -> ResponseEntity.status(HttpStatus.CONFLICT).body(
                mapOf(
                    "error" to "PRE_RESET_ARRIVAL",
                    "windowOpenAt" to res.windowOpenAt,
                    "lastKnownEpoch" to res.lastKnownEpoch,
                )
            )
            is ArmResult.PayloadMismatch -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(mapOf("error" to "Payload mismatch for Idempotency-Key"))
        }
    }

    @PostMapping("/mixer/queue/invalidate")
    fun invalidate(
        @org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key", required = false) idemKey: String?,
        @RequestBody body: InvalidateRequest,
    ): ResponseEntity<Any> {
        val key = idemKey ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Idempotency-Key header")
        val guildId = gid(body.guildId)
        val mixer = plugin.getOrCreate(guildId)
        return when (val res = mixer.invalidate(body.epoch, key)) {
            is InvalidateResult.Success -> ResponseEntity.ok(mapOf("state" to res.state.name, "epoch" to res.epoch, "refiredNeedNext" to res.refiredNeedNext))
            is InvalidateResult.Duplicate -> ResponseEntity.ok(mapOf("duplicate" to true))
            is InvalidateResult.Stale -> ResponseEntity.status(HttpStatus.CONFLICT).body(ConflictErrorResponse("STALE_EPOCH", res.lastKnown))
            is InvalidateResult.PreResetArrival -> ResponseEntity.status(HttpStatus.CONFLICT).body(
                mapOf(
                    "error" to "PRE_RESET_ARRIVAL",
                    "windowOpenAt" to res.windowOpenAt,
                    "lastKnownEpoch" to res.lastKnownEpoch,
                )
            )
            is InvalidateResult.PayloadMismatch -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(mapOf("error" to "Payload mismatch for Idempotency-Key"))
        }
    }

    @PostMapping("/mixer/queue/override")
    fun override(
        @org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key", required = false) idemKey: String?,
        @RequestBody body: OverrideRequest,
    ): ResponseEntity<Any> {
        val key = idemKey ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Idempotency-Key header")
        val guildId = gid(body.guildId)
        val mixer = plugin.getOrCreate(guildId)
        val track = body.encodedTrack?.let {
            try {
                plugin.decodeTrack(it)
            } catch (e: Exception) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid encodedTrack: ${e.message}", e)
            }
        }
        return when (val res = mixer.override(body.epoch, key, body.action, track, body.encodedTrack)) {
            is OverrideResult.Success -> ResponseEntity.ok(mapOf("state" to res.state.name, "epoch" to res.epoch))
            is OverrideResult.Duplicate -> ResponseEntity.ok(mapOf("duplicate" to true))
            is OverrideResult.BadRequest -> ResponseEntity.badRequest().body(mapOf("error" to res.message))
            is OverrideResult.Stale -> ResponseEntity.status(HttpStatus.CONFLICT).body(ConflictErrorResponse("STALE_EPOCH", res.lastKnown))
            is OverrideResult.PreResetArrival -> ResponseEntity.status(HttpStatus.CONFLICT).body(
                mapOf(
                    "error" to "PRE_RESET_ARRIVAL",
                    "windowOpenAt" to res.windowOpenAt,
                    "lastKnownEpoch" to res.lastKnownEpoch,
                )
            )
            is OverrideResult.PayloadMismatch -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(mapOf("error" to "Payload mismatch for Idempotency-Key"))
        }
    }

    @PostMapping("/mixer/reset")
    fun reset(
        @org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key", required = false) idemKey: String?,
        @RequestBody body: ResetRequest,
    ): ResponseEntity<Any> {
        val key = idemKey ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Idempotency-Key header")
        val guildId = gid(body.guildId)
        val mixer = plugin.getOrCreate(guildId)
        return when (val res = mixer.reset(body.epoch, key, body.windowOpenGraceMs)) {
            is ResetResult.Success -> ResponseEntity.ok(mapOf<String, Any>("lastKnownEpoch" to res.lastKnownEpoch, "protocolVersion" to 2))
            is ResetResult.Duplicate -> ResponseEntity.ok(mapOf<String, Any>("lastKnownEpoch" to res.lastKnownEpoch, "protocolVersion" to 2, "duplicate" to true))
            is ResetResult.PayloadMismatch -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(mapOf("error" to "Payload mismatch for Idempotency-Key"))
        }
    }


    @PostMapping("/mixer/analyze")
    fun analyze(@RequestBody body: AnalyzeRequest): ResponseEntity<Map<String, Boolean>> {
        val guildId = gid(body.guildId)
        val track = try { plugin.decodeTrack(body.encodedTrack) }
        catch (e: Exception) { throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid encodedTrack", e) }
        return ResponseEntity.accepted().body(mapOf("accepted" to plugin.getOrCreate(guildId).requestPreanalysis(track)))
    }

    /** Names for `spatial.hrtf`: the built-in presets and the server's HRTF folder as it is now. */
    @GetMapping("/mixer/hrtfs")
    fun hrtfs(): ResponseEntity<HrtfListResponse> =
        ResponseEntity.ok(HrtfListResponse(plugin.hrtfs.list().map { HrtfEntry(it.name, it.source.wireName) }))

    @GetMapping("/mixer/state")
    fun state(@RequestParam guildId: Long): ResponseEntity<MixerState> {
        return stateById(guildId.toString(), guildId)
    }

    private fun stateById(raw: String, guildId: Long): ResponseEntity<MixerState> {
        val mixer = plugin.getOrCreate(guildId)
        val tempo = mixer.currentTempo()
        val transition = mixer.transitionStatus
        return ResponseEntity.ok(
            MixerState(
                guildId = raw,
                hasNext = mixer.hasNext(),
                overlayActive = mixer.isOverlayActive(),
                idleCarrierActive = mixer.isIdleCarrierActive(),
                crossfadeActive = mixer.isXfadeActive(),
                crossfadeEnabled = mixer.crossfadeEnabled,
                crossfadeMs = mixer.crossfadeMs,
                crossfadeCurve = mixer.crossfadeCurve.wireName,
                crossfadeMode = mixer.crossfadeMode.wireName,
                currentTransition = mixer.currentTransition()?.let {
                    CurrentTransitionResponse(it.mode, it.axes.volume.wireName, it.axes.eq.wireName, it.axes.filter.wireName, it.axes.effect.wireName)
                },
                duckLevel = mixer.duckLevel,
                protocolVersion = 2,
                state = mixer.playbackState.name,
                lastKnownEpoch = mixer.lastKnownEpoch,
                normalizationEnabled = mixer.normalizationEnabled,
                spatialEnabled = mixer.spatialEnabled,
                spatialIntensity = mixer.spatialIntensity,
                spatialHrtf = mixer.spatialHrtf,
                spatialTone = mixer.spatialTone,
                silenceEnabled = mixer.silenceSkipEnabled,
                silenceThresholdDb = mixer.silenceThresholdDb,
                tailConfirmMs = mixer.tailConfirmMs,
                nextTrimMs = mixer.peekNextTrim()?.let { listOf(it.leadMs, it.trailMs) },
                nextTrackIdentifier = mixer.nextTrackIdentifier(),
                nextTrackTitle = mixer.nextTrackTitle(),
                analysisState = mixer.analysisState(),
                subTrackIdentifier = mixer.subTrackIdentifier(),
                mixerFilterActive = mixer.mixerFilterActive(),
                crossfadeHandoffInMs = mixer.crossfadeHandoffInMs(),
                announcementsQueued = mixer.announcementQueueSize(),
                currentTrackGain = mixer.currentTrackGain(),
                currentTrackGainDb = gainToDb(mixer.currentTrackGain()),
                nextTrackGain = mixer.nextTrackGain(),
                nextTrackGainDb = mixer.nextTrackGain()?.let { gainToDb(it) },
                keyDetectionEnabled = mixer.keyDetectionEnabled,
                keyScanMs = mixer.keyScanMs,
                currentTrackKey = mixer.currentKey()?.toResponse(),
                nextTrackKey = mixer.peekNextKey()?.toResponse(),
                adaptiveTransitionsSupported = true,
                currentTrackBpm = tempo?.bpm,
                currentTrackBpmIdentifier = tempo?.identifier,
                transitionKind = transition.kind,
                decisionReason = transition.reason,
                nextTrackBpm = mixer.peekNextBeatGrid()?.bpm ?: mixer.peekNextBpm()?.bpm,
                nextTrackPhaseMs = mixer.peekNextBeatGrid()?.phaseMs ?: mixer.peekNextBpm()?.firstBeatMs,
                nextTrackBpmConfidence = mixer.peekNextBeatGrid()?.bpmConfidence ?: mixer.peekNextBpm()?.confidence,
            )
        )
    }

    /** Linear gain → dB (e.g. gain 0.5 = -6.0dB). */
    /** Floored at -120 dB: log10 of zero is -Infinity, which strict JSON cannot carry. */
    private fun gainToDb(gain: Float): Float = 20f * log10(gain.coerceAtLeast(MIN_REPORTED_GAIN))

    @PostMapping("/mixer/announce")
    fun announce(@RequestBody body: AnnounceRequest): ResponseEntity<AnnounceQueuedResponse> {
        requireTrackRef(body.identifier, body.encodedTrack)
        val guildId = gid(body.guildId)
        val mode = when (body.mode?.lowercase()) {
            null, "", "sequential" -> AnnounceMode.SEQUENTIAL
            "parallel" -> AnnounceMode.PARALLEL
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown announce mode '${body.mode}' (use 'sequential' or 'parallel')")
        }
        val channel = AnnounceChannel.from(body.channel)
        val (id, position) = plugin.announce(guildId, body.identifier, body.encodedTrack, body.duckLevel, mode, channel, body.gain)
        return ResponseEntity.accepted().body(
            AnnounceQueuedResponse(
                guildId = body.guildId,
                id = id,
                position = position,
                queueLength = plugin.find(guildId)?.announcementQueueSize() ?: position,
            )
        )
    }

    @DeleteMapping("/mixer/announce/queue")
    fun clearAnnounceQueue(@RequestParam guildId: Long): ResponseEntity<Map<String, Int>> {
        val mixer = plugin.find(guildId) ?: throw notFound(guildId)
        return ResponseEntity.ok(mapOf("cleared" to mixer.clearAnnouncements()))
    }

    @PostMapping("/mixer/announce/cancel")
    fun cancelAnnounce(@RequestBody body: AnnounceCancelRequest): ResponseEntity<Unit> {
        val guildId = gid(body.guildId)
        val mixer = plugin.find(guildId) ?: throw notFound(guildId)
        return if (mixer.cancelOverlay()) ResponseEntity.noContent().build()
        else throw ResponseStatusException(HttpStatus.NOT_FOUND, "No active overlay on guild $guildId")
    }

    /**
     * Partial update of the guild's settings: every field is optional and only what is present
     * changes. All values are checked before any is applied, so a bad value changes nothing.
     */
    @PatchMapping("/mixer/{guildId}")
    fun patch(@PathVariable guildId: String, @RequestBody body: MixerPatchRequest): ResponseEntity<MixerState> {
        val id = gid(guildId)
        val c = body.crossfade
        val n = body.normalization
        val si = body.silenceSkip
        val k = body.key
        val sp = body.spatial
        if (c == null && n == null && si == null && k == null && sp == null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Nothing to update (send crossfade, normalization, silenceSkip, key, or spatial)")
        }
        if ((c != null && c.enabled == null && c.durationMs == null && c.curve == null && c.mode == null) ||
            (n != null && n.enabled == null && n.targetLufs == null) ||
            (si != null && si.enabled == null && si.thresholdDb == null && si.minSoundMs == null &&
                si.headScanMs == null && si.tailScanMs == null && si.tailConfirmMs == null) ||
            (k != null && k.enabled == null && k.scanMs == null) ||
            (sp != null && sp.enabled == null && sp.intensity == null && sp.hrtf == null && sp.tone == null)
        ) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "A section was sent with no fields to update")
        }
        val curve = c?.curve?.let {
            RampCurve.fromWire(it) ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST, "Unknown crossfade curve '$it' (use 'equalPower', 'linear', or 'sCurve')",
            )
        }
        val mode = c?.mode?.let {
            CrossfadeMode.fromWire(it) ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST, "Unknown crossfade mode '$it' (use 'simple' or 'automix')",
            )
        }
        val hrtf = sp?.hrtf?.let {
            try { plugin.hrtfs.select(it) }
            catch (e: IllegalArgumentException) { throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message, e) }
        }
        val mixer = plugin.getOrCreate(id)
        if (c != null) {
            c.enabled?.let { mixer.crossfadeEnabled = it }
            c.durationMs?.let { mixer.crossfadeMs = it.coerceIn(500, 30000) }
            curve?.let { mixer.crossfadeCurve = it }
            mode?.let { mixer.crossfadeMode = it }
        }
        if (n != null) mixer.updateNormalization(n.enabled, n.targetLufs)
        if (si != null) {
            mixer.updateSilence(
                enabledOrNull = si.enabled,
                thresholdDb = si.thresholdDb,
                minSoundMs = si.minSoundMs,
                headScanMs = si.headScanMs,
                tailScanMs = si.tailScanMs,
                confirmMs = si.tailConfirmMs,
            )
        }
        if (k != null) mixer.updateKey(k.enabled, k.scanMs)
        if (sp != null) mixer.updateSpatial(sp.enabled, sp.intensity, hrtf, sp.tone)
        return stateById(guildId, id)
    }

    private fun notFound(guildId: Long) =
        ResponseStatusException(HttpStatus.NOT_FOUND, "No mixer state for guild $guildId (player never seen?)")

    private fun gid(raw: String): Long =
        raw.toLongOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid guildId: $raw")

    private fun requireTrackRef(identifier: String?, encodedTrack: String?) {
        if (identifier.isNullOrBlank() && encodedTrack.isNullOrBlank()) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide identifier or encodedTrack")
        }
    }

    companion object {
        private const val MIN_REPORTED_GAIN = 1e-6f
    }
}
