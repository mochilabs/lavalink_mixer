package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.lavalink.api.IPlayer
import kotlinx.serialization.json.JsonObjectBuilder
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProtocolPrefetchTest {
    private class Fixture(
        private val durationMs: Long = 120_000L,
        private val initialPositionMs: Long = 50_000L,
        private val crossfadeDurationMs: Long = 5_000L,
        private val leadMs: Long = 20_000L,
    ) : AutoCloseable {
        var position = initialPositionMs
        val event = CountDownLatch(1)
        val secondEvent = CountDownLatch(1)
        val eventCount = AtomicInteger()
        val track = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioTrack::class.java)) { _, method, _ ->
            when (method.name) {
                "getDuration" -> durationMs
                "getPosition" -> position
                else -> null
            }
        } as AudioTrack
        val controller = ProtocolController(object : MixerCore {
            override val guildId = 71L
            override val lock = Any()
            override val playerMutationLock = Any()
            override val playerManager: AudioPlayerManager get() = error("not needed")
            override val mainPlayer: IPlayer? = null
            override val playingTrack: AudioTrack get() = track
            override val crossfadeMs = crossfadeDurationMs
            override val prefetchLeadMs = leadMs
            override val isXfadeActive = false
            override val isOverlayActive = false
            override fun safePosition(track: AudioTrack) = position
            override fun clearNextLocked() = Unit
            override fun preloadArmedTrackLocked(track: AudioTrack) = Unit
            override fun scheduleArmedAnalysis(track: AudioTrack) = Unit
            override fun clearMaskingLocked() = Unit
            override fun restoreUnityGainAfterStopLocked() = Unit
            override fun syncPlayingStateOnResetLocked(playing: AudioTrack?) = Unit
            override fun abortXfadeOutsideLock(reason: String) = Unit
            override fun cancelOverlayOutsideLock() = false
            override fun notifyEvent(type: String, body: JsonObjectBuilder.() -> Unit) {
                if (type == "MixerNeedNextTrackEvent") {
                    if (eventCount.incrementAndGet() == 1) event.countDown() else secondEvent.countDown()
                }
            }
        })
        init { controller.playbackState = PlaybackState.PLAYING }
        override fun close() = controller.shutdown()
    }

    @Test
    fun `default automix prefetch lead is 20s instead of 2x bpmScanMs`() {
        val manager = DefaultAudioPlayerManager()
        val mixer = GuildMixer(72L, manager, MixerConfig().apply {
            crossfadeEnabled = true
            crossfadeMode = CrossfadeMode.AUTOMIX
            bpmScanMs = 30_000L
        }, java.util.concurrent.Executor { })
        try {
            assertEquals(20_000L, mixer.automixPrefetchLeadMs)
            val protocolField = GuildMixer::class.java.getDeclaredField("protocol").apply { isAccessible = true }
            val protocol = protocolField.get(mixer) as ProtocolController
            val coreField = ProtocolController::class.java.getDeclaredField("core").apply { isAccessible = true }
            val core = coreField.get(protocol) as MixerCore
            assertEquals(20_000L, core.prefetchLeadMs)
            mixer.crossfadeMode = CrossfadeMode.SIMPLE
            assertEquals(7_000L, core.prefetchLeadMs)
        } finally {
            mixer.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `BPM scan prefetches next track before the final crossfade window`() {
        Fixture(durationMs = 120_000L, initialPositionMs = 95_000L, leadMs = 20_000L).use { f ->
            f.controller.checkJitWindow()
            assertTrue(f.event.await(1, TimeUnit.SECONDS), "automix should prefetch at crossfadeMs + 20s remaining")
        }
    }

    @Test
    fun `short track waits for minimum elapsed time before requesting next track`() {
        // duration = 24_000 <= tWindow (25_000); minElapsed = min(15_000, 8_000, 17_000) = 8_000.
        Fixture(durationMs = 24_000L, initialPositionMs = 0L, crossfadeDurationMs = 5_000L, leadMs = 20_000L).use { f ->
            f.controller.checkJitWindow()
            assertFalse(f.event.await(200, TimeUnit.MILLISECONDS), "must not fire immediately at track start")

            f.position = 7_999L
            f.controller.checkJitWindow()
            assertFalse(f.event.await(200, TimeUnit.MILLISECONDS), "must wait until minElapsedMs")

            f.position = 8_000L
            f.controller.checkJitWindow()
            assertTrue(f.event.await(1, TimeUnit.SECONDS), "must fire once minElapsedMs is reached")
        }
    }

    @Test
    fun `invalidate respects the short track minimum elapsed guard`() {
        Fixture(durationMs = 24_000L, initialPositionMs = 3_000L, crossfadeDurationMs = 5_000L, leadMs = 20_000L).use { f ->
            assertIs<ArmResult.Success>(f.controller.arm(1, "empty-early", null, true))
            val earlyInv = assertIs<InvalidateResult.Success>(f.controller.invalidate(2, "inv-early"))
            assertFalse(earlyInv.refiredNeedNext, "invalidate early in a short track must not refire immediately")

            f.position = 8_000L
            val readyInv = assertIs<InvalidateResult.Success>(f.controller.invalidate(3, "inv-ready"))
            assertTrue(readyInv.refiredNeedNext, "invalidate past minElapsedMs must refire")
            assertTrue(f.event.await(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `queue changes after an early empty arm request the next track again`() {
        Fixture(durationMs = 120_000L, initialPositionMs = 50_000L, leadMs = 67_000L).use { f ->
            f.controller.checkJitWindow()
            assertTrue(f.event.await(1, TimeUnit.SECONDS))
            assertIs<ArmResult.Success>(f.controller.arm(1, "empty", null, true))
            f.position = 60_000L
            val invalidated = assertIs<InvalidateResult.Success>(f.controller.invalidate(2, "changed"))
            assertTrue(invalidated.refiredNeedNext, "the new queue head must be requested before the old 12s window")
            assertTrue(f.secondEvent.await(1, TimeUnit.SECONDS), "the refire must dispatch after the first event")
        }
    }

    @Test
    fun `actionQueue submissions after shutdown do not throw RejectedExecutionException`() {
        Fixture(durationMs = 120_000L, initialPositionMs = 50_000L, leadMs = 67_000L).use { f ->
            f.controller.shutdown()

            f.controller.checkJitWindow()

            val invalidated = assertIs<InvalidateResult.Success>(f.controller.invalidate(1, "inv-after-shutdown"))
            assertTrue(invalidated.refiredNeedNext)

            assertIs<OverrideResult.Success>(f.controller.override(2, "stop-after-shutdown", "STOP", null))
            assertIs<OverrideResult.Success>(
                f.controller.override(3, "play-after-shutdown", "PLAY_NOW", f.track, "encoded"),
            )

            assertIs<ResetResult.Success>(f.controller.reset(4, "reset-for-delayed-jit", windowOpenGraceMs = 1500L))
            f.controller.checkJitWindow()
        }
    }
}
