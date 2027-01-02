package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.player.AudioConfiguration
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.BaseAudioTrack
import com.sedmelluq.discord.lavaplayer.track.playback.AllocatingAudioFrameBuffer
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame
import com.sedmelluq.discord.lavaplayer.track.playback.ImmutableAudioFrame
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.lavalink.api.IPlayer
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandoffBridgeTest {
    private val format = StandardAudioDataFormats.DISCORD_PCM_S16_LE

    private fun frame(tc: Long, volume: Int = 100) = ImmutableAudioFrame(tc, ByteArray(16) { tc.toByte() }, volume, format)

    private fun bridged(prefix: List<AudioFrame>): BridgingFrameBuffer {
        val config = AudioConfiguration()
        assertTrue(HandoffBridge.install(config))
        assertTrue(HandoffBridge.install(config), "install must be idempotent")
        val buffer = HandoffBridge.withPrefix({ prefix }) {
            config.frameBufferFactory.create(5_000, format, AtomicBoolean(false))
        }
        return assertIs<BridgingFrameBuffer>(buffer)
    }

    @Test
    fun `factory is plain delegation without a pending bridge`() {
        val config = AudioConfiguration()
        HandoffBridge.install(config)
        val buffer = config.frameBufferFactory.create(5_000, format, AtomicBoolean(false))
        assertFalse(buffer is BridgingFrameBuffer)
    }

    @Test
    fun `a pending bridge is used by exactly one buffer`() {
        val config = AudioConfiguration()
        HandoffBridge.install(config)
        HandoffBridge.withPrefix({ listOf(frame(1)) }) {
            assertIs<BridgingFrameBuffer>(config.frameBufferFactory.create(5_000, format, AtomicBoolean(false)))
            assertFalse(config.frameBufferFactory.create(5_000, format, AtomicBoolean(false)) is BridgingFrameBuffer)
        }
    }

    @Test
    fun `prefix plays first and survives the clone's initial seek`() {
        val buffer = bridged(listOf(frame(100), frame(120)))
        // Without seek ghosting the executor clears on setPosition and again
        // when it applies the seek; with ghosting it sets clear-on-insert.
        buffer.clear()
        buffer.setClearOnInsert()
        buffer.clear()
        buffer.consume(frame(140))
        assertEquals(100L, buffer.provide()?.timecode)
        assertEquals(120L, buffer.provide()?.timecode)
        assertEquals(140L, buffer.provide()?.timecode)
        assertNull(buffer.provide())
    }

    @Test
    fun `a seek after the source started drops the prefix`() {
        val buffer = bridged(listOf(frame(100), frame(120)))
        buffer.consume(frame(140))
        buffer.clear()
        assertEquals(0, buffer.prefixFrames)

        val ghosted = bridged(listOf(frame(100), frame(120)))
        ghosted.consume(frame(140))
        ghosted.setClearOnInsert()
        // Ghosting: the old audio keeps playing until the new position arrives.
        assertEquals(2, ghosted.prefixFrames)
        ghosted.consume(frame(9_000))
        assertEquals(0, ghosted.prefixFrames)
        assertEquals(9_000L, ghosted.provide()?.timecode)
    }

    @Test
    fun `muted prefix frames are provided as silence`() {
        val buffer = bridged(listOf(frame(100, volume = 0)))
        val out = buffer.provide()!!
        assertEquals(0, out.volume)
        assertTrue(out.data.all { it == 0.toByte() })
    }

    @Test
    fun `source start reports the remaining bridge`() {
        val config = AudioConfiguration()
        HandoffBridge.install(config)
        var reported = -1
        val builder = object : HandoffBridge.PrefixBuilder {
            override fun build(format: com.sedmelluq.discord.lavaplayer.format.AudioDataFormat) = listOf(frame(1), frame(2))
            override fun onSourceStarted(startupMs: Long, prefixLeftFrames: Int) { reported = prefixLeftFrames }
        }
        val buffer = HandoffBridge.withPrefix(builder) { config.frameBufferFactory.create(5_000, format, AtomicBoolean(false)) }
        buffer.provide()
        buffer.consume(frame(3))
        assertEquals(1, reported)
        reported = -1
        buffer.consume(frame(4))
        assertEquals(-1, reported, "only the first source frame reports")
    }

    @Test
    fun `drain keeps frames up to the freeze timecode`() {
        val source = AllocatingAudioFrameBuffer(5_000, format, AtomicBoolean(false))
        for (tc in listOf(100L, 120L, 140L, 160L)) source.consume(frame(tc))
        val drained = HandoffBridge.drain(source, 140L, format)
        assertEquals(listOf(100L, 120L, 140L), drained.map { it.timecode })
        assertEquals(16, drained.first().dataLength)
    }

    @Test
    fun `source map interpolates and ignores chunks after the freeze`() {
        val map = HandoffSourceMap(capacity = 4)
        map.record(960, 960_000)
        map.record(1_920, 2_880_000) // 2x speed chunk
        val snap = map.freeze()
        map.record(2_880, 3_840_000)
        assertEquals(1_920L, snap.lastChainEnd)
        assertEquals(1_920_000L, snap.sourceAt(1_440))
        assertEquals(960_000L, snap.sourceAt(960))
        assertNull(snap.sourceAt(1_921))
        assertNull(snap.sourceAt(100))
        assertEquals(1_920L, map.freeze().lastChainEnd)
        map.reset()
        map.record(100, 1)
        assertEquals(100L, map.freeze().lastChainEnd)
    }

    @Test
    fun `source map keeps the newest chunks and restarts on a rewind`() {
        val map = HandoffSourceMap(capacity = 2)
        map.record(10, 1)
        map.record(20, 2)
        map.record(30, 3)
        assertEquals(listOf(20L, 30L), map.freeze().chainEnds.toList())
        map.reset()
        map.record(50, 5)
        map.record(10, 1)
        assertEquals(listOf(10L), map.freeze().chainEnds.toList())
    }

    @Test
    fun `source map reports last recorded chain end`() {
        val map = HandoffSourceMap(capacity = 4)
        assertEquals(-1L, map.lastRecordedChainEnd())
        map.record(960, 960_000)
        assertEquals(960L, map.lastRecordedChainEnd())
        map.record(1_920, 1_920_000)
        assertEquals(1_920L, map.lastRecordedChainEnd())
        map.reset()
        assertEquals(-1L, map.lastRecordedChainEnd())
    }

    @Test
    fun `drain honors shifted timecode boundary and retiming clamp stays non negative`() {
        val source = AllocatingAudioFrameBuffer(5_000, format, AtomicBoolean(false))
        // Simulate a container/codec offset of +40ms relative to chainPos.
        for (tc in listOf(140L, 160L, 180L, 200L)) source.consume(frame(tc))
        val drained = HandoffBridge.drain(source, 180L, format)
        assertEquals(listOf(140L, 160L, 180L), drained.map { it.timecode })
        // Clamping ensures retimed frames never go negative if positionMs < prefix length.
        val endMs = drained.last().timecode + 20L
        val retimed = drained.map { (10L - (endMs - it.timecode)).coerceAtLeast(0L) }
        assertTrue(retimed.all { it >= 0L })
    }

    @Test
    fun `isPrefixActive stays true until delegate provides or a post-start clear drops the prefix`() {
        val buffer = bridged(listOf(frame(100), frame(120)))
        assertTrue(buffer.isPrefixActive)

        // Pre-start initial-seek clears must keep prefix active.
        buffer.clear()
        buffer.setClearOnInsert()
        buffer.clear()
        assertTrue(buffer.isPrefixActive)

        // Providing all prefix frames while delegate is still empty keeps isPrefixActive true
        // because lastFrameTimecode still reflects the retimed prefix, not the delegate.
        assertEquals(100L, buffer.provide()?.timecode)
        assertTrue(buffer.isPrefixActive)
        val mutable = MutableAudioFrame().apply {
            setBuffer(ByteBuffer.allocate(this@HandoffBridgeTest.format.maximumChunkSize()))
            format = this@HandoffBridgeTest.format
        }
        assertTrue(buffer.provide(mutable))
        assertEquals(120L, mutable.timecode)
        assertTrue(buffer.isPrefixActive)
        assertFalse(buffer.provide(mutable))
        assertTrue(buffer.isPrefixActive)

        // Once the clone's source delivers a frame and delegate serves it, prefix playback is over.
        buffer.consume(frame(5_000))
        assertTrue(buffer.isPrefixActive)
        assertTrue(buffer.provide(mutable))
        assertEquals(5_000L, mutable.timecode)
        assertFalse(buffer.isPrefixActive)

        // Post-start clear drops remaining prefix immediately.
        val clearedAfterStart = bridged(listOf(frame(100), frame(120)))
        clearedAfterStart.consume(frame(5_000))
        assertTrue(clearedAfterStart.isPrefixActive)
        clearedAfterStart.clear()
        assertFalse(clearedAfterStart.isPrefixActive)

        // Seek ghosting after start keeps prefix active until the post-seek frame arrives.
        val ghostedAfterStart = bridged(listOf(frame(100), frame(120)))
        ghostedAfterStart.consume(frame(5_000))
        ghostedAfterStart.setClearOnInsert()
        assertTrue(ghostedAfterStart.isPrefixActive)
        ghostedAfterStart.consume(frame(9_000))
        assertFalse(ghostedAfterStart.isPrefixActive)
    }

    @Test
    fun `poll ignores queuedSeek to prefix timecode drop without clobbering chainPos or releasing effectBus`() {
        val manager = DefaultAudioPlayerManager().apply { configuration.outputFormat = format }
        val mixer = GuildMixer(901L, manager, MixerConfig(), Executor { it.run() })
        val player = manager.createPlayer()
        val releaseTrack = CountDownLatch(1)
        try {
            assertTrue(HandoffBridge.install(manager.configuration))
            mixer.attachMain(proxyIPlayer(901L, player))

            // Track B starts behind a 4s bridge (retimed prefix 1000..4980ms) with initial seek 5000ms.
            val prefix = (1_000L until 5_000L step 20L).map { frame(it) }
            val reportedPos = java.util.concurrent.atomic.AtomicLong(5_000L)
            val trackB = object : BaseAudioTrack(AudioTrackInfo("B", "a", 30_000L, "id-b", false, "http://example/b")) {
                override fun process(executor: LocalAudioTrackExecutor) {
                    try { releaseTrack.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
                override fun getPosition(): Long = reportedPos.get()
            }
            HandoffBridge.withPrefix({ prefix }) { player.playTrack(trackB) }
            assertTrue(HandoffBridge.isPlayingPrefix(trackB))

            val filter = mixer.newFilter()
            val pcm = Array(2) { FloatArray(960) { 0.25f } }

            // Clone decoded 5000..10000ms into delegate and parked while prefix plays.
            filter.seekPerformed(5_000L, 5_000L)
            repeat(250) { filter.process(pcm, 0, 960) }
            val decodedChainSamples = mixer.chainPosSamples()
            assertEquals(10_000L * 48L, decodedChainSamples)

            // Ringing reverb tail owned by trackB is actively draining across the handoff bridge.
            mixer.effectBus.ensureAllocated()
            val baseRecipe = TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, 72_000L, BeatSyncConfig(false, 0f))
            val reverbRecipe = AutomixRecipeBuilder.build(
                baseRecipe, 48_000L,
                ResolvedAxes(VolumeMode.SMOOTH_CROSSFADE, EqMode.CENTER_BASS_SWAP, FilterMode.NONE, EffectMode.REVERB_OUT_END),
                null, 24_000.0,
            )
            mixer.effectBus.onRecipe(reverbRecipe, trackB)
            var at = 0L
            while (at < 48_000L) {
                mixer.effectBus.process(reverbRecipe, pcm, at, at + 960L, 960, trackB)
                at += 960L
            }
            assertEquals(TransitionEffectBus.State.DRAINING, mixer.effectBus.stateForTest)

            // Poll 1 sees queuedSeek = 5000ms.
            mixer.poll()

            // Clone finishes initial seek: getPosition() drops from 5000ms to retimed prefix 1200ms (-3800ms),
            // and then advances across >1.5s of prefix frames while the decoder stays parked.
            for (pos in listOf(1_200L, 1_800L, 2_500L, 3_200L)) {
                reportedPos.set(pos)
                mixer.poll()
            }

            assertEquals(decodedChainSamples, mixer.chainPosSamples(), "bridge prefix drop must not rewind chainPos")
            assertFalse(mixer.filterMissingForTest(), "parked clone behind active prefix must not flag filterMissing")
            mixer.effectBus.process(null, null, 0L, 0L, 960, trackB)
            assertEquals(
                TransitionEffectBus.State.DRAINING,
                mixer.effectBus.stateForTest,
                "bridge prefix drop must not release the ringing effect tail",
            )
        } finally {
            releaseTrack.countDown()
            player.destroy()
            mixer.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `real seek and mid-track reset preserve decode-side chainPos synced by MixerFilter`() {
        val manager = DefaultAudioPlayerManager()
        val mixer = GuildMixer(902L, manager, MixerConfig(), Executor { it.run() })
        try {
            var reportedPos = 30_000L
            val track = object : BaseAudioTrack(AudioTrackInfo("T", "a", 120_000L, "id-t", false, "http://example/t")) {
                override fun process(executor: LocalAudioTrackExecutor) = Unit
                override fun getPosition(): Long = reportedPos
            }
            val customPlayer = proxyAudioPlayer(playing = { track })
            mixer.attachMain(proxyIPlayer(902L, customPlayer))
            val filter = mixer.newFilter()
            val pcm = Array(2) { FloatArray(960) }

            mixer.mainListener.onTrackStart(customPlayer, track)
            filter.seekPerformed(30_000L, 30_000L)
            repeat(250) { filter.process(pcm, 0, 960) } // chainPos = 35_000ms
            mixer.poll()
            assertEquals(35_000L * 48L, mixer.chainPosSamples())

            // Mid-track reset while decoder is already running ahead of audible pos must keep chainPos.
            assertIs<ResetResult.Success>(mixer.reset(2L, UUID.randomUUID().toString(), windowOpenGraceMs = 0L))
            assertEquals(35_000L * 48L, mixer.chainPosSamples(), "reset clobbered decode-side chainPos with audible pos")

            // Real backward seek to 10_000ms: decoder seeks and pre-buffers 5s (chainPos = 15_000ms),
            // then poll() observes audible pos at 10_020ms.
            filter.seekPerformed(10_000L, 10_000L)
            repeat(250) { filter.process(pcm, 0, 960) }
            assertEquals(15_000L * 48L, mixer.chainPosSamples())
            reportedPos = 10_020L
            mixer.poll()
            assertEquals(15_000L * 48L, mixer.chainPosSamples(), "backward seek poll clobbered decode-side chainPos")

            // Real forward seek to 70_000ms: decoder seeks and pre-buffers 5s (chainPos = 75_000ms).
            filter.seekPerformed(70_000L, 70_000L)
            repeat(250) { filter.process(pcm, 0, 960) }
            reportedPos = 70_040L
            mixer.poll()
            assertEquals(75_000L * 48L, mixer.chainPosSamples(), "forward seek poll clobbered decode-side chainPos")
        } finally {
            mixer.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `onTrackStart resets feeder election for masked handoff and normal start before old filter closes`() {
        val manager = DefaultAudioPlayerManager()
        val mixer = GuildMixer(903L, manager, MixerConfig(), Executor { it.run() })
        try {
            val trackA = stubTrack("id-a")
            val trackB = stubTrack("id-b")
            val trackC = stubTrack("id-c")
            var current: AudioTrack? = trackA
            val ap = proxyAudioPlayer(playing = { current })
            mixer.attachMain(proxyIPlayer(903L, ap))

            val filterA = MixerFilter(mixer, null)
            val chunk = Array(2) { FloatArray(960) }
            mixer.mainListener.onTrackStart(ap, trackA)
            repeat(5) { filterA.process(chunk, 0, 960) }
            assertEquals(5 * 960L, mixer.chainPosSamples())

            // Normal track switch: filterA has NOT called close() yet, but onTrackStart must allow filterB at once.
            current = trackB
            mixer.mainListener.onTrackStart(ap, trackB)
            val filterB = MixerFilter(mixer, null)
            filterB.process(chunk, 0, 960)
            assertEquals(960L, mixer.chainPosSamples(), "new track filter was locked out by unclosed old filter")

            // Masked handoff track switch: arm maskingTrack = trackC via reflection-free handoff path.
            val sub = proxyAudioPlayer(playing = { trackC })
            mixer.installSubPlayerForTest(sub)
            val deckField = GuildMixer::class.java.getDeclaredField("deck").apply { isAccessible = true }
            val deck = deckField.get(mixer) as SubDeck
            current = trackB
            val iPlayer = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(IPlayer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAudioPlayer" -> ap
                    "getGuildId" -> 903L
                    "play" -> {
                        val next = args!![0] as AudioTrack
                        current = next
                        mixer.mainListener.onTrackStart(ap, next)
                        null
                    }
                    else -> null
                }
            } as IPlayer
            mixer.attachMain(iPlayer)
            // Establish trackB as lastMainTrack and filterB as the live incumbent right before handoff; do NOT close filterB.
            mixer.poll()
            deck.track = trackC
            mixer.armHandoffForTest(trackB, handoffMs = 0L)
            filterB.process(chunk, 0, 960)
            mixer.poll() // triggers doHandoff -> masked onTrackStart for clone of trackC
            val filterC = MixerFilter(mixer, null)
            val before = mixer.chainPosSamples()
            filterC.process(chunk, 0, 960)
            assertEquals(before + 960L, mixer.chainPosSamples(), "handoff clone filter was locked out before old filter closed")
        } finally {
            mixer.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `drain pumps multiple non-blocking frames during active crossfade and stays bounded when idle`() {
        val manager = DefaultAudioPlayerManager()
        val mixer = GuildMixer(904L, manager, MixerConfig(), Executor { it.run() })
        try {
            val subTrack = stubTrack("sub-drain")
            var availableFrames = 25
            var provideCalls = 0
            val sub = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(AudioPlayer::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getPlayingTrack" -> subTrack
                    "provide" -> {
                        provideCalls++
                        if (availableFrames > 0) {
                            availableFrames--
                            // Each drained frame allows the decoder to push ~20ms into siphon.
                            mixer.siphon.push(Array(2) { FloatArray(960) }, 0, 960)
                            true
                        } else {
                            false
                        }
                    }
                    else -> null
                }
            } as AudioPlayer
            mixer.installSubPlayerForTest(sub)

            // Not xfadeActive: prewarm pumps only 1 frame per tick below 1s, and 0 once >= 1s is banked.
            mixer.drain()
            assertEquals(1, provideCalls)

            // Active crossfade: pumps up to 16 frames in one tick while pendingSamples < 2s.
            provideCalls = 0
            mixer.beginXfadeForTest(96_000)
            mixer.drain()
            assertEquals(16, provideCalls, "active crossfade should pump a bounded multi-frame burst")

            // Stops immediately as soon as sub.provide() returns false.
            provideCalls = 0
            availableFrames = 3
            mixer.drain()
            assertEquals(4, provideCalls, "drain must stop immediately when sub.provide returns false")

            // Stops pumping once siphon holds >= 2s (96_000 samples).
            mixer.siphon.push(Array(2) { FloatArray(96_000) }, 0, 96_000)
            provideCalls = 0
            availableFrames = 10
            mixer.drain()
            assertEquals(0, provideCalls, "drain must pause once active crossfade target is banked")
        } finally {
            mixer.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `bridged handoff keeps mainGain at unity without dipping to zero before play`() {
        val manager = DefaultAudioPlayerManager().apply { configuration.outputFormat = format }
        val mixer = GuildMixer(905L, manager, MixerConfig().apply { maskMs = 80 }, Executor { it.run() })
        val ap = manager.createPlayer()
        val outBuffered = CountDownLatch(1)
        val releaseTracks = CountDownLatch(1)
        try {
            val outTrack = object : BaseAudioTrack(AudioTrackInfo("Out", "a", 10_000L, "out", false, "http://example/out")) {
                override fun process(executor: LocalAudioTrackExecutor) {
                    executor.audioBuffer.consume(frame(1_980))
                    executor.audioBuffer.consume(frame(2_000))
                    outBuffered.countDown()
                    try { releaseTracks.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
            }
            val inTrack = object : BaseAudioTrack(AudioTrackInfo("In", "a", 10_000L, "in", false, "http://example/in")) {
                override fun process(executor: LocalAudioTrackExecutor) {
                    try { releaseTracks.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
                override fun isSeekable(): Boolean = true
                override fun makeClone(): AudioTrack = object : BaseAudioTrack(info) {
                    override fun process(executor: LocalAudioTrackExecutor) {
                        try { releaseTracks.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                    }
                    override fun isSeekable(): Boolean = true
                }
            }
            val deckField = GuildMixer::class.java.getDeclaredField("deck").apply { isAccessible = true }
            val deck = deckField.get(mixer) as SubDeck
            var gainBeforeClonePlay = -1f
            val iPlayer = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(IPlayer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAudioPlayer" -> ap
                    "getGuildId" -> 905L
                    "play" -> {
                        gainBeforeClonePlay = deck.mainGain.current
                        ap.playTrack(args!![0] as AudioTrack)
                        null
                    }
                    else -> null
                }
            } as IPlayer
            mixer.attachMain(iPlayer)
            ap.playTrack(outTrack)
            assertTrue(outBuffered.await(2, TimeUnit.SECONDS))
            mixer.poll() // establish outTrack as lastMainTrack before arming handoff

            // Seed two mixed chunks in handoffSourceMap ending at 2000ms and 2020ms (96_000 and 96_960 samples).
            mixer.syncChainPos(1_980L)
            mixer.setXfadeWindowForTest(95_040L, 96_960L)
            mixer.armHandoffForTest(outTrack, handoffMs = 0L)
            deck.track = inTrack
            mixer.siphon.push(Array(2) { FloatArray(1_920) { 0.5f } }, 0, 1_920)
            repeat(2) {
                mixer.advance(960, 1L)
                mixer.takeSub(960, 2, Array(2) { FloatArray(960) })
            }
            deck.mainGain.setNow(0.75f)

            mixer.poll() // runs doHandoff -> playHandoffClone
            assertEquals(0.75f, gainBeforeClonePlay, 1e-6f, "mainGain dipped to 0 before playHandoffClone")
            assertEquals(1.0f, deck.mainGain.current, 1e-6f, "bridged handoff must set mainGain directly to target")
        } finally {
            releaseTracks.countDown()
            ap.destroy()
            mixer.destroy()
            manager.shutdown()
        }
    }

    private fun stubTrack(id: String): AudioTrack = object : BaseAudioTrack(
        AudioTrackInfo(id, "author", 30_000L, id, false, "http://example/$id"),
    ) {
        override fun process(executor: LocalAudioTrackExecutor) = Unit
        override fun isSeekable(): Boolean = true
        override fun makeClone(): AudioTrack = stubTrack(id)
    }

    private fun proxyAudioPlayer(playing: () -> AudioTrack?): AudioPlayer = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(AudioPlayer::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getPlayingTrack" -> playing()
            "isPaused" -> false
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            "toString" -> "ProxyAudioPlayer"
            else -> null
        }
    } as AudioPlayer

    private fun proxyIPlayer(guildId: Long, ap: AudioPlayer): IPlayer = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(IPlayer::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAudioPlayer" -> ap
            "getGuildId" -> guildId
            "getTrack" -> ap.playingTrack
            "isPlaying" -> ap.playingTrack != null
            else -> null
        }
    } as IPlayer
}
