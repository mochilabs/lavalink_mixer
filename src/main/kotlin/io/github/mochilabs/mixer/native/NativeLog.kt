package io.github.mochilabs.mixer

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Admits one event per key and interval, counting what it holds back. Keys are throttled
 * separately, so a noisy problem never hides a different one.
 */
internal class LogThrottle(
    private val intervalMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val admittedAt: Long, val heldBack: Int)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Number of events held back since the last admitted one, or null to hold this one back too. */
    fun admit(key: String): Int? {
        val now = clock()
        var heldBack: Int? = null
        entries.compute(key) { _, previous ->
            if (previous == null || now - previous.admittedAt >= intervalMs) {
                heldBack = previous?.heldBack ?: 0
                Entry(now, 0)
            } else {
                Entry(previous.admittedAt, previous.heldBack + 1)
            }
        }
        return heldBack
    }

    fun clear() = entries.clear()
}

/**
 * The one logger for everything about the optional Rust library. Each warning says what failed,
 * why, and what is used instead. Runtime warnings are throttled because they can come from the
 * audio thread on every 20 ms chunk.
 */
internal object NativeLog {
    private const val THROTTLE_MS = 60_000L

    private val log = LoggerFactory.getLogger(NativeLog::class.java)
    private val throttle = LogThrottle(THROTTLE_MS)

    /** State changes that happen at most a few times per process. Never throttled. */
    fun info(message: String) = log.info("mixer_native: {}", message)

    fun warnOnce(message: String) = log.warn("mixer_native: {}", message)

    fun error(message: String) = log.error("mixer_native: {}", message)

    fun debug(cause: Throwable? = null, message: () -> String) {
        if (log.isDebugEnabled) log.debug("mixer_native: ${message()}", cause)
    }

    /** [key] names the operation, from a fixed set: it is the throttling unit and is kept forever. */
    fun warn(key: String, message: String, cause: Throwable? = null) {
        val heldBack = throttle.admit(key) ?: return
        val suffix = if (heldBack > 0) " ($heldBack more since the last warning)" else ""
        log.warn("mixer_native: $message$suffix", cause)
    }

    internal fun resetForTest() = throttle.clear()
}
