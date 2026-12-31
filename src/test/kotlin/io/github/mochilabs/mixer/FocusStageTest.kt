package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FocusStageTest {
    private val chunk = 960

    private fun noise(seed: Int, n: Int, amp: Float): FloatArray {
        val r = java.util.Random(seed.toLong())
        return FloatArray(n) { (r.nextGaussian() * amp).toFloat() }
    }

    private fun tone(hz: Double, n: Int, amp: Float) = FloatArray(n) { amp * sin(2 * PI * hz * it / 48_000).toFloat() }

    private fun power(x: FloatArray, from: Int, to: Int = x.size): Double {
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return s / (to - from)
    }

    private fun db(a: Double, b: Double) = 10 * log10(a / b)

    /** Level of one frequency. */
    private fun level(x: FloatArray, hz: Double, from: Int): Double {
        var re = 0.0; var im = 0.0
        for (i in from until x.size) { re += x[i] * sin(2 * PI * hz * i / 48_000); im += x[i] * kotlin.math.cos(2 * PI * hz * i / 48_000) }
        return re * re + im * im
    }

    private fun run(p: SpatialProcessor, l: FloatArray, r: FloatArray) {
        for (at in l.indices step chunk) p.process(arrayOf(l, r), at, minOf(chunk, l.size - at), null)
    }

    private fun each(block: (FocusPreset, Boolean) -> Unit) {
        for (preset in FocusPreset.entries) for (tone in listOf(true, false)) block(preset, tone)
    }

    /** A centered part plus something different on each side, like a pop mix. */
    private fun mix(n: Int, amp: Float): Pair<FloatArray, FloatArray> {
        val center = noise(1, n, amp)
        val l = noise(2, n, amp * 0.4f)
        val r = noise(3, n, amp * 0.4f)
        return FloatArray(n) { center[it] + l[it] } to FloatArray(n) { center[it] + r[it] }
    }

    @Test
    fun `centered sound stays centered and the sides grow`() = each { preset, tone ->
        val n = 48_000 * 4
        val (l, r) = mix(n, 0.05f)
        fun width(a: FloatArray, b: FloatArray) = power(FloatArray(n) { (a[it] - b[it]) / 2 }, n / 2) / (power(a, n / 2) + power(b, n / 2))
        val before = width(l, r)
        run(SpatialProcessor(true, 0.7f, preset, tone), l, r)
        // vocal lifts the center too, so the sides gain less on it.
        assertTrue(db(width(l, r), before) > if (preset == FocusPreset.VOCAL) 0.3 else 1.5, "$preset tone $tone: ${db(width(l, r), before)} dB wider")
        assertEquals(0.0, db(power(l, n / 2), power(r, n / 2)), 0.5, "$preset balance")

        val mono = noise(4, n, 0.05f)
        val a = mono.copyOf()
        val b = mono.copyOf()
        run(SpatialProcessor(true, 0.7f, preset, tone), a, b)
        // wide adds the most room on purpose.
        assertTrue(width(a, b) < if (preset == FocusPreset.WIDE) 0.05 else 0.03, "$preset spreads mono by ${width(a, b)}")
    }

    @Test
    fun `a panned instrument moves out and the one in the middle does not`() = each { preset, tone ->
        val n = 48_000 * 3
        val middle = tone(1000.0, n, 0.1f)
        val left = tone(3000.0, n, 0.1f)
        val l = FloatArray(n) { middle[it] + 0.9f * left[it] }
        val r = FloatArray(n) { middle[it] + 0.45f * left[it] }
        run(SpatialProcessor(true, 0.7f, preset, tone), l, r)
        fun lean(hz: Double) = db(level(l, hz, n / 2), level(r, hz, n / 2))
        assertTrue(lean(3000.0) > 9, "$preset tone $tone: left instrument leans ${lean(3000.0)} dB, was 6")
        // Reflections interfere with a pure tone a little differently at each ear.
        assertEquals(0.0, lean(1000.0), if (preset == FocusPreset.WIDE) 3.5 else 2.5, "$preset middle")
    }

    @Test
    fun `without tone the loudness and the bass stay, with tone it gets louder`() {
        val n = 48_000 * 12
        for (preset in FocusPreset.entries) for (amp in listOf(0.01f, 0.05f)) {
            val (inL, inR) = mix(n, amp)
            fun change(tone: Boolean): Double {
                val l = inL.copyOf()
                val r = inR.copyOf()
                run(SpatialProcessor(true, 0.7f, preset, tone), l, r)
                return db(power(l, n * 2 / 3) + power(r, n * 2 / 3), power(inL, n * 2 / 3) + power(inR, n * 2 / 3))
            }
            assertEquals(0.0, change(false), 1.0, "$preset at $amp")
            assertEquals(preset.liftDb.toDouble(), change(true), 1.0, "$preset with tone at $amp")
        }
    }

    @Test
    fun `loud masters stay below the limit without distortion`() = each { preset, tone ->
        val n = 48_000 * 10
        val l = FloatArray(n) { 0.6f * sin(2 * PI * 220 * it / 48_000).toFloat() + 0.55f * sin(2 * PI * 1900 * it / 48_000).toFloat() }
        val r = l.copyOf()
        run(SpatialProcessor(true, 0.7f, preset, tone), l, r)
        var peak = 0f
        for (i in n / 2 until n) peak = max(peak, max(abs(l[i]), abs(r[i])))
        assertTrue(peak <= LookAheadLimiter.CEILING + 0.01f, "$preset tone $tone peaks at $peak")
        val clean = level(l, 220.0, n / 2) + level(l, 1900.0, n / 2)
        val strange = level(l, 660.0, n / 2) + level(l, 2340.0, n / 2) + level(l, 5700.0, n / 2)
        assertTrue(db(strange, clean) < -30, "$preset tone $tone distorts at ${db(strange, clean)} dB")
    }

    @Test
    fun `limiter turns down before a peak arrives and stays exact below the ceiling`() {
        val limiter = LookAheadLimiter()
        val n = 512 * 40
        val x = tone(300.0, n, 0.5f)
        for (i in 9000 until 11_400) x[i] *= 1f + 2f * sin(PI * (i - 9000) / 2400).toFloat().let { it * it }
        val l = x.copyOf()
        val r = x.copyOf()
        for (at in 0 until n step 512) {
            val a = l.copyOfRange(at, at + 512)
            val b = r.copyOfRange(at, at + 512)
            limiter.process(a, b)
            a.copyInto(l, at)
            b.copyInto(r, at)
        }
        assertTrue(l.all { abs(it) <= LookAheadLimiter.CEILING + 1e-4f }, "peak ${l.maxOf { abs(it) }}")
        for (i in 1000 until 8000) assertEquals(x[i - LookAheadLimiter.DELAY], l[i], 1e-6f)
        assertTrue((1 until n).maxOf { abs(l[it] - l[it - 1]) } < 0.12f, "no steps in the gain")
    }

    @Test
    fun `it starts without a gap, survives silence, changes tone smoothly, and leaves cleanly`() {
        for (preset in FocusPreset.entries) {
            val n = chunk * 300
            val (inL, inR) = mix(n, 0.05f)
            for (i in chunk * 100 until chunk * 150) { inL[i] = 0f; inR[i] = 0f }
            val l = inL.copyOf()
            val r = inR.copyOf()
            val p = SpatialProcessor(true, 0.7f, preset)
            for (k in 0 until 300) {
                if (k == 200) p.use(preset, false)
                if (k == 260) p.configure(false, 0.7f)
                if (p.isActive) p.process(arrayOf(l, r), k * chunk, chunk, null)
                val now = db(power(l, k * chunk, (k + 1) * chunk), power(inL, 0, chunk * 50))
                if (k !in 100..152) assertTrue(now in -6.0..9.0, "$preset chunk $k at $now dB")
                // By then the room has died away.
                if (k in 130 until 150) assertTrue(now < -60, "$preset chunk $k is not silent: $now dB")
            }
            assertTrue(l.all { it.isFinite() } && r.all { it.isFinite() })
            for (i in chunk * 280 until n) assertEquals(inL[i], l[i])
        }
    }
}
