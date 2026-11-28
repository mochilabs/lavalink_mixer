package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the lock-free voice path: [GuildMixer.advance] and
 * [GuildMixer.noteSubOutput] must follow the equal-power curve and stay
 * race-free under concurrent control-plane writes, otherwise a stalled
 * voice thread surfaces as a false TrackStuck on a healthy main track.
 */
class XfadeVoicePathTest {
    @Test
    fun `complete PCM filter forwards overlap audio while control lock is held`() {
        val m = mixer()
        m.beginXfadeForTest(48000)
        m.siphon.push(Array(2) { FloatArray(960) { 0.2f } }, 0, 960)
        val delivered = CountDownLatch(1)
        val downstream = object : FloatPcmAudioFilter {
            override fun process(input: Array<FloatArray>, offset: Int, length: Int) { delivered.countDown() }
            override fun seekPerformed(requestedTime: Long, providedTime: Long) = Unit
            override fun flush() = Unit
            override fun close() = Unit
        }
        val filter = m.newFilter(downstream)
        val controlLock = GuildMixer::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(m)
        val pool = Executors.newSingleThreadExecutor()
        try {
            synchronized(controlLock) {
                pool.submit { filter.process(Array(2) { FloatArray(960) { 0.1f } }, 0, 960) }
                assertTrue(delivered.await(1, TimeUnit.SECONDS), "PCM output waited for the control lock")
            }
        } finally {
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            m.destroy()
        }
    }

    private fun mixer(): GuildMixer {
        val manager = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(AudioPlayerManager::class.java),
        ) { _, _, _ -> throw UnsupportedOperationException("not needed") } as AudioPlayerManager
        return GuildMixer(123L, manager, MixerConfig(), java.util.concurrent.Executor { it.run() })
    }

    @Test
    fun `advance follows equal power curve`() {
        val m = mixer()
        val total = 48_000
        m.beginXfadeForTest(total)

        var gains = m.advance(24_000, 1L)
        val t = 0.5f
        assertEquals(cos(t * PI.toFloat() / 2f), gains.main, 1e-5f)
        assertEquals(sin(t * PI.toFloat() / 2f), gains.sub, 1e-5f)

        gains = m.advance(24_000, 1L)
        assertEquals(0f, gains.main, 1e-5f)
        assertEquals(1f, gains.sub, 1e-5f)

        // Overshooting clamps instead of wrapping.
        gains = m.advance(1_000, 1L)
        assertEquals(0f, gains.main, 1e-5f)
        assertEquals(1f, gains.sub, 1e-5f)
    }

    @Test
    fun `advance follows the selected s curve`() {
        val m = mixer()
        m.beginXfadeForTest(48_000, RampCurve.S_CURVE)

        // Smoothstep at a quarter of the fade: 3(0.25)^2 - 2(0.25)^3 = 0.15625.
        var gains = m.advance(12_000, 1L)
        assertEquals(1f - 0.15625f, gains.main, 1e-5f)
        assertEquals(0.15625f, gains.sub, 1e-5f)

        gains = m.advance(12_000, 1L)
        assertEquals(0.5f, gains.main, 1e-5f)
        assertEquals(0.5f, gains.sub, 1e-5f)
        m.destroy()
    }

    @Test
    fun `sub output counted only while overlap active`() {
        val m = mixer()
        m.noteSubOutput(100)
        assertEquals(0L, m.subOutputSamplesForTest())

        m.beginXfadeForTest(48_000)
        m.noteSubOutput(100)
        m.noteSubOutput(0)
        m.noteSubOutput(-5)
        assertEquals(100L, m.subOutputSamplesForTest())

        m.endXfadeForTest()
        m.noteSubOutput(100)
        assertEquals(100L, m.subOutputSamplesForTest())
    }

    @Test
    fun `concurrent advance and control writes stay consistent`() {
        val m = mixer()
        m.beginXfadeForTest(48_000)
        val threads = 8
        val latch = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(threads) { i ->
            pool.execute {
                try {
                    repeat(5_000) { n ->
                        if ((n + i) % 997 == 0) m.beginXfadeForTest(48_000)
                        val g = m.advance(96, 1L)
                        // cos(pi/2) is -4.37e-8 in float; downstream clamps to [-1, 1].
                        check(g.main in -1e-6f..1.000001f && g.sub in -1e-6f..1.000001f) {
                            "gains out of range: $g"
                        }
                        m.noteSubOutput(96)
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS), "worker threads did not finish")
        pool.shutdownNow()
        assertTrue(failures.isEmpty(), "voice path threw: ${failures.firstOrNull()}")
        assertTrue(m.subOutputSamplesForTest() >= 0L)
    }
}
