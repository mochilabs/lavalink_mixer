package io.github.mochilabs.mixer

data class CrossfadePlan(
    /** Point where the Mix Window (Zone 1) opens in the outgoing track. */
    val startMs: Long,
    /** Point where Zone 3 ends and mainPlayer hands off to Deck B (always <= effectiveEndMs). */
    val handoffMs: Long,
    val durationMs: Long,
    val beatMatched: Boolean = false,
    val rateRatio: Float = 1.0f,
    val incomingStartMs: Long = 0L,
    val fadeBeats: Int = 0,
    val targetBpm: Float = 0f,
    val fallbackReason: String? = null,
    /** Length of Zone 2 (A<->B overlap). */
    val overlapMs: Long = durationMs,
    val recoveryMs: Long = 0L,
    val transitionKind: String = if (beatMatched) "beat_matched" else "crossfade",
    val reason: String? = fallbackReason,
    /** Recipe this plan was derived from; null for plain crossfades. Travels with the plan so a re-plan can't swap it. */
    val recipe: TransitionRecipe? = null,
    /** Guild fade curve frozen at planning, so a settings change can't reshape a running fade. The recipe-less gain path uses it directly. */
    val curve: RampCurve = RampCurve.EQUAL_POWER,
    /** Why automix chose the recipe's axes, for logs and the overlapStart event; null outside automix. */
    val axesNote: AxesNote? = null,
    /** Start of Zone 2 (Deck B dequeue & beat-snap anchor) in the outgoing track. */
    val bStartMs: Long = startMs,
    /** End of Zone 2 (Deck A dry gain reaches 0) in the outgoing track. */
    val aEndMs: Long = (handoffMs - recoveryMs).coerceAtLeast(bStartMs),
    /** Outgoing grid beat/bar step (ms) for late-prefill forward beat shifting; 0 when unsynced. */
    val outStepMs: Double = 0.0,
) {
    val preLeadMs: Long get() = (bStartMs - startMs).coerceAtLeast(0L)
    val postTailMs: Long get() = (handoffMs - aEndMs).coerceAtLeast(0L)
}

/** Explanation and score of an automix axis choice. */
data class AxesNote(val reason: String, val score: Float)

/** Timing rules for silence-trimmed transitions. */
object TrimTransition {
    /** Never let an invalid measured tail move the content end before 0. */
    fun contentEnd(durationMs: Long, trailingSilenceMs: Long): Long =
        (durationMs - trailingSilenceMs.coerceAtLeast(0)).coerceAtLeast(0)

    /**
     * Fades across the final audible part of the track, not its trailing
     * silence. The handoff happens exactly at [contentEndMs].
     */
    fun crossfade(contentEndMs: Long, requestedMs: Long): CrossfadePlan? {
        if (contentEndMs <= 0 || requestedMs <= 0) return null
        val duration = minOf(contentEndMs, requestedMs)
        return CrossfadePlan(contentEndMs - duration, contentEndMs, duration)
    }
}
