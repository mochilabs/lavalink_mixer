package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Crossover3BandLR4Test {
    private val n = 48_000

    private fun tone(freq: Double) = FloatArray(n) { sin(2.0 * PI * freq * it / 48000.0).toFloat() }

    private fun rmsDb(x: FloatArray, from: Int = 9_600): Double {
        var sum = 0.0
        for (i in from until x.size) sum += x[i].toDouble() * x[i]
        return 10.0 * log10(sum / (x.size - from) + 1e-30)
    }

    private class Bands(val low: FloatArray, val mid: FloatArray, val high: FloatArray)

    private fun split(freq: Double): Pair<FloatArray, Bands> {
        val x = tone(freq)
        val b = Bands(FloatArray(n), FloatArray(n), FloatArray(n))
        Crossover3BandLR4().process(x, 0, n, b.low, b.mid, b.high)
        return x to b
    }

    @Test
    fun `three bands add back to the input level at every frequency`() {
        for (f in doubleArrayOf(40.0, 100.0, 200.0, 250.0, 400.0, 1000.0, 2000.0, 2500.0, 4000.0, 8000.0, 15000.0)) {
            val (x, b) = split(f)
            val sum = FloatArray(n) { b.low[it] + b.mid[it] + b.high[it] }
            assertEquals(rmsDb(x), rmsDb(sum), 0.1, "sum level at $f Hz")
        }
    }

    @Test
    fun `each crossover sits at minus six dB`() {
        val (x250, b250) = split(250.0)
        assertEquals(rmsDb(x250) - 6.0, rmsDb(b250.low), 0.6)
        assertEquals(rmsDb(x250) - 6.0, rmsDb(b250.mid), 0.6)
        val (x2500, b2500) = split(2500.0)
        assertEquals(rmsDb(x2500) - 6.0, rmsDb(b2500.mid), 0.6)
        assertEquals(rmsDb(x2500) - 6.0, rmsDb(b2500.high), 0.6)
    }

    @Test
    fun `bands reject the other bands by at least 20 dB`() {
        val (xl, bl) = split(60.0)
        assertTrue(rmsDb(bl.mid) < rmsDb(xl) - 20.0 && rmsDb(bl.high) < rmsDb(xl) - 20.0)
        val (xm, bm) = split(800.0)
        assertTrue(rmsDb(bm.low) < rmsDb(xm) - 20.0 && rmsDb(bm.high) < rmsDb(xm) - 20.0)
        val (xh, bh) = split(10_000.0)
        assertTrue(rmsDb(bh.low) < rmsDb(xh) - 20.0 && rmsDb(bh.mid) < rmsDb(xh) - 20.0)
    }

    @Test
    fun `chunked processing equals one pass and honors the input offset`() {
        val x = FloatArray(5000) { sin(it * 0.07f) + 0.3f * sin(it * 0.9f) }
        val whole = Bands(FloatArray(4000), FloatArray(4000), FloatArray(4000))
        Crossover3BandLR4().process(x, 1000, 4000, whole.low, whole.mid, whole.high)
        val chunked = Bands(FloatArray(4000), FloatArray(4000), FloatArray(4000))
        val c = Crossover3BandLR4()
        val lo = FloatArray(960); val mi = FloatArray(960); val hi = FloatArray(960)
        var pos = 0
        while (pos < 4000) {
            val len = minOf(960, 4000 - pos)
            c.process(x, 1000 + pos, len, lo, mi, hi)
            lo.copyInto(chunked.low, pos, 0, len); mi.copyInto(chunked.mid, pos, 0, len); hi.copyInto(chunked.high, pos, 0, len)
            pos += len
        }
        for (i in 0 until 4000) {
            assertEquals(whole.low[i], chunked.low[i], 1e-5f)
            assertEquals(whole.mid[i], chunked.mid[i], 1e-5f)
            assertEquals(whole.high[i], chunked.high[i], 1e-5f)
        }
    }

    @Test
    fun `pre roll makes the first chunk continuous with an already running filter`() {
        val x = FloatArray(12_000) { 0.5f * sin(it * 0.03f) + 0.2f * sin(it * 0.5f) }
        val warm = Crossover3BandLR4()
        val sink = Bands(FloatArray(12_000), FloatArray(12_000), FloatArray(12_000))
        warm.process(x, 0, 12_000, sink.low, sink.mid, sink.high)
        val reference = Bands(FloatArray(2000), FloatArray(2000), FloatArray(2000))
        // Continue the warm filter on a fresh chunk.
        val next = FloatArray(2000) { 0.5f * sin((it + 12_000) * 0.03f) + 0.2f * sin((it + 12_000) * 0.5f) }
        warm.process(next, 0, 2000, reference.low, reference.mid, reference.high)
        val cold = Crossover3BandLR4()
        cold.preRoll(x.copyOfRange(12_000 - 4800, 12_000), 4800)
        val got = Bands(FloatArray(2000), FloatArray(2000), FloatArray(2000))
        cold.process(next, 0, 2000, got.low, got.mid, got.high)
        for (i in 0 until 2000) {
            assertEquals(reference.mid[i], got.mid[i], 2e-3f)
            assertEquals(reference.high[i], got.high[i], 2e-3f)
            assertEquals(reference.low[i], got.low[i], 2e-3f)
        }
    }

    @Test
    fun `reset clears filter state`() {
        val c = Crossover3BandLR4()
        val x = FloatArray(960) { 1f }
        val a = Bands(FloatArray(960), FloatArray(960), FloatArray(960))
        c.process(x, 0, 960, a.low, a.mid, a.high)
        c.reset()
        val b = Bands(FloatArray(960), FloatArray(960), FloatArray(960))
        c.process(x, 0, 960, b.low, b.mid, b.high)
        for (i in 0 until 960) assertEquals(a.low[i], b.low[i], 0f)
    }

    @Test
    fun `processing does not allocate`() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val c = Crossover3BandLR4()
        val x = FloatArray(960) { sin(it * 0.1f) }
        val lo = FloatArray(960); val mi = FloatArray(960); val hi = FloatArray(960)
        repeat(2000) { c.process(x, 0, 960, lo, mi, hi) } // warm up
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        repeat(500) { c.process(x, 0, 960, lo, mi, hi) }
        val after = bean.getThreadAllocatedBytes(id)
        assertTrue(after - before <= 512, "allocated ${after - before} bytes")
        assertTrue(abs(lo[10]) < 10f && sqrt(mi[10] * mi[10]) < 10f)
    }
}
