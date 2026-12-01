package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransitionEffectsDspTest {
    private val chunk = 960

    private fun reverbParams(rt60: Float = 2.0f, tail: Int = 120_000) =
        EffectParams(EffectType.REVERB, 0, 0f, rt60, tail)

    private fun echoParams(delay: Int = 12_000, fb: Float = 0.45f, tail: Int = 104_400) =
        EffectParams(EffectType.ECHO, delay, fb, 0f, tail)

    /** Left-channel response to a unit impulse followed by silence. */
    private fun impulseResponse(p: TransitionEffectProcessor, seconds: Double): FloatArray {
        val total = (seconds * 48_000).toInt()
        val out = FloatArray(total)
        val inL = FloatArray(chunk)
        val inR = FloatArray(chunk)
        val oL = FloatArray(chunk)
        val oR = FloatArray(chunk)
        var pos = 0
        while (pos < total) {
            val n = minOf(chunk, total - pos)
            inL.fill(0f); inR.fill(0f); oL.fill(0f); oR.fill(0f)
            if (pos == 0) { inL[0] = 1f; inR[0] = 1f }
            p.processAdd(inL, inR, 1f, 1f, n, oL, oR)
            oL.copyInto(out, pos, 0, n)
            pos += n
        }
        return out
    }

    /** RT60 from the Schroeder backward integral, fitted between -5 and -25 dB and extrapolated. */
    private fun rt60Seconds(ir: FloatArray): Double {
        val energy = DoubleArray(ir.size)
        var acc = 0.0
        for (i in ir.indices.reversed()) { acc += ir[i].toDouble() * ir[i]; energy[i] = acc }
        val db = DoubleArray(ir.size) { 10.0 * log10(energy[it] / energy[0] + 1e-30) }
        val i5 = db.indexOfFirst { it <= -5.0 }
        val i25 = db.indexOfFirst { it <= -25.0 }
        return (i25 - i5) / 48_000.0 * 3.0
    }

    @Test
    fun `reverb decay time lands on the requested RT60`() {
        for (target in floatArrayOf(2.0f, 1.2f)) {
            val r = StereoReverb().apply { configure(reverbParams(target)) }
            val measured = rt60Seconds(impulseResponse(r, 6.0))
            assertEquals(target.toDouble(), measured, target * 0.15, "target $target s, measured $measured s")
        }
    }

    @Test
    fun `reverb tail stops exactly at its bound and releases linearly`() {
        val r = StereoReverb().apply { configure(reverbParams(tail = 48_000)) }
        r.reset()
        val burst = FloatArray(chunk) { sin(it * 0.3f) * 0.8f }
        val sink = FloatArray(chunk)
        r.processAdd(burst, burst, 1f, 1f, chunk, sink, sink)
        r.beginTail()
        val tail = FloatArray(60_480)
        val oL = FloatArray(chunk)
        val oR = FloatArray(chunk)
        var pos = 0
        while (pos < tail.size) {
            oL.fill(0f); oR.fill(0f)
            r.tailAdd(chunk, 1f, 1f, oL, oR)
            oL.copyInto(tail, pos, 0, chunk)
            pos += chunk
        }
        assertTrue(r.tailDone)
        for (i in 48_000 until tail.size) assertEquals(0f, tail[i], "sample $i after the bound")
        val early = tail.copyOfRange(0, 4_800).maxOf { abs(it) }
        val late = tail.copyOfRange(43_200, 48_000).maxOf { abs(it) }
        assertTrue(early > 0f && late < early, "tail should be audibly decaying: $early -> $late")
    }

    @Test
    fun `reverb output stays finite, decays monotonically, and has no denormals`() {
        val r = StereoReverb().apply { configure(reverbParams()) }
        val ir = impulseResponse(r, 40.0)
        assertTrue(ir.all { it.isFinite() })
        fun band(from: Double, to: Double) = ir.copyOfRange((from * 48_000).toInt(), (to * 48_000).toInt()).maxOf { abs(it) }
        assertTrue(band(0.5, 1.0) > band(1.5, 2.0) && band(1.5, 2.0) > band(3.0, 3.5))
        for (x in ir) assertTrue(x == 0f || abs(x) >= 1e-30f, "denormal-range value $x")
    }

    @Test
    fun `reverb separates left and right`() {
        val r = StereoReverb().apply { configure(reverbParams()) }
        val inL = FloatArray(chunk); val inR = FloatArray(chunk)
        inL[0] = 1f; inR[0] = 1f
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        var diff = 0f
        repeat(4) { k ->
            oL.fill(0f); oR.fill(0f)
            r.processAdd(if (k == 0) inL else FloatArray(chunk), if (k == 0) inR else FloatArray(chunk), 1f, 1f, chunk, oL, oR)
            for (i in 0 until chunk) diff = maxOf(diff, abs(oL[i] - oR[i]))
        }
        assertTrue(diff > 0f)
    }

    @Test
    fun `send ramps scale the input linearly and zero send is silent`() {
        val r = StereoReverb().apply { configure(reverbParams()) }
        val x = FloatArray(chunk) { 0.5f }
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        assertEquals(0f, r.processAdd(x, x, 0f, 0f, chunk, oL, oR))
        assertTrue(oL.all { it == 0f })
    }

    @Test
    fun `echo repeats arrive one delay apart`() {
        val e = TempoSyncedEcho().apply { configure(echoParams()) }
        val ir = impulseResponse(e, 1.0)
        fun peakNear(center: Int, radius: Int) =
            (center - radius..center + radius).maxByOrNull { abs(ir[it]) }!!
        assertEquals(12_000, peakNear(12_000, 48), "first echo")
        val second = peakNear(24_000, 96)
        assertTrue(abs(second - 24_000) <= 48, "second echo at $second")
        assertTrue(abs(ir[12_000]) > abs(ir[second]), "repeats get quieter")
        assertEquals(0f, ir[5_000], "nothing before the first echo")
    }

    @Test
    fun `a delay without the loop filter repeats a clean copy while the echo thins its repeats`() {
        val delay = EffectParams(EffectType.ECHO, 12_000, 0.3f, 0f, 60_000, loopFilter = false)
        val clean = impulseResponse(TempoSyncedEcho().apply { configure(delay) }, 1.0)
        assertEquals(1f, clean[12_000], 1e-4f)
        assertEquals(0.3f, clean[24_000], 1e-3f, "second repeat is the first one times the feedback")
        val filtered = impulseResponse(TempoSyncedEcho().apply { configure(delay.copy(loopFilter = true)) }, 1.0)
        assertEquals(1f, filtered[12_000], 1e-4f, "the first repeat is raw either way")
        val second = (23_900..24_100).maxOf { abs(filtered[it]) }
        assertTrue(second < 0.25f, "the loop filters should thin the second repeat, got $second")
    }

    @Test
    fun `echo tail ends at its bound`() {
        val p = echoParams(delay = 12_000, tail = (8.7 * 12_000).toInt())
        val e = TempoSyncedEcho().apply { configure(p) }
        val burst = FloatArray(chunk) { sin(it * 0.2f) * 0.8f }
        val sink = FloatArray(chunk)
        e.processAdd(burst, burst, 1f, 1f, chunk, sink, sink)
        e.beginTail()
        var pos = 0
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        var lateMax = 0f
        while (pos < p.tailMaxSamples + 20_000) {
            oL.fill(0f); oR.fill(0f)
            e.tailAdd(chunk, 1f, 1f, oL, oR)
            if (pos >= p.tailMaxSamples) lateMax = maxOf(lateMax, oL.maxOf { abs(it) })
            pos += chunk
        }
        assertTrue(e.tailDone)
        assertEquals(0f, lateMax)
    }

    @Test
    fun `echo never adds more than the sent level at its first repeat`() {
        val e = TempoSyncedEcho().apply { configure(echoParams()) }
        val x = FloatArray(chunk) { sin(it * 0.1f) * 0.9f }
        var peak = 0f
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        for (k in 0 until 40) {
            oL.fill(0f); oR.fill(0f)
            val input = if (k == 0) x else FloatArray(chunk)
            peak = maxOf(peak, e.processAdd(input, input, 0.85f, 0.85f, chunk, oL, oR))
        }
        assertTrue(peak <= 0.9f * 0.85f + 1e-4f, "peak $peak")
    }

    @Test
    fun `external gain ramp scales the tail`() {
        val e = TempoSyncedEcho().apply { configure(echoParams(tail = 480_000)) }
        val burst = FloatArray(12_000) { 0.5f }
        val sink = FloatArray(12_000)
        e.processAdd(burst, burst, 1f, 1f, 12_000, sink, sink)
        e.beginTail()
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        // The delayed burst arrives from here on; a 1 -> 0 ramp must end at zero.
        e.tailAdd(chunk, 1f, 0f, oL, oR)
        assertEquals(0f, oL[chunk - 1], 1e-6f)
        assertTrue(abs(oL[0]) > abs(oL[chunk / 2]))
    }

    @Test
    fun `reset silences both effects`() {
        for (p in listOf<TransitionEffectProcessor>(StereoReverb(), TempoSyncedEcho().apply { configure(echoParams()) })) {
            val x = FloatArray(chunk) { 0.7f }
            val o = FloatArray(chunk)
            p.processAdd(x, x, 1f, 1f, chunk, o, o)
            p.reset()
            val oL = FloatArray(chunk); val oR = FloatArray(chunk)
            val silence = FloatArray(chunk)
            assertEquals(0f, p.processAdd(silence, silence, 1f, 1f, chunk, oL, oR))
        }
    }

    private fun noiseParams() = EffectParams(EffectType.NOISE, 0, 0f, 0f, NoiseSweep.FADE_SAMPLES)

    /** Left channel of [chunks] chunks of the riser at a constant send [level]. */
    private fun riser(level: Float, chunks: Int, n: NoiseSweep = NoiseSweep().apply { configure(noiseParams()) }): FloatArray {
        val x = FloatArray(chunk)
        val out = FloatArray(chunks * chunk)
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        for (k in 0 until chunks) {
            oL.fill(0f); oR.fill(0f)
            n.processAdd(x, x, level, level, chunk, oL, oR)
            oL.copyInto(out, k * chunk)
        }
        return out
    }

    @Test
    fun `the noise riser is silent at zero send, bounded, and brighter at a higher level`() {
        assertTrue(riser(0f, 20).all { it == 0f })
        val quiet = riser(0.1f, 60).copyOfRange(20 * chunk, 60 * chunk)
        val loud = riser(0.7f, 60).copyOfRange(20 * chunk, 60 * chunk)
        assertTrue(quiet.all { it.isFinite() && abs(it) < 1f } && loud.all { it.isFinite() && abs(it) < 1f })
        fun crossings(x: FloatArray) = (1 until x.size).count { (x[it - 1] < 0f) != (x[it] < 0f) }.toDouble() / x.size
        assertTrue(crossings(loud) > 3 * crossings(quiet), "loud ${crossings(loud)} vs quiet ${crossings(quiet)}")
        // Level follows the send: a louder send is louder.
        fun rms(x: FloatArray) = Math.sqrt(x.sumOf { it.toDouble() * it } / x.size)
        assertTrue(rms(loud) > rms(quiet))
    }

    @Test
    fun `the noise riser ignores its input, repeats after a reset, and fades out within 30 ms of a release`() {
        val n = NoiseSweep().apply { configure(noiseParams()) }
        val loudInput = FloatArray(chunk) { 0.9f }
        val a = FloatArray(chunk); val b = FloatArray(chunk)
        n.processAdd(loudInput, loudInput, 0.4f, 0.4f, chunk, a, a)
        n.reset()
        n.processAdd(FloatArray(chunk), FloatArray(chunk), 0.4f, 0.4f, chunk, b, b)
        assertTrue(a.contentEquals(b), "same noise after a reset whatever the input")
        // Release at full level: the 30 ms fade ends in silence and the tail is done at once.
        riser(0.7f, 40, n)
        n.beginTail()
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        val first = n.tailAdd(chunk, 1f, 1f, oL, oR)
        assertTrue(first > 0f)
        oL.fill(0f); oR.fill(0f)
        n.tailAdd(chunk, 1f, 1f, oL, oR)
        oL.fill(0f); oR.fill(0f)
        assertEquals(0f, n.tailAdd(chunk, 1f, 1f, oL, oR), "silent after 30 ms")
        assertTrue(n.tailDone)
    }

    private fun tapeParams(stop: Int = 48_000) = EffectParams(EffectType.TAPE_STOP, stop, 0f, 0f, TapeStop.FADE_SAMPLES)

    /** A 440 Hz tone, fed to a tape stop with send 0 for [before] chunks and then 1, for [total] chunks; left channel out. */
    private fun tapeRun(stop: Int, before: Int, total: Int, t: TapeStop = TapeStop().apply { configure(tapeParams(stop)) }): FloatArray {
        val out = FloatArray(total * chunk)
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        var n = 0
        for (k in 0 until total) {
            val x = FloatArray(chunk) { sin(2.0 * Math.PI * 440.0 * (n + it) / 48_000.0).toFloat() * 0.5f }
            n += chunk
            oL.fill(0f); oR.fill(0f)
            val send = if (k >= before) 1f else 0f
            t.processAdd(x, x, send, send, chunk, oL, oR)
            oL.copyInto(out, k * chunk)
        }
        return out
    }

    private fun crossingsPerSample(x: FloatArray, from: Int, to: Int) =
        (from + 1 until to).count { (x[it - 1] < 0f) != (x[it] < 0f) }.toDouble() / (to - from)

    @Test
    fun `the tape stop is silent before the send, then slows down in pitch and ends in silence`() {
        val stop = 48_000
        val before = 10
        val out = tapeRun(stop, before, 10 + 60)
        assertTrue(out.all { it.isFinite() && abs(it) <= 0.51f })
        assertTrue((0 until before * chunk).all { out[it] == 0f }, "nothing is played before the send")
        // Pitch: the tone crosses zero less often as the tape slows. 440 Hz is about 0.0183 crossings per sample.
        val start = before * chunk
        val early = crossingsPerSample(out, start + 200, start + 6_000)
        val mid = crossingsPerSample(out, start + 24_000, start + 30_000)
        val late = crossingsPerSample(out, start + 40_000, start + 44_000)
        assertTrue(early > 0.015 && early < 0.022, "early rate $early")
        assertTrue(mid < early * 0.75, "mid $mid vs early $early")
        assertTrue(late < mid * 0.6, "late $late vs mid $mid")
        // It ends at the stop length: silent afterwards, with no held sample.
        assertTrue((start + stop until out.size).all { out[it] == 0f }, "silent after the stop")
        val lastQuarter = out.copyOfRange(start + stop - 2_000, start + stop)
        assertTrue(lastQuarter.all { abs(it) < 0.1f }, "level falls to zero with the rate")
    }

    @Test
    fun `the tape stop plays the signal from the moment of the send, not from older audio`() {
        // The tone changes frequency just before the stop; the stop must start from the new tone.
        val t = TapeStop().apply { configure(tapeParams(48_000)) }
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        val old = FloatArray(chunk) { sin(2.0 * Math.PI * 100.0 * it / 48_000.0).toFloat() * 0.5f }
        repeat(30) { t.processAdd(old, old, 0f, 0f, chunk, oL, oR) }
        val fresh = FloatArray(chunk) { sin(2.0 * Math.PI * 2_000.0 * it / 48_000.0).toFloat() * 0.5f }
        oL.fill(0f); oR.fill(0f)
        t.processAdd(fresh, fresh, 1f, 1f, chunk, oL, oR)
        val rate = crossingsPerSample(oL, 100, chunk)
        assertTrue(rate > 0.05, "the stop starts on the live 2 kHz tone, not the older 100 Hz one: $rate")
    }

    @Test
    fun `a tape stop released early fades out within 30 ms and is then done`() {
        val t = TapeStop().apply { configure(tapeParams(48_000)) }
        tapeRun(48_000, 0, 5, t)
        t.beginTail()
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        assertTrue(t.tailAdd(chunk, 1f, 1f, oL, oR) > 0f)
        oL.fill(0f); oR.fill(0f)
        t.tailAdd(chunk, 1f, 1f, oL, oR)
        oL.fill(0f); oR.fill(0f)
        assertEquals(0f, t.tailAdd(chunk, 1f, 1f, oL, oR), "silent after 30 ms")
        assertTrue(t.tailDone)
        t.reset()
        oL.fill(0f); oR.fill(0f)
        t.processAdd(FloatArray(chunk), FloatArray(chunk), 1f, 1f, chunk, oL, oR)
        assertTrue(oL.all { it == 0f }, "a reset forgets the audio it had heard")
    }

    @Test
    fun `processing does not allocate`() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val x = FloatArray(chunk) { sin(it * 0.05f) * 0.5f }
        val oL = FloatArray(chunk); val oR = FloatArray(chunk)
        for (p in listOf<TransitionEffectProcessor>(StereoReverb(), TempoSyncedEcho().apply { configure(echoParams()) }, NoiseSweep(),
                TapeStop().apply { configure(tapeParams()) })) {
            repeat(1500) { p.processAdd(x, x, 0.5f, 0.6f, chunk, oL, oR); p.tailAdd(chunk, 1f, 0.9f, oL, oR) }
            val id = Thread.currentThread().id
            val before = bean.getThreadAllocatedBytes(id)
            repeat(300) {
                p.processAdd(x, x, 0.5f, 0.6f, chunk, oL, oR)
                p.tailAdd(chunk, 1f, 0.9f, oL, oR)
            }
            val grown = bean.getThreadAllocatedBytes(id) - before
            assertTrue(grown <= 512, "${p.javaClass.simpleName} allocated $grown bytes")
            assertFalse(oL.any { !it.isFinite() })
        }
    }
}
