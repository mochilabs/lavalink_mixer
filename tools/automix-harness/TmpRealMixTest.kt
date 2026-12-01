package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory
import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.local.LocalAudioSourceManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.lavalink.api.IPlayer
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

class TmpRealMixTest {
    private fun load(m: DefaultAudioPlayerManager, f: File): AudioTrack {
        val fut = CompletableFuture<AudioTrack>()
        m.loadItem(f.absolutePath, object : AudioLoadResultHandler {
            override fun trackLoaded(track: AudioTrack) { fut.complete(track) }
            override fun playlistLoaded(playlist: AudioPlaylist) { fut.completeExceptionally(IllegalStateException()) }
            override fun noMatches() { fut.completeExceptionally(IllegalStateException("missing")) }
            override fun loadFailed(exception: FriendlyException) { fut.completeExceptionally(exception) }
        })
        return fut.get(30, TimeUnit.SECONDS)
    }

    @Test
    fun render() {
        val a = File(System.getenv("MIX_A")); val b = File(System.getenv("MIX_B")); val out = File(System.getenv("MIX_OUT"))
        val fmt = StandardAudioDataFormats.DISCORD_PCM_S16_LE
        val manager = DefaultAudioPlayerManager().apply {
            registerSourceManager(LocalAudioSourceManager()); configuration.outputFormat = fmt
        }
        val config = MixerConfig().apply {
            crossfadeEnabled = true; crossfadeMs = 8000; fadeInMs = 0; maskMs = 0
            crossfadeMode = CrossfadeMode.AUTOMIX
            silenceSkipEnabled = true
        }
        val cap = TransitionLogCapture(8888L, debug = false)
        val pool = Executors.newFixedThreadPool(2)
        val mixer = GuildMixer(8888L, manager, config, pool)
        val player = manager.createPlayer()
        val raw = File(out.path + ".pcm")
        try {
            player.setFilterFactory(PcmFilterFactory { _, _, d -> mutableListOf(mixer.newFilter(d)) })
            val ip = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IPlayer::class.java)) { _, m, args ->
                when (m.name) {
                    "getGuildId" -> 8888L; "getAudioPlayer" -> player; "getTrack" -> player.playingTrack
                    "isPlaying" -> player.playingTrack != null
                    "play" -> { player.playTrack(args!![0] as AudioTrack); null }
                    "stop" -> { player.stopTrack(); null }
                    else -> null
                }
            } as IPlayer
            mixer.attachMain(ip)
            val ta = load(manager, a); val tb = load(manager, b)
            player.playTrack(ta)
            mixer.queueNext(CompletableFuture.completedFuture(tb))
            pool.execute {
                try {
                    var n = 0
                    while (!(AnalysisCaches.trim.contains(tb.identifier) && AnalysisCaches.bpmHead.contains(tb.identifier)) && n++ < 120) {
                        mixer.analyzeBlocking(tb.makeClone()); Thread.sleep(1000)
                    }
                } catch (e: Throwable) { println("ANALYZE_B_FAILED $e") }
            }
            val idB = tb.identifier; val idA = ta.identifier
            val t0 = System.nanoTime()
            while (System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(240)) {
                mixer.poll(); Thread.sleep(200)
                if (AnalysisCaches.trim.contains(idB) && AnalysisCaches.bpmHead.contains(idB) && AnalysisCaches.featuresHead.contains(idB) &&
                    AnalysisCaches.bpmTail.contains(idA) && AnalysisCaches.featuresTail.contains(idA)) break
            }
            println("WAITED ${(System.nanoTime() - t0) / 1e9}s trimB=${AnalysisCaches.trim.contains(idB)} bpmB=${AnalysisCaches.bpmHead[idB]?.bpm} bpmA=${AnalysisCaches.bpmTail[idA]?.bpm}")
            val paceFrom = (ta.duration / 1000 - 45).coerceAtLeast(0) * 192000L
            val paceTo = (ta.duration / 1000 + 20) * 192000L
            val frame = MutableAudioFrame(ByteBuffer.allocate(fmt.maximumChunkSize()))
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(20)
            var frames = 0L; var handed = false; var bytes = 0L
            raw.outputStream().buffered().use { o ->
                while (System.nanoTime() < deadline) {
                    if (!handed && player.playingTrack != null && player.playingTrack !== ta) { handed = true; println("HANDOFF at ${bytes / 192000.0}s") }
                    if (bytes in paceFrom..paceTo) Thread.sleep(20)
                    if (player.provide(frame)) {
                        if (frame.dataLength > 0) { o.write(frame.data, 0, frame.dataLength); bytes += frame.dataLength }
                        frames++; mixer.drain(); if (frames % 5L == 0L) mixer.poll()
                    } else { mixer.poll(); Thread.sleep(1) }
                    if (handed && player.playingTrack == null) break
                }
            }
            cap.messages.filter { it.second.startsWith("crossfade guild") || it.second.contains("analysis guild") }.forEach { println("LOG ${it.second.replace(Regex("outgoing=\\{[^}]*\\}|incoming=\\{[^}]*\\}"), "")}") }
            println("RENDERED_BYTES=$bytes handed=$handed seconds=${bytes / 192000.0}")
        } finally {
            mixer.destroy(); player.destroy(); manager.shutdown(); pool.shutdownNow()
        }
    }
}
