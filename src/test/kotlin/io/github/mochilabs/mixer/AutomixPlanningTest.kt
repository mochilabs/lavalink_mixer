package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AutomixPlanningTest {
    private class FakeTrack {
        val id = "automix-plan-${UUID.randomUUID()}"
        val track: AudioTrack = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioTrack::class.java)) { proxy, method, args ->
            when (method.name) {
                "getInfo" -> AudioTrackInfo("fixture", "fixture", 30_000, id, false, "fixture", null, null)
                "getIdentifier" -> id
                "getDuration" -> 30_000L
                "getPosition" -> 0L
                "isSeekable" -> true
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> null
            }
        } as AudioTrack
    }

    private class Fixture(mode: CrossfadeMode, enabled: Boolean = true, curve: RampCurve = RampCurve.EQUAL_POWER) : AutoCloseable {
        val manager = DefaultAudioPlayerManager()
        val mixer = GuildMixer(94949, manager, MixerConfig().apply {
            crossfadeMode = mode
            crossfadeEnabled = enabled
            crossfadeMs = 5000
            crossfadeCurve = curve
        }, Executor { })
        private val method = GuildMixer::class.java.getDeclaredMethod(
            "planCrossfadeLocked", AudioTrack::class.java, AudioTrack::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        private val lock = GuildMixer::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(mixer)

        fun plan(out: AudioTrack, inc: AudioTrack?, contentEndMs: Long = 30_000L): CrossfadePlan? =
            synchronized(lock) { method.invoke(mixer, out, inc, contentEndMs) as CrossfadePlan? }

        override fun close() {
            TransitionMemory.global.clear(94949)
            mixer.destroy()
            manager.shutdown()
        }
    }

    private fun seed(out: FakeTrack, inc: FakeTrack, bpmOut: Float = 120f, bpmIn: Float = 120f) {
        AnalysisCaches.bpm[out.id] = BpmDetector.BpmResult(bpmOut, 0L, 0.9f)
        AnalysisCaches.bpm[inc.id] = BpmDetector.BpmResult(bpmIn, 0L, 0.9f)
        AnalysisCaches.bpmTail[out.id] = ExtendedBeatGrid(bpmOut, 0L, 0.9f)
        AnalysisCaches.bpmHead[out.id] = ExtendedBeatGrid(bpmOut, 0L, 0.9f)
        AnalysisCaches.bpmHead[inc.id] = ExtendedBeatGrid(bpmIn, 0L, 0.9f)
        val f = TransitionFeatures(0, 30_000, 0.2f, 0.9f, KeyEstimate.Candidate(0, KeyMode.MAJOR, 0.6f), emptyList(), endRms = 0.05f)
        AnalysisCaches.featuresHead[out.id] = f
        AnalysisCaches.featuresTail[out.id] = f
        AnalysisCaches.featuresHead[inc.id] = f
        AnalysisCaches.featuresTail[inc.id] = f
    }

    @Test
    fun `simple mode plans a plain fade with no recipe`() {
        Fixture(CrossfadeMode.SIMPLE).use { f ->
            val plan = assertNotNull(f.plan(FakeTrack().track, FakeTrack().track))
            assertNull(plan.recipe)
            assertEquals("simple_mode", plan.fallbackReason)
            assertEquals(5000L, plan.durationMs)
        }
    }

    @Test
    fun `crossfade off plans nothing even in automix mode`() {
        Fixture(CrossfadeMode.AUTOMIX, enabled = false).use { f ->
            assertNull(f.plan(FakeTrack().track, FakeTrack().track))
        }
    }

    @Test
    fun `automix builds axes without any beat analysis`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            val plan = assertNotNull(f.plan(FakeTrack().track, FakeTrack().track))
            val recipe = assertNotNull(plan.recipe)
            val axes = assertNotNull(recipe.axes, "no grids or features still gets a decided transition")
            assertEquals(recipe.fadeSamples, 5000L * 48)
            assertNotNull(plan.axesNote)
            // Nothing is known, so volume and EQ stay safe, but one tempo-free sweep or the reverb still runs.
            assertEquals(VolumeMode.SMOOTH_CROSSFADE, axes.volume)
            assertEquals(EqMode.CENTER_BASS_SWAP, axes.eq)
            assertTrue(axes.filter != FilterMode.NONE || axes.effect != EffectMode.NONE, axes.describe())
            assertTrue(axes.filter in setOf(FilterMode.NONE, FilterMode.LOWPASS_OUT), axes.describe())
            assertTrue(axes.effect in setOf(EffectMode.NONE, EffectMode.REVERB_OUT_END), axes.describe())
        }
    }

    @Test
    fun `a missing incoming track still gets a window recipe`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            val plan = assertNotNull(f.plan(FakeTrack().track, null))
            assertNotNull(plan.recipe?.axes)
            assertEquals("missing_incoming_track", plan.recipe?.reason)
        }
    }

    @Test
    fun `repeated polls reuse one choice and do not write history`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            val out = FakeTrack()
            val inc = FakeTrack()
            seed(out, inc)
            val first = assertNotNull(f.plan(out.track, inc.track)?.recipe?.axes)
            repeat(10) { assertEquals(first, f.plan(out.track, inc.track)?.recipe?.axes) }
            assertTrue(TransitionMemory.global.historyAxes(94949).volume.isEmpty(), "planning is not playing; history is written at overlap start")
        }
    }

    @Test
    fun `the fade curve setting does not reshape an automix recipe`() {
        val out = FakeTrack()
        val inc = FakeTrack()
        seed(out, inc)
        val ramps = CrossfadeMode.entries.let { _ ->
            listOf(RampCurve.EQUAL_POWER, RampCurve.LINEAR).map { curve ->
                Fixture(CrossfadeMode.AUTOMIX, curve = curve).use { f ->
                    assertNotNull(f.plan(out.track, inc.track)?.recipe).volumeRamps.map { it.curve }
                }
            }
        }
        assertEquals(ramps[0], ramps[1])
    }

    @Test
    fun `synced tracks keep the planner's window and beat sync under automix`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            val out = FakeTrack()
            val inc = FakeTrack()
            seed(out, inc, 120f, 124f)
            val plan = assertNotNull(f.plan(out.track, inc.track))
            val recipe = assertNotNull(plan.recipe)
            assertNotNull(recipe.axes)
            assertTrue(recipe.fadeSamples <= recipe.totalSamples)
            if (recipe.sync.enabled) {
                assertTrue(plan.beatMatched)
                assertEquals("beat_matched", plan.transitionKind)
                assertTrue(recipe.sync.recoverySamples >= 0L)
            }
            assertSame(recipe, plan.recipe)
        }
    }

    @Test
    fun `a downbeat cut keeps its recipe and reports fixed axes`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            val out = FakeTrack()
            val inc = FakeTrack()
            // 90 vs 150 bpm is far outside the sync margin; confident downbeats and loud audio select the bar-line cut.
            AnalysisCaches.bpm[out.id] = BpmDetector.BpmResult(90f, 0L, 0.9f)
            AnalysisCaches.bpm[inc.id] = BpmDetector.BpmResult(150f, 0L, 0.9f)
            AnalysisCaches.bpmTail[out.id] = ExtendedBeatGrid(90f, 0L, 0.9f, downbeatSample = 0L, downbeatConfidence = 0.9f)
            AnalysisCaches.bpmHead[out.id] = AnalysisCaches.bpmTail[out.id]!!
            AnalysisCaches.bpmHead[inc.id] = ExtendedBeatGrid(150f, 0L, 0.9f, downbeatSample = 0L, downbeatConfidence = 0.9f)
            val loud = TransitionFeatures(0, 30_000, 0.5f, 0.9f, KeyEstimate.Candidate(0, KeyMode.MAJOR, 0.6f), emptyList(), endRms = 0.4f)
            for (id in listOf(out.id, inc.id)) {
                AnalysisCaches.featuresHead[id] = loud
                AnalysisCaches.featuresTail[id] = loud
            }
            val recipe = assertNotNull(f.plan(out.track, inc.track)?.recipe)
            assertEquals(TransitionStrategy.DOWNBEAT_CUT, recipe.strategy)
            assertNull(recipe.axes, "a 10 ms cut runs the planner's own recipe")
            assertEquals(
                ResolvedAxes(VolumeMode.FADE_IN_CUT_OUT, EqMode.QUICK_BASS_CUT, FilterMode.NONE, EffectMode.NONE),
                recipe.reportedAxes,
            )
        }
    }

    @Test
    fun `automix mode switches analysis on and off with crossfade`() {
        Fixture(CrossfadeMode.AUTOMIX).use { f ->
            assertTrue(f.mixer.automixActive)
            f.mixer.crossfadeMode = CrossfadeMode.SIMPLE
            assertTrue(!f.mixer.automixActive)
        }
    }

    @Test
    fun `unseekable incoming track falls back to gapless advance`() {
        val unseekable = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioTrack::class.java)) { proxy, method, args ->
            when (method.name) {
                "getInfo" -> AudioTrackInfo("stream", "stream", Long.MAX_VALUE, "stream-id", true, "stream", null, null)
                "getIdentifier" -> "stream-id"
                "getDuration" -> Long.MAX_VALUE
                "getPosition" -> 0L
                "isSeekable" -> false
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> null
            }
        } as AudioTrack
        for (mode in listOf(CrossfadeMode.SIMPLE, CrossfadeMode.AUTOMIX)) {
            Fixture(mode).use { f ->
                assertNull(f.plan(FakeTrack().track, unseekable), "$mode must fall back to gapless for unseekable incoming tracks")
                assertEquals("preserve", f.mixer.transitionStatus.kind)
                assertEquals("incoming_unseekable", f.mixer.transitionStatus.reason)
            }
        }
    }
}
