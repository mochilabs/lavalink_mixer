package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import org.springframework.web.server.ResponseStatusException
import java.lang.reflect.Proxy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpatialProcessorTest {
    private val chunk = 960

    private fun <T> stub(type: Class<T>): T = type.cast(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, _, _ ->
            throw UnsupportedOperationException("not needed")
        },
    )

    private fun mixer(id: Long) =
        GuildMixer(id, stub(AudioPlayerManager::class.java), MixerConfig(), java.util.concurrent.Executor { it.run() })

    /** Paul Kellet's pink noise, close enough to a music spectrum for level checks. */
    private fun pink(seed: Int, amp: Float, n: Int): FloatArray {
        val rnd = java.util.Random(seed.toLong())
        var a = 0.0; var b = 0.0; var c = 0.0
        return FloatArray(n) {
            val w = rnd.nextDouble() * 2 - 1
            a = 0.99765 * a + w * 0.0990460
            b = 0.96300 * b + w * 0.2965164
            c = 0.57000 * c + w * 1.0526913
            (amp * (a + b + c + w * 0.1848)).toFloat()
        }
    }

    private fun sine(freq: Double, amp: Float, n: Int) =
        FloatArray(n) { (amp * sin(2 * PI * freq * it / 48000)).toFloat() }

    private fun run(p: SpatialProcessor, l: FloatArray, r: FloatArray) {
        val audio = arrayOf(l, r)
        var at = 0
        while (at < l.size) {
            val n = minOf(chunk, l.size - at)
            p.process(audio, at, n, null)
            at += n
        }
    }

    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size): Double {
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return sqrt(s / (to - from))
    }

    private fun db(a: Double, b: Double) = 20 * log10(a / b)

    private fun correlation(a: FloatArray, b: FloatArray, from: Int): Double {
        var ab = 0.0; var aa = 0.0; var bb = 0.0
        for (i in from until a.size) { ab += a[i] * b[i]; aa += a[i] * a[i]; bb += b[i] * b[i] }
        return ab / sqrt(aa * bb)
    }

    @Test
    fun `loudness stays level for wide, partly correlated, and mono music`() {
        val n = 48_000 * 4
        for (shared in listOf(0f, 0.7f, 1f)) for (intensity in listOf(0.3f, 0.7f, 1f)) {
            val common = pink(1, 0.05f, n)
            val a = pink(2, 0.05f, n)
            val b = pink(3, 0.05f, n)
            val l = FloatArray(n) { common[it] * shared + a[it] * (1 - shared) }
            val r = FloatArray(n) { common[it] * shared + b[it] * (1 - shared) }
            val before = rms(l, n / 2)
            run(SpatialProcessor(true, intensity), l, r)
            val change = db(rms(l, n / 2), before)
            assertTrue(abs(change) < 1.3, "shared=$shared intensity=$intensity changed level by $change dB")
        }
    }

    @Test
    fun `mono music gains width while bass stays centered`() {
        val n = 48_000 * 2
        val l = pink(4, 0.05f, n)
        val r = l.copyOf()
        run(SpatialProcessor(true, 1f), l, r)
        assertTrue(correlation(l, r, n / 2) < 0.97, "a mono source must decorrelate")

        val bassL = sine(50.0, 0.3f, n)
        val bassR = bassL.copyOf()
        run(SpatialProcessor(true, 1f), bassL, bassR)
        assertTrue(correlation(bassL, bassR, n / 2) > 0.995, "bass must stay centered")
    }

    @Test
    fun `head model delays and dulls the far ear`() {
        fun ear(right: Boolean): FloatArray {
            val ring = FloatArray(SpatialRenderer.RING).also { it[0] = 1f }
            return FloatArray(512).also { HeadModel(90.0, 0.0, 0.0, right).renderAdd(ring, 0, 512, 1f, it) }
        }
        val near = ear(true)
        val far = ear(false)
        fun onset(x: FloatArray) = x.indexOfFirst { abs(it) > 0.02f }
        // A source straight to the side reaches the far ear about 0.6-0.75 ms later.
        assertTrue(onset(far) - onset(near) in 26..40, "ITD ${onset(far) - onset(near)} samples")
        assertTrue(rms(near) > rms(far) * 2, "near ${rms(near)} far ${rms(far)}")
        // Both ears hear low frequencies alike.
        assertEquals(1f, near.sum(), 0.02f)
        assertEquals(1f, far.sum(), 0.02f)
    }

    @Test
    fun `toggling ramps without a click and ends in exact passthrough`() {
        val n = 48_000
        val l = sine(440.0, 0.4f, n)
        val r = l.copyOf()
        val p = SpatialProcessor(false, 1f)
        assertFalse(p.isActive)
        val audio = arrayOf(l, r)
        for (k in 0 until n / chunk) {
            if (k == 5) p.configure(true, 1f)
            if (k == 25) p.configure(false, 1f)
            if (p.isActive) p.process(audio, k * chunk, chunk, null)
        }
        val worst = (1 until n).maxOf { abs(l[it] - l[it - 1]) }
        assertTrue(worst < 0.06f, "largest step $worst")
        assertFalse(p.isActive)
        val dry = sine(440.0, 0.4f, n)
        assertContentEquals(dry.copyOfRange(n - 4800, n), l.copyOfRange(n - 4800, n))
    }

    @Test
    fun `chunk size does not change the result`() {
        val n = 9600
        fun render(size: Int): FloatArray {
            val renderer = SpatialRenderer()
            val l = pink(5, 0.1f, n)
            val r = pink(6, 0.1f, n)
            for (at in 0 until n step size) renderer.process(l, r, at, minOf(size, n - at), 1f, 1f)
            return l
        }
        val a = render(960)
        val b = render(137)
        for (i in 0 until n) assertEquals(a[i], b[i], 1e-5f)
    }

    @Test
    fun `filter renders music, stays bounded at full scale, and survives a chain swap`() {
        val m = mixer(9700L)
        m.updateSpatial(true, 1f)
        val first = MixerFilter(m, null)
        val second = MixerFilter(m, null)
        var filter = first
        val tone = sine(330.0, 0.5f, chunk * 40)
        val out = FloatArray(chunk * 40)
        for (k in 0 until 40) {
            if (k == 20) { first.close(); filter = second }
            val c = tone.copyOfRange(k * chunk, (k + 1) * chunk)
            val input = arrayOf(c, c.copyOf())
            filter.process(input, 0, chunk)
            input[0].copyInto(out, k * chunk)
        }
        // 330 Hz at 0.5 moves at most ~0.022 per sample; losing the room tail at the swap would step.
        val seam = (20 * chunk - 50 until 20 * chunk + 50).maxOf { abs(out[it] - out[it - 1]) }
        assertTrue(seam < 0.04f, "step at the chain swap: $seam")

        val loud = arrayOf(pink(7, 1f, chunk * 20), pink(8, 1f, chunk * 20))
        for (k in 0 until 20) second.process(loud, k * chunk, chunk)
        assertTrue(loud.all { c -> c.all { it.isFinite() && abs(it) <= 1f } })
    }

    @Test
    fun `announcements stay dry and keep their channel`() {
        // Sequential: the secondary deck carries the voice.
        val seq = mixer(9701L)
        seq.updateSpatial(true, 1f)
        seq.gainsForTest(0f, 1f)
        seq.overlayForTest(true, AnnounceChannel.LEFT)
        val seqFilter = MixerFilter(seq, null)
        val voice = sine(1000.0, 0.3f, chunk)
        for (k in 0 until 10) {
            seq.siphon.push(arrayOf(voice.copyOf(), voice.copyOf()), 0, chunk)
            val input = arrayOf(FloatArray(chunk), FloatArray(chunk))
            seqFilter.process(input, 0, chunk)
            assertContentEquals(voice, input[0])
            assertTrue(input[1].all { it == 0f }, "voice leaked to the right")
        }

        // Parallel: its own siphon, mixed at the slot's ramp.
        val par = mixer(9702L)
        par.updateSpatial(true, 1f)
        val slot = OverlaySlot(1L, stub(AudioPlayer::class.java), SiphonQueue(), AnnounceChannel.RIGHT)
        slot.active = true
        slot.ramp.rampTo(1f, 1)
        par.installParallelOverlayForTest(slot)
        slot.siphon.push(arrayOf(voice.copyOf(), voice.copyOf()), 0, chunk)
        val input = arrayOf(FloatArray(chunk), FloatArray(chunk))
        MixerFilter(par, null).process(input, 0, chunk)
        assertTrue(input[0].all { it == 0f }, "voice leaked to the left")
        assertTrue(rms(input[1]) > 0.1)
    }

    @Test
    fun `REST patch sets, clamps, and reports spatial settings`() {
        val manager = DefaultAudioPlayerManager()
        val plugin = MixerPlugin(manager, MixerConfig())
        try {
            val handler = MixerRestHandler(plugin)
            fun patch(s: SpatialPatch) = handler.patch("1", MixerPatchRequest(spatial = s)).body!!
            assertFalse(handler.state(1L).body!!.spatialEnabled)
            assertEquals(0.7f, handler.state(1L).body!!.spatialIntensity)
            assertTrue(patch(SpatialPatch(enabled = true)).spatialEnabled)
            assertTrue(plugin.find(1L)!!.spatial.isActive)
            val clamped = patch(SpatialPatch(intensity = 3f))
            assertEquals(1f, clamped.spatialIntensity)
            assertTrue(clamped.spatialEnabled, "omitting enabled keeps it")
            assertFailsWith<ResponseStatusException> { patch(SpatialPatch()) }
        } finally {
            plugin.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `renders far faster than realtime`() {
        val p = SpatialProcessor(true, 1f)
        val l = pink(9, 0.1f, 48_000 * 20)
        val r = pink(10, 0.1f, 48_000 * 20)
        run(p, l, r)
        val start = System.nanoTime()
        run(p, l, r)
        val ms = (System.nanoTime() - start) / 1e6
        assertTrue(ms < 5_000, "20 s of audio took $ms ms")
    }
}
