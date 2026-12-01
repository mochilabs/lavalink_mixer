package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack

/**
 * Remembers the axes chosen for one track pair so that repeated polls during
 * the armed window do not reshuffle the transition. A cached choice is
 * re-checked against the current window and analysis before reuse, and
 * replaced when it no longer passes the gates or when analysis changed what is known about the pair
 * (planning runs on every poll, so the first one may happen before the tail grid exists).
 *
 * Owned by [GuildMixer]; every method must run under the guild lock.
 */
internal class AxisSelectionCache {
    /** Track identity, not equality: a reloaded clone of the same song is a different pair. */
    class Key(val outgoing: AudioTrack, val incoming: AudioTrack, val advanceSeq: Long) {
        override fun equals(other: Any?): Boolean =
            other is Key && other.outgoing === outgoing && other.incoming === incoming && other.advanceSeq == advanceSeq

        override fun hashCode(): Int =
            (System.identityHashCode(outgoing) * 31 + System.identityHashCode(incoming)) * 31 + advanceSeq.hashCode()
    }

    private var key: Key? = null
    private var value: AutomixAxisSelector.Selection? = null
    private var valueInputs: SelectorInputs? = null

    fun getOrSelectLocked(
        key: Key,
        ctx: SelectorInputs,
        history: AxisHistory,
        seed: Int,
    ): AutomixAxisSelector.Selection {
        val cached = value
        val seen = valueInputs
        if (this.key == key && cached != null && seen != null && seen.sameSituation(ctx) &&
            AutomixAxisSelector.eligible(cached.axes, ctx)
        ) {
            return cached
        }
        val fresh = AutomixAxisSelector.select(ctx, history, seed)
        this.key = key
        value = fresh
        valueInputs = ctx
        return fresh
    }

    fun clearLocked() {
        key = null
        value = null
        valueInputs = null
    }
}
