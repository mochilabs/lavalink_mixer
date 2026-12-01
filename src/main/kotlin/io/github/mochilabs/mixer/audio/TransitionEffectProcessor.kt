package io.github.mochilabs.mixer

/**
 * A send effect for automix transitions (reverb, tempo-synced echo, noise riser, or tape stop).
 *
 * Every method runs on the audio thread and must not allocate, lock, or box:
 * all buffers belong to the implementation and are created in its constructor,
 * which the effect bus calls once from the control thread.
 *
 * Output is always added to [outL]/[outR] from index 0, never overwritten, so
 * the bus can stack the wet signal on top of the mix.
 */
interface TransitionEffectProcessor {
    /** Applies [p]. Call [reset] first when the effect was already ringing. */
    fun configure(p: EffectParams)

    /**
     * Feeds `in * send` (send ramps linearly from [sendFrom] to [sendTo] over [len] samples),
     * adds the wet output to [outL]/[outR], and returns the peak of what was added.
     */
    fun processAdd(
        inL: FloatArray, inR: FloatArray, sendFrom: Float, sendTo: Float, len: Int,
        outL: FloatArray, outR: FloatArray,
    ): Float

    /**
     * Runs the effect with no input and adds its ringing tail, scaled by a gain that ramps
     * from [gainFrom] to [gainTo] over [len] samples. Returns the peak of what was added.
     */
    fun tailAdd(len: Int, gainFrom: Float, gainTo: Float, outL: FloatArray, outR: FloatArray): Float

    /** Marks the start of the drain; [tailAdd] counts [EffectParams.tailMaxSamples] from here. */
    fun beginTail()

    /** True once the tail has passed its bound and [tailAdd] only adds silence. */
    val tailDone: Boolean

    /** Clears all delay lines and filter state. */
    fun reset()
}

/** Shared bookkeeping for the bounded tail: 0.5 s linear release at the end, zero after the bound. */
internal class TailClock {
    private var max = 0
    private var elapsed = 0

    fun configure(maxSamples: Int) {
        max = maxSamples.coerceAtLeast(1)
        elapsed = 0
    }

    fun begin() {
        elapsed = 0
    }

    val done: Boolean get() = elapsed >= max

    /** Release gain at tail sample [at]. */
    fun gainAt(at: Int): Float {
        if (at >= max) return 0f
        val releaseStart = max - RELEASE_SAMPLES
        return if (at <= releaseStart) 1f else (max - at).toFloat() / RELEASE_SAMPLES.toFloat()
    }

    fun advance(n: Int) {
        elapsed = (elapsed.toLong() + n).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    val position: Int get() = elapsed

    companion object {
        const val RELEASE_SAMPLES = 24_000
    }
}
