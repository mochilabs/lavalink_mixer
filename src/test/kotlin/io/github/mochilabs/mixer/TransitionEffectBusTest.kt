package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TransitionEffectBusTest {
    private val chunk = 960
    private val fade = 96_000L

    private fun track(): AudioTrack = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(AudioTrack::class.java),
    ) { _, _, _ -> null } as AudioTrack

    private fun recipe(x: EffectMode = EffectMode.REVERB_OUT_END): TransitionRecipe {
        val base = TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, fade + 24_000, BeatSyncConfig(false, 0f))
        return AutomixRecipeBuilder.build(
            base, fade, ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, x), null, 24_000.0,
        )
    }

    private fun noise(n: Int): Array<FloatArray> {
        var s = 12345L
        fun next() = FloatArray(n) { s = s * 6364136223846793005L + 1442695040888963407L; (((s ushr 40).toInt() and 0xFFFF) / 32768f - 1f) * 0.5f }
        return arrayOf(next(), next())
    }

    private fun TransitionEffectBus.step(r: TransitionRecipe?, from: Long, current: AudioTrack?, input: Array<FloatArray>? = noise(chunk)) {
        process(r, input, from, from + chunk, chunk, current)
    }

    private fun TransitionEffectBus.wetPeak(): Float = maxOf(wet[0].take(chunk).maxOf { abs(it) }, wet[1].take(chunk).maxOf { abs(it) })

    @Test
    fun `activates on a recipe with an effect and drains after the fade`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val r = recipe()
        assertTrue(bus.isIdle)
        bus.onRecipe(r, main)
        assertEquals(TransitionEffectBus.State.ACTIVE, bus.stateForTest)
        assertTrue(!bus.isIdle)
        var at = 0L
        while (at < fade) { bus.step(r, at, main); at += chunk }
        assertEquals(TransitionEffectBus.State.DRAINING, bus.stateForTest)
        // Handoff: the recipe is gone, the tail keeps ringing on the same track.
        bus.onRecipe(null, main)
        bus.step(null, 0L, main, null)
        assertTrue(bus.wetPeak() > 0f, "tail audible after the recipe ended")
        // The tail stops at its bound (2.5 s) and the bus goes idle.
        repeat(130) { bus.step(null, 0L, main, null) }
        assertTrue(bus.isIdle)
        bus.step(null, 0L, main, null)
        assertEquals(0f, bus.wetPeak())
    }

    @Test
    fun `a noise riser recipe runs on the bus, is silent early and loud late, and ends with the window`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val base = TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, fade + 24_000, BeatSyncConfig(false, 0f))
        val r = AutomixRecipeBuilder.build(
            base, fade, ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.START_BASS_SWAP, FilterMode.NOISE_OUT_END, EffectMode.NONE),
            null, 24_000.0,
        )
        assertEquals(EffectType.NOISE, r.effect?.type)
        bus.onRecipe(r, main)
        assertEquals(TransitionEffectBus.State.ACTIVE, bus.stateForTest)
        var at = 0L
        var earlyPeak = 0f
        var latePeak = 0f
        while (at < fade) {
            bus.step(r, at, main)
            if (at < fade / 4) earlyPeak = maxOf(earlyPeak, bus.wetPeak())
            if (at > fade - 20_000) latePeak = maxOf(latePeak, bus.wetPeak())
            at += chunk
        }
        assertEquals(0f, earlyPeak)
        assertTrue(latePeak > 0.05f, "riser at the end: $latePeak")
        assertEquals(TransitionEffectBus.State.DRAINING, bus.stateForTest)
        repeat(8) { bus.step(null, 0L, main, null) }
        assertTrue(bus.isIdle, "no ringing tail after the riser")
    }

    @Test
    fun `a riser stopped while loud fades over its full 30 ms across chunks instead of cutting`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val base = TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, fade + 24_000, BeatSyncConfig(false, 0f))
        val r = AutomixRecipeBuilder.build(
            base, fade, ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.START_BASS_SWAP, FilterMode.NOISE_OUT_END, EffectMode.NONE),
            null, 24_000.0,
        )
        bus.onRecipe(r, main)
        var at = 0L
        while (at < fade - 20_000) { bus.step(r, at, main); at += chunk }
        assertTrue(bus.wetPeak() > 0.05f, "riser loud before the stop")
        // The track is skipped: the recipe goes away mid-riser.
        bus.onRecipe(null, main)
        bus.step(null, 0L, main, null)
        // 960 of the 1,440 fade samples have passed; the bus must keep going rather than reset at a third of the level.
        assertTrue(!bus.isIdle, "bus reset before the fade finished")
        bus.step(null, 0L, main, null)
        val rest = 1_440 - chunk
        for (c in 0..1) for (i in rest until chunk) assertEquals(0f, bus.wet[c][i], "noise after the fade at $i")
        repeat(2) { bus.step(null, 0L, main, null) }
        assertTrue(bus.isIdle)
    }

    @Test
    fun `a tape stop recipe is silent until the cut, plays the slowing outgoing track, and ends with the window`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val base = TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, fade + 24_000, BeatSyncConfig(false, 0f))
        val r = AutomixRecipeBuilder.build(
            base, fade, ResolvedAxes(VolumeMode.FADE_IN_CUT_OUT, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.TAPE_STOP),
            null, null,
        )
        assertEquals(EffectType.TAPE_STOP, r.effect?.type)
        bus.onRecipe(r, main)
        assertEquals(TransitionEffectBus.State.ACTIVE, bus.stateForTest)
        val cut = fade - 48_000L
        var at = 0L
        var earlyPeak = 0f
        var stopPeak = 0f
        while (at < fade) {
            bus.step(r, at, main)
            if (at + chunk < cut) earlyPeak = maxOf(earlyPeak, bus.wetPeak())
            if (at >= cut + 960 && at < cut + 20_000) stopPeak = maxOf(stopPeak, bus.wetPeak())
            at += chunk
        }
        assertEquals(0f, earlyPeak)
        assertTrue(stopPeak > 0.1f, "the stop is audible after the cut: $stopPeak")
        assertEquals(TransitionEffectBus.State.DRAINING, bus.stateForTest)
        repeat(4) { bus.step(null, 0L, main, null) }
        assertTrue(bus.isIdle, "no ringing tail after the stop")
    }

    @Test
    fun `no effect or no allocation leaves the bus idle`() {
        val noEffect = TransitionEffectBus().apply { ensureAllocated() }
        noEffect.onRecipe(recipe(EffectMode.NONE), track())
        assertTrue(noEffect.isIdle)
        val cold = TransitionEffectBus()
        cold.onRecipe(recipe(), track())
        assertTrue(cold.isIdle, "effects never start before ensureAllocated")
    }

    @Test
    fun `the handoff owner may keep the tail but a different track releases it`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val outgoing = track()
        val clone = track()
        val r = recipe()
        bus.onRecipe(r, outgoing)
        var at = 0L
        while (at < fade) { bus.step(r, at, outgoing); at += chunk }
        bus.setOwner(clone)
        bus.onRecipe(null, outgoing)
        bus.step(null, 0L, outgoing, null) // still the old track, owner announced
        assertEquals(TransitionEffectBus.State.DRAINING, bus.stateForTest)
        bus.step(null, 0L, clone, null) // the clone took over
        assertEquals(TransitionEffectBus.State.DRAINING, bus.stateForTest)
        bus.step(null, 0L, track(), null) // someone else started playing
        assertEquals(TransitionEffectBus.State.RELEASING, bus.stateForTest)
        repeat(3) { bus.step(null, 0L, track(), null) }
        assertTrue(bus.isIdle)
    }

    @Test
    fun `a burst of commands cannot lose the release`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val r = recipe()
        bus.onRecipe(r, main)
        bus.step(r, 0L, main)
        bus.setOwner(track())
        bus.requestRelease()
        bus.setOwner(track())
        bus.step(r, chunk.toLong(), main)
        assertEquals(TransitionEffectBus.State.RELEASING, bus.stateForTest)
    }

    @Test
    fun `commands posted from another thread are all seen`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val r = recipe()
        val owner = track()
        repeat(200) {
            bus.onRecipe(r, main)
            bus.step(r, 0L, main)
            val go = CountDownLatch(1)
            val t = Thread {
                go.await()
                repeat(50) { bus.setOwner(owner) }
                bus.requestRelease()
            }
            t.start()
            go.countDown()
            t.join()
            repeat(4) { bus.step(r, 0L, main) }
            assertTrue(bus.isIdle, "release lost on iteration $it")
        }
    }

    @Test
    fun `a new recipe waits for the old tail to release, then starts`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val first = recipe()
        bus.onRecipe(first, main)
        var at = 0L
        while (at < fade) { bus.step(first, at, main); at += chunk }
        val second = recipe(EffectMode.ECHO_HALF_CUT_END)
        bus.onRecipe(second, main)
        assertEquals(TransitionEffectBus.State.RELEASING, bus.stateForTest)
        repeat(3) { bus.step(second, 0L, main) }
        assertEquals(TransitionEffectBus.State.ACTIVE, bus.stateForTest)
    }

    @Test
    fun `reset drops the effect immediately`() {
        val bus = TransitionEffectBus().apply { ensureAllocated() }
        val main = track()
        val r = recipe()
        bus.onRecipe(r, main)
        bus.step(r, 0L, main)
        bus.requestReset()
        bus.step(r, chunk.toLong(), main)
        assertTrue(bus.isIdle)
        assertEquals(0f, bus.wetPeak())
    }
}
