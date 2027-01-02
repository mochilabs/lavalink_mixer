package io.github.mochilabs.mixer

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free, zero-allocation owner for an opaque Rust heap pointer (`jlong`).
 *
 * Combines an [AtomicLong] pointer (cleared once via `getAndSet(0L)`) with an
 * [AtomicInteger] packing `CLOSED` (bit 31) and active `inFlight` call count
 * (bits 0..30). This prevents both double-free and use-after-free when a
 * control thread calls [close] while an audio thread is inside [withHandle].
 */
class NativeHandle(
    ptr: Long,
    private val destructor: (Long) -> Unit,
) : AutoCloseable {
    init {
        require(ptr != 0L) { "NativeHandle pointer must be non-zero" }
    }

    private val handle = AtomicLong(ptr)
    private val state = AtomicInteger(0)

    val isClosed: Boolean
        get() = (state.get() and CLOSED_BIT) != 0

    /**
     * Runs [block] with the live native pointer while keeping it pinned against
     * concurrent [close]. Returns [closedResult] immediately if already closed.
     */
    inline fun <R> withHandle(closedResult: R, block: (Long) -> R): R {
        if (!acquire()) return closedResult
        return try {
            val ptr = pointerOrZero()
            if (ptr == 0L) closedResult else block(ptr)
        } finally {
            release()
        }
    }

    @PublishedApi
    internal fun acquire(): Boolean {
        while (true) {
            val cur = state.get()
            if ((cur and CLOSED_BIT) != 0) return false
            val count = cur and COUNT_MASK
            if (count == COUNT_MASK) return false
            if (state.compareAndSet(cur, cur + 1)) return true
        }
    }

    @PublishedApi
    internal fun pointerOrZero(): Long = handle.get()

    @PublishedApi
    internal fun release() {
        while (true) {
            val cur = state.get()
            val count = cur and COUNT_MASK
            if (count == 0) return
            val next = cur - 1
            if (state.compareAndSet(cur, next)) {
                if ((next and CLOSED_BIT) != 0 && (next and COUNT_MASK) == 0) {
                    freeOnce()
                }
                return
            }
        }
    }

    /**
     * Marks this handle closed and invokes [destructor] exactly once—either
     * immediately if no call is in flight, or from the last exiting [withHandle].
     */
    override fun close() {
        while (true) {
            val cur = state.get()
            if ((cur and CLOSED_BIT) != 0) return
            val next = cur or CLOSED_BIT
            if (state.compareAndSet(cur, next)) {
                if ((next and COUNT_MASK) == 0) {
                    freeOnce()
                }
                return
            }
        }
    }

    private fun freeOnce() {
        val ptr = handle.getAndSet(0L)
        if (ptr != 0L) {
            destructor(ptr)
        }
    }

    companion object {
        private const val CLOSED_BIT = Int.MIN_VALUE
        private const val COUNT_MASK = 0x7FFF_FFFF
    }
}
