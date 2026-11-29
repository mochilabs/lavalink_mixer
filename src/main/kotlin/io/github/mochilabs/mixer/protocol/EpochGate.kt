package io.github.mochilabs.mixer

import org.slf4j.LoggerFactory

/**
 * Pure idempotency and epoch/window gate for the v2 control plane.
 *
 * Callers must hold [GuildMixer]'s lock when mutating via [checkAndRecord] or
 * [recordReset].
 */
internal class EpochGate(
    private val guildId: Long,
) {
    @Volatile var lastKnownEpoch: Long = 0L
        private set

    @Volatile var windowOpenAt: Long = 0L
        private set

    private val recentRequestIds = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 64
    }

    fun peek(idemKey: String, fingerprint: String): GateResult? {
        val prev = recentRequestIds[idemKey] ?: return null
        return if (prev == fingerprint) GateResult.Duplicate else GateResult.PayloadMismatch
    }

    fun checkAndRecord(epoch: Long, idemKey: String, fingerprint: String): GateResult {
        val prev = recentRequestIds[idemKey]
        if (prev != null) {
            return if (prev == fingerprint) GateResult.Duplicate else GateResult.PayloadMismatch
        }
        val now = System.currentTimeMillis()
        if (now < windowOpenAt) return GateResult.PreResetArrival(windowOpenAt, lastKnownEpoch)
        if (epoch < lastKnownEpoch) return GateResult.Stale(lastKnownEpoch)
        recentRequestIds[idemKey] = fingerprint
        lastKnownEpoch = epoch
        return GateResult.Ok
    }

    fun recordReset(epoch: Long, idemKey: String, windowOpenGraceMs: Long): ResetResult {
        val fp = "reset|$epoch"
        val prev = recentRequestIds[idemKey]
        if (prev != null) {
            return if (prev == fp) ResetResult.Duplicate(lastKnownEpoch) else ResetResult.PayloadMismatch
        }
        if (epoch < lastKnownEpoch) {
            log.warn(
                "reset epoch {} < lastKnown {} on guild {}; keeping {}",
                epoch,
                lastKnownEpoch,
                guildId,
                lastKnownEpoch,
            )
        }
        lastKnownEpoch = maxOf(lastKnownEpoch, epoch)
        recentRequestIds.clear()
        recentRequestIds[idemKey] = fp
        // Capped: an unbounded grace locks every control command out until the next reset,
        // and Long.MAX_VALUE would overflow into a negative time that disables the window.
        windowOpenAt = if (windowOpenGraceMs > 0) {
            System.currentTimeMillis() + windowOpenGraceMs.coerceAtMost(MAX_WINDOW_OPEN_GRACE_MS)
        } else 0L
        return ResetResult.Success(lastKnownEpoch)
    }

    companion object {
        /** Upper bound for a reset's `windowOpenGraceMs`. */
        const val MAX_WINDOW_OPEN_GRACE_MS = 60_000L
        private val log = LoggerFactory.getLogger(EpochGate::class.java)
    }
}
