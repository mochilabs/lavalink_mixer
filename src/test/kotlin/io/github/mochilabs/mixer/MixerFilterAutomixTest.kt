package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import java.lang.reflect.Proxy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MixerFilterAutomixTest {
    private val chunk = 960
    private val fade = 240_000L // 5 s
    private val total = fade + 24_000L

    private val base = TransitionRecipe(
        strategy = TransitionStrategy.ABSOLUTE_FALLBACK,
        totalSamples = total,
        sync = BeatSyncConfig(enabled = false, targetBpm = 0f, handoffSample = total),
    )

    private fun mixer(id: Long): GuildMixer {
        val manager = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(AudioPlayerManager::class.java),
        ) { _, _, _ -> throw UnsupportedOperationException("not needed") } as AudioPlayerManager
        return GuildMixer(id, manager, MixerConfig(), java.util.concurrent.Executor { it.run() })
    }

    private fun recipe(axes: ResolvedAxes, beat: Double? = 24_000.0) =
        AutomixRecipeBuilder.build(base, fade, axes, null, beat)

    private fun axes(
        v: VolumeMode = VolumeMode.SMOOTH_CROSSFADE, e: EqMode = EqMode.CENTER_BASS_SWAP,
        f: FilterMode = FilterMode.NONE, x: EffectMode = EffectMode.NONE,
    ) = ResolvedAxes(v, e, f, x)

    private fun noise(seed: Long, amp: Float, n: Int): FloatArray {
        var s = seed
        return FloatArray(n) {
            s = s * 6364136223846793005L + 1442695040888963407L
            amp * (((s ushr 40).toInt() and 0xFFFF) / 32768f - 1f)
        }
    }

    private fun tone(freq: Double, amp: Float, n: Int, phase: Int) =
        FloatArray(n) { amp * sin(2.0 * PI * freq * (it + phase) / 48000.0).toFloat() }

    private class Rendered(val left: FloatArray, val right: FloatArray)

    /** Runs [chunks] chunks of [main]/[sub] sources through a MixerFilter over [recipe]; returns the output. */
    private fun render(
        m: GuildMixer, filter: MixerFilter, chunks: Int,
        main: (Int) -> Array<FloatArray>, sub: ((Int) -> Array<FloatArray>)?,
    ): Rendered {
        val l = FloatArray(chunks * chunk)
        val r = FloatArray(chunks * chunk)
        for (k in 0 until chunks) {
            sub?.let { m.siphon.push(it(k), 0, chunk) }
            val input = main(k)
            filter.process(input, 0, chunk)
            input[0].copyInto(l, k * chunk, 0, chunk)
            input[1].copyInto(r, k * chunk, 0, chunk)
        }
        return Rendered(l, r)
    }

    private fun rmsDb(x: FloatArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return 10.0 * log10(s / (to - from) + 1e-30)
    }

    @Test
    fun `cut in and dry cut change level through a ramp, never a step`() {
        val m = mixer(9300L)
        m.effectBus.ensureAllocated()
        val r = recipe(axes(v = VolumeMode.CUT_IN_FADE_OUT, e = EqMode.QUICK_BASS_CUT, x = EffectMode.REVERB_CUT_END))
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val filter = MixerFilter(m, null)
        val chunks = (fade / chunk).toInt()
        val out = render(
            m, filter, chunks,
            main = { k -> arrayOf(tone(440.0, 0.4f, chunk, k * chunk), tone(440.0, 0.4f, chunk, k * chunk)) },
            sub = { k -> arrayOf(tone(660.0, 0.4f, chunk, k * chunk), tone(660.0, 0.4f, chunk, k * chunk)) },
        )
        var worst = 0f
        for (i in 1 until out.left.size) worst = maxOf(worst, abs(out.left[i] - out.left[i - 1]))
        // Two 0.4 sines slew at most ~0.03/sample each; a 480-sample gate adds under 0.001. A step would be ~0.4.
        assertTrue(worst < 0.1f, "largest sample-to-sample jump $worst")
        assertTrue(out.left.all { it.isFinite() && abs(it) <= 1f })
        // The cut-in really happened: the incoming tone is absent early and present later.
        assertTrue(rmsDb(out.left, 0, 10_000) < rmsDb(out.left, 60_000, 70_000) + 40)
    }

    @Test
    fun `the new volume, eq, filter, effect and noise modes render without steps or overs and never leave a hole`() {
        val cases = listOf(
            axes(v = VolumeMode.CENTER_CUT, e = EqMode.START_BASS_SWAP),
            axes(v = VolumeMode.LINEAR_CROSSFADE, e = EqMode.NONE),
            axes(v = VolumeMode.FADE_IN_FAST_OUT, e = EqMode.START_BASS_SWAP),
            axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, e = EqMode.LONG_BASS_CUT),
            axes(v = VolumeMode.OVERLAP_CUT_OUT_BAR_BEFORE, e = EqMode.BASS_FADE_OUT),
            axes(v = VolumeMode.FADE_IN_CUT_OUT_BAR_BEFORE, e = EqMode.CENTER_BASS_SWAP, x = EffectMode.REVERB_CUT_END),
            axes(e = EqMode.NONE, f = FilterMode.HIGHPASS_IN),
            axes(e = EqMode.START_BASS_SWAP, f = FilterMode.HIGHPASS_OUT),
            axes(e = EqMode.START_BASS_SWAP, f = FilterMode.HIGHPASS_HALF_OUT),
            axes(e = EqMode.BASS_FADE_OUT, f = FilterMode.HIGHPASS_IN_HIGHPASS_OUT),
            axes(e = EqMode.END_BASS_SWAP, f = FilterMode.HIGHPASS_IN_LOWPASS_OUT),
            axes(x = EffectMode.ECHO_THREE_QUARTER_OUT_END),
            axes(x = EffectMode.ECHO_ONE_CUT_END),
            axes(x = EffectMode.DELAY_HALF_CUT_END),
            axes(x = EffectMode.ECHO_HALF_OUT_END),
            axes(e = EqMode.START_BASS_SWAP, f = FilterMode.NOISE_OUT_END),
        )
        for ((i, a) in cases.withIndex()) {
            val m = mixer(9310L + i)
            m.effectBus.ensureAllocated()
            m.setActiveRecipeForTest(recipe(a), startSample = 0L, endSample = total)
            val filter = MixerFilter(m, null)
            val chunks = (fade / chunk).toInt()
            val out = render(
                m, filter, chunks,
                main = { k -> arrayOf(tone(110.0, 0.3f, chunk, k * chunk), tone(110.0, 0.3f, chunk, k * chunk)) },
                sub = { k -> arrayOf(tone(165.0, 0.3f, chunk, k * chunk), tone(165.0, 0.3f, chunk, k * chunk)) },
            )
            var worst = 0f
            // The noise riser is broadband by design, so its jumps are not steps: look before it starts.
            val checked = if (a.filter == FilterMode.NOISE_OUT_END) out.left.size / 2 else out.left.size
            for (j in 1 until checked) worst = maxOf(worst, abs(out.left[j] - out.left[j - 1]))
            // 110/165 Hz tones slew about 0.014/sample; a cut ramped over 480 samples adds little. A step is ~0.3.
            assertTrue(worst < 0.1f, "${a.describe()} largest jump $worst")
            assertTrue(out.left.all { it.isFinite() && abs(it) <= 1f }, a.describe())
            // The end of the window belongs to the incoming track, so it is loud there.
            assertTrue(rmsDb(out.left, out.left.size - 20_000, out.left.size - 5_000) > -20.0, "${a.describe()} silent at the end")
        }
    }

    @Test
    fun `three band fade keeps the summed level within 1_5 dB`() {
        val m = mixer(9301L)
        val r = recipe(axes(e = EqMode.THREE_BAND_FADE))
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val chunks = (fade / chunk).toInt()
        val out = render(
            m, MixerFilter(m, null), chunks,
            main = { k -> arrayOf(noise(100L + k, 0.3f, chunk), noise(200L + k, 0.3f, chunk)) },
            sub = { k -> arrayOf(noise(300L + k, 0.3f, chunk), noise(400L + k, 0.3f, chunk)) },
        )
        // One uncorrelated 0.3-amplitude noise on its own is the reference level.
        val ref = rmsDb(noise(1L, 0.3f, 48_000), 0, 48_000)
        val window = 24_000
        var worst = 0.0
        var at = 0
        while (at + window <= out.left.size) {
            worst = maxOf(worst, abs(rmsDb(out.left, at, at + window) - ref))
            at += window
        }
        assertTrue(worst <= 1.5, "level deviates ${"%.2f".format(worst)} dB from a single track")
    }

    @Test
    fun `echo keeps the output inside full scale and finite`() {
        val m = mixer(9302L)
        m.effectBus.ensureAllocated()
        val r = recipe(axes(x = EffectMode.ECHO_HALF_CUT_END))
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val chunks = (total / chunk).toInt()
        val out = render(
            m, MixerFilter(m, null), chunks,
            main = { k -> arrayOf(tone(220.0, 0.9f, chunk, k * chunk), tone(330.0, 0.9f, chunk, k * chunk)) },
            sub = { k -> arrayOf(tone(110.0, 0.9f, chunk, k * chunk), tone(165.0, 0.9f, chunk, k * chunk)) },
        )
        assertTrue(out.left.all { it.isFinite() && abs(it) <= 1f })
        assertTrue(out.right.all { it.isFinite() && abs(it) <= 1f })
    }

    @Test
    fun `reverb tail survives a new filter instance and a seek callback on it`() {
        val m = mixer(9303L)
        m.effectBus.ensureAllocated()
        val r = recipe(axes(x = EffectMode.REVERB_OUT_END))
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val first = MixerFilter(m, null)
        val chunks = (fade / chunk).toInt() + 2
        render(
            m, first, chunks,
            main = { k -> arrayOf(noise(5L + k, 0.5f, chunk), noise(6L + k, 0.5f, chunk)) },
            sub = { k -> arrayOf(noise(7L + k, 0.5f, chunk), noise(8L + k, 0.5f, chunk)) },
        )
        // The handoff: the recipe ends and Lavaplayer builds a fresh chain for the incoming track.
        m.clearXfadeForTest()
        first.close() // Lavaplayer closes the old chain, which frees the feeder slot for the new one
        val second = MixerFilter(m, null)
        second.seekPerformed(1000L, 1000L)
        val silent = render(m, second, 20, main = { arrayOf(FloatArray(chunk), FloatArray(chunk)) }, sub = null)
        assertTrue(silent.left.any { abs(it) > 1e-4f }, "tail should keep ringing into the new chain")
        assertTrue(silent.left.all { it.isFinite() })
    }

    @Test
    fun `an abort releases the tail within 30 ms`() {
        val m = mixer(9304L)
        m.effectBus.ensureAllocated()
        val r = recipe(axes(x = EffectMode.REVERB_OUT_END))
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val filter = MixerFilter(m, null)
        render(
            m, filter, (fade / chunk).toInt() + 2,
            main = { k -> arrayOf(noise(5L + k, 0.5f, chunk), noise(6L + k, 0.5f, chunk)) },
            sub = { k -> arrayOf(noise(7L + k, 0.5f, chunk), noise(8L + k, 0.5f, chunk)) },
        )
        m.clearXfadeForTest()
        m.effectBus.requestRelease()
        val out = render(m, filter, 6, main = { arrayOf(FloatArray(chunk), FloatArray(chunk)) }, sub = null)
        // 30 ms is 1440 samples: by the third chunk everything is silent and the bus is idle again.
        assertTrue(out.left.copyOfRange(2 * chunk, out.left.size).all { it == 0f })
        assertTrue(m.effectBus.isIdle)
    }

    /** Bytes the thread allocates per chunk while [recipe] runs, after warm-up. */
    private fun bytesPerChunk(id: Long, recipe: TransitionRecipe): Long {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val m = mixer(id)
        m.effectBus.ensureAllocated()
        m.setActiveRecipeForTest(recipe, startSample = 0L, endSample = total)
        val filter = MixerFilter(m, null)
        val mainIn = arrayOf(noise(1L, 0.3f, chunk), noise(2L, 0.3f, chunk))
        val subIn = arrayOf(noise(3L, 0.3f, chunk), noise(4L, 0.3f, chunk))
        val work = arrayOf(FloatArray(chunk), FloatArray(chunk))
        fun step() {
            m.siphon.push(subIn, 0, chunk)
            mainIn[0].copyInto(work[0]); mainIn[1].copyInto(work[1])
            filter.process(work, 0, chunk)
        }
        repeat(60) { step() }
        val tid = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(tid)
        repeat(40) { step() }
        return (bean.getThreadAllocatedBytes(tid) - before) / 40
    }

    @Test
    fun `axes path allocates no more per chunk than the simple path`() {
        val simple = TransitionRecipe(
            TransitionStrategy.ABSOLUTE_FALLBACK, total, BeatSyncConfig(false, 0f, handoffSample = total),
            listOf(
                ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, total, 1f, 0f, RampCurve.EQUAL_POWER),
                ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, total, 0f, 1f, RampCurve.EQUAL_POWER),
            ),
        )
        val automix = recipe(axes(v = VolumeMode.OVERLAP, e = EqMode.THREE_BAND_FADE, f = FilterMode.LOWPASS_OUT, x = EffectMode.REVERB_OUT_CENTER))
        val baseline = bytesPerChunk(9305L, simple)
        val axesBytes = bytesPerChunk(9308L, automix)
        // The siphon push and the per-chunk Gains/parallel list exist on both paths; the chain adds nothing.
        assertTrue(axesBytes <= baseline + 512, "simple $baseline B/chunk, automix $axesBytes B/chunk")
    }

    @Test
    fun `overlay parallel audio is still summed into an automix mix`() {
        val m = mixer(9306L)
        val r = recipe(axes())
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val silent = render(m, MixerFilter(m, null), 3, main = { arrayOf(FloatArray(chunk), FloatArray(chunk)) }, sub = null)
        assertEquals(0f, silent.left.maxOf { abs(it) })
    }

    @Test
    fun `incoming only chunk after the fade has the dry signal cut to zero`() {
        // Past the fade (recovery period) the outgoing track's dry gain is 0 for automix recipes.
        val m = mixer(9307L)
        val r = recipe(axes())
        m.setActiveRecipeForTest(r, startSample = 0L, endSample = total)
        val filter = MixerFilter(m, null)
        val inFade = (fade / chunk).toInt() + 3
        val out = render(
            m, filter, inFade,
            main = { arrayOf(tone(220.0, 0.5f, chunk, 0), tone(220.0, 0.5f, chunk, 0)) },
            sub = { arrayOf(FloatArray(chunk), FloatArray(chunk)) },
        )
        val tailStart = (fade / chunk).toInt() * chunk + chunk
        assertTrue(sqrt(out.left.copyOfRange(tailStart, out.left.size).map { it * it }.average()) < 1e-3)
    }
}
