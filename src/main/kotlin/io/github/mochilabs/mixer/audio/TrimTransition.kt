package io.github.mochilabs.mixer

data class CrossfadePlan(
    /** Point where the fade begins in the outgoing track. */
    val startMs: Long,
    /** Point where the outgoing track's audible content ends. */
    val handoffMs: Long,
    val durationMs: Long,
    val beatMatched: Boolean = false,
    val rateRatio: Float = 1.0f,
    val incomingStartMs: Long = 0L,
    val fadeBeats: Int = 0,
    val targetBpm: Float = 0f,
    val fallbackReason: String? = null,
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
)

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
