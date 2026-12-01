package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-guild home of the transition send effects. A recipe's effect (reverb, echo, noise riser, or tape stop) must outlive the
 * [MixerFilter] that started it: Lavaplayer builds a new filter chain for the incoming track at the
 * handoff, and the wet tail keeps ringing over that track. So the effect state lives here, in the
 * [GuildMixer], and every chain that wins feeder election reads and feeds it.
 *
 * Threading: [requestRelease], [setOwner] and [ensureAllocated] belong to the control side; everything
 * else, and all effect state, belongs to the audio thread. They meet only in [commandSeq] /
 * [pendingBits] / [pendingOwner]. Commands are OR-ed into a bit set so a burst of them cannot lose one.
 *
 * ```
 * IDLE ──recipe with effect──▶ ACTIVE ──recipe sample ≥ F, or recipe gone──▶ DRAINING ──tail done/silent──▶ IDLE
 * ACTIVE/DRAINING ──release command, or a foreign main track──▶ RELEASING (30 ms) ──▶ IDLE
 * ACTIVE/DRAINING/RELEASING ──new recipe with effect──▶ RELEASING ──▶ reset ──▶ ACTIVE
 * ```
 */
class TransitionEffectBus {
    enum class State { IDLE, ACTIVE, DRAINING, RELEASING }

    private val commandSeq = AtomicLong()
    private val pendingBits = AtomicInteger()
    @Volatile private var pendingOwner: AudioTrack? = null
    @Volatile private var allocated = false

    private var reverb: StereoReverb? = null
    private var echo: TempoSyncedEcho? = null
    private var noise: NoiseSweep? = null
    private var tape: TapeStop? = null

    // ---- audio-thread state ----
    private var lastSeq = 0L
    private var state = State.IDLE
    private var proc: TransitionEffectProcessor? = null
    private var attached: AudioTrack? = null
    private var owner: AudioTrack? = null
    private var pendingRecipe: TransitionRecipe? = null
    private var runningRecipe: TransitionRecipe? = null
    private var releaseLeft = 0
    private var silentRun = 0

    /** Wet output of the last [process] call, from index 0. Valid until the next call. */
    val wet: Array<FloatArray> = arrayOf(FloatArray(MAX_BLOCK), FloatArray(MAX_BLOCK))

    /** True when [process] would add nothing; lets [MixerFilter] keep its passthrough fast path. */
    @Volatile var isIdle: Boolean = true
        private set

    val stateForTest: State get() = state

    // ---- control side ----

    /** Creates the effect processors (about 1.1 MB) off the audio thread. Safe to call repeatedly. */
    @Synchronized
    fun ensureAllocated() {
        if (allocated) return
        reverb = StereoReverb()
        echo = TempoSyncedEcho()
        noise = NoiseSweep()
        tape = TapeStop()
        allocated = true
    }

    /** Fade the wet signal out over 30 ms and free the effect (stop, abort, seek, destroy). */
    fun requestRelease() = post(BIT_RELEASE)

    /** The track that takes over the main player at a handoff; the tail may keep ringing on it. */
    fun setOwner(track: AudioTrack) {
        pendingOwner = track
        post(BIT_OWNER)
    }

    /** Drop everything now, without a release ramp (tests, teardown). */
    fun requestReset() = post(BIT_RESET)

    private fun post(bit: Int) {
        pendingBits.getAndUpdate { it or bit }
        commandSeq.incrementAndGet()
    }

    // ---- audio thread ----

    /** Called when the feeder sees a different active recipe (or none). [currentTrack] is the main track now. */
    fun onRecipe(recipe: TransitionRecipe?, currentTrack: AudioTrack?) {
        consumeCommands()
        val wantsEffect = recipe?.effect != null && recipe.axes != null && allocated
        // A handoff chain re-reports the recipe the bus already runs; that must not restart the effect.
        if (wantsEffect && state != State.IDLE && (recipe === runningRecipe || recipe === pendingRecipe)) return
        if (wantsEffect) {
            if (state == State.IDLE) activate(recipe!!, currentTrack) else {
                pendingRecipe = recipe
                if (state != State.RELEASING) beginRelease()
            }
        } else if (state == State.ACTIVE) {
            startDrain()
        }
    }

    /**
     * Advances the effects by one block and leaves the wet signal in [wet]. [recipe]/[mainPre] are the
     * running automix recipe and the outgoing signal at send point (after EQ and normalization, before
     * the fader), or null when only the tail should run.
     */
    fun process(
        recipe: TransitionRecipe?, mainPre: Array<FloatArray>?, sampleFrom: Long, sampleTo: Long,
        len: Int, currentTrack: AudioTrack?,
    ) {
        require(len <= MAX_BLOCK) { "block of $len samples exceeds ${MAX_BLOCK}" }
        wet[0].fill(0f, 0, len)
        wet[1].fill(0f, 0, len)
        consumeCommands()
        if (state == State.IDLE) return
        val p = proc ?: return finishToIdle(currentTrack)
        if ((state == State.ACTIVE || state == State.DRAINING) && foreign(currentTrack)) beginRelease()
        when (state) {
            State.ACTIVE -> {
                if (recipe == null || mainPre == null || recipe.effect == null) {
                    startDrain()
                    drain(p, len, currentTrack)
                } else {
                    p.processAdd(
                        mainPre[0], mainPre[1],
                        recipe.effectSendAt(sampleFrom), recipe.effectSendAt(sampleTo), len, wet[0], wet[1],
                    )
                    if (sampleTo >= recipe.fadeSamples) startDrain()
                }
            }
            State.DRAINING -> drain(p, len, currentTrack)
            State.RELEASING -> release(p, len, currentTrack)
            State.IDLE -> Unit
        }
    }

    private fun drain(p: TransitionEffectProcessor, len: Int, currentTrack: AudioTrack?) {
        val peak = p.tailAdd(len, 1f, 1f, wet[0], wet[1])
        silentRun = if (peak < SILENT) silentRun + len else 0
        if (p.tailDone || silentRun >= SILENT_RUN) finishToIdle(currentTrack)
    }

    private fun release(p: TransitionEffectProcessor, len: Int, currentTrack: AudioTrack?) {
        val from = releaseLeft.toFloat() / RELEASE_SAMPLES
        releaseLeft = (releaseLeft - len).coerceAtLeast(0)
        val to = releaseLeft.toFloat() / RELEASE_SAMPLES
        p.tailAdd(len, from, to, wet[0], wet[1])
        if (releaseLeft == 0) finishToIdle(currentTrack)
    }

    private fun activate(recipe: TransitionRecipe, currentTrack: AudioTrack?) {
        val params = recipe.effect ?: return
        val next: TransitionEffectProcessor = when (params.type) {
            EffectType.REVERB -> reverb!!
            EffectType.ECHO -> echo!!
            EffectType.NOISE -> noise!!
            EffectType.TAPE_STOP -> tape!!
        }
        next.reset()
        next.configure(params)
        proc = next
        runningRecipe = recipe
        attached = currentTrack
        owner = null
        silentRun = 0
        state = State.ACTIVE
        isIdle = false
    }

    private fun startDrain() {
        proc?.beginTail()
        silentRun = 0
        state = State.DRAINING
    }

    private fun beginRelease() {
        if (state == State.ACTIVE) proc?.beginTail()
        releaseLeft = RELEASE_SAMPLES
        state = State.RELEASING
    }

    private fun finishToIdle(currentTrack: AudioTrack?) {
        proc?.reset()
        proc = null
        runningRecipe = null
        attached = null
        owner = null
        val next = pendingRecipe
        pendingRecipe = null
        state = State.IDLE
        isIdle = true
        if (next != null && allocated) activate(next, currentTrack)
    }

    /** The main track is neither the one the effect started on nor the handoff target. */
    private fun foreign(current: AudioTrack?): Boolean {
        if (current == null) return false
        if (attached == null && owner == null) return false
        return current !== attached && current !== owner
    }

    private fun consumeCommands() {
        val seq = commandSeq.get()
        if (seq == lastSeq) return
        lastSeq = seq
        val bits = pendingBits.getAndSet(0)
        if (bits and BIT_OWNER != 0) owner = pendingOwner
        if (bits and BIT_RESET != 0) {
            pendingRecipe = null
            finishToIdle(null)
            return
        }
        if (bits and BIT_RELEASE != 0) {
            pendingRecipe = null
            if (state == State.ACTIVE || state == State.DRAINING) beginRelease()
            return
        }
    }

    companion object {
        /** Largest block [process] accepts; callers split longer chunks. */
        const val MAX_BLOCK = 4096
        private const val BIT_RESET = 1
        private const val BIT_OWNER = 2
        private const val BIT_RELEASE = 4
        private const val RELEASE_SAMPLES = 1440 // 30 ms
        private const val SILENT = 0.001f // -60 dBFS
        private const val SILENT_RUN = 4800 // 100 ms
    }
}
