package io.github.mochilabs.mixer

import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeHandleTest {
    @Test
    fun `10000 sequential create-use-close cycles free each handle exactly once`() {
        val frees = AtomicInteger(0)
        for (i in 1L..10_000L) {
            val handle = NativeHandle(i) { frees.incrementAndGet() }
            val seen = handle.withHandle(-1L) { it * 2L }
            assertEquals(i * 2L, seen)
            handle.close()
            handle.close() // idempotent
            assertTrue(handle.isClosed)
            assertEquals(-1L, handle.withHandle(-1L) { it })
        }
        assertEquals(10_000, frees.get())
    }

    @Test
    fun `concurrent withHandle and close never double-free or use-after-free`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(500) { iter ->
                val freed = AtomicBoolean(false)
                val freeCount = AtomicInteger(0)
                val uafDetected = AtomicBoolean(false)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val inFlight = AtomicInteger(0)
                val maxFreeWhileInFlight = AtomicInteger(0)
                val handle = NativeHandle(iter + 1L) {
                    freeCount.incrementAndGet()
                    freed.set(true)
                    if (inFlight.get() > 0) {
                        maxFreeWhileInFlight.set(inFlight.get())
                    }
                }

                // Thread pinned inside withHandle while close() arrives concurrently.
                val reader = pool.submit {
                    val result = handle.withHandle(-1) {
                        val active = inFlight.incrementAndGet()
                        entered.countDown()
                        try {
                            release.await(2, TimeUnit.SECONDS)
                            if (freed.get()) uafDetected.set(true)
                            active
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                    assertTrue(result >= 1)
                }

                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val closeDone = CountDownLatch(4)
                val closers = (1..4).map {
                    pool.submit {
                        try {
                            handle.close()
                        } finally {
                            closeDone.countDown()
                        }
                    }
                }
                // Wait deterministically for all close() calls to mark CLOSED_BIT while reader is pinned.
                assertTrue(closeDone.await(2, TimeUnit.SECONDS))
                assertTrue(handle.isClosed)
                assertEquals(0, freeCount.get(), "destructor must wait for in-flight call")
                assertEquals(-1, handle.withHandle(-1) { 1 }, "new callers must be rejected after close")
                release.countDown()

                reader.get(2, TimeUnit.SECONDS)
                closers.forEach { it.get(2, TimeUnit.SECONDS) }

                assertEquals(1, freeCount.get(), "destructor must run exactly once")
                assertFalse(uafDetected.get(), "use-after-free detected")
                assertEquals(0, maxFreeWhileInFlight.get(), "destructor ran while caller was active")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `high-contention racing readers and closers stay strictly safe`() {
        val pool = Executors.newFixedThreadPool(8)
        val totalFrees = AtomicInteger(0)
        val totalCalls = AtomicLong(0)
        try {
            repeat(200) { iter ->
                val freeCount = AtomicInteger(0)
                val alive = AtomicBoolean(true)
                val uaf = AtomicBoolean(false)
                val handle = NativeHandle(iter + 100L) {
                    freeCount.incrementAndGet()
                    totalFrees.incrementAndGet()
                    alive.set(false)
                }
                val start = CountDownLatch(1)
                val futures = (0 until 6).map { idx ->
                    pool.submit {
                        start.await()
                        if (idx < 4) {
                            repeat(200) {
                                handle.withHandle(Unit) {
                                    if (!alive.get()) uaf.set(true)
                                    totalCalls.incrementAndGet()
                                }
                            }
                        } else {
                            Thread.yield()
                            handle.close()
                        }
                    }
                }
                start.countDown()
                futures.forEach { it.get(5, TimeUnit.SECONDS) }
                handle.close()
                assertEquals(1, freeCount.get())
                assertFalse(uaf.get())
            }
            assertEquals(200, totalFrees.get())
            assertTrue(totalCalls.get() >= 0)
        } finally {
            pool.shutdownNow()
        }
    }
}
